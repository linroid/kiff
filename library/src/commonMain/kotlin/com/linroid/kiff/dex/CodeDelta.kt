package com.linroid.kiff.dex

import com.linroid.kiff.delta.MatchIndex
import com.linroid.kiff.dex.DexCode.Companion.DEBUG

internal const val MAX_SPANS = 131072
internal typealias IdMap = Array<IntArray>

/**
 * A span names source instructions. Its ordinary bytes and reference operands are sent separately.
 * The reader discovers the referenced IDs from the same spans, so the maps need no keys.
 */
internal class CodeDelta(private val bank: CodeBank, private val stream: DexStream) {
  val maps = List(bank.parts.size) { Array(4) { IntArray(65536) { -1 } } }
  private val starts = IntArray(bank.methods.size) { -1 }
  private val changes = IntArray(256)

  fun translatedStart(owner: Int, offset: Int): Int {
    if (offset !in bank.parts[owner].indices) return -1
    val rank = bank.methods.rankOf(bank.bases[owner] + offset)
    return if (rank < 0) -1 else starts[rank]
  }

  fun transfer(bytes: ByteArray, index: MatchIndex?) {
    val spans = if (index == null) {
      val decoded = transferSpans(bytes, null)
      collect(bytes, decoded, maps)
      decoded
    } else {
      val search = CodeSearch(bank, index, bytes)
      val hints = List(maps.size) { Array(4) { IntArray(65536) { -1 } } }
      collect(bytes, search.find(null), hints)
      val chosen = search.find(hints)
      transferSpans(bytes, chosen)
      collect(bytes, chosen, maps)
      chosen
    }
    for (map in maps) {
      for ((kind, table) in map.withIndex()) {
        var shift = 0
        var previous = -1
        for (id in table.indices) {
          if (table[id] < 0) continue
          val context = when {
            id > previous + 8 -> 44 + kind
            id == previous + 1 -> 4 + kind
            else -> 8 + kind
          }
          shift += stream.delta(context, table[id] - id - shift)
          table[id] = id + shift
          if (table[id] !in 0..65535) invalidDex()
          previous = id
        }
      }
    }
    references(bytes, spans)
  }

  private fun transferSpans(bytes: ByteArray, spans: List<CodeSpan>?): List<CodeSpan> {
    val decoded = ArrayList<CodeSpan>()
    var at = 0
    var cursor = 0
    var next = 0
    while (at < bytes.size) {
      val span = spans?.getOrNull(next)
      val gap = stream.uint(0, (span?.target ?: bytes.size) - at)
      if (gap !in 0..bytes.size - at) invalidDex()
      var previous = 0
      repeat(gap) {
        val context = (previous and 127) + (at % 2) * 128
        previous = stream.byte(256 + context, bytes[at].toInt())
        bytes[at++] = previous.toByte()
      }
      if (at == bytes.size) break
      if (at % 2 != 0 || next >= MAX_SPANS) invalidDex()
      val context = if (gap == 0) 1 else if (gap < 12) 2 else 14
      val delta = stream.delta(context, ((span?.source ?: 0) - cursor) / 2)
      if (delta !in -cursor / 2..(bank.size - cursor - 16) / 2) invalidDex()
      val offset = cursor + delta * 2
      val owner = bank.owner(offset)
      val source = bank.parts[owner]
      val local = offset - bank.bases[owner]
      val units = stream.uint(3, (span?.length ?: 16) / 2 - 8)
      val limit = minOf(source.size - local, bytes.size - at)
      if (limit < 16 || units !in 0..(limit - 16) / 2) invalidDex()
      val length = 16 + units * 2
      if (bank.kind(offset + length - 2) == DEBUG) invalidDex()
      if (!stream.writing) {
        source.copyInto(bytes, at, local, local + length)
        decoded.add(CodeSpan(offset, at, length))
      }
      corrections(source, local, bytes, at, offset, length)
      at += length
      cursor = offset + length
      next++
    }
    return spans ?: decoded
  }

