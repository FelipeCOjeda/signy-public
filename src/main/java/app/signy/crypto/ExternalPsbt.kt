package app.signy.crypto

import app.signy.Base58
import app.signy.crypto.ByteSerializer.readVarInt
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

/**
 * PSBT que veio de outra carteira (BlueWallet, Sparrow…): lê os bytes em
 * binário, base64 ou hex, confere o magic e monta um resumo pra revisão
 * antes de mandar ao PokeSigner. Só leitura: quem assina e valida de verdade
 * é a placa; isto existe pra o usuário ver destinos/valores/taxa no celular
 * e pra conferir o txid depois de assinar.
 */
object ExternalPsbt {

    private val MAGIC = byteArrayOf(0x70, 0x73, 0x62, 0x74, 0xff.toByte())

    class Output(val address: String, val sats: Long, val isChange: Boolean)

    class Summary(
        val txid: String,
        val network: Network?,
        val inputCount: Int,
        val outputs: List<Output>,
        /** null quando algum input não traz o valor (não dá pra calcular a taxa). */
        val feeSats: Long?,
        val vbytes: Int,
        /** true = nenhuma derivação, ou só com fingerprint 00000000: o PokeSigner recusa. */
        val zeroFingerprint: Boolean,
        val signedInputs: Int
    )

    /** Aceita binário (70 73 62 74 ff), base64 (cHNidP8…) ou hex (70736274ff…). */
    fun normalize(raw: ByteArray): ByteArray {
        if (raw.size >= 5 && raw.copyOfRange(0, 5).contentEquals(MAGIC)) return raw
        val text = String(raw, Charsets.UTF_8).trim().filter { !it.isWhitespace() }
        return normalize(text)
    }

    fun normalize(text0: String): ByteArray {
        val text = text0.trim().filter { !it.isWhitespace() }
        require(text.isNotEmpty()) { "Nada para ler: a PSBT veio vazia." }
        val bytes: ByteArray? = when {
            text.startsWith("70736274ff", ignoreCase = true) && text.length % 2 == 0 &&
                text.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' } ->
                text.hexToBytes()
            else -> try {
                Base64.getDecoder().decode(text)
            } catch (_: IllegalArgumentException) {
                try { Base64.getUrlDecoder().decode(text) } catch (_: IllegalArgumentException) { null }
            }
        }
        require(bytes != null && bytes.size >= 5 && bytes.copyOfRange(0, 5).contentEquals(MAGIC)) {
            "Isto não é uma PSBT (esperado começar com psbt\\xff, em binário, base64 ou hex)."
        }
        return bytes
    }

