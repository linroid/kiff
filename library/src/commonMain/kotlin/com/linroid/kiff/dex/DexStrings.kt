package com.linroid.kiff.dex

/**
 * A pool in physical order, plus the permutation that makes up the sorted id table.
 * The last string can be followed by up to three alignment bytes.
 */
internal class DexStrings(val ids: ByteArray, val data: ByteArray, val base: Int) {
  val size = ids.size / 4
  val lengths = IntArray(size)
  val order = IntArray(size)

  fun index() {
    if (size !in 1..65536 || ids.size % 4 != 0) invalidDex()
    // Sorting offsets first also rejects overlaps without walking a string more than once.
    val sorted = LongArray(size) { (offset(it).toLong() shl 32) or it.toLong() }
    sorted.sort()
    var offset = 0
    for (i in sorted.indices) {
      val id = sorted[i].toInt()
      if ((sorted[i] shr 32).toInt() != offset) invalidDex()
      order[i] = id
      // Skip the UTF-16 length before looking for the terminator, even for the empty string.
      while (offset < data.size && data[offset] < 0) offset++
      offset++
      while (offset < data.size && data[offset] != 0.toByte()) offset++
      offset++
      if (offset > data.size) invalidDex()
      lengths[id] = offset - offset(id)
    }
    if (data.size - offset > 3) invalidDex()
  }

  fun offset(id: Int): Int = ids.i32(id * 4) - base

  fun hash(id: Int): Int {
    var hash = 1
    val pos = offset(id)
    for (p in pos until pos + lengths[id]) hash = (hash xor data[p].toInt()) * 16777619
    return hash
  }

  fun same(id: Int, other: DexStrings, otherId: Int): Boolean {
    if (lengths[id] != other.lengths[otherId]) return false
    val a = offset(id)
    val b = other.offset(otherId)
    for (i in 0 until lengths[id]) if (data[a + i] != other.data[b + i]) return false
    return true
  }
}

/**
 * Send string identity in ID order, then the permutation into physical order. A match always
 * compares the original bytes, including the length prefix and modified UTF-8 terminator.
 */
internal class StringDelta(
  private val sources: List<DexStrings>,
  private val out: DexStrings,
  private val stream: DexStream
) {
  fun transfer(): Array<IntArray> {
    val maps = Array(sources.size) { IntArray(65536) { -1 } }
    val writing = stream.writing
    if (writing) out.index()
    val dictionary = HashMap<Int, Int>()
    if (writing) {
      for (i in sources.indices.reversed()) {
        val src = sources[i]
        for (id in 0 until src.size) dictionary[src.hash(id)] = (i shl 16) or id
      }
    }
    val source = IntArray(out.size)
    var prevOwner = 0
    val last = IntArray(sources.size)
    for (id in 0 until out.size) {
      var match = if (writing) dictionary[out.hash(id)] ?: -1 else -1
      if (match >= 0 && !out.same(id, sources[match ushr 16], match and 65535)) match = -1
      val from = if (match < 0) sources.size else match ushr 16
      val owner = stream.uint(if (prevOwner == 0) 50 else 55, from)
      prevOwner = owner
      if (owner == sources.size) {
        source[id] = -1
        out.lengths[id] = stream.uint(51, out.lengths[id])
      } else {
        if (owner !in sources.indices) invalidDex()
        val gap = stream.delta(if (owner == 0) 52 else 56, (match and 65535) - last[owner])
        val slot = last[owner] + gap
        if (slot !in 0 until sources[owner].size) invalidDex()
        out.lengths[id] = sources[owner].lengths[slot]
        last[owner] = slot + 1
        source[id] = (owner shl 16) or slot
        maps[owner][slot] = id
      }
    }
    val successor = IntArray(out.size) { -1 }
    for ((i, pool) in sources.withIndex()) {
      var previous = -1
      for (id in pool.order) {
        val translated = maps[i][id]
        if (translated < 0) continue
        if (previous >= 0) successor[previous] = translated
        previous = translated
      }
    }
    var pos = 0
    var previous = -1
    var state = 0
    for (i in 0 until out.size) {
      val guess = if (previous < 0) -1 else successor[previous]
      val hit = guess >= 0 && stream.flag(160 + state, guess == out.order[i])
      val context = if (state == 0) 53 else 57
      val id = if (hit) guess else previous + 1 + stream.delta(context, out.order[i] - previous - 1)
      state = if (hit) minOf(state + 1, 3) else 0
      previous = id
      if (id !in 0 until out.size) invalidDex()
      val length = out.lengths[id]
      if (length !in 2..out.data.size - pos) invalidDex()
      out.lengths[id] = 0
      out.ids.put32(id * 4, out.base + pos)
      val match = source[id]
      if (match < 0) {
        for (at in pos until pos + length) {
          out.data[at] = stream.byte(54, out.data[at].toInt()).toByte()
        }
      } else if (!writing) {
        val src = sources[match ushr 16]
        val from = src.offset(match and 65535)
        src.data.copyInto(out.data, pos, from, from + length)
      }
      pos += length
    }
    if (out.data.size - pos > 3) invalidDex()
    while (pos < out.data.size) {
      out.data[pos] = stream.byte(54, out.data[pos].toInt()).toByte()
      pos++
    }
    return maps
  }
}
