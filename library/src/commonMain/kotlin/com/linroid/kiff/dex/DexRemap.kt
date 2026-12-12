package com.linroid.kiff.dex

import com.linroid.kiff.KiffException
import com.linroid.kiff.Structure
import com.linroid.kiff.container.ContainerRegistry
import com.linroid.kiff.container.DexFormat
import com.linroid.kiff.format.ByteReader
import com.linroid.kiff.format.ByteWriter
import com.linroid.kiff.format.LzHuffman
import com.linroid.kiff.io.ByteArraySource
import com.linroid.kiff.io.SeekableSource
import com.linroid.kiff.io.readBytes
import com.linroid.kiff.zip.ZipReader

/**
 * Version 2 keeps the ordinary patch payload but changes the source view it addresses. A short
 * prefix describes the substitutions shared by code and id tables. The input CRC still covers
 * the original file, and no caller's bytes are mutated.
 */
internal object DexRemap {
  private const val MAX_IMAGES = 64
  private const val MAX_BYTES = 32 * 1024 * 1024
  private const val MAX_PREFIX = 4 * 1024 * 1024
  private val names = listOf("field_ids", "method_ids", "code", "class_data")

  class Candidate(
    val source: ByteArraySource,
    val prefix: ByteArray,
    val recordSizes: Map<String, Int>
  )

  fun prepare(
    source: ByteArraySource,
    target: ByteArraySource,
    structure: Structure,
    registry: ContainerRegistry
  ): Candidate? {
    val pairs = when (structure) {
      is Structure.Weighed -> {
        if (structure.format !is DexFormat) return null
        listOf(DexPair("code", 0, source.size, 0, target.size))
      }
      is Structure.Archive -> {
        val new = ZipReader.parseOrNull(target) ?: return null
        if (new.entries.none { it.isStored && it.name.endsWith(".dex") }) return null
        val old = ZipReader.parseOrNull(source) ?: return null
        old.entries.mapNotNull { a ->
          val b = new.entriesByName[a.name] ?: return@mapNotNull null
          if (!a.isStored || !b.isStored || a.crc32 == b.crc32 ||
            !a.name.endsWith(".dex")
          ) return@mapNotNull null
          DexPair(
            a.name,
            a.dataOffset.toLong(), a.dataOffset.toLong() + a.compressedSize,
            b.dataOffset.toLong(), b.dataOffset.toLong() + b.compressedSize
          )
        }
      }
      else -> return null
    }
    val records = ByteWriter()
    val recordSizes = mutableMapOf<String, Int>()
    var count = 0
    var budget = MAX_BYTES
    var rewritten: ByteArray? = null
    for (pair in pairs.take(MAX_IMAGES)) {
      val size = maxOf(pair.end - pair.start, pair.to - pair.from)
      if (size > budget) continue
      val format = registry.formatFor(target, pair.from, pair.to) as? DexFormat ?: continue
      budget -= size.toInt()
      val old = image(format, source, pair.start, pair.end) ?: continue
      val new = image(format, target, pair.from, pair.to) ?: continue
      if (old.code.size < 256 || new.code.size < 256) continue
      val mapping = try {
        val result = DexMatcher(old, new).match() ?: continue
        result.rewrite(old)
        result
      } catch (_: KiffException.InvalidPatch) {
        // A malformed method or an unfamiliar layout can always use the ordinary byte search.
        continue
      }
      val bytes = rewritten ?: source.bytes.copyOf().also { rewritten = it }
      val start = records.size
      for ((index, section) in old.sections.withIndex()) {
        records.writeVarLong(old.offsets[index])
        records.writeVarInt(section.size)
        section.copyInto(bytes, old.offsets[index].toInt())
      }
      mapping.write(records)
      if (records.size >= MAX_PREFIX) return null
      recordSizes[pair.name] = (recordSizes[pair.name] ?: 0) + records.size - start
      count++
    }
    val view = rewritten ?: return null
    val prefix = ByteWriter()
    prefix.writeVarInt(count)
    prefix.writeBytes(records.toByteArray())
    val raw = prefix.toByteArray()
    val packed = LzHuffman.compress(raw)
    val stored = if (packed.size < raw.size) packed else raw
    val framed = ByteWriter(stored.size + 8)
    framed.writeVarInt(raw.size)
    framed.writeVarInt(stored.size)
    framed.writeBytes(stored)
    return Candidate(ByteArraySource(view), framed.toByteArray(), recordSizes)
  }

  private class DexPair(
    val name: String,
    val start: Long,
    val end: Long,
    val from: Long,
    val to: Long
  )

  private fun image(
    format: DexFormat,
    source: ByteArraySource,
    from: Long,
    to: Long
  ): DexImage? {
    val children = format.decompose(source, from, to)
    val offsets = LongArray(names.size)
    var previous = from
    val sections = Array(names.size) { i ->
      val child = children.singleOrNull { it.name == names[i] }
      if (i == 3 && (child == null || child.from < previous)) {
        offsets[i] = previous
        return@Array ByteArray(0)
      }
      if (child == null) return null
      if (child.from < previous || !validLength(i, child.size)) return null
      previous = child.to
      offsets[i] = child.from
      source.readBytes(child.from, child.size.toInt())
    }
    return DexImage(offsets, sections, (offsets[2] - from).toInt())
  }

  private fun validLength(index: Int, size: Long): Boolean = when (index) {
    2 -> size >= 16
    3 -> size >= 0
    else -> size in 8..(65536 * 8) && size % 8 == 0L
  }

  fun read(source: SeekableSource, patch: ByteReader): SeekableSource {
    val raw = patch.readVarInt()
    val stored = patch.readVarInt()
    if (raw !in 1..MAX_PREFIX || stored !in 1..raw) invalidDex()
    val input = if (stored == raw) {
      patch.window(stored)
    } else {
      if (raw > LzHuffman.maxUnpackedSize(stored)) invalidDex()
      ByteReader(LzHuffman.decompress(patch.readBytes(stored), raw, "Dex remapping"))
    }
    val count = input.readVarInt()
    if (count !in 1..MAX_IMAGES) invalidDex()
    val slices = ArrayList<Slice>()
    var previous = 0L
    var budget = MAX_BYTES
    repeat(count) {
      val offsets = LongArray(names.size)
      val sections = Array(names.size) { i ->
        val from = input.readVarLong()
        val size = input.readVarInt()
        if (from < previous || size > source.size - from || size > budget ||
          !validLength(i, size.toLong())
        ) invalidDex()
        offsets[i] = from
        previous = from + size
        budget -= size
        source.readBytes(from, size).also { slices.add(Slice(from, it)) }
      }
      val mapping = DexMapping()
      mapping.read(input)
      mapping.rewrite(DexImage(offsets, sections))
    }
    input.requireConsumed("Dex remappings")
    return Overlay(source, slices)
  }

  private class Slice(val start: Long, val data: ByteArray)

  /** A read stops at the next boundary. SeekableSource.readFully handles short reads. */
  private class Overlay(val original: SeekableSource, val slices: List<Slice>) : SeekableSource {
    override val size: Long get() = original.size

    override fun read(position: Long, into: ByteArray, offset: Int, length: Int): Int {
      for (slice in slices) {
        val relative = position - slice.start
        if (relative < 0) {
          return original.read(position, into, offset, minOf(length.toLong(), -relative).toInt())
        }
        if (relative < slice.data.size) {
          val at = relative.toInt()
          val n = minOf(length, slice.data.size - at)
          slice.data.copyInto(into, offset, at, at + n)
          return n
        }
      }
      return original.read(position, into, offset, length)
    }
  }
}
