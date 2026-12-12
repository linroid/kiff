package com.linroid.kiff.format

import com.linroid.kiff.KiffException

/**
 * The codec the content stream is packed with: LZ77 matching, then Huffman coding of what it found.
 * A region tree is packed with it too, as a stream of its own, where that makes a patch smaller.
 *
 * Matching alone, with its tokens written as varints, spends a whole byte on a literal however
 * common that byte is, and a whole byte on a length however predictable. On a real patch that left
 * about a fifth of the content on the table: 4.7 MB where gzip manages 3.7 from the same input, and
 * the difference is entirely the entropy coding gzip does and matching alone does not.
 *
 * Nothing here is bit-compatible with deflate, and it does not need to be - this codec is internal
 * to the patch format, which is what makes it a few hundred lines rather than a few thousand. The
 * distance buckets are deflate's thirty, extended by ten to reach a 1 MiB window; the length
 * buckets are Kiff's own, thirty-two of them covering 4 to 4,119 bytes.
 *
 * On rebuilt dex files the difference stream is mostly zeroes punctuated by changed references.
 * Many matches compete for those zeroes. [parseBlocks] uses the first pass's code lengths to
 * price different ways of covering them, still writing the same LZ77 and Huffman stream.
 */
internal object LzHuffman {

  /** Packs [data] as a patch stores it. */
  fun compress(data: ByteArray): ByteArray = pack(data, lazy = true)

  /**
   * About what [compress] packs [data] to, for weighing one way of describing bytes against
   * another. The encoder weighs several alternatives per region, so only the final stream gets
   * the more expensive search.
   */
  fun estimate(data: ByteArray): Int = pack(data, lazy = false).size

  /**
   * The whole bytes of a packed stream that go to the code lengths it opens with, however little
   * it holds. A stream packed with other content shares them, so its own share of [estimate] is
   * the rest.
   */
  val tableBytes: Int get() = TABLE_BITS / 8

  private fun pack(data: ByteArray, lazy: Boolean): ByteArray {
    if (data.isEmpty()) return ByteArray(0)
    val tokens = Tokens(data.size)
    match(data, tokens, lazy)
    val literalBits = codeLengths(tokens.literalFrequencies, MAX_CODE_BITS)
    val distanceBits = codeLengths(tokens.distanceFrequencies, MAX_CODE_BITS)
    val first = encode(tokens, data.size, literalBits, distanceBits)
    // Pay for a second search only on substantial difference streams. Skip both noise and
    // very long runs that the first pass already packed to almost nothing.
    if (
      !lazy || data.size < BLOCK_SIZE || first.size < data.size / 64 ||
      data.count { it == 0.toByte() } < data.size / 4
    ) return first

    tokens.clear()
    parseBlocks(data, tokens, literalBits, distanceBits)
    val second = encode(tokens, data.size)
    return if (second.size < first.size) second else first
  }

  private fun encode(
    tokens: Tokens,
    size: Int,
    literalLengths: IntArray = codeLengths(tokens.literalFrequencies, MAX_CODE_BITS),
    distanceLengths: IntArray = codeLengths(tokens.distanceFrequencies, MAX_CODE_BITS)
  ): ByteArray {
    val out = BitWriter(size / 3 + 64)
    for (length in literalLengths) out.write(length, CODE_LENGTH_BITS)
    for (length in distanceLengths) out.write(length, CODE_LENGTH_BITS)

    val literalCodes = canonicalCodes(literalLengths)
    val distanceCodes = canonicalCodes(distanceLengths)
    tokens.replay { symbol, extraBits, extraValue, distanceSymbol, distanceExtraBits, distanceExtra ->
      out.write(literalCodes[symbol], literalLengths[symbol])
      if (extraBits > 0) out.write(extraValue, extraBits)
      if (distanceSymbol >= 0) {
        out.write(distanceCodes[distanceSymbol], distanceLengths[distanceSymbol])
        if (distanceExtraBits > 0) out.write(distanceExtra, distanceExtraBits)
      }
    }
    out.write(literalCodes[END], literalLengths[END])
    return out.toByteArray()
  }

