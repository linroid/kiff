package com.linroid.kiff.dex

import com.linroid.kiff.Kiff
import com.linroid.kiff.KiffException
import com.linroid.kiff.KiffOptions
import com.linroid.kiff.KiffReports
import com.linroid.kiff.apk.TestApkBuilder
import com.linroid.kiff.container.ContainerFormatTiling
import com.linroid.kiff.container.DexFormat
import com.linroid.kiff.container.TestDexBuilder
import com.linroid.kiff.format.ByteReader
import com.linroid.kiff.format.ByteWriter
import com.linroid.kiff.format.PatchFormat
import com.linroid.kiff.io.ByteArrayRestoreTarget
import com.linroid.kiff.io.asSource
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DexRemapTest {
  // Two field rows, two method rows, one method and a class. The frozen patch swaps the
  // fields, shifts all five kinds of references and both offsets, then copies all 77 bytes.
  private val source = (
    "0000010001000000010002000200000002000300030000000300040004000000" +
      "05000100010000003c0000000a0000001a0101001c020200520001006e000000" +
      "00000e00010001000001000120"
    ).hexToByteArray()
  private val target = (
    "0300040007000000020003000600000002000300030000000400060008000000" +
      "0500010001000000400000000a0000001a0106001c020400520000006e000100" +
      "00000e00010001000101010130"
    ).hexToByteArray()
  private val patch = (
    "4b4946460201004dbd54a50a4dafac09431e1e01001010102024440908012020" +
      "0102010300010200010a00010400010600070000004d0104ea040000"
    ).hexToByteArray()

  @Test
  fun readsFrozenVersionTwoPatchAcrossSectionBoundaries() {
    assertEquals(2, Kiff.info(patch).formatVersion)
    val original = source.copyOf()
    assertContentEquals(target, Kiff.applyPatch(source, patch))
    val out = ByteArrayRestoreTarget(target.size)
    Kiff.applyPatch(source.asSource(), patch, out)
    assertContentEquals(target, out.toByteArray())
    assertContentEquals(original, source)
    assertFailsWith<KiffException.SourceMismatch> { Kiff.applyPatch(target, patch) }
    val wrongShift = patch.copyOf().also { it[28] = 12 }
    assertFailsWith<KiffException.VerificationFailed> { Kiff.applyPatch(source, wrongShift) }
  }

  @Test
  fun rejectsMalformedMappingsBeforeApplyingTheDelta() {
    fun reject(index: Int, value: Int) {
      val broken = patch.copyOf().also { it[index] = value.toByte() }
      assertFailsWith<KiffException.InvalidPatch>("byte $index") { Kiff.applyPatch(source, broken) }
    }
    reject(17, 29) // stored size exceeds unpacked size
    reject(18, 1) // impossibly small packed stream
    reject(19, 65) // too many images
    reject(21, 15) // partial row
    reject(22, 15) // overlapping sections
    reject(25, 32) // instruction runs past its section
    reject(27, 10) // outside the source
    reject(27, 8) // missing code_off
    reject(30, 0) // code intervals must ascend
    reject(33, 0) // zero change in a sparse map
    reject(48, 1) // unterminated table
    val extra = patch.copyOf().also {
      it[17] = 31
      it[18] = 31
    }
    assertFailsWith<KiffException.InvalidPatch> { Kiff.applyPatch(source, extra) }
    assertFailsWith<KiffException.InvalidPatch> { Kiff.applyPatch(source, patch.copyOf(48)) }
  }

  @Test
  fun boundsTheUnpackedBlockAndEachIndexMap() {
    val tooBig = ByteWriter().apply {
      writeVarInt(4 * 1024 * 1024 + 1)
      writeVarInt(4 * 1024 * 1024 + 1)
    }
    assertFailsWith<KiffException.InvalidPatch> {
      DexRemap.read(source.asSource(), ByteReader(tooBig.toByteArray()))
    }
    val invalidGap = ByteWriter().apply {
      writeSignedVarLong(0)
      writeVarInt(0)
      writeVarInt(65537) // from -1 to 65536
      writeSignedVarLong(1)
      repeat(5) { writeByte(0) }
    }
    assertFailsWith<KiffException.InvalidPatch> {
      DexMapping().read(ByteReader(invalidGap.toByteArray()))
    }
  }

  @Test
  fun classOffsetsKeepTheirOriginalWidthsAndUseTheLastApplicableShift() {
    val shifts = CodeShifts(intArrayOf(64, 128), intArrayOf(4, -1))
    val bytes = byteArrayOf(
      0, 0, 5, 0,
      1, 1, 0,       // no code
      1, 1, 64,      // first interval starts here
      1, 1, 124,     // 128 would need another byte
      1, 1, -128, 1, // 127 would need one fewer
      1, 1, -124, 1  // 132 becomes 131
    )
    val expected = bytes.copyOf()
    expected[9] = 68
    expected[19] = -125
    val ids = DexMapping()
    ids.complete(DexCode.METHOD)
    shifts.rewrite(bytes, ids.ids)
    assertContentEquals(expected, bytes)
  }

  @Test
  fun independentMappingsShrinkAnApkAndLeaveVersionOneAvailable() {
    fun apk(change: Int) = TestApkBuilder().manifest()
      .dex("classes.dex", dex(change, seed = 5))
      .dex("classes2.dex", dex(change * 2, seed = 43))
      .signingBlock(Random(change).nextBytes(80))
      .build()

    val before = apk(0)
    val after = apk(1)
    val legacy = Kiff.createPatch(before, after, KiffOptions(maxFormatVersion = 1))
    val compact = Kiff.createPatch(before, after)
    assertEquals(1, Kiff.info(legacy).formatVersion)
    assertEquals(2, Kiff.info(compact).formatVersion)
    assertTrue(compact.size < legacy.size / 2, "${compact.size} vs ${legacy.size}")
    assertContentEquals(after, Kiff.applyPatch(before, legacy))
    assertContentEquals(after, Kiff.applyPatch(before, compact))
    assertContentEquals(apk(0), before)
    assertContentEquals(apk(1), after)
    val report = KiffReports.explain(before, after)
    assertEquals(compact.size.toLong(), report.patchSize)
    assertEquals(after.size.toLong(), report.regions.sumOf { it.targetBytes })

    val header = ByteReader(compact)
    PatchFormat.readHeader(header)
    val unpacked = header.readVarInt()
    assertTrue(header.readVarInt() < unpacked)
    val broken = compact.copyOf().also { it.fill(-1, header.offset, header.offset + 4) }
    assertFailsWith<KiffException.InvalidPatch> { Kiff.applyPatch(before, broken) }
  }

  @Test
  fun standaloneDexFallsBackForUnchangedOrMalformedCode() {
    val before = dex(0)
    val after = dex(1)
    assertNull(ContainerFormatTiling.describe(DexFormat(), before.asSource()))
    val compact = Kiff.createPatch(before, after)
    assertEquals(2, Kiff.info(compact).formatVersion)
    assertContentEquals(after, Kiff.applyPatch(before, compact))
    assertEquals(1, Kiff.info(Kiff.createPatch(before, before)).formatVersion)

    val code = DexFormat().decompose(before.asSource(), 0, before.size.toLong())
      .single { it.name == "code" }
    before.put32(code.from.toInt() + 12, Int.MAX_VALUE)
    val fallback = Kiff.createPatch(before, after)
    assertEquals(1, Kiff.info(fallback).formatVersion)
    assertContentEquals(after, Kiff.applyPatch(before, fallback))
  }

  @Test
  fun skipsPayloadsAndCatchHandlersBeforeVisitingTheNextMethod() {
    val code = ByteArray(56)
    code.put16(6, 1)
    code.put32(12, 3)
    code.put16(16, 0x0100) // payload marker, followed by what looks like a field reference
    code.put16(18, 0x52)
    // One unit of padding, then an eight-byte try and one signed -1 handler with a catch-all.
    byteArrayOf(1, 127, 1, 2, 3).copyInto(code, 32)
    val visited = mutableListOf<Int>()
    DexCode(code).walk { _, at -> visited.add(at) }
    assertEquals(listOf(8, 48), visited)
    assertFailsWith<KiffException.InvalidPatch> { DexCode(code.copyOf(36)).walk { _, _ -> } }
  }

  /** Repeated references to the same ids in unrelated orders, with insertions every 16 ids. */
  private fun dex(change: Int, seed: Int = 5): ByteArray {
    val random = Random(seed)
    fun mapped(id: Int) = id + (id / 16 + 1) * change
    val members = ByteArray((mapped(1023) + 1) * 8)
    repeat(1024) { id ->
      val at = mapped(id) * 8
      members.put16(at, mapped(id / 8))
      members.put16(at + 2, mapped(id % 113))
      members.put32(at + 4, mapped(id))
    }
    val code = ByteArray(16 + 2048 * 18)
    code.put32(8, 1000 + change)
    code.put32(12, (code.size - 16) / 2)
    var at = 16
    fun reference(opcode: Int) {
      code.put16(at, opcode or (random.nextInt(16) shl 8))
      code.put16(at + 2, mapped(random.nextInt(1024)))
      at += if (opcode == 0x6e) 6 else 4
    }
    repeat(2048) {
      reference(0x6e)
      reference(0x52)
      reference(0x1a)
      reference(0x1c)
    }
    return TestDexBuilder()
      .section(0x0004, members)
      .section(0x0005, members)
      .section(0x2001, code)
      .section(0x2000, byteArrayOf(0, 0, 1, 0, mapped(1).toByte(), 1, 0))
      .build()
  }
}
