package app.signy

import app.signy.crypto.ExternalPsbt
import app.signy.crypto.Network
import app.signy.crypto.toHex
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class ExternalPsbtTest {

    private fun le(v: Long, n: Int) = ByteArray(n) { ((v shr (8 * it)) and 0xff).toByte() }
    private fun kv(out: ByteArrayOutputStream, key: ByteArray, value: ByteArray) {
        out.write(key.size); out.write(key); out.write(value.size); out.write(value)
    }

    /** PSBT v0 com 1 entrada (p2wpkh, 100000 sats) e 2 saídas (60000 externa + 39000 troco). */
    private fun build(fp: ByteArray): ByteArray {
        val tx = ByteArrayOutputStream().apply {
            write(le(2, 4)); write(1)
            write(ByteArray(32) { 0x11 }); write(le(0, 4)); write(0); write(le(0xfffffffdL, 4))
            write(2)
            write(le(60000, 8)); write(22); write(byteArrayOf(0, 20)); write(ByteArray(20) { 0x22 })
            write(le(39000, 8)); write(22); write(byteArrayOf(0, 20)); write(ByteArray(20) { 0x33 })
            write(le(0, 4))
        }.toByteArray()
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x70, 0x73, 0x62, 0x74, 0xff.toByte()))
        kv(out, byteArrayOf(0x00), tx); out.write(0)
        // input: witness_utxo + bip32 derivation m/84'/0'/0'/0/0
        val utxo = le(100000, 8) + byteArrayOf(22, 0, 20) + ByteArray(20) { 0x44 }
        kv(out, byteArrayOf(0x01), utxo)
        val path = listOf(0x80000054L, 0x80000000L, 0x80000000L, 0L, 0L).flatMap { le(it, 4).toList() }.toByteArray()
        kv(out, byteArrayOf(0x06) + ByteArray(33) { 0x02 }, fp + path)
        out.write(0)
        out.write(0) // output 0
        kv(out, byteArrayOf(0x02) + ByteArray(33) { 0x03 }, fp + path); out.write(0) // output 1 = troco
        return out.toByteArray()
    }

    @Test fun summarizesFeeAndChange() {
        val s = ExternalPsbt.summarize(build(byteArrayOf(1, 2, 3, 4)), null)
        assertEquals(Network.MAINNET, s.network)
        assertEquals(1000L, s.feeSats)
        assertFalse(s.zeroFingerprint)
        assertFalse(s.outputs[0].isChange); assertTrue(s.outputs[1].isChange)
        assertTrue(s.outputs[0].address.startsWith("bc1q"))
    }

    @Test fun flagsZeroFingerprint() {
        assertTrue(ExternalPsbt.summarize(build(ByteArray(4)), null).zeroFingerprint)
    }

    @Test fun acceptsBinaryBase64AndHex() {
        val bin = build(byteArrayOf(1, 2, 3, 4))
        val b64 = java.util.Base64.getEncoder().encodeToString(bin)
        assertArrayEquals(bin, ExternalPsbt.normalize(bin))
        assertArrayEquals(bin, ExternalPsbt.normalize(b64))
        assertArrayEquals(bin, ExternalPsbt.normalize(" " + bin.toHex() + "\n"))
        assertArrayEquals(bin, ExternalPsbt.normalize(b64.toByteArray()))
    }

    @Test fun rejectsGarbage() {
        assertThrows(IllegalArgumentException::class.java) { ExternalPsbt.normalize("olá mundo") }
    }
}