  /**
   * The most [packedSize] bytes of this codec's output can unpack to.
   *
   * The code lengths take a fixed number of bits up front and the end symbol at least one more.
   * Every other symbol costs bits in proportion to what it produces: a literal is one byte for at
   * least a bit, and the most a match produces per bit is [MAX_MATCH] bytes for the
   * [DENSEST_MATCH_BITS] its length symbol, their extra bits and a distance symbol take. So a
   * declared size past this cannot be what the stream holds, and a reader can refuse it before
   * allocating for it.
   */
  fun maxUnpackedSize(packedSize: Int): Long {
    val header = TABLE_BITS + 1
    val symbolBits = packedSize * 8L - header
    return if (symbolBits <= 0) 0 else symbolBits * MAX_MATCH / DENSEST_MATCH_BITS
  }

  /**
   * Unpacks [data] into exactly [expectedSize] bytes. [what] names the stream in a refusal, since
   * the region tree is packed the same way as the content.
   */
  fun decompress(data: ByteArray, expectedSize: Int, what: String = "Content stream"): ByteArray {
    val result = ByteArray(expectedSize)
    if (expectedSize == 0) {
      // Packing nothing writes nothing, so nothing is the only stream that unpacks to nothing.
      if (data.isNotEmpty()) {
        throw KiffException.InvalidPatch("$what holds ${data.size} byte(s) of nothing")
      }
      return result
    }
    val bits = BitReader(data, what)

    val literalLengths = IntArray(LITERAL_SYMBOLS) { bits.read(CODE_LENGTH_BITS) }
    val distanceLengths = IntArray(DISTANCE_SYMBOLS) { bits.read(CODE_LENGTH_BITS) }
    val literals = Decoder(literalLengths, what)
    val distances = Decoder(distanceLengths, what)

    var position = 0
    while (true) {
      val symbol = literals.decode(bits)
      when {
        symbol == END -> break
        symbol < LITERALS -> {
          if (position >= expectedSize) overflow(what, expectedSize)
          result[position++] = symbol.toByte()
        }
        else -> {
          val lengthIndex = symbol - LITERALS - 1
          if (lengthIndex >= LENGTH_BASE.size) {
            throw KiffException.InvalidPatch("$what holds an unknown length symbol $symbol")
          }
          val length = LENGTH_BASE[lengthIndex] + bits.read(LENGTH_EXTRA[lengthIndex])
          val distanceIndex = distances.decode(bits)
          if (distanceIndex >= DISTANCE_BASE.size) {
            throw KiffException.InvalidPatch("$what holds an unknown distance symbol")
          }
          val distance = DISTANCE_BASE[distanceIndex] + bits.read(DISTANCE_EXTRA[distanceIndex])
          if (distance > position) {
            throw KiffException.InvalidPatch("$what refers back $distance bytes, before its start")
          }
          if (length > expectedSize - position) overflow(what, expectedSize)
          var from = position - distance
          repeat(length) { result[position++] = result[from++] }
        }
      }
    }
    if (position != expectedSize) {
      throw KiffException.InvalidPatch("$what produced $position of $expectedSize bytes")
    }
    bits.finish()
    return result
  }

  private fun overflow(what: String, expectedSize: Int): Nothing =
    throw KiffException.InvalidPatch("$what overflows $expectedSize bytes")

  // ---- matching -------------------------------------------------------------------------

  /**
   * What the match finder found, kept as symbols rather than bytes because the Huffman trees have
   * to be built from the whole stream before any of it can be written.
   *
   * Literals are the bulk of it, so each is kept as the byte it is, in one array; a match is three
   * ints, in another, the first of which says how many literals come before it. Kept as five ints
   * per token, incompressible content cost twenty bytes of tokens per byte of input, which put the
   * peak of packing a large stream in the gigabytes.
   */
  private class Tokens(size: Int) {
    val literalFrequencies = IntArray(LITERAL_SYMBOLS)
    val distanceFrequencies = IntArray(DISTANCE_SYMBOLS)

    private var literals = ByteArray(maxOf(64, size / 8))
    private var literalCount = 0

    // Per match: the number of literals before it, its length and its distance.
    private var matches = IntArray(3 * maxOf(16, size / 256))
    private var matchCount = 0

