package com.linroid.kiff.dex

import com.linroid.kiff.format.ByteReader
import com.linroid.kiff.format.ByteWriter

/** Rebuild class_data in physical order. Each start then gives a class_def offset for free. */
internal class DexClasses(
  dest: Map<String, ByteArray>,
  private val stream: DexStream,
  private val codeBase: Int,
  private val classBase: Int,
  private val tables: DexTables
) {
  private val defs = dest.getValue("class_defs")
  private val data = dest.getValue("class_data")
  private val code = dest.getValue("code")
  private val owners = listOf("field_ids", "method_ids").map { name ->
    val rows = dest.getValue(name)
    IntArray(65536).also { first ->
      for (i in rows.size / 8 - 1 downTo 0) first[rows.u16(i * 8)] = i
    }
  }
  private val input = if (stream.writing) ByteReader(data) else null
  private val output = ByteWriter(data.size)
  private val starts = IntArray(minOf(65536, code.size / 16))
  private var total = 0
  private var lastCode = -1

  fun transfer() {
    DexCode(code).walk { kind, p ->
      if (kind == DexCode.DEBUG) {
        if (total == starts.size) invalidDex()
        starts[total++] = codeBase + p - 8
      }
    }
    val order = definitions()
    val counts = IntArray(4)
    var last = -1
    for (entry in order) {
      val row = last + 1 + stream.delta(105, entry.toInt() - last - 1)
      if (row !in 0 until defs.size / 32 || defs.i32(row * 32 + 24) != -1) invalidDex()
      last = row
      defs.put32(row * 32 + 24, output.size + classBase)
      val declared = defs.i32(row * 32)
      val origin = tables.origins[declared]
      for (group in counts.indices) {
        val prediction = if (origin < 0) -1 else {
          tables.members[origin ushr 16].count(origin and 65535, group)
        }
        val actual = input?.readVarInt() ?: 0
        val count = if (prediction >= 0 && stream.flag(140 + group, prediction == actual)) {
          prediction
        } else stream.uint(106 + group, actual)
        if (count !in 0..65536) invalidDex()
        counts[group] = count
        output.writeVarInt(count)
      }
      for (group in counts.indices) members(group, declared, counts[group])
      if (output.size > data.size) invalidDex()
    }
    if (data.size - output.size !in 0..3) invalidDex()
    val reconstructed = output.toByteArray()
    if (stream.writing) {
      for (i in reconstructed.indices) if (data[i] != reconstructed[i]) invalidDex()
    } else reconstructed.copyInto(data)
    for (i in output.size until data.size) data[i] = stream.byte(122, data[i].toInt()).toByte()
  }

  private fun definitions(): LongArray {
    val order = LongArray(defs.size / 32)
    var size = 0
    var type = -1
    var source = 0
    val last = IntArray(8)
    for (at in defs.indices step 32) {
      type += 1 + stream.delta(84, defs.i32(at) - type - 1)
      if (type !in 0..65535) invalidDex()
      defs.put32(at, type)
      val origin = tables.origins[type]
      val old = if (origin < 0) null else tables.members[origin ushr 16]
      val row = old?.definedAt?.get(origin and 65535) ?: -1
      val flags = defs.i32(at + 4)
      val prev = if (old != null && row >= 0) old.definitions.i32(row + 4) else -1
      val access = if (prev >= 0 && stream.flag(164, flags == prev)) prev
      else stream.uint(85, flags)
      defs.put32(at + 4, access)
      val parent = defs.i32(at + 8)
      val guess = if (old != null && row >= 0) {
        tables.maps[origin ushr 16][DexCode.TYPE][old.definitions.u16(row + 8)]
      } else -1
      val actual = when {
        guess >= 0 && stream.flag(165, parent == guess) -> guess
        stream.flag(166, parent == -1) -> -1
        else -> stream.symbol(86, parent)
      }
      defs.put32(at + 8, actual)
      source += stream.delta(87, defs.i32(at + 16) - source)
      defs.put32(at + 16, source)
      for (col in 3..7) {
        if (col == 4) continue
        val loc = at + col * 4
        val value = defs.i32(loc)
        if (!stream.flag(88 + col, value != 0)) continue
        if (col == 6) {
          order[size++] = (value.toLong() shl 32) or (at / 32).toLong()
          defs.put32(loc, -1)
        } else {
          last[col] += stream.delta(96 + col, value - last[col])
          defs.put32(loc, last[col])
        }
      }
    }
    if (stream.writing) order.sort(0, size)
    return order.copyOf(size)
  }

  private fun members(group: Int, declared: Int, count: Int) {
    val kind = group / 2
    var index = 0
    repeat(count) { ordinal ->
      val guess = if (ordinal == 0) owners[kind][declared] else index + 1
      val gap = input?.readVarInt() ?: 0
      if (gap > 65535 - index) invalidDex()
      val next = guess + stream.delta(110 + group, index + gap - guess)
      if (next !in index until tables.fromIds[kind].size) invalidDex()
      output.writeVarInt(next - index)
      index = next
      val from = tables.fromIds[kind][next]
      val src = if (from < 0) null else tables.members[from ushr 16]
      val prev = src?.flags?.get(kind)?.get(from and 65535) ?: -1
      val raw = input?.readVarInt() ?: 0
      val flags = if (prev >= 0 && stream.flag(144 + group, prev == raw)) prev
      else stream.uint(114 + group, raw)
      if (flags < 0) invalidDex()
      output.writeVarInt(flags)
      if (kind == DexCode.METHOD) codeOffset(group, from, src)
      if (output.size > data.size) invalidDex()
    }
  }

  private fun codeOffset(group: Int, from: Int, src: DexMembers?) {
    val off = input?.readVarInt() ?: 0
    if (!stream.flag(118, off > 0)) {
      output.writeVarInt(0)
      return
    }
    val old = src?.offsets?.get(from and 65535) ?: -1
    val aligned = if (old < 0) -1 else tables.code.translatedStart(from ushr 16, old)
    if (aligned >= 0 && stream.flag(148 + group, off == codeBase + aligned)) {
      lastCode = starts.rankOf(codeBase + aligned, total)
    } else {
      val rank = if (stream.writing) starts.rankOf(off, total) else 0
      lastCode += 1 + stream.delta(119 + group, rank - lastCode - 1)
    }
    if (lastCode !in 0 until total) invalidDex()
    output.writeVarInt(starts[lastCode])
  }
}
