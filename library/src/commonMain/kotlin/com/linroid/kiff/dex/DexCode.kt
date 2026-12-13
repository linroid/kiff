package com.linroid.kiff.dex

import com.linroid.kiff.KiffException

internal fun invalidDex(): Nothing = throw KiffException.InvalidPatch("Invalid DEX data")

/** The ordinal of an offset in a sorted table, or -1 if the offset is not a boundary. */
internal fun IntArray.rankOf(offset: Int, count: Int = size): Int {
  var low = 0
  var high = count
  while (low < high) {
    val mid = (low + high) ushr 1
    when {
      this[mid] < offset -> low = mid + 1
      this[mid] > offset -> high = mid
      else -> return mid
    }
  }
  return -1
}

internal fun ByteArray.u16(at: Int): Int =
  (this[at].toInt() and 255) or ((this[at + 1].toInt() and 255) shl 8)

internal fun ByteArray.i32(at: Int): Int = u16(at) or (u16(at + 2) shl 16)

internal fun ByteArray.put16(at: Int, value: Int) {
  this[at] = value.toByte()
  this[at + 1] = (value ushr 8).toByte()
}

internal fun ByteArray.put32(at: Int, value: Int) {
  put16(at, value)
  put16(at + 2, value ushr 16)
}

/**
 * Walk the operands whose indices can be translated in place. The walk is part of format 2.
 * Stop at an embedded data payload and leave the rest of that method to the ordinary delta.
 * No operand or debug offset we visit controls how far the walk advances.
 */
internal class DexCode(private val bytes: ByteArray) {
  private var at = 0

  inline fun walk(visit: (kind: Int, offset: Int) -> Unit) = walk(null, visit)

  inline fun walk(opcodes: ByteArray?, visit: (kind: Int, offset: Int) -> Unit) {
    while (bytes.size - at >= 16) {
      val tries = bytes.u16(at + 6)
      val units = bytes.i32(at + 12)
      if (units !in 0..(bytes.size - at - 16) / 2) invalidDex()
      visit(DEBUG, at + 8)
      at += 16
      val end = at + units * 2
      while (at < end) {
        val opcode = bytes[at].toInt() and 255
        if (opcode == 0 && bytes[at + 1] != 0.toByte()) break
        if (opcodes != null) {
          opcodes[at] = opcode.toByte()
          if (opcode in 0x6e..0x72 || opcode in 0x74..0x78) {
            opcodes[at + 1] = (bytes[at + 1].toInt() and 0xf0).toByte()
          }
        }
        val width = width(opcode) * 2
        if (width > end - at) invalidDex()
        when (opcode) {
          0x1a -> visit(STRING, at + 2)
          0x1c, 0x1f, 0x20, in 0x22..0x25 -> visit(TYPE, at + 2)
          in 0x52..0x6d -> visit(FIELD, at + 2)
          in 0x6e..0x72, in 0x74..0x78 -> visit(METHOD, at + 2)
        }
        at += width
      }
      at = end
      if (tries > 0) skipHandlers(tries)
      at = (at + 3) and -4
    }
    if (bytes.size - at > 3) invalidDex()
  }

  private fun width(op: Int): Int = when (op) {
    0x18 -> 5
    0xfa, 0xfb -> 4
    3, 6, 9, 0x14, 0x17, 0x1b, in 0x24..0x26, in 0x2a..0x2c,
    in 0x6e..0x72, in 0x74..0x78, 0xfc, 0xfd -> 3
    2, 5, 8, 0x13, 0x15, 0x16, 0x19, 0x1a, 0x1c, 0x1f, 0x20, 0x22, 0x23, 0x29,
    in 0x2d..0x3d, in 0x44..0x6d, in 0x90..0xaf, in 0xd0..0xe2, 0xfe, 0xff -> 2
    else -> 1
  }

  private fun skipHandlers(tries: Int) {
    at = ((at + 3) and -4) + tries * 8
    val handlers = leb()
    if (handlers !in 0..(bytes.size - at)) invalidDex()
    repeat(handlers) {
      val count = leb(signed = true)
      val pairs = kotlin.math.abs(count)
      if (pairs !in 0..(bytes.size - at) / 2) invalidDex()
      repeat(pairs) {
        leb() // type_idx
        leb() // address
      }
      if (count <= 0) leb() // catch-all
    }
  }

  private fun leb(signed: Boolean = false): Int {
    var value = 0
    for (shift in 0..28 step 7) {
      if (at >= bytes.size) invalidDex()
      val byte = bytes[at++].toInt() and 255
      value = value or ((byte and 127) shl shift)
      if (byte < 128) {
        if (signed && shift < 28 && byte and 64 != 0) {
          return value or (-1 shl (shift + 7))
        }
        return value
      }
    }
    invalidDex()
  }

  companion object {
    const val FIELD = 0
    const val METHOD = 1
    const val STRING = 2
    const val TYPE = 3
    const val PROTO = 4
    const val DEBUG = 5
  }
}