    init {
      literalFrequencies[END] = 1
    }

    fun clear() {
      literalCount = 0
      matchCount = 0
      literalFrequencies.fill(0)
      distanceFrequencies.fill(0)
      literalFrequencies[END] = 1
    }

    fun literal(byte: Int) {
      if (literalCount == literals.size) literals = literals.copyOf(grown(literals.size))
      literals[literalCount++] = byte.toByte()
      literalFrequencies[byte]++
    }

    fun match(length: Int, distance: Int) {
      if (matchCount + 3 > matches.size) matches = matches.copyOf(grown(matches.size))
      matches[matchCount++] = literalCount
      matches[matchCount++] = length
      matches[matchCount++] = distance
      literalFrequencies[LITERALS + 1 + lengthIndexOf(length)]++
      distanceFrequencies[distanceIndexOf(distance)]++
    }

    /**
     * Every token in order: its symbol, the extra bits a length carries and their value, and for a
     * match its distance symbol and that symbol's extra bits and value; -1 for a literal's.
     */
    inline fun replay(emit: (Int, Int, Int, Int, Int, Int) -> Unit) {
      var literal = 0
      var at = 0
      while (at < matchCount) {
        val before = matches[at]
        while (literal < before) emit(literals[literal++].toInt() and 0xFF, 0, 0, -1, 0, 0)
        val length = matches[at + 1]
        val distance = matches[at + 2]
        val lengthIndex = lengthIndexOf(length)
        val distanceIndex = distanceIndexOf(distance)
        emit(
          LITERALS + 1 + lengthIndex, LENGTH_EXTRA[lengthIndex], length - LENGTH_BASE[lengthIndex],
          distanceIndex, DISTANCE_EXTRA[distanceIndex], distance - DISTANCE_BASE[distanceIndex]
        )
        at += 3
      }
      while (literal < literalCount) emit(literals[literal++].toInt() and 0xFF, 0, 0, -1, 0, 0)
    }

    /** The next capacity after [capacity], or a refusal where no array could hold it. */
    private fun grown(capacity: Int): Int {
      if (capacity >= LARGEST_ARRAY) {
        throw KiffException.UnsupportedInput(
          "Content of $capacity tokens is more than the packer can hold at once"
        )
      }
      return if (capacity > LARGEST_ARRAY - capacity / 2) LARGEST_ARRAY else capacity + capacity / 2
    }
  }

  /**
   * LZ77 matching through hash chains over a window of up to [MAX_WINDOW] bytes.
   *
   * Taking the first match found can swallow the start of a better one, so [lazy] matching puts a
   * match off when the next position starts a longer one, and writes that byte as a literal. It
   * looks one byte ahead, not further. On real patches it takes 0.6-2.9% off for about a tenth more
   * time to create them. It is the writer's choice of what to emit, so the stream it writes is the
   * same encoding, and every reader reads it.
   */
  private fun match(data: ByteArray, tokens: Tokens, lazy: Boolean) {
    val head = IntArray(HASH_SIZE) { -1 }
    val window = windowFor(data.size)
    val windowMask = window - 1
    val prev = IntArray(window)

    // The longest match at [position] among what is already inserted, as its length in the high
    // half and its distance in the low, or zero for none.
    fun longest(position: Int): Long {
      var candidate = head[hash4(data, position)]
      var bestLength = 0
      var bestDistance = 0
      var chain = 0
      while (candidate >= 0 && chain < MAX_CHAIN) {
        val distance = position - candidate
        if (distance <= 0 || distance > window) break
        val length = matchLength(data, candidate, position)
        if (length > bestLength) {
          bestLength = length
          bestDistance = distance
          if (length >= MAX_MATCH) break
        }
        candidate = prev[candidate and windowMask]
        chain++
      }
      return (bestLength.toLong() shl 32) or bestDistance.toLong()
    }

    fun insert(position: Int) {
      val hash = hash4(data, position)
      prev[position and windowMask] = head[hash]
      head[hash] = position
    }

    var position = 0
    while (position < data.size) {
      if (position + MIN_MATCH > data.size) {
        while (position < data.size) tokens.literal(data[position++].toInt() and 0xFF)
        break
      }
      var found = longest(position)
      insert(position)
      var length = (found ushr 32).toInt()

      if (lazy && length in MIN_MATCH until MAX_MATCH && position + 1 + MIN_MATCH <= data.size) {
        val next = longest(position + 1)
        if ((next ushr 32).toInt() > length) {
          tokens.literal(data[position].toInt() and 0xFF)
          position++
          insert(position)
          found = next
          length = (next ushr 32).toInt()
        }
      }

      if (length >= MIN_MATCH) {
        tokens.match(length, found.toInt())
        for (i in position + 1 until position + length) {
          if (i + MIN_MATCH > data.size) break
          insert(i)
        }
        position += length
      } else {
        tokens.literal(data[position].toInt() and 0xFF)
        position++
      }
    }
  }

