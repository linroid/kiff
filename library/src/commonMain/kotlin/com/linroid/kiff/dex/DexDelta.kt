package com.linroid.kiff.dex

import com.linroid.kiff.KiffException
import com.linroid.kiff.Structure
import com.linroid.kiff.container.ContainerRegistry
import com.linroid.kiff.container.DexFormat
import com.linroid.kiff.format.ByteReader
import com.linroid.kiff.format.ByteWriter
import com.linroid.kiff.io.ByteArraySource
import com.linroid.kiff.io.SeekableSource
import com.linroid.kiff.io.readBytes
import com.linroid.kiff.zip.ZipReader

/** Format 3 appends a dictionary of reconstructed sections to the ordinary source address space. */
internal object DexDelta {
  private const val LIMIT = 16 * 1024 * 1024
  private const val IMAGES = 8
  private val inputs = listOf(
    "code", "field_ids", "method_ids", "string_ids", "string_data", "class_defs",
    "class_data", "type_list", "proto_ids"
  )
  private val optional = listOf("annotation_sets", "annotations_dir")
  private val sections = inputs + "type_ids" + optional

  class Reference(val offset: Long, val length: Int)
  class Plan(
    val prefix: ByteArray,
    val references: Map<Long, Reference>,
    val costs: Map<String, Int>
  )

  private class Image(
    val name: String,
    val start: Long,
    val bases: Map<String, Int>,
    val bytes: Map<String, ByteArray>
  ) {
    fun strings() = DexStrings(
      bytes.getValue("string_ids"), bytes.getValue("string_data"), bases.getValue("string_data")
    )

    fun write(out: ByteWriter, keys: List<String>) {
      for (key in keys) {
        out.writeVarInt(bases.getValue(key))
        out.writeVarInt(bytes.getValue(key).size)
      }
    }
  }

  private class Pool(val images: List<Image>) {
    val bank = CodeBank(images.map { it.bytes.getValue("code") })
    val members = images.map { DexMembers(it.bytes, it.bases.getValue("code")) }
    val strings = images.map { it.strings().apply { index() } }
    val search by lazy { bank.index() }

    fun transfer(target: Image, primary: Int, stream: DexStream) {
      val data = target.bytes
      val code = CodeDelta(bank, stream)
      code.transfer(data.getValue("code"), if (stream.writing) search else null)
      val order = strings.toMutableList()
      order.add(0, order.removeAt(primary))
      val names = StringDelta(order, target.strings(), stream).transfer().toMutableList()
      names.add(primary, names.removeAt(0))
      val tables = DexTables(images.map { it.bytes }, data, stream, code, primary, members, names)
      tables.transfer()
      DexClasses(
        data, stream, target.bases.getValue("code"), target.bases.getValue("class_data"), tables
      ).transfer()
      DexProtos(
        stream, data.getValue("type_list"), data.getValue("proto_ids"),
        target.bases.getValue("type_list"), tables, images.map { it.bases.getValue("type_list") }
      ).transfer()
      for (name in optional) annotations(data.getValue(name), stream)
    }
  }

  // Annotation sets and directories interleave small counts, member IDs and file offsets.
  // Each sequence tends to advance independently, even if every absolute offset changed.
  private fun annotations(bytes: ByteArray, stream: DexStream) {
    val previous = IntArray(3)
    var state = 0
    for (i in bytes.indices step 4) {
      val value = bytes.i32(i)
      val kind = stream.uint(185 + state, when (value) {
        in 0..15 -> 0
        in 16..65535 -> 1
        else -> 2
      })
      if (kind !in previous.indices) invalidDex()
      val base = previous[kind]
      val actual = base + stream.delta(190 + kind, value - base)
      bytes.put32(i, actual)
      if (kind != 0) previous[kind] = actual
      state = kind
    }
  }

