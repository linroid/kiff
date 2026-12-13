package com.linroid.kiff.format

import com.linroid.kiff.KiffException
import com.linroid.kiff.PatcherId

/**
 * The patch container:
 *
 * ```
 * "KIFF"  4 bytes
 * version 1 byte
 * patcher 1 byte
 * flags   1 byte
 * varint  source size    u32 source CRC-32
 * varint  target size    u32 target CRC-32
 * source remapping (version 2) or section dictionary (version 3)
 * payload region tree and content
 * ```
 *
 * Sizes and the source offsets inside the delta are 64-bit varints, so a patch can describe
 * inputs beyond 2 GB.
 *
 * The checksums are what let [com.linroid.kiff.Kiff.applyPatch] refuse the wrong source file and
 * prove the restored bytes are exactly the ones the patch was built from.
 */
internal object PatchFormat {

  /** The original format, still used whenever no source remapping is needed. */
  const val VERSION = 1
  const val DEX_REMAP = 2
  const val DEX_DELTA = 3
  const val LATEST = DEX_DELTA

  /** Versions this build can read. */
  val SUPPORTED = setOf(VERSION, DEX_REMAP, DEX_DELTA)

  private val magic = byteArrayOf(0x4B, 0x49, 0x46, 0x46)

  /**
   * Every region that produces target bytes carries a checksum of them.
   *
   * Two whole-file checksums can say a patch did not restore; they cannot say where. On a package
   * of seventy megabytes and several hundred regions that is the difference between a bug you can
   * find and one you can only stare at.
   */
  const val FLAG_REGION_CHECKSUMS = 1

  /**
   * The region tree is packed with the content stream's codec, rather than written as it is.
   *
   * A tree is shape and instructions, and for most patches it is small beside the content. For
   * text it is not: on a pair of R8 mapping files it was 3.4 MiB of a 4.8 MiB patch, every line
   * script and delta stored as written, and gzip still took a fifth off the patch. A writer sets
   * this only when it makes the patch smaller, so a patch that gains nothing stays readable by the
   * releases that predate it - though a release APK's tree, some 6% of its patch, still packs by a
   * quarter, and so is packed too.
   */
  const val FLAG_PACKED_TREE = 2

  /**
   * The most bytes a header can take: the magic, three single bytes, and two sizes as varints of
   * at most ten bytes, each with its four-byte checksum.
   */
  const val LONGEST_HEADER = 4 + 3 + 2 * (10 + 4)

  fun writeHeader(
    out: ByteWriter,
    patcher: PatcherId,
    sourceSize: Long,
    sourceCrc32: UInt,
    targetSize: Long,
    targetCrc32: UInt,
    flags: Int = 0,
    version: Int = VERSION
  ) {
    out.writeBytes(magic)
    out.writeByte(version)
    out.writeByte(patcher.code)
    out.writeByte(flags)
    out.writeVarLong(sourceSize)
    out.writeUInt32(sourceCrc32)
    out.writeVarLong(targetSize)
    out.writeUInt32(targetCrc32)
  }

  fun readHeader(reader: ByteReader): Header {
    for (expected in magic) {
      if (reader.readByte() != expected.toInt()) {
        throw KiffException.InvalidPatch("Not a Kiff patch: bad magic")
      }
    }
    val version = reader.readByte()
    if (version !in SUPPORTED) {
      throw KiffException.InvalidPatch(
        "Unsupported patch version $version (this build reads ${SUPPORTED.joinToString(", ")})"
      )
    }
    val patcher = PatcherId.fromCode(reader.readByte())
    val flags = reader.readByte()
    if (flags and UNKNOWN_FLAGS != 0) {
      // A flag this build does not know changes how the payload is laid out, so reading on would
      // produce bytes rather than an error, which is the worse failure.
      throw KiffException.InvalidPatch("Patch uses features this build does not know (flags $flags)")
    }
    return Header(
      patcher = patcher,
      version = version,
      flags = flags,
      sourceSize = readSize(reader, "source"),
      sourceCrc32 = reader.readUInt32(),
      targetSize = readSize(reader, "target"),
      targetCrc32 = reader.readUInt32()
    )
  }

  private fun readSize(reader: ByteReader, what: String): Long {
    val size = reader.readVarLong()
    if (size < 0) throw KiffException.InvalidPatch("Patch declares a $what of $size bytes")
    return size
  }

  private const val UNKNOWN_FLAGS = (FLAG_REGION_CHECKSUMS or FLAG_PACKED_TREE).inv()

  data class Header(
    val patcher: PatcherId,
    val version: Int,
    val flags: Int,
    val sourceSize: Long,
    val sourceCrc32: UInt,
    val targetSize: Long,
    val targetCrc32: UInt
  ) {
    val regionChecksums: Boolean get() = flags and FLAG_REGION_CHECKSUMS != 0
    val treePacked: Boolean get() = flags and FLAG_PACKED_TREE != 0
  }
}
