package com.linroid.kiff.container

import com.linroid.kiff.Kiff
import com.linroid.kiff.KiffOptions
import com.linroid.kiff.NestedContainers
import com.linroid.kiff.apk.TestApkBuilder
import com.linroid.kiff.asApk
import com.linroid.kiff.asZip
import com.linroid.kiff.assertRestores
import com.linroid.kiff.format.RegionEncoding
import com.linroid.kiff.io.asSource
import com.linroid.kiff.structuredBytes
import com.linroid.kiff.zip.TestZipBuilder
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DexFormatTest {

  private val format = DexFormat()

  private fun dex(seed: Int, codeSize: Int = 4_000) = TestDexBuilder()
    .section(0x0001, structuredBytes(800, seed))       // string_ids
    .section(0x0002, structuredBytes(400, seed + 1))   // type_ids
    .section(0x0006, structuredBytes(600, seed + 2))   // class_defs
    .section(0x2001, structuredBytes(codeSize, seed + 3))  // code
    .section(0x2002, structuredBytes(1_200, seed + 4)) // string_data
    .build()

  @Test
  fun itTilesTheWholeFile() {
    assertNull(ContainerFormatTiling.describe(format, dex(seed = 1).asSource()))
  }

  @Test
  fun itTilesInsideAnArchiveToo() {
    // The offsets a dex records are relative to its own start, so a dex found inside something
    // else has to be read in its own coordinates and reported in its parent's.
    val bytes = dex(seed = 2)
    val wrapped = ByteArray(64) + bytes + ByteArray(32)
    assertNull(ContainerFormatTiling.describe(format, wrapped.asSource(), 64, 64L + bytes.size))
  }

  @Test
  fun sectionsAreNamedAfterTheirMapType() {
    val bytes = dex(seed = 3)
    val children = format.decompose(bytes.asSource(), 0, bytes.size.toLong())
    val names = children.map { it.name }
    assertEquals("header", names.first())
    assertEquals("map_list", names.last())
    assertTrue("code" in names, names.toString())
    assertTrue("string_data" in names, names.toString())
  }

  @Test
  fun theHeaderIsNotSwallowedByTheFirstSection() {
    val bytes = dex(seed = 4)
    val header = format.decompose(bytes.asSource(), 0, bytes.size.toLong()).first()
    assertEquals(0, header.from)
    assertEquals(112, header.to, "the header runs to the first section, not past it")
  }

  @Test
  fun anythingThatIsNotADexIsLeftAlone() {
    assertFalse(format.detect(structuredBytes(500, seed = 5).asSource(), 0, 500))
    assertFalse(format.detect(ByteArray(8).asSource(), 0, 8), "too short to hold a header")
    // "dex\n" followed by something that is not three digits and a NUL.
    val impostor = "dex\nXYZ!".encodeToByteArray() + ByteArray(200)
    assertFalse(format.detect(impostor.asSource(), 0, impostor.size.toLong()))
  }

  @Test
  fun aMapListThatIsNotSortedIsRefused() {
    val bytes = dex(seed = 6)
    // Corrupt the last map item's offset so the list no longer ascends.
    val mapOffset = u32(bytes, 0x34)
    val count = u32(bytes, mapOffset)
    val lastOffset = mapOffset + 4 + (count - 1) * 12 + 8
    bytes[lastOffset] = 0
    bytes[lastOffset + 1] = 0
    bytes[lastOffset + 2] = 0
    bytes[lastOffset + 3] = 0
    assertTrue(
      format.decompose(bytes.asSource(), 0, bytes.size.toLong()).isEmpty(),
      "a dex it cannot describe exactly must be left whole, not described wrongly"
    )
  }

  @Test
  fun aDexInsideAnApkStillRestoresExactly() {
    val source = TestZipBuilder().entry("classes.dex", dex(seed = 10)).build()
    val target = TestZipBuilder().entry("classes.dex", dex(seed = 11)).build()
    assertRestores(asZip(), source, target)
  }

  @Test
  fun knowingAboutDexNeverCostsSize() {
    val source = TestZipBuilder().entry("classes.dex", dex(seed = 20)).build()
    val target = TestZipBuilder().entry("classes.dex", dex(seed = 20, codeSize = 4_400)).build()

    val aware = asZip(KiffOptions(containers = NestedContainers)).createPatch(source, target).size
    val unaware = asZip(KiffOptions(containers = ContainerRegistry(ZipFormat())))
      .createPatch(source, target).size
    assertTrue(aware <= unaware, "describing the dex cost size: $aware against $unaware")
  }

  @Test
  fun takingADexApartNeverCostsSizeEvenWhenTheDexAreGrouped() {
    // Grouping lets a dex be searched against every dex, which makes describing it whole much
    // better and so raises the bar its sections have to clear. They clear it or they are dropped;
    // what must not happen is the two features costing size by working against each other.
    val a = structuredBytes(50_000, seed = 60)
    val b = structuredBytes(50_000, seed = 61)
    val source = TestApkBuilder()
      .manifest()
      .dex("classes.dex", dexWith(a, seed = 62))
      .dex("classes2.dex", dexWith(b, seed = 63))
      .build()
    val target = TestApkBuilder()
      .manifest()
      .dex("classes.dex", dexWith(a, seed = 64))
      .dex("classes2.dex", dexWith(b, seed = 65))
      .build()

    val withDex = asApk(KiffOptions(containers = NestedContainers))
    val withoutDex = asApk(KiffOptions(containers = ContainerRegistry(ZipFormat())))
    val aware = assertRestores(withDex, source, target)
    val unaware = assertRestores(withoutDex, source, target)
    assertTrue(aware <= unaware, "describing the dex cost size: $aware against $unaware")
  }

  private fun dexWith(code: ByteArray, seed: Int) = TestDexBuilder()
    .section(0x0001, structuredBytes(600, seed))
    .section(0x2001, code)
    .section(0x2002, structuredBytes(900, seed + 100))
    .build()

  @Test
  fun anIdTableIsReadAsColumnsWhenThatIsSmaller() {
    // A table of offsets where an entry was inserted early: every later offset shifts, so read as
    // they lie the two builds share nothing, and the table would be carried whole.
    fun dexWith(table: ByteArray) = TestZipBuilder().entry(
      "classes.dex",
      TestDexBuilder().section(0x0001, table).section(0x2001, structuredBytes(3_000, 1)).build()
    ).build()
    val source = dexWith(stringIdTable(400))
    val target = dexWith(stringIdTable(400, insertAt = 20))

    assertRestores(asZip(), source, target)
    val table = asZip().explain(source, target).allRegions.first { it.name == "string_ids" }
    // The encoding is the claim worth making: a candidate only wins by packing smaller than every
    // other. The reported ratio is not - it counts unpacked bytes, and the delta inside a columns
    // region is mostly difference-encoded, which emits one byte per target byte whatever it packs
    // down to.
    assertEquals(
      RegionEncoding.COLUMNS,
      table.encoding,
      "a table of shifting offsets should be read as columns of differences"
    )
  }

  @Test
  fun anInsertedStringDoesNotHideTheRestOfALargeOffsetTable() {
    // Gaps fit in one byte. A shifted table still agrees on three bytes of every gap, enough
    // for a difference run to keep comparing the wrong rows unless the low bytes are separated.
    val rows = 12_000
    fun apk(insertAt: Int? = null): ByteArray {
      val random = Random(45)
      val table = stringIdTable(rows, insertAt) { random.nextInt(3, 70) }
      val dex = TestDexBuilder().section(0x0001, table).build()
      return TestApkBuilder().manifest().dex("classes.dex", dex).build()
    }
    val size = assertRestores(asApk(), apk(), apk(insertAt = 100))
    assertTrue(size < rows / 3, "one new string cost $size bytes")
  }

  @Test
  fun aDexTakenApartToAlmostNoContentIsKeptApart() {
    // Every offset moves by the same 64, so as columns of differences the table is one changed
    // value, and taking the dex apart leaves two bytes of content. A patch with that little stores
    // it rather than pack it; weighed only as packed, the dex tied with being described whole, and
    // was, in a patch two thirds larger.
    fun dexWith(table: ByteArray) = TestZipBuilder().entry(
      "classes.dex",
      TestDexBuilder().section(0x0001, table).section(0x2001, structuredBytes(3_000, 1)).build()
    ).build()
    val source = dexWith(stringIdTable(400))
    val target = dexWith(stringIdTable(400, firstOffset = 564))

    val aware = assertRestores(asZip(), source, target)
    val table = asZip().explain(source, target).allRegions.first { it.name == "string_ids" }
    assertEquals(RegionEncoding.COLUMNS, table.encoding)
    val whole = asZip(KiffOptions(containers = ContainerRegistry(ZipFormat())))
    val unaware = assertRestores(whole, source, target)
    assertTrue(aware < unaware, "taking the dex apart did not pay: $aware against $unaware")
  }

  @Test
  fun anOffsetNearIntMaxLeavesTheDexWhole() {
    // Checked as from + offset, an offset near Int.MAX_VALUE wraps negative for any dex that does
    // not start its range - every dex inside an archive - and so passed, and was read out of range.
    // Neither of these describes a dex; each has to leave it an opaque leaf.
    val bytes = dex(seed = 9)
    val mapOffset = u32(bytes, 0x34)
    val lastItem = mapOffset + 4 + (u32(bytes, mapOffset) - 1) * 12
    val crafted = listOf(
      "map_off" to withU32(bytes, 0x34, Int.MAX_VALUE),
      "a section offset" to withU32(bytes, lastItem + 8, Int.MAX_VALUE - 7)
    )
    for ((field, broken) in crafted) {
      val wrapped = ByteArray(64) + broken
      val children = format.decompose(wrapped.asSource(), 64, wrapped.size.toLong())
      assertTrue(children.isEmpty(), "$field was trusted")

      val source = TestZipBuilder().entry("classes.dex", bytes).build()
      val target = TestZipBuilder().entry("classes.dex", broken).build()
      assertRestores(asZip(), source, target)
      assertRestores(asApk(), target, source)
    }
  }

  private fun withU32(bytes: ByteArray, at: Int, value: Int): ByteArray = bytes.copyOf().also {
    for (i in 0 until 4) it[at + i] = (value ushr (8 * i)).toByte()
  }

  private fun u32(bytes: ByteArray, at: Int): Int {
    var value = 0
    for (i in 3 downTo 0) value = (value shl 8) or (bytes[at + i].toInt() and 0xFF)
    return value
  }
}
