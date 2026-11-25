package app.signy.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.signy.ble.NodePrefs
import app.signy.ble.PokeSignerClient
import app.signy.ble.TorPrefs
import app.signy.crypto.Network
import app.signy.crypto.PokeSignerPsbt
import app.signy.crypto.PsbtAssembler
import app.signy.crypto.SpendResolver
import app.signy.crypto.SpendType
import app.signy.crypto.hexToBytes
import app.signy.crypto.parseSignedTxidHex
import app.signy.network.BlockstreamClient
import app.signy.network.FeeEstimates
import app.signy.network.UtxoValueVerifier
import app.signy.network.WalletScanner
import app.signy.network.XpubAddressDeriver
import app.signy.wallet.SignyStore
import app.signy.wallet.SignyWallet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class BroadcastMode { Internet, Tor }

data class Balance(val confirmedSats: Long, val pendingSats: Long)

/** Estado de uma operação com o PokeSigner (conectar ou assinar um envio). */
sealed class SignerState {
    object Idle : SignerState()
    /** [interactive]: assinatura pendente na placa — mostra ◀ ▶ ✖ e o campo do código. */
    data class Working(val message: String, val interactive: Boolean = false) : SignerState()
    data class Done(val txid: String) : SignerState()
    data class Error(val message: String) : SignerState()
}

class SignyViewModel(app: Application) : AndroidViewModel(app) {

    private val store = SignyStore(app)

    private val _wallet = MutableStateFlow(store.load())
    val wallet: StateFlow<SignyWallet?> = _wallet.asStateFlow()

    private val _balance = MutableStateFlow<Balance?>(null)
    val balance: StateFlow<Balance?> = _balance.asStateFlow()

    private val _receiveAddress = MutableStateFlow<String?>(null)
    val receiveAddress: StateFlow<String?> = _receiveAddress.asStateFlow()

    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val _signer = MutableStateFlow<SignerState>(SignerState.Idle)
    val signer: StateFlow<SignerState> = _signer.asStateFlow()

    private val _fees = MutableStateFlow(FeeEstimates.FALLBACK)
    val fees: StateFlow<FeeEstimates> = _fees.asStateFlow()

    @Volatile private var activeClient: PokeSignerClient? = null

    fun consumeMessage() { _message.value = null }
    fun resetSigner() { _signer.value = SignerState.Idle }

    // ── Conectar (ler a xpub do PokeSigner) ──────────────────────────

    fun connectSigner(network: Network, spendType: SpendType) {
        _signer.value = SignerState.Working("Procurando o PokeSigner…")
        viewModelScope.launch {
            val client = PokeSignerClient(getApplication())
            try {
                val w = withContext(Dispatchers.IO) {
                    val device = client.findDevice()
                    _signer.value = SignerState.Working("Conectando… se pedir, digite o código de 6 dígitos da tela da placa")
                    client.connect(device)
                    _signer.value = SignerState.Working("Lendo a chave pública…")
                    val info = client.getInfo(testnet = network != Network.MAINNET)
                    val wanted = if (spendType == SpendType.BIP86) "tr" else "wpkh"
                    val accounts = info.getJSONArray("accounts")
                    var xpub: String? = null
                    for (i in 0 until accounts.length()) {
                        val acc = accounts.getJSONObject(i)
                        if (acc.getString("type") == wanted) { xpub = acc.getString("xpub"); break }
                    }
                    SignyWallet(
                        fingerprint = info.getString("fingerprint"),
                        xpub = xpub ?: throw PokeSignerClient.SignerException("O PokeSigner não informou uma conta do tipo escolhido."),
                        network = network,
                        spendType = spendType
                    )
                }
                store.save(w)
                _wallet.value = w
                _balance.value = null
                _signer.value = SignerState.Idle
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _signer.value = SignerState.Error(errorText(e))
            } finally {
                client.close()
            }
        }
    }

    fun forgetWallet() {
        store.clear()
        _wallet.value = null
        _balance.value = null
        _receiveAddress.value = null
    }

    // ── Saldo e endereço de recebimento ──────────────────────────────

