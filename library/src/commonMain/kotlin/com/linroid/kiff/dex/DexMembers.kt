package com.linroid.kiff.dex

import com.linroid.kiff.format.ByteReader

/** Reverse the source class_data stream to look up each member's flags and code. */
internal class DexMembers(data: Map<String, ByteArray>, codeBase: Int) {
  val definitions = data.getValue("class_defs")
  val definedAt = IntArray(65536) { -1 }
  private val rows = arrayOf(data.getValue("field_ids"), data.getValue("method_ids"))
  val flags = Array(2) { IntArray(rows[it].size / 8) { -1 } }
  val offsets = IntArray(flags[1].size) { -1 }
  val first = Array(2) { IntArray(65536) { -1 } }
  private val counts = IntArray(definitions.size / 8) { -1 }

  fun count(type: Int, group: Int): Int {
    val row = definedAt[type]
    return if (row < 0) -1 else counts[row / 8 + group]
  }

  init {
    for (at in definitions.indices step 32) definedAt[definitions.u16(at)] = at
    for (kind in rows.indices) {
      val bytes = rows[kind]
      for (i in bytes.size / 8 - 1 downTo 0) first[kind][bytes.u16(i * 8)] = i
    }
    val input = ByteReader(data.getValue("class_data"))
    val sizes = IntArray(4)
    while (input.remaining >= 4) {
      for (i in sizes.indices) sizes[i] = input.readVarInt()
      var owner = -1
      for (g in sizes.indices) {
        val kind = g / 2
        var id = 0
        repeat(sizes[g]) {
          val gap = input.readVarInt()
          if (gap > 65535 - id) invalidDex()
          id += gap
          if (id !in flags[kind].indices) invalidDex()
          owner = rows[kind].u16(id * 8)
          flags[kind][id] = input.readVarInt()
          if (kind == 1) offsets[id] = input.readVarInt() - codeBase
        }
      }
      if (owner >= 0 && definedAt[owner] >= 0) sizes.copyInto(counts, definedAt[owner] / 8)
    }
  }
}
