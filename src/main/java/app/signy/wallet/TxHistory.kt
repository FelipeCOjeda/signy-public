package app.signy.wallet

import android.content.Context
import app.signy.crypto.AddressCodec
import app.signy.crypto.Network
import app.signy.crypto.parseRawTx
import app.signy.crypto.toHex
import app.signy.network.ChainDataSource
import app.signy.network.WalletScanner
import org.json.JSONArray
import org.json.JSONObject

/**
 * Uma transação da carteira.
 * [netSats]: entrou (+) ou saiu (−) do cofre, já descontada a taxa quando foi um envio.
 * [feeSats]: só quando a carteira pagou a taxa (envio). [height] <= 0 = ainda na mempool.
 * [firstSeen]: quando o Signy viu a tx pela primeira vez (epoch ms) — a blockchain não
 * guarda "hora" de forma barata; confirmações vêm de [height] e da altura atual da chain.
 */
data class TxEntry(
    val txid: String,
    val height: Long,
    val netSats: Long,
    val feeSats: Long?,
    val firstSeen: Long
)

/** Cache local do histórico (só dados públicos da blockchain), apagado ao desconectar a placa. */
class TxHistoryStore(context: Context) {
    private val prefs = context.getSharedPreferences("signy_history", Context.MODE_PRIVATE)

    fun load(): List<TxEntry> = try {
        val arr = JSONArray(prefs.getString("txs", "[]"))
        (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            TxEntry(
                o.getString("txid"), o.getLong("height"), o.getLong("net"),
                if (o.has("fee")) o.getLong("fee") else null, o.getLong("seen")
            )
        }
    } catch (_: Exception) { emptyList() }

    fun save(list: List<TxEntry>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(JSONObject().put("txid", it.txid).put("height", it.height).put("net", it.netSats)
                .put("seen", it.firstSeen).apply { it.feeSats?.let { f -> put("fee", f) } })
        }
        prefs.edit().putString("txs", arr.toString()).apply()
    }

    fun clear() = prefs.edit().clear().apply()
}

object TxHistoryBuilder {

    /**
     * Monta o histórico a partir dos endereços com atividade do [scan]. Cada transação (e as
     * transações-mãe dos seus inputs) é baixada e tem o txid RECALCULADO dos bytes, então o
     * servidor não consegue inventar valores. Transações já confirmadas e em [cache] não são
     * recalculadas (o valor líquido de uma tx confirmada não muda).
     */
    fun build(
        scan: WalletScanner.ScanResult,
        network: Network,
        ds: ChainDataSource,
        cache: List<TxEntry>,
        now: Long = System.currentTimeMillis()
    ): List<TxEntry> {
        val own = HashSet<String>()
        val heights = LinkedHashMap<String, Long>()
        for (a in scan.allWithActivity) {
            own += AddressCodec.addressToScriptPubKey(a.address, network).toHex()
            for (ref in ds.getAddressHistory(a.address, network)) {
                val prev = heights[ref.txid]
                if (prev == null || (prev <= 0 && ref.height > 0)) heights[ref.txid] = ref.height
            }
        }

        val cached = cache.associateBy { it.txid }
        val rawCache = HashMap<String, app.signy.crypto.ParsedRawTx>()
        fun fetch(txid: String): app.signy.crypto.ParsedRawTx = rawCache.getOrPut(txid) {
            val parsed = parseRawTx(ds.getRawTx(txid, network))
            require(parsed.txid.equals(txid, ignoreCase = true)) { "Servidor devolveu uma tx diferente da pedida ($txid)" }
            parsed
        }

        val result = ArrayList<TxEntry>()
        for ((txid, height) in heights) {
            val c = cached[txid]
            if (c != null && c.height > 0 && height > 0) { result += c; continue }
            val seen = c?.firstSeen ?: now
            try {
                val tx = fetch(txid)
                val received = tx.outputs.filter { own.contains(it.scriptPubKey.toHex()) }.sumOf { it.value }
                var spent = 0L
                var totalIn = 0L
                var allKnown = true
                for (i in tx.inputs) {
                    if (i.prevTxId.all { it == 0.toByte() }) { allKnown = false; continue } // coinbase
                    val prev = fetch(i.prevTxId.reversedArray().toHex())
                    val out = prev.outputs.getOrNull(i.prevIndex)
                    if (out == null) { allKnown = false; continue }
                    totalIn += out.value
                    if (own.contains(out.scriptPubKey.toHex())) spent += out.value
                }
                val fee = if (spent > 0 && allKnown) totalIn - tx.outputs.sumOf { it.value } else null
                result += TxEntry(txid, height, received - spent, fee, seen)
            } catch (e: Exception) {
                // Falha de rede numa tx: mantém a versão em cache, se houver; senão tenta no próximo refresh.
                if (c != null) result += c.copy(height = height)
            }
        }
        return result.sortedWith(
            compareByDescending<TxEntry> { it.height <= 0 }.thenByDescending { it.height }.thenByDescending { it.firstSeen }
        )
    }
}
