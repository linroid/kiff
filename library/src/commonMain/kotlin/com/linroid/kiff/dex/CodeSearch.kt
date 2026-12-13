package com.linroid.kiff.dex

import com.linroid.kiff.delta.MatchIndex
import com.linroid.kiff.delta.RollingHash
import com.linroid.kiff.dex.DexCode.Companion.DEBUG
import kotlin.math.abs

/**
 * Give the source code sections a common address space. No copy of the code or search index
 * is needed on the reader. Keep one tag per code unit and one offset per method.
 */
internal class CodeBank(val parts: List<ByteArray>) {
  val bases = IntArray(parts.size)
  val size = parts.sumOf { (it.size + 3) and -4 }
  private val tags = ByteArray(size / 2)
  val methods: IntArray

  init {
    var base = 0
    var count = 0
    for ((i, part) in parts.withIndex()) {
      bases[i] = base
      DexCode(part).walk { kind, at ->
        tags[(base + at) / 2] = (kind + 1).toByte()
        if (kind == DEBUG && ++count > 65536 * parts.size) invalidDex()
      }
      base += (part.size + 3) and -4
    }
    methods = IntArray(count)
    var i = 0
    for (unit in tags.indices) {
      if (tags[unit].toInt() == DEBUG + 1) methods[i++] = unit * 2 - 8
    }
  }

  fun kind(at: Int): Int = tags[at / 2].toInt() - 1

  fun owner(at: Int): Int {
    var i = bases.lastIndex
    while (bases[i] > at) i--
    return i
  }

  fun index(): MatchIndex {
    val masked = ByteArray(size)
    for ((i, part) in parts.withIndex()) normalized(part).copyInto(masked, bases[i])
    return MatchIndex(masked, codeUnits = true)
  }
}

// Preserve opcodes, call arities and method shapes. Registers and references change even when
// the compiler produces essentially the same program. Tags distinguish references from opcodes.
private fun normalized(code: ByteArray, tags: ByteArray? = null): ByteArray {
  val key = ByteArray(code.size)
  DexCode(code).walk(key) { kind, at ->
    if (tags != null) tags[at / 2] = (kind + 1).toByte()
    if (kind == DEBUG) {
      key[at - 8] = -1
      key[at - 7] = code[at - 6]
      key.put32(at + 4, code.i32(at + 4))
    } else {
      key[at] = (kind + 1).toByte()
    }
  }
  return key
}

internal class CodeSpan(val source: Int, val target: Int, val length: Int)

/**
 * A short method prologue can match thousands of places. Look a few instructions ahead for a
 * more distinctive anchor, then extend it in both directions. The second pass can also penalize
 * candidates that disagree with the reference translations learned in the first pass.
 */