    fun summarize(psbt: ByteArray, walletNetwork: Network?): Summary {
        val buf = ByteBuffer.wrap(psbt).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(5)

        var unsignedRaw: ByteArray? = null
        while (true) {
            val keyLen = readVarInt(buf)
            if (keyLen == 0L) break
            val key = ByteArray(keyLen.toInt()).also { buf.get(it) }
            val value = ByteArray(readVarInt(buf).toInt()).also { buf.get(it) }
            if (key[0].toInt() == 0x00 && key.size == 1) unsignedRaw = value
            // 0xFB = PSBT_GLOBAL_VERSION: só v0 é suportada (a placa também)
            if (key[0].toInt() == 0xFB && value.isNotEmpty() && value[0].toInt() != 0)
                error("PSBT versão ${value[0]} não é suportada (só v0).")
        }
        requireNotNull(unsignedRaw) { "PSBT sem a transação não assinada (formato v2 não é suportado)." }
        val tx = UnsignedTransaction.parse(unsignedRaw)

        val inValues = arrayOfNulls<Long>(tx.inputs.size)
        var anyDerivation = false
        var allZero = true
        var signed = 0
        var coinType: Int? = null

        fun noteDerivation(fp: ByteArray, path: List<Int>) {
            anyDerivation = true
            if (fp.any { it != 0.toByte() }) allZero = false
            if (path.size >= 2 && coinType == null) coinType = path[1] and 0x7fffffff
        }

        for (i in tx.inputs.indices) {
            var hasSig = false
            while (true) {
                val keyLen = readVarInt(buf)
                if (keyLen == 0L) break
                val key = ByteArray(keyLen.toInt()).also { buf.get(it) }
                val value = ByteArray(readVarInt(buf).toInt()).also { buf.get(it) }
                when (key[0].toInt()) {
                    0x00 -> { // non_witness_utxo: tx anterior inteira
                        val prev = parseRawTx(value.toHex())
                        val idx = tx.inputs[i].prevIndex
                        if (idx in prev.outputs.indices && inValues[i] == null) inValues[i] = prev.outputs[idx].value
                    }
                    0x01 -> inValues[i] = TxOut.parse(value).value
                    0x02, 0x13 -> hasSig = true // partial_sig / tap_key_sig
                    0x06 -> { val d = Bip32Derivation.parse(value); noteDerivation(d.masterFingerprint, d.path) }
                    0x16 -> { // tap_bip32_derivation: <n hashes> <hashes> <fp> <path>
                        val b = ByteBuffer.wrap(value).order(ByteOrder.LITTLE_ENDIAN)
                        val n = readVarInt(b).toInt()
                        b.position(b.position() + 32 * n)
                        val rest = ByteArray(b.remaining()).also { b.get(it) }
                        val d = Bip32Derivation.parse(rest)
                        noteDerivation(d.masterFingerprint, d.path)
                    }
                }
            }
            if (hasSig) signed++
        }

        val changeFlags = BooleanArray(tx.outputs.size)
        for (o in tx.outputs.indices) {
            while (true) {
                val keyLen = readVarInt(buf)
                if (keyLen == 0L) break
                val key = ByteArray(keyLen.toInt()).also { buf.get(it) }
                val value = ByteArray(readVarInt(buf).toInt()).also { buf.get(it) }
                if (key[0].toInt() == 0x02 || key[0].toInt() == 0x07) {
                    changeFlags[o] = true
                    // só os fingerprints reais contam como "do seu cofre"
                    if (key[0].toInt() == 0x02) {
                        val d = Bip32Derivation.parse(value)
                        if (d.masterFingerprint.all { it == 0.toByte() }) changeFlags[o] = false
                    }
                }
            }
        }

        val network = when (coinType) {
            0 -> Network.MAINNET
            1 -> Network.TESTNET
            else -> walletNetwork
        }
        val addrNet = network ?: Network.MAINNET

        val total = inValues.all { it != null }
        val fee = if (total) inValues.sumOf { it!! } - tx.outputs.sumOf { it.value } else null

        return Summary(
            txid = tx.txid(),
            network = network,
            inputCount = tx.inputs.size,
            outputs = tx.outputs.mapIndexed { i, o ->
                Output(addressOf(o.scriptPubKey, addrNet), o.value, changeFlags[i])
            },
            feeSats = fee,
            vbytes = estimateVbytes(tx),
            zeroFingerprint = !anyDerivation || allZero,
            signedInputs = signed
        )
    }

    /** Estimativa grosseira (assumindo witness típica) só pra mostrar sat/vB. */
    private fun estimateVbytes(tx: UnsignedTransaction): Int {
        val outBytes = tx.outputs.sumOf { 9 + it.scriptPubKey.size }
        return 11 + tx.inputs.size * 68 + outBytes
    }

    fun addressOf(spk: ByteArray, network: Network): String {
        val s = spk
        return try {
            when {
                s.size == 22 && s[0].toInt() == 0x00 && s[1].toInt() == 20 ->
                    Bech32.encodeSegWit(network.hrp, 0, s.copyOfRange(2, 22))
                s.size == 34 && s[0].toInt() == 0x00 && s[1].toInt() == 32 ->
                    Bech32.encodeSegWit(network.hrp, 0, s.copyOfRange(2, 34))
                s.size == 34 && s[0].toInt() == 0x51 && s[1].toInt() == 32 ->
                    Bech32.encodeSegWit(network.hrp, 1, s.copyOfRange(2, 34))
                s.size == 25 && s[0].toInt() == 0x76 && s[1] == 0xa9.toByte() && s[2].toInt() == 20 ->
                    Base58.encodeCheck(byteArrayOf(if (network == Network.MAINNET) 0x00 else 0x6f) + s.copyOfRange(3, 23))
                s.size == 23 && s[0] == 0xa9.toByte() && s[1].toInt() == 20 ->
                    Base58.encodeCheck(byteArrayOf(if (network == Network.MAINNET) 0x05 else 0xc4.toByte()) + s.copyOfRange(2, 22))
                s.isNotEmpty() && s[0] == 0x6a.toByte() -> "OP_RETURN (dados)"
                else -> "script ${s.toHex()}"
            }
        } catch (_: Exception) { "script ${s.toHex()}" }
    }
}