  fun prepare(
    source: ByteArraySource,
    target: ByteArraySource,
    structure: Structure,
    registry: ContainerRegistry
  ): Plan? {
    val original = if (structure is Structure.Archive) ZipReader.parseOrNull(source) else null
    fun images(file: ByteArraySource, keys: List<String>): List<Image> {
      var budget = LIMIT
      val result = ArrayList<Image>()
      fun add(name: String, from: Long, to: Long) {
        if (result.size == IMAGES || to - from > LIMIT) return
        val dex = registry.formatFor(file, from, to) as? DexFormat ?: return
        val parts = dex.decompose(file, from, to)
        val bases = mutableMapOf<String, Int>()
        val bytes = mutableMapOf<String, ByteArray>()
        var remaining = budget
        for (key in keys) {
          val part = parts.singleOrNull { it.name == key }
          if (part == null && key in optional) {
            bases[key] = 0
            bytes[key] = ByteArray(0)
            continue
          }
          if (part == null) return
          if (part.size > remaining || !valid(key, part.size.toInt())) return
          bases[key] = (part.from - from).toInt()
          bytes[key] = file.readBytes(part.from, part.size.toInt())
          remaining -= part.size.toInt()
        }
        budget = remaining
        result.add(Image(name, from, bases, bytes))
      }
      when (structure) {
        is Structure.Archive -> {
          val archive = if (file === source) original else ZipReader.parseOrNull(file)
          if (archive == null || original == null) return emptyList()
          for (entry in archive.entries) {
            if (!entry.isStored || !entry.name.endsWith(".dex")) continue
            // Unchanged entries already cost one ordinary copy. Keep them searchable as sources.
            if (file === target && original.entriesByName[entry.name]?.crc32 == entry.crc32) {
              continue
            }
            val offset = entry.dataOffset.toLong()
            add(entry.name, offset, offset + entry.compressedSize)
          }
        }
        is Structure.Weighed -> if (structure.format is DexFormat) add("code", 0, file.size)
        else -> Unit
      }
      return result
    }

    val targets = images(target, sections)
    if (targets.isEmpty()) return null
    val sources = images(source, inputs)
    if (sources.isEmpty()) return null
    val bytes = ByteWriter()
    val references = mutableMapOf<Long, Reference>()
    val costs = mutableMapOf<String, Int>()
    var next = source.size
    try {
      val pool = Pool(sources)
      bytes.writeVarInt(sources.size)
      for (image in sources) {
        bytes.writeVarLong(image.start)
        image.write(bytes, inputs)
      }
      bytes.writeVarInt(targets.size)
      for (image in targets) {
        val primary = sources.indexOfFirst { it.name == image.name }.coerceAtLeast(0)
        bytes.writeVarInt(primary)
        image.write(bytes, sections)
        val stream = DexStream()
        pool.transfer(image, primary, stream)
        val packed = stream.finish()
        bytes.writeVarInt(packed.size)
        bytes.writeBytes(packed)
        costs[image.name] = packed.size
        for (key in sections) {
          val start = image.start + image.bases.getValue(key)
          val part = image.bytes.getValue(key)
          if (part.isEmpty()) continue
          for (i in part.indices) if (part[i] != target.bytes[start.toInt() + i]) return null
          references[start] = Reference(next, part.size)
          next += part.size
        }
      }
    } catch (_: KiffException.InvalidPatch) {
      // An unfamiliar layout is still handled by the ordinary byte search.
      return null
    }
    return Plan(bytes.toByteArray(), references, costs)
  }

  private fun valid(key: String, size: Int): Boolean = when (key) {
    in optional -> size % 4 == 0
    "code" -> size >= 16
    "string_ids", "type_ids" -> size in 4..65536 * 4 && size % 4 == 0
    "method_ids", "field_ids" -> size in 8..65536 * 8 && size % 8 == 0
    "class_defs" -> size in 32..65536 * 32 && size % 32 == 0
    "proto_ids" -> size in 12..65536 * 12 && size % 12 == 0
    else -> size > 0
  }

  fun read(source: SeekableSource, patch: ByteReader, targetSize: Long): SeekableSource {
    var budget = LIMIT
    fun image(file: SeekableSource?): Image {
      val start = if (file == null) 0L else patch.readVarLong()
      if (start < 0) invalidDex()
      val bases = mutableMapOf<String, Int>()
      val bytes = mutableMapOf<String, ByteArray>()
      for (key in if (file == null) sections else inputs) {
        val base = patch.readVarInt()
        val size = patch.readVarInt()
        if (!valid(key, size) || size > budget || base > LIMIT - size) invalidDex()
        budget -= size
        bases[key] = base
        if (file != null && start > file.size - base - size) invalidDex()
        bytes[key] = file?.readBytes(start + base, size) ?: ByteArray(size)
      }
      return Image("", start, bases, bytes)
    }
    fun count() = patch.readVarInt().also { if (it !in 1..IMAGES) invalidDex() }
    val pool = Pool(List(count()) { image(source) })
    val slices = ArrayList<ByteArray>()
    budget = minOf(LIMIT.toLong(), targetSize).toInt()
    repeat(count()) {
      val primary = patch.readVarInt()
      if (primary !in pool.images.indices) invalidDex()
      val target = image(null)
      val stream = DexStream(patch.window(patch.readVarInt()))
      pool.transfer(target, primary, stream)
      stream.finish()
      for (key in sections) slices.add(target.bytes.getValue(key))
    }
    if (source.size > Long.MAX_VALUE - slices.sumOf { it.size }) invalidDex()
    return Dictionary(source, slices)
  }

  private class Dictionary(
    private val original: SeekableSource,
    private val blocks: List<ByteArray>
  ) : SeekableSource {
    override val size: Long = original.size + blocks.sumOf { it.size }
    override fun read(position: Long, into: ByteArray, offset: Int, length: Int): Int {
      if (length == 0) return 0
      if (position < original.size) {
        val count = minOf(length.toLong(), original.size - position).toInt()
        return original.read(position, into, offset, count)
      }
      var at = position - original.size
      for (block in blocks) {
        if (at < block.size) {
          val count = minOf(length, block.size - at.toInt())
          block.copyInto(into, offset, at.toInt(), at.toInt() + count)
          return count
        }
        at -= block.size
      }
      return -1
    }
  }
}