  /**
   * Finds a low-cost path through each block. At each byte we can emit a literal or any prefix
   * of a match. A short, nearby match can be cheaper than the longest one, especially if it
   * ends just where a good match for the next changed reference starts.
   *
   * The dictionary spans blocks. Only the path is bounded, so its memory and the largest cost
   * in bits stay small even for a large patch. Blocks leave no markers in the stream.
   */
  private fun parseBlocks(
    data: ByteArray,
    tokens: Tokens,
    literalBits: IntArray,
    distanceBits: IntArray
  ) {
    // Symbols missing from the first pass still have a price. The winning parse gets new trees.
    for (i in literalBits.indices) if (literalBits[i] == 0) literalBits[i] = MAX_CODE_BITS
    for (i in distanceBits.indices) if (distanceBits[i] == 0) distanceBits[i] = MAX_CODE_BITS
    val lengthBits = IntArray(MAX_MATCH + 1) { length ->
      val index = lengthIndexOf(length)
      literalBits[LITERALS + 1 + index] + LENGTH_EXTRA[index]
    }
    val cost = IntArray(BLOCK_SIZE + 1)
    val lengths = IntArray(BLOCK_SIZE + 1)
    val distances = IntArray(BLOCK_SIZE + 1)
    val dictionary = MatchChains(data)
    var start = 0
    while (start < data.size) {
      val size = minOf(BLOCK_SIZE, data.size - start)
      cost.fill(Int.MAX_VALUE)
      cost[0] = 0
      var at = 0
      while (at < size) {
        val position = start + at
        val literal = cost[at] + literalBits[data[position].toInt() and 0xFF]
        if (literal < cost[at + 1]) {
          cost[at + 1] = literal
          lengths[at + 1] = 1
        }
        val limit = minOf(MAX_MATCH, size - at)
        val longest = dictionary.find(position, limit) { distance, first, last ->
          val index = distanceIndexOf(distance)
          val base = cost[at] + distanceBits[index] + DISTANCE_EXTRA[index]
          for (length in first..last) {
            val end = at + length
            val bits = base + lengthBits[length]
            if (bits < cost[end]) {
              cost[end] = bits
              lengths[end] = length
              distances[end] = distance
            }
          }
        }
        // Searching again at every byte of a long run would repeatedly find the same run.
        val step = if (longest >= LONG_MATCH) longest else 1
        for (i in 1 until step) dictionary.insert(position + i)
        at += step
      }

      // Walk the cheapest path backwards, reusing the costs as forward links for replay.
      at = size
      while (at > 0) {
        val before = at - lengths[at]
        cost[before] = at
        at = before
      }
      while (at < size) {
        val end = cost[at]
        if (end == at + 1) tokens.literal(data[start + at].toInt() and 0xFF)
        else tokens.match(end - at, distances[end])
        at = end
      }
      start += size
    }
  }

  /**
   * Keep the nearest four-byte hit and chain eight-byte hits. Chaining on four zeroes spends
   * the whole probe budget on short runs before reaching the next interesting difference.
   */
  private class MatchChains(private val data: ByteArray) {
    private val short = IntArray(HASH_SIZE) { -1 }
    private val head = IntArray(HASH_SIZE) { -1 }
    private val previous = IntArray(windowFor(data.size))
    private val mask = previous.size - 1

