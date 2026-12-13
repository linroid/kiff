package com.linroid.kiff.dex

import com.linroid.kiff.dex.DexCode.Companion.FIELD
import com.linroid.kiff.dex.DexCode.Companion.METHOD
import com.linroid.kiff.dex.DexCode.Companion.PROTO
import com.linroid.kiff.dex.DexCode.Companion.STRING
import com.linroid.kiff.dex.DexCode.Companion.TYPE

/** Extend instruction-derived translations to the field, method and type tables. */
internal class DexTables(
  val old: List<Map<String, ByteArray>>,
  private val dest: Map<String, ByteArray>,
  private val stream: DexStream,
  val code: CodeDelta,
  val primary: Int,
  val members: List<DexMembers>,
  val names: List<IntArray>
) {
  val maps = Array(old.size) { i ->
    Array(5) { k -> if (k < 4) code.maps[i][k] else IntArray(65536) { -1 } }
  }

  val origins = IntArray(65536) { -1 }
  val fromIds = listOf("field_ids", "method_ids").map { name ->
    IntArray(dest.getValue(name).size / 8) { -1 }
  }

  /** A packed row has the source number in its high bits and the row index in its low 16. */
  private inner class MemberTable(private val kind: Int) {
    private val name = if (kind == FIELD) "field_ids" else "method_ids"
    private val target = dest.getValue(name)
    private val rows = old.map { it.getValue(name) }
    private val ctx = 60 + 12 * kind
    private val source = IntArray(target.size / 8) { -1 }
    private val second = if (kind == FIELD) TYPE else PROTO
    private val covered = BooleanArray(source.size)

    fun transfer() {
      owners()
      signatures()
      columns()
    }

    // A known call or field access also tells us the declaring type's new ID.
    private fun owners() {
      for (i in rows.indices.reversed()) {
        val dex = (primary + i) % rows.size
        val table = maps[dex][kind]
        for (j in 0 until rows[dex].size / 8) {
          val to = table[j]
          if (to in source.indices) source[to] = (dex shl 16) or j
        }
      }
      var owner = 0
      for (j in source.indices) {
        val at = j * 8
        val from = source[j]
        val known = if (from < 0) -1 else maps[from ushr 16][TYPE][
          rows[from ushr 16].u16((from and 65535) * 8)
        ]
        val guess = if (known < 0) owner else known
        val next = guess + stream.delta(ctx + if (known < 0) 0 else 1, target.u16(at) - guess)
        if (next !in owner..65535) invalidDex()
        target.put16(at, next)
        owner = next
        if (from >= 0) {
          val dex = from ushr 16
          val type = rows[dex].u16((from and 65535) * 8)
          if (members[dex].count(type, 0) >= 0 || origins[owner] == -1) {
            origins[owner] = (dex shl 16) or type
          }
          maps[dex][TYPE][type] = owner
        }
      }
    }

    // Encode the first occurrence of each unmapped field type or prototype in source ID order.
    private fun signatures() {
      val fresh = Array(rows.size) { IntArray(65536) { -1 } }
      for (j in source.indices) {
        val from = source[j]
        if (from < 0) continue
        val dex = from ushr 16
        val idx = rows[dex].u16((from and 65535) * 8 + 2)
        if (maps[dex][second][idx] < 0 && fresh[dex][idx] < 0) {
          fresh[dex][idx] = j
          covered[j] = true
        }
      }
      for (dex in rows.indices) {
        var shift = 0
        for ((idx, j) in fresh[dex].withIndex()) {
          if (j < 0) continue
          val d = stream.delta(250 + kind, target.u16(j * 8 + 2) - idx - shift)
          shift += d
          if (idx + shift !in 0..65535) invalidDex()
          maps[dex][second][idx] = idx + shift
          target.put16(j * 8 + 2, idx + shift)
        }
      }
    }

    // Unreferenced members often retain their ordinal within a class.
    private fun columns() {
      var first = 0
      var last = -1
      var lastName = 0
      for (j in source.indices) {
        val at = j * 8
        val owner = target.u16(at)
        if (owner != last) {
          last = owner
          lastName = 0
          first = j
        }
        var from = source[j]
        val origin = origins[owner]
        if (from < 0 && origin >= 0) {
          val dex = origin ushr 16
          val type = origin and 65535
          val start = members[dex].first[kind][type]
          val slot = start + j - first
          if (start >= 0 && slot < rows[dex].size / 8 && rows[dex].u16(slot * 8) == type) {
            from = (dex shl 16) or slot
          }
        }
        fromIds[kind][j] = from
        for (col in 1..2) {
          if (col == 1 && covered[j]) continue
          val k = if (col == 1) second else STRING
          val off = at + col * 2
          val prev = if (col == 1) 0 else lastName
          var idx = -1
          var predicted = -1
          if (from >= 0) {
            val p = (from and 65535) * 8 + col * 2
            idx = rows[from ushr 16].u16(p)
            predicted = maps[from ushr 16][k][idx]
            if (k == STRING && names[from ushr 16][idx] >= 0) predicted = names[from ushr 16][idx]
          }
          val c = ctx + 2 + (col - 1) * 4
          val value = target.u16(off)
          val actual = if (predicted >= 0 && stream.flag(c, predicted == value)) {
            predicted
          } else if (col == 2 && stream.flag(c + 1, prev == value)) {
            prev
          } else {
            stream.symbol(c + 2, value)
          }
          target.put16(off, actual)
          if (col == 2) {
            if (target.u16(off + 2) != 0) invalidDex()
            lastName = actual
          }
          if (from >= 0 && predicted < 0) {
            maps[from ushr 16][k][idx] = actual
          }
        }
      }
    }
  }

  // A type table is an ordered subset of the strings. Model membership from the descriptor.
  private fun types() {
    val types = dest.getValue("type_ids")
    val strings = dest.getValue("string_data")
    val ids = dest.getValue("string_ids")
    var base = Int.MAX_VALUE
    for (p in ids.indices step 4) base = minOf(base, ids.i32(p))
    var at = 0
    for (p in ids.indices step 4) {
      val pos = ids.i32(p) - base
      if (pos !in 0..strings.size - 2) invalidDex()
      val descriptor = when {
        strings[pos].toInt() == 1 -> 1
        strings[pos + 1].toInt() == 'L'.code -> 2
        strings[pos + 1].toInt() == '['.code -> 3
        else -> 0
      }
      if (stream.flag(180 + descriptor, at < types.size && types.i32(at) == p / 4)) {
        if (at >= types.size) invalidDex()
        types.put32(at, p / 4)
        at += 4
      }
    }
    if (at != types.size) invalidDex()
  }

  fun transfer() {
    types()
    for (i in members.indices.reversed()) {
      val dex = (primary + i) % members.size
      for ((type, target) in maps[dex][TYPE].withIndex()) {
        if (target >= 0 && members[dex].count(type, 0) >= 0) {
          origins[target] = (dex shl 16) or type
        }
      }
    }
    for (kind in FIELD..METHOD) {
      MemberTable(kind).transfer()
    }
  }
}
