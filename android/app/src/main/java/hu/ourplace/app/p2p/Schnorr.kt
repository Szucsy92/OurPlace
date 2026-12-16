// ══════════════════════════════════════════════════════════════════════════════
// Schnorr.kt — BIP-340 Schnorr aláírás
//
// secp256k1 Schnorr-aláírás a Nostr-eseményekhez. A görbeműveletek sajátok (BigInteger, Jacobi-koordináták):
// a BouncyCastle-könyvtár csak ezért volt bent, és több MB-tal növelte az APK-t.
//
// Részei:
//   • Secp256k1 – pontösszeadás, duplázás, skalárszorzás
//   • sha256 / tagged hash
//   • newSecretKey / publicKey
//   • sign
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.p2p

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/** A secp256k1 görbe (y² = x³ + 7 mod p) minimális, csak aláíráshoz szükséges műveletei. */
internal object Secp256k1 {
    val p = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEFFFFFC2F", 16)
    val n = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141", 16)
    private val gx = BigInteger("79BE667EF9DCBBAC55A06295CE870B07029BFCDB2DCE28D959F2815B16F81798", 16)
    private val gy = BigInteger("483ADA7726A3C4655DA4FBFC0E1108A8FD17B448A68554199C47D08FFB10D4B8", 16)
    private val TWO = BigInteger.valueOf(2); private val THREE = BigInteger.valueOf(3); private val EIGHT = BigInteger.valueOf(8)

    /** Jacobi-koordinátás pont (x = X/Z², y = Y/Z³); Z = 0 a végtelen pont. */
    private class J(val x: BigInteger, val y: BigInteger, val z: BigInteger)
    private val INF = J(BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

    /** Pontduplázás (Jacobi-koordinátákban). */
    private fun dbl(a: J): J {
        if (a.z.signum() == 0 || a.y.signum() == 0) return INF
        val ysq = a.y.multiply(a.y).mod(p)
        val s = BigInteger.valueOf(4).multiply(a.x).multiply(ysq).mod(p)
        val m = THREE.multiply(a.x).multiply(a.x).mod(p)                 // a = 0 a secp256k1-en
        val nx = m.multiply(m).subtract(TWO.multiply(s)).mod(p)
        val ny = m.multiply(s.subtract(nx)).subtract(EIGHT.multiply(ysq).multiply(ysq)).mod(p)
        val nz = TWO.multiply(a.y).multiply(a.z).mod(p)
        return J(nx, ny, nz)
    }

    /** Pontösszeadás (Jacobi-koordinátákban). */
    private fun add(a: J, b: J): J {
        if (a.z.signum() == 0) return b
        if (b.z.signum() == 0) return a
        val z1z1 = a.z.multiply(a.z).mod(p); val z2z2 = b.z.multiply(b.z).mod(p)
        val u1 = a.x.multiply(z2z2).mod(p); val u2 = b.x.multiply(z1z1).mod(p)
        val s1 = a.y.multiply(b.z).multiply(z2z2).mod(p); val s2 = b.y.multiply(a.z).multiply(z1z1).mod(p)
        if (u1 == u2) return if (s1 == s2) dbl(a) else INF
        val h = u2.subtract(u1).mod(p); val r = s2.subtract(s1).mod(p)
        val h2 = h.multiply(h).mod(p); val h3 = h2.multiply(h).mod(p)
        val u1h2 = u1.multiply(h2).mod(p)
        val nx = r.multiply(r).subtract(h3).subtract(TWO.multiply(u1h2)).mod(p)
        val ny = r.multiply(u1h2.subtract(nx)).subtract(s1.multiply(h3)).mod(p)
        val nz = h.multiply(a.z).multiply(b.z).mod(p)
        return J(nx, ny, nz)
    }

    /** k·G affin (x, y) alakban. */
    fun mulG(k: BigInteger): Pair<BigInteger, BigInteger> {
        var r = INF; var q = J(gx, gy, BigInteger.ONE)
        for (i in 0 until k.bitLength()) { if (k.testBit(i)) r = add(r, q); q = dbl(q) }
        require(r.z.signum() != 0)
        val zi = r.z.modInverse(p); val zi2 = zi.multiply(zi).mod(p)
        return r.x.multiply(zi2).mod(p) to r.y.multiply(zi2).multiply(zi).mod(p)
    }
}

/** BIP-340 Schnorr aláírás (secp256k1) – a Nostr-események aláírásához. */
object Schnorr {
    private val n: BigInteger = Secp256k1.n

    /** SHA-256 kivonat. */
    fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)
    /** Címkézett kivonat (BIP-340). */
    private fun tagged(tag: String, vararg parts: ByteArray): ByteArray {
        val th = sha256(tag.toByteArray(Charsets.UTF_8))
        return sha256(parts.fold(th + th) { a, b -> a + b })
    }
    /** Szám → 32 bájt (nagy endian, nullákkal kitöltve). */
    private fun b32(x: BigInteger): ByteArray { val r = x.toByteArray().dropWhile { it == 0.toByte() }.toByteArray(); return ByteArray(32 - r.size) + r }

    /** Új titkos kulcs (véletlen, a csoportrendnél kisebb). */
    fun newSecretKey(): ByteArray {
        val rnd = SecureRandom()
        while (true) { val b = ByteArray(32).also { rnd.nextBytes(it) }; val d = BigInteger(1, b); if (d.signum() > 0 && d < n) return b }
    }
    /** Nyilvános kulcs (x-koordináta, 32 bájt). */
    fun publicKey(sk: ByteArray): ByteArray = b32(Secp256k1.mulG(BigInteger(1, sk)).first)

    /** BIP-340 Schnorr-aláírás (Nostr-eseményekhez). */
    fun sign(sk: ByteArray, msg: ByteArray, aux: ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }): ByteArray {
        val d0 = BigInteger(1, sk)
        val p = Secp256k1.mulG(d0)
        val d = if (p.second.testBit(0)) n.subtract(d0) else d0
        val px = b32(p.first)
        val t = b32(d).zip(tagged("BIP0340/aux", aux)) { a, b -> (a.toInt() xor b.toInt()).toByte() }.toByteArray()
        val k0 = BigInteger(1, tagged("BIP0340/nonce", t, px, msg)).mod(n)
        val r = Secp256k1.mulG(k0)
        val k = if (r.second.testBit(0)) n.subtract(k0) else k0
        val rx = b32(r.first)
        val e = BigInteger(1, tagged("BIP0340/challenge", rx, px, msg)).mod(n)
        return rx + b32(k.add(e.multiply(d)).mod(n))
    }
}