    /** Records both hashes and returns the previous position with the short hash. */
    fun insert(position: Int): Int {
      if (data.size - position < MIN_MATCH) return -1
      val hash = hash4(data, position)
      val nearest = short[hash]
      short[hash] = position
      if (data.size - position >= 8) {
        val slot = (hash * 31 + hash4(data, position + 4)) and (HASH_SIZE - 1)
        previous[position and mask] = head[slot]
        head[slot] = position
      }
      return nearest
    }

    inline fun find(position: Int, limit: Int, offer: (Int, Int, Int) -> Unit): Int {
      val nearest = insert(position)
      if (limit < MIN_MATCH || nearest < 0 || position - nearest > previous.size) return 0
      var candidate = nearest
      var best = MIN_MATCH - 1
      // Visit the nearest hit first, then offer only the extra lengths each older hit reaches.
      var link = position
      for (probe in 0..MAX_CHAIN) {
        if (probe > 0) {
          if (limit < 8) break
          candidate = previous[link and mask]
          if (candidate < 0 || position - candidate >= previous.size) break
          link = candidate
          if (candidate == nearest) continue
        }
        if (data[candidate + best] != data[position + best]) continue
        val length = matchLength(data, candidate, position, limit)
        if (length > best) {
          offer(position - candidate, best + 1, length)
          best = length
          if (best == limit || best >= LONG_MATCH) break
        }
      }
      return best
    }
  }

  // ---- Huffman --------------------------------------------------------------------------

  /**
   * Code lengths for [frequencies], none longer than [limit].
   *
   * The limit is not decoration: the decoder reads a code length in a fixed number of bits, and an
   * unbounded tree on skewed input can want more than that. Halving the counts and rebuilding
   * flattens the tree until it fits, which costs a fraction of a percent and always terminates.
   */
  private fun codeLengths(frequencies: IntArray, limit: Int): IntArray {
    var counts = frequencies
    while (true) {
      val lengths = huffmanLengths(counts)
      if (lengths.max() <= limit) return lengths
      counts = IntArray(counts.size) { if (counts[it] == 0) 0 else (counts[it] + 1) / 2 }
    }
  }

  private fun huffmanLengths(frequencies: IntArray): IntArray {
    val used = frequencies.indices.filter { frequencies[it] > 0 }
    val lengths = IntArray(frequencies.size)
    if (used.isEmpty()) return lengths
    if (used.size == 1) {
      lengths[used[0]] = 1
      return lengths
    }

    // A straightforward two-queue merge: nodes by weight, smallest two joined each round.
    val weight = ArrayList<Int>(used.size * 2)
    val left = ArrayList<Int>(used.size * 2)
    val right = ArrayList<Int>(used.size * 2)
    val leaves = used.sortedBy { frequencies[it] }
    for (symbol in leaves) {
      weight.add(frequencies[symbol])
      left.add(-1 - symbol)
      right.add(-1)
    }
    var next = 0
    val pending = ArrayDeque<Int>()
    var merged = 0
    fun take(): Int {
      val fromLeaves = next < leaves.size
      val fromPending = pending.isNotEmpty()
      return when {
        fromLeaves && (!fromPending || weight[next] <= weight[pending.first()]) -> next++
        fromPending -> pending.removeFirst()
        else -> error("nothing left to merge")
      }
    }
    while (next < leaves.size || pending.size > 1 || merged == 0) {
      if (next >= leaves.size && pending.size == 1) break
      val a = take()
      val b = take()
      weight.add(weight[a] + weight[b])
      left.add(a)
      right.add(b)
      pending.addLast(weight.size - 1)
      merged++
    }

    fun assign(node: Int, depth: Int) {
      var stack = mutableListOf(node to depth)
      while (stack.isNotEmpty()) {
        val (current, currentDepth) = stack.removeAt(stack.lastIndex)
        if (left[current] < 0 && right[current] < 0) {
          lengths[-1 - left[current]] = maxOf(1, currentDepth)
          continue
        }
        stack.add(left[current] to currentDepth + 1)
        stack.add(right[current] to currentDepth + 1)
      }
    }
    assign(weight.size - 1, 0)
    return lengths
  }

