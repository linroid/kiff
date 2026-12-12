package com.linroid.kiff.dex

import com.linroid.kiff.dex.DexCode.Companion.FIELD
import com.linroid.kiff.dex.DexCode.Companion.METHOD
import com.linroid.kiff.format.ByteReader
import com.linroid.kiff.format.ByteWriter
import com.linroid.kiff.format.varSize

/**
 * A small number of insertions in the code section can move every method's code_off.
 * The intervals are ordered by old code offset, independent of the order of the classes.
 */
internal class CodeShifts(private val starts: IntArray, private val shifts: IntArray) {
  fun write(out: ByteWriter) {
    out.writeVarInt(starts.size)
    var previous = 0
    for (i in starts.indices) {
      out.writeVarInt(starts[i] - previous)
      out.writeSignedVarLong(shifts[i].toLong())
      previous = starts[i]
    }
  }

  private fun shift(offset: Int): Int {
    if (offset == 0) return 0
    var low = 0
    var high = starts.size
    while (low < high) {
      val mid = (low + high) ushr 1
      if (starts[mid] <= offset) low = mid + 1 else high = mid
    }
    return if (low == 0) offset else offset + shifts[low - 1]
  }

  /** Rewrite only values that fit the bytes they already occupy. */
  fun rewrite(bytes: ByteArray, ids: Array<IntArray>) {
    val input = ByteReader(bytes)
    val counts = IntArray(4)
    while (input.remaining >= 4) {
      for (i in counts.indices) counts[i] = input.readVarInt()
      for (group in counts.indices) {
        val kind = if (group < 2) FIELD else METHOD
        var index = 0
        var mapped = 0
        repeat(counts[group]) {
          val at = input.offset
          val gap = input.readVarInt()
          if (gap > 65535 - index) invalidDex()
          index += gap
          val next = ids[kind][index]
          bytes.replace(at, input.offset, next - mapped)
          mapped = next
          input.readVarInt() // access flags
          if (kind == METHOD) {
            val start = input.offset
            val code = input.readVarInt()
            bytes.replace(start, input.offset, shift(code))
          }
        }
      }
    }
  }

  private fun ByteArray.replace(from: Int, to: Int, value: Int) {
    if (value < 0) return
    if (varSize(value.toLong()).toInt() != to - from) return
    var rest = value
    for (at in from until to - 1) {
      this[at] = (rest or 128).toByte()
      rest = rest ushr 7
    }
    this[to - 1] = rest.toByte()
  }

  companion object {
    const val LIMIT = 4096
    val EMPTY = CodeShifts(IntArray(0), IntArray(0))

    fun read(input: ByteReader): CodeShifts {
      val count = input.readVarInt()
      if (count > LIMIT) invalidDex()
      val starts = IntArray(count)
      val shifts = IntArray(count)
      var start = 0
      for (i in starts.indices) {
        val gap = input.readVarInt()
        val shift = input.readSignedVarLong()
        if (gap <= 0 || gap > Int.MAX_VALUE - start || shift !in Int.MIN_VALUE..Int.MAX_VALUE) {
          invalidDex()
        }
        start += gap
        starts[i] = start
        shifts[i] = shift.toInt()
      }
      return CodeShifts(starts, shifts)
    }
  }
}
