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

class DexDeltaTest {
  @Test
  fun readsFrozenVersionThreePatch() {
    val patch = (
      "4b494646030101f00e9c3d8a36f00eca674f450100bc048008bc0140fc014070" +
        "20c40c48bc0280028c0d50bc0c08b0010c0100bc048008bc0140fc01407020c4" +
        "0c48bc0280028c0d50bc0c08b0010c90012000000000467fec07ec119ac4933e" +
        "13e62b41784d035f285f0535b1eec3960ea89d332f610a14c633144635bd8348" +
        "e2f30dfe8c254818a572689c56b58bd6abdbdbcd8364909c4899980000890100" +
        "0000f00e000b70014f47c481048207000020019fe81c40058202e02f00200179" +
        "0723dc058202f836000c01c5a5fdc40462e03600800101741d3f68058208e02d" +
        "00800201277bc791058210b0310080080114b52e82058240e01d000801a988df" +
        "f70442d036004801d326b6dd05c204a030005001f99a5efb058205b035009401" +
        "01f8da9cef05a209b81b00"
      ).hexToByteArray()
    val source = image(3, false, count = 8)
    val target = image(3, true, count = 8)
    assertEquals(3, Kiff.info(patch).formatVersion)
    assertContentEquals(target, Kiff.applyPatch(source, patch))
  }

  @Test
  fun unchangedArchiveEntryDoesNotNeedASecondDictionary() {
    fun apk(change: Boolean) = TestApkBuilder().manifest()
      .dex("classes.dex", image(3, change))
      .dex("classes2.dex", image(9, false))
      .build()
    val source = apk(false)
    val target = apk(true)
    val patch = Kiff.createPatch(source, target)
    val reader = ByteReader(patch)
    assertEquals(3, PatchFormat.readHeader(reader).version)
    assertEquals(2, reader.readVarInt())
    repeat(2) {
      reader.readVarLong()
      repeat(18) { reader.readVarInt() }
    }
    assertEquals(1, reader.readVarInt())
    assertContentEquals(target, Kiff.applyPatch(source, patch))
  }

  @Test
  fun reusesMethodsAcrossFilesAfterReorderingAndRenumbering() {
    fun apk(change: Boolean) = TestApkBuilder().manifest()
      .dex("classes.dex", image(if (change) 7 else 11, change))
      .dex("classes2.dex", image(if (change) 11 else 7, change))
      .build()

    val source = apk(false)
    val target = apk(true)
    val old = Kiff.createPatch(source, target, KiffOptions(maxFormatVersion = 2))
    val patch = Kiff.createPatch(source, target)
    assertTrue(Kiff.info(old).formatVersion <= 2)
    assertEquals(3, Kiff.info(patch).formatVersion)
    assertTrue(patch.size * 2 < old.size, "${patch.size} vs ${old.size}")
    assertContentEquals(target, Kiff.applyPatch(source, patch))
    assertContentEquals(target, Kiff.applyPatch(source, old))
    val out = ByteArrayRestoreTarget(target.size)
    Kiff.applyPatch(source.asSource(), patch, out)
    assertContentEquals(target, out.toByteArray())
    assertContentEquals(apk(false), source)
    assertContentEquals(apk(true), target)
    val report = KiffReports.explain(source, target)
    assertEquals(patch.size.toLong(), report.patchSize)
    assertEquals(target.size.toLong(), report.regions.sumOf { it.targetBytes })
  }

  @Test
  fun rejectsBadCountsRangesAndDamagedStreams() {
    val source = image(3, false)
    val target = image(3, true)
    val patch = Kiff.createPatch(source, target)
    val reader = ByteReader(patch)
    assertEquals(3, PatchFormat.readHeader(reader).version)
    assertContentEquals(target, Kiff.applyPatch(source, patch))
    fun reject(index: Int, value: Int) {
      val bad = patch.copyOf().also { it[index] = value.toByte() }
      assertFailsWith<KiffException.InvalidPatch>("byte $index") { Kiff.applyPatch(source, bad) }
    }
    reject(reader.offset, 0)
    reject(reader.offset, 9)
    assertEquals(1, reader.readVarInt())
    reader.readVarLong()
    repeat(18) { reader.readVarInt() }
    assertEquals(1, reader.readVarInt())
    reject(reader.offset, 1)
    reader.readVarInt()
    repeat(24) { reader.readVarInt() }
    val size = reader.readVarInt()
    val last = reader.offset + size - 1
    reject(last, patch[last].toInt() xor 1)
    assertFailsWith<KiffException.InvalidPatch> { Kiff.applyPatch(source, patch.copyOf(last)) }
    assertFailsWith<KiffException.SourceMismatch> { Kiff.applyPatch(target, patch) }
  }

  @Test
  fun invalidStringOffsetsFallBackToAnOrdinaryPatch() {
    val source = image(3, false)
    val target = image(3, true)
    target.put32(112, Int.MAX_VALUE)
    val patch = Kiff.createPatch(source, target)
    assertTrue(Kiff.info(patch).formatVersion < 3)
    assertContentEquals(target, Kiff.applyPatch(source, patch))
  }

