package com.linroid.kiff.dex

/** Use the signatures of matched methods to predict each return type and parameter list. */
internal class DexProtos(
  private val stream: DexStream,
  private val types: ByteArray,
  private val protos: ByteArray,
  private val base: Int,
  private val tables: DexTables,
  private val oldBases: List<Int>
) {
  private val old = tables.old.map { it.getValue("proto_ids") }
  private val params = tables.old.map { it.getValue("type_list") }

  fun transfer() {
    val starts = IntArray(minOf(65536, types.size / 4))
    var count = 0
    if (stream.writing) {
      var p = 0
      while (p < types.size) {
        if (p > types.size - 4 || count == starts.size) invalidDex()
        starts[count++] = p + base
        val n = types.i32(p)
        if (n !in 0..(types.size - p - 4) / 2) invalidDex()
        p += 4 + 2 * n
        if (p % 4 != 0 && p < types.size) p += 2
      }
    }
    count = stream.uint(130, count)
    if (count !in 0..starts.size) invalidDex()
    val origin = IntArray(protos.size / 12) { -1 }
    for (j in old.indices.reversed()) {
      val dex = (tables.primary + j) % old.size
      val proto = tables.maps[dex][DexCode.PROTO]
      for (i in 0 until old[dex].size / 12) {
        val dest = proto[i]
        if (dest in origin.indices) origin[dest] = (dex shl 16) or i
      }
    }
    val entries = IntArray(count) { -1 }
    val ranks = IntArray(origin.size) { -1 }
    var result = 0
    var list = -1
    val order = LongArray(origin.size)
    var orderSize = 0
    for ((i, from) in origin.withIndex()) {
      val p = i * 12
      val dex = from ushr 16
      val idx = (from and 65535) * 12
      val prev = if (from < 0) -1 else {
        tables.names[dex][old[dex].u16(idx)]
      }
      val actual = protos.i32(p)
      val id = if (prev >= 0 && stream.flag(131, actual == prev)) prev
      else stream.symbol(135, actual)
      protos.put32(p, id)
      val gap = stream.uint(136, protos.i32(p + 4) - result)
      if (gap !in 0..65535 - result) invalidDex()
      result += gap
      protos.put32(p + 4, result)
      val parameters = protos.i32(p + 8)
      if (stream.flag(137, parameters != 0)) {
        val offset = if (from >= 0) old[dex].i32(idx + 8) else 0
        val key = if (offset == 0) 0L else (dex.toLong() shl 32) or offset.toLong()
        order[orderSize++] = (key shl 16) or i.toLong()
      }
    }

    // Signatures can share a list. Visit them in source list order to group repeated and
    // consecutive ranks, then fill in byte offsets once the list lengths are known.
    order.sort(0, orderSize)
    for (j in 0 until orderSize) {
      val i = order[j].toInt() and 65535
      val from = origin[i]
      val parameters = protos.i32(i * 12 + 8)
      val rank = if (stream.writing) starts.rankOf(parameters, count) else 0
      val key = order[j] ushr 16
      val same = j > 0 && key != 0L && key == order[j - 1] ushr 16
      val guess = if (same) list else list + 1
      val context = if (same) 155 else if (key == 0L) 138 else 156
      list = guess + stream.delta(context, rank - guess)
      if (list !in 0 until count) invalidDex()
      ranks[i] = list
      if (key != 0L) entries[list] = from
    }

    var at = 0
    for ((i, from) in entries.withIndex()) {
      if (at > types.size - 4) invalidDex()
      starts[i] = at + base
      val dex = from ushr 16
      val pos = if (from < 0) -1 else old[dex].i32((from and 65535) * 12 + 8) - oldBases[dex]
      val src = if (from < 0) null else params[dex]
      val prev = if (src != null && pos in 0..src.size - 4) src.i32(pos) else -1
      val wanted = types.i32(at)
      val n = if (prev >= 0 && stream.flag(139, wanted == prev)) prev
      else stream.uint(140, wanted)
      if (n !in 0..(types.size - at - 4) / 2) invalidDex()
      types.put32(at, n)
      at += 4
      repeat(n) { j ->
        val id = if (src != null && j < prev && pos + 6 + j * 2 <= src.size) {
          tables.maps[dex][DexCode.TYPE][src.u16(pos + 4 + j * 2)]
        } else -1
        val v = types.u16(at)
        val value = if (id >= 0 && stream.flag(151, id == v)) id
        else stream.symbol(152 + minOf(j, 2), v)
        types.put16(at, value)
        at += 2
      }
      if (at % 4 != 0 && at < types.size) {
        if (at > types.size - 2 || types.u16(at) != 0) invalidDex()
        at += 2
      }
    }
    if (at != types.size) invalidDex()
    for (i in ranks.indices) {
      protos.put32(i * 12 + 8, if (ranks[i] < 0) 0 else starts[ranks[i]])
    }
  }
}