  /** Canonical codes: shorter lengths first, and within a length in symbol order. */
  private fun canonicalCodes(lengths: IntArray): IntArray {
    val counts = IntArray(MAX_CODE_BITS + 1)
    for (length in lengths) if (length > 0) counts[length]++
    val nextCode = IntArray(MAX_CODE_BITS + 2)
    var code = 0
    for (bits in 1..MAX_CODE_BITS) {
      code = (code + counts[bits - 1]) shl 1
      nextCode[bits] = code
    }
    return IntArray(lengths.size) { symbol ->
      val length = lengths[symbol]
      if (length == 0) 0 else nextCode[length]++
    }
  }

  /** Canonical decoder: counts per length, and the symbols of each length in order. */
  private class Decoder(lengths: IntArray, private val what: String) {
    private val counts = IntArray(MAX_CODE_BITS + 1)
    private val symbols: IntArray

    init {
      for (length in lengths) {
        if (length < 0 || length > MAX_CODE_BITS) {
          throw KiffException.InvalidPatch("$what declares a code length of $length")
        }
        if (length > 0) counts[length]++
      }
      // An over-subscribed tree decodes to nonsense rather than failing, so refuse it up front.
      var available = 1
      for (bits in 1..MAX_CODE_BITS) {
        available = available shl 1
        available -= counts[bits]
        if (available < 0) {
          throw KiffException.InvalidPatch("$what declares an impossible Huffman tree")
        }
      }
      // Where the symbols of each length start, which is also the order decode walks them in.
      val offsets = IntArray(MAX_CODE_BITS + 2)
      for (bits in 1..MAX_CODE_BITS) offsets[bits + 1] = offsets[bits] + counts[bits]
      symbols = IntArray(lengths.count { it > 0 })
      val cursor = offsets.copyOf()
      for (symbol in lengths.indices) {
        val length = lengths[symbol]
        if (length > 0) symbols[cursor[length]++] = symbol
      }
    }

    fun decode(bits: BitReader): Int {
      var code = 0
      var first = 0
      var index = 0
      for (length in 1..MAX_CODE_BITS) {
        code = code or bits.read(1)
        val count = counts[length]
        if (code - first < count) return symbols[index + (code - first)]
        index += count
        first = (first + count) shl 1
        code = code shl 1
      }
      throw KiffException.InvalidPatch("$what holds a code no tree describes")
    }
  }

  // ---- bits -----------------------------------------------------------------------------

  /** Most significant bit first, which is the order canonical Huffman codes are built in. */
  private class BitWriter(capacity: Int) {
    private val out = ByteWriter(capacity)
    private var bits = 0
    private var count = 0

    fun write(value: Int, length: Int) {
      for (i in length - 1 downTo 0) {
        bits = (bits shl 1) or ((value ushr i) and 1)
        count++
        if (count == 8) {
          out.writeByte(bits and 0xFF)
          bits = 0
          count = 0
        }
      }
    }

    fun toByteArray(): ByteArray {
      if (count > 0) out.writeByte((bits shl (8 - count)) and 0xFF)
      return out.toByteArray()
    }
  }

  private class BitReader(private val data: ByteArray, private val what: String) {
    private var at = 0
    private var bits = 0
    private var count = 0

    fun read(length: Int): Int {
      var value = 0
      repeat(length) {
        if (count == 0) {
          if (at >= data.size) {
            throw KiffException.InvalidPatch("$what ended mid-symbol")
          }
          bits = data[at++].toInt() and 0xFF
          count = 8
        }
        value = (value shl 1) or ((bits ushr (count - 1)) and 1)
        count--
      }
      return value
    }

    /**
     * Refuses anything after the end symbol: a whole byte, or a set bit in the padding that fills
     * out the last one, which [BitWriter] always leaves clear.
     */
    fun finish() {
      if (at != data.size || bits and ((1 shl count) - 1) != 0) {
        throw KiffException.InvalidPatch("$what has bits after its end symbol")
      }
    }
  }

  // ---- tables ---------------------------------------------------------------------------

  private const val LITERALS = 256
  private const val END = LITERALS
  private const val MIN_MATCH = 4
  private const val MAX_CODE_BITS = 15
  private const val CODE_LENGTH_BITS = 4
  private const val MAX_WINDOW = 1 shl 20
  private const val HASH_BITS = 17
  private const val HASH_SIZE = 1 shl HASH_BITS
  private const val MAX_CHAIN = 24
  private const val BLOCK_SIZE = 64 * 1024
  private const val LONG_MATCH = 48

