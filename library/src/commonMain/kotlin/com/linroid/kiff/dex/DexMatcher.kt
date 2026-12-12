package com.linroid.kiff.dex

import com.linroid.kiff.delta.DeltaSink
import com.linroid.kiff.delta.RollingHashAlgorithm
import com.linroid.kiff.dex.DexCode.Companion.DEBUG
import com.linroid.kiff.dex.DexCode.Companion.FIELD
import com.linroid.kiff.dex.DexCode.Companion.METHOD
import com.linroid.kiff.dex.DexCode.Companion.PROTO
import com.linroid.kiff.dex.DexCode.Companion.STRING
import com.linroid.kiff.dex.DexCode.Companion.TYPE
import com.linroid.kiff.io.asSource

/**
 * Infer renumbering from corresponding instructions. Masking references first lets even methods
 * in which every instruction changed move as a unit. Neither the alignment nor the masked bytes
 * have to be transmitted to the reader.
 */
internal class DexMatcher(private val old: DexImage, private val new: DexImage) : DeltaSink {
  private val mapping = DexMapping()
  private val ids = mapping.ids
  private val operands = ByteArray(new.code.size)
  private var position = 0
  private var changes = 0
  private val shifts = mutableMapOf<Int, Int>()

  fun match(): DexMapping? {
    val source = masked(old.code, null)
    val target = masked(new.code, operands)
    RollingHashAlgorithm.scanner(source.asSource()).use {
      it.scan(target.asSource(), 0, target.size.toLong(), this)
    }
    if (changes < 64) return null
    if (old.classData.isNotEmpty()) {
      val starts = shifts.keys.toIntArray().also { it.sort() }
      var count = 0
      val values = IntArray(starts.size)
      for (start in starts) {
        val shift = shifts.getValue(start)
        if (count > 0 && shift == values[count - 1]) continue
        starts[count] = start
        values[count++] = shift
      }
      mapping.codeShifts = CodeShifts(starts.copyOf(count), values.copyOf(count))
    }
    // Matching a member tells us how the declaring type, signature and name moved too.
    for (kind in FIELD..METHOD) {
      val before = old.sections[kind]
      val after = new.sections[kind]
      for (i in 0 until before.size / 8) {
        val j = ids[kind][i]
        if (j !in 0 until after.size / 8) continue
        infer(TYPE, before.u16(i * 8), after.u16(j * 8))
        val second = if (kind == FIELD) TYPE else PROTO
        infer(second, before.u16(i * 8 + 2), after.u16(j * 8 + 2))
        infer(STRING, before.i32(i * 8 + 4), after.i32(j * 8 + 4))
      }
    }
    for (kind in STRING..PROTO) mapping.complete(kind)
    for (kind in FIELD..METHOD) {
      inferMembers(kind)
      mapping.complete(kind)
    }
    return mapping
  }

  private fun infer(kind: Int, before: Int, after: Int) {
    val table = ids[kind]
    if (before in table.indices && after in table.indices && table[before] < 0) {
      table[before] = after
    }
  }

  /** Members without a call site often keep their ordinal within their declaring class. */
  private fun inferMembers(kind: Int) {
    val before = old.sections[kind]
    val after = new.sections[kind]
    val first = IntArray(65536) { -1 }
    for (j in after.size / 8 - 1 downTo 0) first[after.u16(j * 8)] = j
    var start = 0
    for (i in 0 until before.size / 8) {
      val owner = before.u16(i * 8)
      if (i == 0 || owner != before.u16(i * 8 - 8)) start = i
      val base = first[ids[TYPE][owner]]
      if (base >= 0) infer(kind, i, base + i - start)
    }
  }

  private fun masked(code: ByteArray, marks: ByteArray?): ByteArray {
    val copy = code.copyOf()
    DexCode(code).walk { kind, at ->
      if (marks != null) marks[at] = (kind + 1).toByte()
      if (kind == DEBUG) copy.put32(at, 0) else copy.put16(at, 0)
    }
    return copy
  }

  override fun add(bytes: ByteArray, from: Int, to: Int) {
    position += to - from
  }

  override fun run(value: Byte, length: Long) {
    position += length.toInt()
  }

  override fun diff(sourceOffset: Long, target: ByteArray, from: Int, to: Int) {
    copy(sourceOffset, (to - from).toLong())
  }

  override fun copy(sourceOffset: Long, length: Long) {
    val end = position + length.toInt()
    val shift = sourceOffset.toInt() - position
    if (length >= 128 && shifts.size < CodeShifts.LIMIT) {
      shifts[old.codeBase + sourceOffset.toInt()] = new.codeBase - old.codeBase - shift
    }
    val a = old.code
    val b = new.code
    for (i in position until end - 1) {
      val kind = operands[i].toInt() - 1
      if (kind < 0) continue
      val j = i + shift
      if (kind == DEBUG) {
        if (i <= end - 4 && a.i32(j) != 0 && b.i32(i) != 0 && mapping.debugShift == 0) {
          mapping.debugShift = b.i32(i) - a.i32(j)
        }
      } else if (j >= 2 && a.u16(j - 2) == b.u16(i - 2)) {
        val before = a.u16(j)
        val after = b.u16(i)
        if (before != after) changes++
        ids[kind][before] = after
      }
    }
    position = end
  }
}
