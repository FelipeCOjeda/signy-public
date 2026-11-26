package app.signy.network

import app.signy.crypto.Network

/**
 * Taxas do momento (rápida = 1 bloco, média = 3, lenta = 6) vindas de servidores Electrum.
 *
 * Ordem: (1) o nó Electrum do próprio usuário, se configurado; (2) amostras do pool público
 * (mainnet), até [WANTED_SAMPLES] servidores — usa a MEDIANA de cada alvo, então um servidor
 * que erra ou mente não puxa a taxa sozinho; (3) a fonte padrão (Esplora); (4) valores
 * padrão. Os servidores só veem a consulta de taxa, nunca seus endereços.
 */
object ElectrumFees {

    data class Result(val estimates: FeeEstimates, val note: String)

    private const val WANTED_SAMPLES = 3
    private const val MAX_ATTEMPTS = 10
    private const val CONNECT_TIMEOUT_MS = 3_000
    private const val READ_TIMEOUT_MS = 6_000

    fun fetch(primary: ChainDataSource, network: Network): Result {
        val samples = mutableListOf<FeeEstimates>()
        var ownNode = false

        if (primary is ElectrumClient) {
            try { samples += primary.getFeeEstimatesStrict(); ownNode = true } catch (_: Exception) { }
        }

        if (network == Network.MAINNET && samples.size < WANTED_SAMPLES) {
            var attempts = 0
            for (entry in PublicElectrumServers.MAINNET.shuffled()) {
                if (samples.size >= WANTED_SAMPLES || attempts >= MAX_ATTEMPTS) break
                attempts++
                val client = ElectrumClient(
                    entry.host, entry.port,
                    connectTimeoutMs = CONNECT_TIMEOUT_MS, readTimeoutMs = READ_TIMEOUT_MS, useTls = true
                )
                try { samples += client.getFeeEstimatesStrict() } catch (_: Exception) { } finally { client.close() }
            }
        }

        if (samples.isNotEmpty()) {
            val fastest = median(samples.map { it.fastest })
            val half = median(samples.map { it.halfHour })
            val hour = median(samples.map { it.hour })
            // Garante a ordem rápida >= média >= lenta, mesmo com amostras discordantes.
            val f = maxOf(fastest, half, hour)
            val h = minOf(fastest, half, hour)
            val m = fastest + half + hour - f - h
            val est = FeeEstimates(f, m, h, mapOf(1 to f, 3 to m, 6 to h)).withMinimum()
            val note = when {
                ownNode && samples.size == 1 -> "Taxas do seu nó Electrum, agora."
                else -> "Taxas de ${samples.size} servidor(es) Electrum (mediana), agora."
            }
            return Result(est, note)
        }

        return try {
            Result(primary.getFeeEstimates(network).withMinimum(), "Taxas do servidor de dados padrão (Electrum indisponível).")
        } catch (_: Exception) {
            Result(FeeEstimates.FALLBACK.withMinimum(), "Sem conexão: taxas aproximadas, confira antes de enviar.")
        }
    }

    private fun median(values: List<Double>): Double {
        val s = values.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2.0
    }
}