internal class CodeSearch(
  private val bank: CodeBank,
  private val index: MatchIndex,
  private val bytes: ByteArray
) {
  private val tags = ByteArray((bytes.size + 1) / 2)
  private val key = normalized(bytes, tags)
  private val old = index.source

  fun find(hints: List<IdMap>?): List<CodeSpan> {
    val spans = ArrayList<CodeSpan>()
    var at = 0
    var cursor = 0
    while (at <= key.size - 16) {
      val match = next(at, cursor, hints) ?: break
      if (spans.size == MAX_SPANS) invalidDex()
      spans.add(match)
      at = match.target + match.length
      cursor = match.source + match.length
    }
    if (hints != null) extend(spans)
    return spans
  }

  // Small gaps often contain a changed opcode surrounded by unchanged arguments. Try treating
  // these as corrections to either adjacent span. Never cross a section or split a debug word.
  private fun extend(spans: MutableList<CodeSpan>) {
    for (i in spans.indices) {
      val span = spans[i]
      val prev = spans.getOrNull(i - 1)
      val start = if (prev == null) 0 else prev.target + prev.length
      val gap = span.target - start
      if (gap == 0) continue
      val back = extension(span.target, span.source, gap, backwards = true)
      val forward = if (prev == null) 0 else {
        extension(start, prev.source + prev.length, gap, backwards = false)
      }
      if (forward > back && prev != null) {
        spans[i - 1] = CodeSpan(prev.source, prev.target, prev.length + forward)
      } else if (back > 0) {
        spans[i] = CodeSpan(span.source - back, span.target - back, span.length + back)
      }
    }
  }

  private fun extension(target: Int, source: Int, gap: Int, backwards: Boolean): Int {
    val owner = bank.owner(if (backwards) source else source - 1)
    val data = bank.parts[owner]
    val local = source - bank.bases[owner]
    val bound = minOf(gap, 32, if (backwards) local else data.size - local)
    var best = 0
    var bestScore = 0
    var score = 0
    for (n in 2..bound step 2) {
      val i = if (backwards) -n else n - 2
      val kind = bank.kind(source + i)
      if (kind == DEBUG || kind != tags[(target + i) / 2].toInt() - 1) break
      if (kind >= 0) {
        score++
      } else {
        for (j in i..i + 1) score += if (data[local + j] == bytes[target + j]) 1 else -1
      }
      if (n == gap) score++ // No literal run.
      if (score > bestScore) {
        best = n
        bestScore = score
      }
    }
    return best
  }

  private fun next(start: Int, cursor: Int, hints: List<IdMap>?): CodeSpan? {
    var best = Int.MIN_VALUE
    var length = 0
    var offset = 0
    var target = start
    var p = start
    val probes = if (hints == null) 32 else 1024

    fun test(at: Int) {
      if (at > old.size - 16 || old.i32(at) != key.i32(p)) return
      val owner = bank.owner(at)
      val src = bank.parts[owner]
      val base = bank.bases[owner]
      val limit = minOf(base + src.size - at, key.size - p)
      var n = 0
      while (n + 2 <= limit && old.u16(at + n) == key.u16(p + n) &&
        bank.kind(at + n) == tags[(p + n) / 2].toInt() - 1
      ) n += 2
      if (n < 16) return
      var back = 0
      val floor = minOf(64, p - start, at - base)
      while (back + 2 <= floor && old.u16(at - back - 2) == key.u16(p - back - 2) &&
        bank.kind(at - back - 2) == tags[(p - back - 2) / 2].toInt() - 1
      ) back += 2

      val dst = p - back
      val pos = at - back
      var end = p + n
      // Leave an incomplete header for the next search.
      for (q in end - 2 downTo maxOf(dst + 16, end - 15) step 2) {
        if (q % 4 == 0 && q + 16 <= key.size && tags[q / 2 + 4].toInt() == DEBUG + 1) {
          end = q
          break
        }
      }
      if (bank.kind(pos + end - dst - 2) == DEBUG) end -= 2
      val size = end - dst
      if (size < 16) return

      val distance = abs(cursor + dst - start - pos)
      val bonus = if (distance == 0) 12 else if (distance < 8192) 4 else 0
      var score = size + bonus - (dst - start) / 2
      if (score <= best) return
      var i = 0
      while (i < minOf(size, 256)) {
        val kind = bank.kind(pos + i)
        when {
          kind < 0 -> {
            if (src[pos - base + i] != bytes[dst + i]) score -= 2
            if (src[pos - base + i + 1] != bytes[dst + i + 1]) score -= 2
          }
          kind == DEBUG -> i += 2
          hints != null -> {
            val id = hints[owner][kind][src.u16(pos - base + i)]
            if (id < 0) score -= 6 else if (id != bytes.u16(dst + i)) score -= 8
          }
        }
        i += 2
      }
      if (score > best) {
        best = score
        offset = pos
        target = dst
        length = size
      }
    }

    while (p <= key.size - 16 && (length == 0 || p < target + minOf(16, length))) {
      test(cursor + p - start)
      if (length < 4096) {
        index.candidates(RollingHash.of(key, p), probes) {
          if (length < 4096) test(it)
        }
      }
      if (length >= 160) break
      p += 2
    }
    return if (length == 0) null else CodeSpan(offset, target, length)
  }
}
