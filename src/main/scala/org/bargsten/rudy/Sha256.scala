package org.bargsten.rudy

import java.lang.Integer.rotateRight
import java.nio.ByteBuffer

/** FIPS 180-4. Scala Native has no java.security.MessageDigest. */
object Sha256 {
  private val primes = Iterator.from(2).filter(n => (2 to math.sqrt(n).toInt).forall(n % _ != 0)).take(64).toArray

  private def toFractionBits(root: Double): Int = ((root - math.floor(root)) * 4294967296.0).toLong.toInt

  private val initial = primes.take(8).map(p => toFractionBits(math.sqrt(p)))
  private val constants = primes.map(p => toFractionBits(math.cbrt(p)))

  /** As written to rudy.lock. */
  def toHash(message: Array[Byte]): String = s"sha256:${toHex(message)}"

  def toHex(data: Array[Byte]): String = {
    val state = initial.clone()
    val blocks = ByteBuffer.wrap(pad(data))
    val w = new Array[Int](64)
    while (blocks.hasRemaining) {
      compress(state, blocks, w)
    }
    state.map(word => f"$word%08x").mkString
  }

  private def pad(data: Array[Byte]): Array[Byte] = {
    val size = (data.length + 9 + 63) / 64 * 64
    val padded = java.util.Arrays.copyOf(data, size)
    padded(data.length) = 0x80.toByte
    ByteBuffer.wrap(padded).putLong(size - 8, data.length * 8L)
    padded
  }

  private def compress(state: Array[Int], blocks: ByteBuffer, w: Array[Int]): Unit = {
    var t = 0
    while (t < 16) { w(t) = blocks.getInt(); t += 1 }
    while (t < 64) {
      val s0 = rotateRight(w(t - 15), 7) ^ rotateRight(w(t - 15), 18) ^ (w(t - 15) >>> 3)
      val s1 = rotateRight(w(t - 2), 17) ^ rotateRight(w(t - 2), 19) ^ (w(t - 2) >>> 10)
      w(t) = w(t - 16) + s0 + w(t - 7) + s1
      t += 1
    }
    var a = state(0); var b = state(1); var c = state(2); var d = state(3)
    var e = state(4); var f = state(5); var g = state(6); var h = state(7)
    t = 0
    while (t < 64) {
      val s1 = rotateRight(e, 6) ^ rotateRight(e, 11) ^ rotateRight(e, 25)
      val t1 = h + s1 + ((e & f) ^ (~e & g)) + constants(t) + w(t)
      val s0 = rotateRight(a, 2) ^ rotateRight(a, 13) ^ rotateRight(a, 22)
      val t2 = s0 + ((a & b) ^ (a & c) ^ (b & c))
      h = g; g = f; f = e; e = d + t1
      d = c; c = b; b = a; a = t1 + t2
      t += 1
    }
    state(0) += a; state(1) += b; state(2) += c; state(3) += d
    state(4) += e; state(5) += f; state(6) += g; state(7) += h
  }
}