  // Register allocation often changes the same byte in the same way throughout a span.
  // A block with no changes takes one decision regardless of how many operands it contains.
  private fun corrections(
    source: ByteArray,
    local: Int,
    bytes: ByteArray,
    at: Int,
    offset: Int,
    length: Int
  ) {
    changes.fill(0)
    var i = 0
    var history = 0
    var skipped = false
    val group = minOf(8, 31 - length.countLeadingZeroBits())
    while (i < length) {
      val end = minOf(length, i + 48)
      var changed = false
      if (stream.writing) {
        var j = i
        while (j < end) {
          val kind = bank.kind(offset + j)
          if (kind < 0 && source.u16(local + j) != bytes.u16(at + j)) {
            changed = true
            break
          }
          j += if (kind == DEBUG) 4 else 2
        }
      }
      skipped = !stream.flag(860 + group * 2 + (if (skipped) 0 else 1), changed)
      if (skipped) {
        history = 0
        i = end + if (bank.kind(offset + end - 2) == DEBUG) 2 else 0
        continue
      }
      while (i < end) {
        val kind = bank.kind(offset + i)
        if (kind < 0) {
          repeat(2) {
            val slot = source[local + i].toInt() and 255
            val before = changes[slot]
            val bucket = if (slot == 0) 0 else if (slot < 16) 1 else 2
            val parity = i and 1
            val recent = (history and 3) * 4 + minOf(3, (history and 0xfffc).countOneBits())
            val context = 560 + recent * 16 + parity * 8 + bucket + if (before == 0) 0 else 4
            val wanted = (bytes[at + i] - slot) and 255
            val change = if (!stream.flag(context, wanted != 0)) {
              0
            } else if (before != 0 && stream.flag(850 + bucket * 2 + parity, before == wanted)) {
              before
            } else {
              val model = 200 + parity + bucket * 4 + if (before == 0) 2 else 0
              stream.byte(model, wanted)
            }
            if (change != 0) changes[slot] = change
            history = (history shl 1) or if (change == 0) 0 else 1
            bytes[at + i] = (slot + change).toByte()
            i++
          }
        } else i += if (kind == DEBUG) 4 else 2
      }
    }
  }

  // A long matching instruction sequence carries more evidence than a common prologue.
  private fun collect(bytes: ByteArray, spans: List<CodeSpan>, ids: List<IdMap>) {
    val weights = if (stream.writing) List(ids.size) { Array(4) { IntArray(65536) } } else null
    visit(spans) { kind, owner, src, dest, length ->
      if (kind != DEBUG) {
        val id = bank.parts[owner].u16(src)
        val table = ids[owner][kind]
        if (weights == null) {
          table[id] = 0
        } else {
          val score = weights[owner][kind]
          val actual = bytes.u16(dest)
          val weight = minOf(length, 1024)
          if (table[id] == actual) {
            score[id] = minOf(1 shl 24, score[id] + weight)
          } else if (score[id] < weight) {
            table[id] = actual
            score[id] = weight - score[id]
          } else score[id] -= weight
        }
      }
    }
  }

  private fun references(bytes: ByteArray, spans: List<CodeSpan>) {
    val debug = IntArray(65536)
    var lastDebug = 0
    visit(spans) { kind, owner, src, dest, length ->
      val source = bank.parts[owner]
      if (kind == DEBUG) {
        if (dest >= 8 && dest % 4 == 0) {
          val method = bank.methods.rankOf(bank.bases[owner] + src - 8)
          if (method < 0) invalidDex()
          starts[method] = dest - 8
        }
        val slot = source.u16(src)
        val last = debug[slot]
        val base = if (last == 0) lastDebug else last
        val value = base + stream.delta(if (last == 0) 12 else 13, bytes.i32(dest) - base)
        if (last == 0) lastDebug = value
        debug[slot] = value
        bytes.put32(dest, value)
      } else {
        val guess = maps[owner][kind][source.u16(src)]
        val context = 16 + kind + 4 * minOf(6, length / 64)
        val actual = bytes.u16(dest)
        val value = if (stream.flag(context, actual == guess)) guess
        else stream.symbol(240 + kind, actual)
        bytes.put16(dest, value)
      }
    }
  }

  private inline fun visit(
    spans: List<CodeSpan>,
    ref: (Int, Int, Int, Int, Int) -> Unit
  ) {
    for (span in spans) {
      val owner = bank.owner(span.source)
      val base = span.source - bank.bases[owner]
      var i = 0
      while (i < span.length) {
        val kind = bank.kind(span.source + i)
        if (kind >= 0) ref(kind, owner, base + i, span.target + i, span.length)
        i += if (kind == DEBUG) 4 else 2
      }
    }
  }
}
