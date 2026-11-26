package app.signy.wallet

import android.content.Context
import app.signy.crypto.Network
import app.signy.crypto.SpendType
import org.json.JSONObject

/**
 * A carteira do Signy é SEMPRE watch-only: só a xpub e o fingerprint real lidos
 * do PokeSigner. Nenhuma seed ou chave privada existe neste app.
 */
data class SignyWallet(
    val fingerprint: String,
    val xpub: String,
    val network: Network,
    val spendType: SpendType,
    val nextExternalIndex: Int = 0,
    val nextInternalIndex: Int = 0
)

class SignyStore(context: Context) {
    private val prefs = context.getSharedPreferences("signy_wallet", Context.MODE_PRIVATE)

    fun load(): SignyWallet? {
        val raw = prefs.getString("wallet", null) ?: return null
        return try {
            val j = JSONObject(raw)
            SignyWallet(
                fingerprint = j.getString("fingerprint"),
                xpub = j.getString("xpub"),
                network = Network.valueOf(j.getString("network")),
                spendType = SpendType.valueOf(j.getString("spendType")),
                nextExternalIndex = j.optInt("nextExternalIndex", 0),
                nextInternalIndex = j.optInt("nextInternalIndex", 0)
            )
        } catch (_: Exception) {
            null
        }
    }

    fun save(w: SignyWallet) {
        val j = JSONObject()
            .put("fingerprint", w.fingerprint)
            .put("xpub", w.xpub)
            .put("network", w.network.name)
            .put("spendType", w.spendType.name)
            .put("nextExternalIndex", w.nextExternalIndex)
            .put("nextInternalIndex", w.nextInternalIndex)
        prefs.edit().putString("wallet", j.toString()).apply()
    }

    /** UTXOs congelados ("txid:vout"): ficam fora de qualquer envio até serem descongelados. */
    fun loadFrozen(): Set<String> = prefs.getStringSet("frozen", emptySet())?.toSet() ?: emptySet()

    fun saveFrozen(keys: Set<String>) = prefs.edit().putStringSet("frozen", keys.toSet()).apply()

    fun clear() = prefs.edit().remove("wallet").remove("frozen").apply()
}
