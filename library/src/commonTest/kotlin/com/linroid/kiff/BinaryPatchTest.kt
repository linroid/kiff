package com.linroid.kiff

import com.linroid.kiff.format.ByteReader
import com.linroid.kiff.format.ByteWriter
import com.linroid.kiff.format.PatchFormat
import com.linroid.kiff.format.toHex
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BinaryPatchTest {

  private val patcher = asBytes()

  @Test
  fun restoresEmptyInputs() {
    assertRestores(patcher, ByteArray(0), ByteArray(0))
    assertRestores(patcher, ByteArray(0), "new content".encodeToByteArray())
    assertRestores(patcher, "old content".encodeToByteArray(), ByteArray(0))
  }

  @Test
  fun restoresTinyInputs() {
    assertRestores(patcher, byteArrayOf(1), byteArrayOf(1))
    assertRestores(patcher, byteArrayOf(1), byteArrayOf(2))
    assertRestores(patcher, byteArrayOf(1, 2, 3), byteArrayOf(1, 2, 3, 4))
  }

  @Test
  fun identicalFilesProduceATinyPatch() {
    val data = structuredBytes(512 * 1024, seed = 1)
    val size = assertRestores(patcher, data, data)
    assertTrue(size < 64, "identical files should cost almost nothing, got $size bytes")
  }

  @Test
  fun insertionInTheMiddleCostsOnlyTheInsertion() {
    val source = structuredBytes(512 * 1024, seed = 2)
    val inserted = Random(99).nextBytes(1024)
    val target =
      source.copyOfRange(0, 200_000) + inserted + source.copyOfRange(200_000, source.size)
    val size = assertRestores(patcher, source, target)
    assertTrue(size < 4096, "expected a patch near the insertion size, got $size bytes")
  }

  @Test
  fun deletionCostsAlmostNothing() {
    val source = structuredBytes(512 * 1024, seed = 3)
    val target = source.copyOfRange(0, 100_000) + source.copyOfRange(150_000, source.size)
    val size = assertRestores(patcher, source, target)
    assertTrue(size < 1024, "expected a tiny patch for a deletion, got $size bytes")
  }

  @Test
  fun appendingCostsOnlyTheAppendedBytes() {
    val source = structuredBytes(256 * 1024, seed = 4)
    val target = source + structuredBytes(8 * 1024, seed = 5)
    val size = assertRestores(patcher, source, target)
    assertTrue(size < 8 * 1024, "expected the patch to stay under the appended size, got $size")
  }

  @Test
  fun restoresWhenEveryByteShifts() {
    val source = structuredBytes(128 * 1024, seed = 6)
    val target = ByteArray(source.size) { (source[it] + 1).toByte() }
    assertRestores(patcher, source, target)
  }

  @Test
  fun restoresUnrelatedFiles() {
    val source = Random(21).nextBytes(64 * 1024)
    val target = Random(22).nextBytes(64 * 1024)
    assertRestores(patcher, source, target)
  }

  @Test
  fun restoresLongRuns() {
    val source = ByteArray(32 * 1024)
    val target = ByteArray(64 * 1024) { if (it < 40_000) 0 else 0x7F }
    val size = assertRestores(patcher, source, target)
    assertTrue(size < 128, "runs should encode in a few bytes, got $size")
  }

  @Test
  fun restoresReorderedBlocks() {
    val first = structuredBytes(64 * 1024, seed = 7)
    val second = structuredBytes(64 * 1024, seed = 8)
    val size = assertRestores(patcher, first + second, second + first)
    assertTrue(size < 1024, "reordering should be pure copies, got $size bytes")
  }

  @Test
  fun restoresManyScatteredEdits() {
    val source = structuredBytes(256 * 1024, seed = 9)
    val target = source.copyOf()
    val random = Random(10)
    repeat(200) {
      val at = random.nextInt(target.size)
      target[at] = (target[at] + 13).toByte()
    }
    val size = assertRestores(patcher, source, target)
    assertTrue(size < 8 * 1024, "scattered edits should stay cheap, got $size bytes")
  }

  @Test
  fun editsTooDenseToMatchAreStillEncodedAsDifferences() {
    // Every 24th byte differs, so exact matches are short and useless: the patch is only small if
    // the region is described as a byte-wise difference from the aligned source.
    val source = structuredBytes(256 * 1024, seed = 30)
    val target = source.copyOf()
    for (at in 0 until target.size step 24) {
      target[at] = (target[at] + 7).toByte()
    }
    val size = assertRestores(patcher, source, target)
    assertTrue(size < target.size / 8, "expected a difference-encoded patch, got $size bytes")
  }

  @Test
  fun editsAfterAnInsertionRealignAndStayCheap() {
    val source = structuredBytes(256 * 1024, seed = 31)
    val head = source.copyOfRange(0, 60_000)
    val tail = source.copyOfRange(60_000, source.size).copyOf()
    for (at in 0 until tail.size step 40) {
      tail[at] = (tail[at] + 3).toByte()
    }
    val target = head + Random(32).nextBytes(4_000) + tail
    val size = assertRestores(patcher, source, target)
    assertTrue(size < target.size / 8, "expected realignment after the insertion, got $size bytes")
  }

  @Test
  fun differencesResumeAfterShiftsWithoutAnExactMatch() {
    // Rebuilt code: a byte in every dozen differs, so no exact match is long enough to be found,
    // and short insertions and deletions keep moving where the target runs parallel to the source.
    // The patch is only small if the scanner finds each shifted alignment without one.
    val source = Random(33).nextBytes(256 * 1024)
    val random = Random(34)
    val target = ByteWriter(source.size + 8 * 1024)
    var at = 0
    while (at < source.size) {
      val end = minOf(source.size, at + 4_000)
      for (i in at until end) target.writeByte(source[i] + if (i % 12 == 0) 1 else 0)
      val shift = 2 * random.nextInt(1, 48)
      at = if (random.nextBoolean()) {
        target.writeBytes(random.nextBytes(shift))
        end
      } else {
        end + shift
      }
    }
    val size = assertRestores(patcher, source, target.toByteArray())
    assertTrue(size < source.size / 8, "expected differences after every shift, got $size bytes")
  }

  @Test
  fun aOneByteShiftCanRealignWithoutAnExactMatch() {
    // A variable-length id grew, and references throughout the following data changed too.
    val source = Random(41).nextBytes(32 * 1024)
    val target = source.copyOf()
    for (i in target.indices step 8) target[i] = (target[i] + 1).toByte()
    val shifted = target.copyOfRange(0, 128) + byteArrayOf(1) + target.copyOfRange(128, target.size)
    val size = assertRestores(patcher, source, shifted)
    assertTrue(size < 512, "expected differences after a one-byte shift, got $size bytes")
  }

  @Test
  fun realignsOnlyWhenTheAlignmentHasCollapsed() {
    // Records renumbered by one: against its own source record each differs by the same small
    // amounts, which pack to almost nothing, while the record after it agrees in more bytes - its
    // number now matches - by differences that do not pack at all. A chunk that briefly fails
    // where it is must not send the scanner to the neighbour for the rest of the table.
    val header = ByteArray(8) { (0x10 + it).toByte() }
    val records = 2_000
    val payloads = Random(35).nextBytes(records * 6)
    fun record(out: ByteWriter, number: Int, payload: Int, changed: Int) {
      out.writeByte(number and 0xFF)
      out.writeByte(number shr 8)
      out.writeBytes(header)
      for (i in 0 until 6) out.writeByte(payloads[payload * 6 + i] + if (i < changed) 1 else 0)
    }
    val source = ByteWriter(records * 16)
    for (i in 0 until records) record(source, i, i, changed = 0)
    val target = ByteWriter(records * 16)
    for (i in 0 until records) {
      when (i) {
        // Overwritten, so the difference stops here...
        in 200..201 -> target.writeBytes(Random(i).nextBytes(16))
        // ...and agrees too little to start again for one chunk...
        in 202..203 -> record(target, i + 1, i, changed = 6)
        // ...before agreeing as it did all along.
        else -> record(target, i + 1, i, changed = 4)
      }
    }
    val size = assertRestores(patcher, source.toByteArray(), target.toByteArray())
    assertTrue(size < 1024, "expected the records' own alignment to be kept, got $size bytes")
  }

  @Test
  fun rejectsTheWrongSource() {
    val source = structuredBytes(4096, seed = 11)
    val target = structuredBytes(4096, seed = 12)
    val patch = patcher.createPatch(source, target)

    val truncated = source.copyOfRange(0, 4000)
    assertFailsWith<KiffException.SourceMismatch> { Kiff.applyPatch(truncated, patch) }

    val corrupted = source.copyOf().also { it[0] = (it[0] + 1).toByte() }
    assertFailsWith<KiffException.SourceMismatch> { Kiff.applyPatch(corrupted, patch) }
  }

  @Test
  fun refusesATargetSizeItsTreeDoesNotCoverWithoutAllocatingIt() {
    // A header naming almost 2 GB for a patch whose tree describes one byte: the array overload
    // used to allocate the header's figure before the tree had a say.
    val patch = patcher.createPatch(ByteArray(0), byteArrayOf(1))
    val reader = ByteReader(patch)
    val header = PatchFormat.readHeader(reader)
    val out = ByteWriter(patch.size)
    PatchFormat.writeHeader(
      out,
      header.patcher,
      header.sourceSize,
      header.sourceCrc32,
      Int.MAX_VALUE - 8L,
      header.targetCrc32,
      header.flags
    )
    out.writeBytes(patch.copyOfRange(reader.offset, patch.size))
    assertFailsWith<KiffException.InvalidPatch> {
      Kiff.applyPatch(ByteArray(0), out.toByteArray())
    }
  }

  @Test
  fun rejectsARestoreThatFailsItsChecksum() {
    val source = structuredBytes(4096, seed = 17)
    val target = structuredBytes(4096, seed = 18)
    val patch = patcher.createPatch(source, target)

    // Rewrite the header with a target checksum no restore can produce, leaving the delta itself
    // alone: the bytes come back correct, so only the final check can reject them.
    val reader = ByteReader(patch)
    val header = PatchFormat.readHeader(reader)
    val expected = header.targetCrc32 xor 1u
    val out = ByteWriter(patch.size)
    PatchFormat.writeHeader(
      out,
      header.patcher,
      header.sourceSize,
      header.sourceCrc32,
      header.targetSize,
      expected,
      // Carried through: the flags say how the payload is laid out, so dropping them would make
      // this a test of misparsing rather than of the final check.
      header.flags
    )
    out.writeBytes(patch.copyOfRange(reader.offset, patch.size))

    val failure = assertFailsWith<KiffException.VerificationFailed> {
      Kiff.applyPatch(source, out.toByteArray())
    }
    assertTrue(expected.toHex() in failure.message.orEmpty(), failure.message.orEmpty())
  }

  @Test
  fun rejectsCorruptPatches() {
    val source = structuredBytes(4096, seed = 13)
    val target = structuredBytes(4096, seed = 14)
    val patch = patcher.createPatch(source, target)

    assertFailsWith<KiffException.InvalidPatch> {
      Kiff.applyPatch(source, "not a patch at all".encodeToByteArray())
    }
    assertFailsWith<KiffException.InvalidPatch> {
      Kiff.applyPatch(source, patch.copyOfRange(0, patch.size / 2))
    }
    assertFailsWith<KiffException.InvalidPatch> {
      Kiff.applyPatch(source, patch.copyOf().also { it[5] = 9 })
    }
  }

  @Test
  fun reportsPatchMetadata() {
    val source = structuredBytes(8192, seed = 15)
    val target = structuredBytes(9000, seed = 16)
    val info = Kiff.info(patcher.createPatch(source, target))
    assertTrue(info.ratio > 0.0)
    assertTrue(info.formatVersion == PatchFormat.VERSION)
  }
}