  @Test
  fun refusesSpanOverflowAndHalfADebugWordBeforeWriting() {
    val bank = CodeBank(listOf(ByteArray(32)))
    fun reject(gap: Int, delta: Int, units: Int) {
      val writer = DexStream()
      writer.uint(0, gap)
      writer.delta(if (gap == 0) 1 else 2, delta)
      writer.uint(3, units)
      val stream = DexStream(ByteReader(writer.finish()))
      val target = ByteArray(32) { 1 }
      assertFailsWith<KiffException.InvalidPatch> {
        CodeDelta(bank, stream).transfer(target, null)
      }
      assertTrue(target.all { it == 1.toByte() })
    }
    reject(Int.MAX_VALUE, 0, 0)
    reject(0, Int.MIN_VALUE, 0)
    reject(0, 0, Int.MAX_VALUE)
    reject(0, 5, 0) // [10,26) includes only half the second method's debug_info_off.
  }

  @Test
  fun repairsChangedRegistersLiteralsAndAnnotations() {
    val source = image(3, false)
    val target = image(3, true, annotations = true)
    val code = DexFormat().decompose(target.asSource(), 0, target.size.toLong())
      .single { it.name == "code" }.from.toInt()
    // Several corrections to the same register, an opcode change and an unmatched method.
    for (p in code + 17 until code + 128 step 4) target[p] = 3
    target[code + 36] = 0x13
    target.fill(0, code + 144, code + 256)
    val patch = Kiff.createPatch(source, target)
    assertEquals(3, Kiff.info(patch).formatVersion)
    assertContentEquals(target, Kiff.applyPatch(source, patch))
  }

  @Test
  fun arithmeticStreamHandlesIntegerExtremesAndRescaling() {
    val values = intArrayOf(Int.MIN_VALUE, -1, 0, 1, Int.MAX_VALUE)
    val writer = DexStream()
    for (n in values) writer.delta(0, n)
    repeat(20000) { writer.flag(8, it % 19 == 0) }
    val encoded = writer.finish()
    val reader = DexStream(ByteReader(encoded))
    for (n in values) assertEquals(n, reader.delta(0, 0))
    repeat(20000) { assertEquals(it % 19 == 0, reader.flag(8, false)) }
    reader.finish()
    assertFailsWith<KiffException.InvalidPatch> {
      DexStream(ByteReader(byteArrayOf(0, 0, 0, 0, 0))).finish()
    }
  }

  /** One method per class. Vary instruction shapes independently of physical order and IDs. */
  private fun image(
    seed: Int,
    change: Boolean,
    count: Int = 96,
    annotations: Boolean = false
  ): ByteArray {
    val ids = ByteArray(count * 4)
    val types = ByteArray(count * 4)
    val fields = ByteArray(count * 8)
    val methods = ByteArray(count * 8)
    val classes = ByteArray(count * 32)
    val lists = byteArrayOf(1, 0, 0, 0, 0, 0, 0, 0)
    val proto = ByteArray(12)
    val code = ByteArray(count * 128)
    val codeBase = 112 + count * 56 + proto.size
    val listBase = codeBase + code.size
    val stringBase = listBase + lists.size
    proto.put32(8, listBase)
    val strings = ByteWriter()
    val data = ByteWriter()
    fun translate(id: Int) = if (change) (id + 13) % count else id
    for (i in 0 until count) {
      val id = translate(i)
      ids.put32(id * 4, stringBase + strings.size)
      val name = "LType$id;".encodeToByteArray()
      strings.writeVarInt(name.size)
      strings.writeBytes(name)
      strings.writeByte(0)
      types.put32(i * 4, i)
      fields.put16(i * 8, i)
      fields.put16(i * 8 + 2, i)
      fields.put32(i * 8 + 4, i)
      methods.put16(i * 8, i)
      methods.put32(i * 8 + 4, i)
      val at = (if (change) count - 1 - i else i) * 128
      val random = Random(seed * 1000 + i)
      code.put16(at, 4)
      code.put32(at + 8, if (change) 900 + i else 800 + i)
      code.put32(at + 12, 56)
      for (p in at + 16 until at + 128 step 4) {
        val op = intArrayOf(0x1a, 0x1c, 0x52, 0x60)[random.nextInt(4)]
        code[p] = op.toByte()
        code[p + 1] = random.nextInt(4).toByte()
        code.put16(p + 2, translate(random.nextInt(count)))
      }
    }
    for (i in 0 until count) {
      classes.put32(i * 32, i)
      classes.put32(i * 32 + 8, if (i == 0) -1 else 0)
      classes.put32(i * 32 + 24, stringBase + strings.size + data.size)
      data.writeBytes(byteArrayOf(0, 1, 1, 0))
      data.writeVarInt(i)
      data.writeVarInt(1)
      data.writeVarInt(i)
      data.writeVarInt(1)
      data.writeVarInt(codeBase + (if (change) count - 1 - i else i) * 128)
    }
    val builder = TestDexBuilder()
      .section(1, ids).section(2, types).section(3, proto)
      .section(4, fields).section(5, methods).section(6, classes)
      .section(0x2001, code).section(0x1001, lists)
      .section(0x2002, strings.toByteArray()).section(0x2000, data.toByteArray())
    if (annotations) {
      builder.section(0x1003, byteArrayOf(1, 0, 0, 0, -3, 2, 3, 0))
        .section(0x2006, ByteArray(16).also { it.put32(0, 555) })
    }
    val result = builder.build()
    assertNull(ContainerFormatTiling.describe(DexFormat(), result.asSource()))
    return result
  }
}
