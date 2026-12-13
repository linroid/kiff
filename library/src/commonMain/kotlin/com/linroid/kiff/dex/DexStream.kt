package com.linroid.kiff.dex

import com.linroid.kiff.format.ByteReader
import com.linroid.kiff.format.ByteWriter

/** Adaptive binary arithmetic coding. Each context models a separate stream of small deltas. */
internal class DexStream(private val input: ByteReader? = null) {
  private val output = ByteWriter()
  // Each bit has a fast model for local runs and a slow one for the whole section. Learn
  // their relative weights as well. All arithmetic is integer so platforms agree on every bit.
  private val recentZeros = ByteArray(1008 * 256 + 1024) { 1 }
  private val recentOnes = ByteArray(recentZeros.size) { 1 }
  private val weight = ShortArray(recentZeros.size) { 16384 }
  private val zeros = ShortArray(recentZeros.size) { 1 }
  private val ones = ShortArray(recentZeros.size) { 1 }
  private var low = 0
  private var high = -1
  private var code = input?.readUInt32()?.toInt() ?: 0
  val writing get() = input == null

  private fun bit(i: Int, value: Int): Int {
    val shortZ = recentZeros[i].toInt()
    val shortO = recentOnes[i].toInt()
    val recent = (shortZ shl 15) / (shortZ + shortO)
    val z = zeros[i].toInt()
    val o = ones[i].toInt()
    val global = (z shl 15) / (z + o)
    val w = weight[i].toInt()
    val probability = (recent * w + global * (32768 - w)) ushr 15

    // Split the unsigned interval without needing a 64-bit product in the inner loop.
    val width = high - low
    val mid = low + (width ushr 15) * probability + ((width and 32767) * probability ushr 15)
    val b = if (input == null) value else if (code.toUInt() <= mid.toUInt()) 0 else 1
    val posterior = if (b == 0) recent * w / probability
    else (32768 - recent) * w / (32768 - probability)
    weight[i] = (posterior + ((16384 - posterior) shr 8)).coerceIn(1, 32767).toShort()
    if (b == 0) {
      high = mid
      recentZeros[i] = (shortZ + 4).toByte()
      zeros[i] = (z + 2).toShort()
    } else {
      low = mid + 1
      recentOnes[i] = (shortO + 4).toByte()
      ones[i] = (o + 2).toShort()
    }
    if (shortZ + shortO >= 16) {
      recentZeros[i] = ((recentZeros[i] + 1) ushr 1).toByte()
      recentOnes[i] = ((recentOnes[i] + 1) ushr 1).toByte()
    }
    if (z + o >= 1024) {
      zeros[i] = ((zeros[i] + 1) ushr 1).toShort()
      ones[i] = ((ones[i] + 1) ushr 1).toShort()
    }
    while ((low xor high) ushr 24 == 0) {
      if (input == null) output.writeByte(low ushr 24)
      else code = (code shl 8) or input.readByte()
      low = low shl 8
      high = (high shl 8) or 255
    }
    return b
  }

  fun flag(context: Int, value: Boolean): Boolean =
    bit(1008 * 256 + context, if (value) 1 else 0) != 0

  fun byte(context: Int, value: Int): Int {
    var node = 1
    for (shift in 7 downTo 0) {
      node = 2 * node + bit(context * 256 + node, (value ushr shift) and 1)
    }
    return node - 256
  }

  fun symbol(context: Int, value: Int): Int {
    if (writing && value !in 0..65535) invalidDex()
    val hi = byte(context, value ushr 8)
    val lo = byte(512 + (context * 131 + hi) % 496, value)
    return (hi shl 8) or lo
  }

  fun delta(context: Int, value: Int): Int {
    val n = uint(context, (value shl 1) xor (value shr 31))
    return (n ushr 1) xor -(n and 1)
  }

  fun uint(context: Int, value: Int): Int {
    val base = context * 256
    val bits = 32 - value.countLeadingZeroBits()
    var n = 0
    while (n < 32 && bit(base + n, if (n < bits) 1 else 0) != 0) n++
    if (n == 0) return 0
    var out = 1
    var pos = base + 32 + minOf(n * (n - 1) / 2, 190)
    for (shift in n - 2 downTo 0) {
      out = (out shl 1) or bit(pos++, (value ushr shift) and 1)
    }
    return out
  }

  fun finish(): ByteArray {
    if (input == null) output.writeUInt32(low.toUInt())
    else {
      if (low != code) invalidDex()
      input.requireConsumed("DEX stream")
    }
    return output.toByteArray()
  }
}
