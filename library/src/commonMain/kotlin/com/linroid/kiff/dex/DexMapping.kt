package com.linroid.kiff.dex

import com.linroid.kiff.dex.DexCode.Companion.DEBUG
import com.linroid.kiff.dex.DexCode.Companion.FIELD
import com.linroid.kiff.dex.DexCode.Companion.METHOD
import com.linroid.kiff.dex.DexCode.Companion.PROTO
import com.linroid.kiff.dex.DexCode.Companion.STRING
import com.linroid.kiff.dex.DexCode.Companion.TYPE
import com.linroid.kiff.format.ByteReader
import com.linroid.kiff.format.ByteWriter

/** Each table belongs to one dex file. A method index can mean something else in its sibling. */
internal class DexMapping {
  val ids = Array(5) { IntArray(65536) { -1 } }
  var debugShift = 0
  var codeShifts = CodeShifts.EMPTY

  /** Between observations, assume subsequent ids moved by the same amount. */
  fun complete(kind: Int) {
    val table = ids[kind]
    var shift = 0
    for (i in table.indices) {
      if (table[i] < 0) table[i] = (i + shift) and 65535
      else shift = table[i] - i
    }
  }

  fun write(out: ByteWriter) {
    out.writeSignedVarLong(debugShift.toLong())
    codeShifts.write(out)
    for (table in ids) {
      var previous = -1
      var shift = 0
      for (i in table.indices) {
        val delta = (table[i] - i - shift).toShort().toInt()
        if (delta == 0) continue
        out.writeVarInt(i - previous)
        out.writeSignedVarLong(delta.toLong())
        previous = i
        shift = table[i] - i
      }
      out.writeByte(0)
    }
  }

  fun read(input: ByteReader) {
    val debug = input.readSignedVarLong()
    if (debug !in Int.MIN_VALUE..Int.MAX_VALUE) invalidDex()
    debugShift = debug.toInt()
    codeShifts = CodeShifts.read(input)
    for (kind in ids.indices) {
      var previous = -1
      var shift = 0
      while (true) {
        val gap = input.readVarInt()
        if (gap == 0) break
        if (gap > 65535 - previous) invalidDex()
        val delta = input.readSignedVarLong()
        if (delta !in -32768..32767 || delta == 0L) invalidDex()
        previous += gap
        shift += delta.toInt()
        ids[kind][previous] = (previous + shift) and 65535
      }
      complete(kind)
    }
  }

  /** The ordinary delta corrects every prediction error, including missing and colliding rows. */
  fun rewrite(image: DexImage) {
    codeShifts.rewrite(image.classData, ids)
    val code = image.code
    DexCode(code).walk { kind, at ->
      if (kind == DEBUG) {
        val offset = code.i32(at)
        if (offset != 0) code.put32(at, offset + debugShift)
      } else {
        code.put16(at, ids[kind][code.u16(at)])
      }
    }
    for (kind in FIELD..METHOD) {
      val rows = image.sections[kind]
      val old = rows.copyOf()
      val second = ids[if (kind == FIELD) TYPE else PROTO]
      for (i in 0 until rows.size / 8) {
        val dest = ids[kind][i] * 8
        if (dest >= rows.size) continue
        val at = i * 8
        rows.put16(dest, ids[TYPE][old.u16(at)])
        rows.put16(dest + 2, second[old.u16(at + 2)])
        val name = old.i32(at + 4)
        rows.put32(dest + 4, if (name in ids[STRING].indices) ids[STRING][name] else name)
      }
    }
  }
}

/** Source slices in wire order, with offsets relative to the whole file. */
internal class DexImage(
  val offsets: LongArray,
  val sections: Array<ByteArray>,
  val codeBase: Int = 0
) {
  val code get() = sections[2]
  val classData get() = sections[3]
}