  /** The most elements an array may hold on any platform. */
  private const val LARGEST_ARRAY = Int.MAX_VALUE - 8

  private val LENGTH_BASE = intArrayOf(
    4, 5, 6, 7, 8, 9, 10, 11,
    12, 14, 16, 18,
    20, 24, 28,
    32, 40, 48,
    56, 72,
    88, 120,
    152, 216,
    280, 408,
    536, 792,
    1048, 1560,
    2072, 3096
  )
  private val LENGTH_EXTRA = intArrayOf(
    0, 0, 0, 0, 0, 0, 0, 0,
    1, 1, 1, 1,
    2, 2, 2,
    3, 3, 3,
    4, 4,
    5, 5,
    6, 6,
    7, 7,
    8, 8,
    9, 9,
    10, 10
  )
  private val MAX_MATCH = LENGTH_BASE.last() + (1 shl LENGTH_EXTRA.last()) - 1

  /**
   * Bits the densest match takes: one for its length symbol, the longest bucket's extra bits, and
   * one for its distance symbol, whose shortest distance has none.
   */
  private val DENSEST_MATCH_BITS = 2 + LENGTH_EXTRA.last()

  init {
    // maxUnpackedSize relies on no length bucket producing more bytes per bit than the longest, so
    // a change to the tables that broke that would make the bound refuse streams that decode.
    for (i in LENGTH_BASE.indices) {
      val longest = LENGTH_BASE[i] + (1 shl LENGTH_EXTRA[i]) - 1L
      check(longest * DENSEST_MATCH_BITS <= MAX_MATCH * (2L + LENGTH_EXTRA[i])) {
        "Length bucket $i packs more bytes per bit than the longest"
      }
    }
  }

  private val DISTANCE_BASE = intArrayOf(
    1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193,
    257, 385, 513, 769, 1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289,
    16385, 24577, 32769, 49153, 65537, 98305, 131073, 196609, 262145, 393217,
    524289, 786433
  )
  private val DISTANCE_EXTRA = intArrayOf(
    0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6,
    7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12,
    13, 13, 14, 14, 15, 15, 16, 16, 17, 17,
    18, 18
  )

  private val LITERAL_SYMBOLS = LITERALS + 1 + LENGTH_BASE.size
  private val DISTANCE_SYMBOLS = DISTANCE_BASE.size

  /** A code length for every symbol of both alphabets, which every packed stream opens with. */
  private val TABLE_BITS = (LITERAL_SYMBOLS + DISTANCE_SYMBOLS) * CODE_LENGTH_BITS

  private fun lengthIndexOf(length: Int): Int {
    var index = LENGTH_BASE.size - 1
    while (index > 0 && LENGTH_BASE[index] > length) index--
    return index
  }

  private fun distanceIndexOf(distance: Int): Int {
    // After the first four distances each power of two spans two equal-sized buckets.
    val offset = distance - 1
    if (offset < 4) return offset
    val highBit = 31 - offset.countLeadingZeroBits()
    return 2 * highBit + ((offset ushr (highBit - 1)) and 1)
  }

  private fun windowFor(size: Int): Int {
    var window = 1 shl 12
    while (window < size && window < MAX_WINDOW) window = window shl 1
    return window
  }

  private fun hash4(data: ByteArray, position: Int): Int {
    val value = (data[position].toInt() and 0xFF) or
      ((data[position + 1].toInt() and 0xFF) shl 8) or
      ((data[position + 2].toInt() and 0xFF) shl 16) or
      ((data[position + 3].toInt() and 0xFF) shl 24)
    return ((value * -1640531527) ushr (32 - HASH_BITS)) and (HASH_SIZE - 1)
  }

  private fun matchLength(
    data: ByteArray,
    candidate: Int,
    position: Int,
    limit: Int = minOf(data.size - position, MAX_MATCH)
  ): Int {
    var length = 0
    while (length < limit && data[candidate + length] == data[position + length]) {
      length++
    }
    return length
  }
}
