package app.signy.network

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Cotação de 1 BTC em dólar e real. Só mostra o saldo em moeda; nada daqui entra em transação. */
data class BtcPrices(val usd: Double, val brl: Double)

object BtcPrice {
    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 5000; c.readTimeout = 7000
        c.setRequestProperty("Accept", "application/json")
        try {
            require(c.responseCode == 200) { "HTTP ${c.responseCode}" }
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }

    /** CoinGecko primeiro, Blockchain.info de reserva; null se nenhum responder com valores válidos. */
    fun fetch(): BtcPrices? {
        try {
            val j = JSONObject(get("https://api.coingecko.com/api/v3/simple/price?ids=bitcoin&vs_currencies=usd,brl")).getJSONObject("bitcoin")
            val p = BtcPrices(j.getDouble("usd"), j.getDouble("brl"))
            if (p.usd > 0 && p.brl > 0) return p
        } catch (_: Exception) { }
        try {
            val j = JSONObject(get("https://blockchain.info/ticker"))
            val p = BtcPrices(j.getJSONObject("USD").getDouble("last"), j.getJSONObject("BRL").getDouble("last"))
            if (p.usd > 0 && p.brl > 0) return p
        } catch (_: Exception) { }
        return null
    }
}