    fun refresh() {
        val w = _wallet.value ?: return
        if (_refreshing.value) return
        _refreshing.value = true
        viewModelScope.launch {
            try {
                val ds = NodePrefs.dataSource(getApplication())
                val scan = withContext(Dispatchers.IO) {
                    WalletScanner.scan(
                        xpub = w.xpub, network = w.network, spendType = w.spendType,
                        startExternalIndex = w.nextExternalIndex, startInternalIndex = w.nextInternalIndex,
                        dataSource = ds
                    )
                }
                val updated = w.copy(
                    nextExternalIndex = maxOf(w.nextExternalIndex, scan.nextExternalIndex),
                    nextInternalIndex = maxOf(w.nextInternalIndex, scan.nextInternalIndex)
                )
                store.save(updated)
                _wallet.value = updated
                _balance.value = Balance(
                    confirmedSats = scan.addressesWithFunds.sumOf { it.stats.confirmedSats },
                    pendingSats = scan.addressesWithFunds.sumOf { it.stats.pendingSats }
                )
                _receiveAddress.value = deriveAddress(updated, 0, updated.nextExternalIndex)
                _fees.value = withContext(Dispatchers.IO) {
                    try { ds.getFeeEstimates(w.network) } catch (_: Exception) { FeeEstimates.FALLBACK }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _message.value = errorText(e)
            } finally {
                _refreshing.value = false
            }
        }
    }

    private fun deriveAddress(w: SignyWallet, chain: Int, index: Int): String = when (w.spendType) {
        SpendType.BIP84 -> XpubAddressDeriver.p2wpkhAddress(w.xpub, chain, index, w.network)
        SpendType.BIP86 -> XpubAddressDeriver.p2trAddress(w.xpub, chain, index, w.network)
    }

    // ── Enviar: monta o PSBT, assina no PokeSigner e transmite ───────

    fun send(
        destination: String,
        amountSats: Long?,
        sweep: Boolean,
        feeRateSatPerVbyte: Double,
        mode: BroadcastMode
    ) {
        val w = _wallet.value ?: return
        _signer.value = SignerState.Working("Montando a transação…")
        viewModelScope.launch {
            val client = PokeSignerClient(getApplication())
            try {
                require(feeRateSatPerVbyte >= 0.5) { "Taxa mínima é 0.5 sat/vB" }
                val ds = NodePrefs.dataSource(getApplication())

                val built = withContext(Dispatchers.IO) {
                    // Scan completo (do índice 0): nunca confia em saldo em cache pra montar um envio.
                    val scan = WalletScanner.scan(
                        xpub = w.xpub, network = w.network, spendType = w.spendType, dataSource = ds
                    )
                    if (scan.totalSats == 0L) error("Saldo zero — nada para enviar.")
                    val candidates = SpendResolver.candidatesFrom(scan.addressesWithFunds, emptySet())
                    val chosen = SpendResolver.chooseUtxos(candidates, amountSats, sweep, null, feeRateSatPerVbyte, w.spendType)
                    // Confere cada valor contra a tx de origem antes de assinar (anti taxa inflada).
                    chosen.forEach { UtxoValueVerifier.verify(ds, w.network, it.utxo) }
                    val resolved = SpendResolver.resolve(chosen, destination, w.network, amountSats, sweep, feeRateSatPerVbyte, w.spendType)
                    val changeIndex = if (resolved.changeValue != null) scan.nextInternalIndex else null
                    PsbtAssembler.build(
                        chosen = resolved.chosen, destSpk = resolved.destSpk, sendAmount = resolved.sendAmount,
                        changeValue = resolved.changeValue, changeIndex = changeIndex,
                        xpub = w.xpub, network = w.network, spendType = w.spendType,
                        masterFingerprint = w.fingerprint.hexToBytes()
                    )
                }

                val rawHex = withContext(Dispatchers.IO) {
                    _signer.value = SignerState.Working("Procurando o PokeSigner…")
                    val device = client.findDevice()
                    _signer.value = SignerState.Working("Conectando… se pedir, digite o código de 6 dígitos da tela da placa")
                    client.connect(device)
                    _signer.value = SignerState.Working(
                        "Revise na placa. Na última tela ela mostra um código de 6 dígitos: digite-o aqui " +
                            "(ou segure BOOT por 2 s na placa) para aprovar.",
                        interactive = true
                    )
                    activeClient = client
                    val signed = client.signPsbt(java.util.Base64.getDecoder().decode(built.psbtBase64)) { status ->
                        _signer.value = SignerState.Working(status, interactive = true)
                    }
                    PokeSignerPsbt.finalizeSigned(signed)
                }

                // Só transmite se a tx assinada for exatamente a que foi montada.
                val actual = parseSignedTxidHex(rawHex)
                if (actual != built.expectedTxid) {
                    error("A tx assinada não bate com a pedida (esperado ${built.expectedTxid}, recebido $actual) — NÃO transmitida.")
                }

                _signer.value = SignerState.Working("Transmitindo…")
                val txid = withContext(Dispatchers.IO) {
                    when (mode) {
                        BroadcastMode.Internet -> ds.broadcast(rawHex, w.network)
                        BroadcastMode.Tor -> try {
                            BlockstreamClient.broadcastViaProxy(rawHex, w.network, TorPrefs.proxy(getApplication()))
                        } catch (e: Exception) {
                            throw RuntimeException(
                                "Não foi possível transmitir via Tor — confira se o Orbot está rodando " +
                                    "em ${TorPrefs.getHost(getApplication())}:${TorPrefs.getPort(getApplication())}. (${e.message})", e
                            )
                        }
                    }
                }
                _signer.value = SignerState.Done(txid)
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _signer.value = SignerState.Error(errorText(e))
            } finally {
                activeClient = null
                client.close()
            }
        }
    }

    // Controle da revisão na placa durante a assinatura (◀ ▶ ✖ e código de aprovação).
    private fun control(action: suspend PokeSignerClient.() -> Unit) {
        val client = activeClient ?: return
        viewModelScope.launch {
            try { client.action() } catch (e: CancellationException) { throw e } catch (_: Exception) {
                // falha de escrita: o SIGN pendente acusa a queda e mostra o erro
            }
        }
    }

    fun confirmCode(code: String) = control { confirmCode(code) }
    fun cancelSigning() = control { cancelSigning() }
    fun nextPage() = control { nextPage() }
    fun prevPage() = control { prevPage() }

    private fun errorText(e: Exception): String =
        if (e is PokeSignerClient.SignerException) e.message ?: "Erro no PokeSigner"
        else e.message ?: "Erro desconhecido"
}
