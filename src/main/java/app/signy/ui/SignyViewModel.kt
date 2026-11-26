package app.signy.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.signy.ble.NodePrefs
import app.signy.ble.PokeSignerClient
import app.signy.ble.TorPrefs
import app.signy.crypto.ExternalPsbt
import app.signy.crypto.Network
import app.signy.crypto.PokeSignerPsbt
import app.signy.crypto.PsbtAssembler
import app.signy.crypto.SpendResolver
import app.signy.crypto.SpendType
import app.signy.crypto.hexToBytes
import app.signy.crypto.parseSignedTxidHex
import app.signy.network.BlockstreamClient
import app.signy.network.BtcPrice
import app.signy.network.BtcPrices
import app.signy.network.FeeEstimates
import app.signy.network.UtxoValueVerifier
import app.signy.network.WalletScanner
import app.signy.network.XpubAddressDeriver
import app.signy.wallet.SignyStore
import app.signy.wallet.TxEntry
import app.signy.wallet.TxHistoryBuilder
import app.signy.wallet.TxHistoryStore
import app.signy.wallet.SignyWallet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class BroadcastMode { Internet, Tor }

/** Um UTXO da carteira, com o endereço que o controla. */
data class UtxoItem(val chain: Int, val index: Int, val address: String, val utxo: app.signy.network.RemoteUtxo) {
    val key: String get() = "${utxo.txid}:${utxo.vout}"
}

data class Balance(val confirmedSats: Long, val pendingSats: Long)

/** Estado da conexão com o PokeSigner (ler a chave pública). */
sealed class SignerState {
    object Idle : SignerState()
    data class Working(val message: String) : SignerState()
    data class Error(val message: String) : SignerState()
}

/**
 * Máquina de estados do envio: Idle → Building → Signing → Broadcasting → Done,
 * com Failed em qualquer ponto. Vive no ViewModel, então sobrevive a rotação de tela.
 * [Failed.retryHex] só existe quando a tx JÁ foi assinada e verificada e só o broadcast falhou.
 */
sealed class SendState {
    object Idle : SendState()
    data class Building(val message: String) : SendState()
    /** [interactive]: assinatura pendente na placa — mostra ◀ ▶ ✖ e o campo do código. */
    data class Signing(val message: String, val interactive: Boolean) : SendState()
    object Broadcasting : SendState()
    data class Done(val txid: String) : SendState()
    data class Failed(val message: String, val retryHex: String? = null) : SendState()
    /** PSBT externa assinada: [rawHex] é null se não deu pra finalizar (o PSBT assinado ainda vale). */
    class ExtSigned(
        val signedPsbt: ByteArray,
        val unsignedTxid: String,
        val rawHex: String?,
        val network: Network,
        val note: String?
    ) : SendState()
}

class SignyViewModel(app: Application) : AndroidViewModel(app) {

    private val store = SignyStore(app)
    private val historyStore = TxHistoryStore(app)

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

    private val _send = MutableStateFlow<SendState>(SendState.Idle)
    val send: StateFlow<SendState> = _send.asStateFlow()

    private val _history = MutableStateFlow(historyStore.load())
    val history: StateFlow<List<TxEntry>> = _history.asStateFlow()

    private val _utxos = MutableStateFlow<List<UtxoItem>>(emptyList())
    val utxos: StateFlow<List<UtxoItem>> = _utxos.asStateFlow()

    private val _frozen = MutableStateFlow(store.loadFrozen())
    val frozen: StateFlow<Set<String>> = _frozen.asStateFlow()

    /** UTXOs escolhidos à mão para o próximo envio (vazio = seleção automática). */
    private val _selected = MutableStateFlow<Set<String>>(emptySet())
    val selected: StateFlow<Set<String>> = _selected.asStateFlow()

    private val _tipHeight = MutableStateFlow(0L)
    val tipHeight: StateFlow<Long> = _tipHeight.asStateFlow()

    /** Linhas Para/Valor/Taxa/Troco mostradas enquanto a placa pede aprovação. */
    private val _signRows = MutableStateFlow<List<Pair<String, String>>>(emptyList())
    val signRows: StateFlow<List<Pair<String, String>>> = _signRows.asStateFlow()

    private fun fmtSats(v: Long) = java.text.NumberFormat.getIntegerInstance(java.util.Locale("pt", "BR")).format(v) + " sats"
    private fun shortAddr(a: String) = if (a.length > 18) a.take(8) + "…" + a.takeLast(6) else a

    private val prefs = app.getSharedPreferences("signy_prefs", android.content.Context.MODE_PRIVATE)
    private val _unit = MutableStateFlow(prefs.getString("balance_unit", "SATS") ?: "SATS")
    /** Unidade do saldo: SATS, BTC, USD ou BRL. */
    val unit: StateFlow<String> = _unit.asStateFlow()
    fun setUnit(u: String) { _unit.value = u; prefs.edit().putString("balance_unit", u).apply() }

    private val _prices = MutableStateFlow<BtcPrices?>(null)
    val prices: StateFlow<BtcPrices?> = _prices.asStateFlow()

    private val _feeNote = MutableStateFlow("")
    val feeNote: StateFlow<String> = _feeNote.asStateFlow()

    private val _fees = MutableStateFlow(FeeEstimates.FALLBACK)
    val fees: StateFlow<FeeEstimates> = _fees.asStateFlow()

    @Volatile private var activeClient: PokeSignerClient? = null
    private var retryMode: BroadcastMode = BroadcastMode.Internet
    /** Rede da PSBT externa em retransmissão (null = a da carteira). */
    private var retryNetwork: Network? = null

    /** Fluxo de PSBT externa em andamento (muda pra onde os botões "voltar" levam). */
    var externalFlow: Boolean = false
        private set
    var extSummary: ExternalPsbt.Summary? = null
        private set
    var extBaseName: String = "signy"
        private set

    /** Busca as taxas do momento em servidores Electrum (ver [ElectrumFees]). */
    private suspend fun fetchFees(ds: app.signy.network.ChainDataSource, network: Network) {
        val r = withContext(Dispatchers.IO) { app.signy.network.ElectrumFees.fetch(ds, network) }
        _fees.value = r.estimates
        _feeNote.value = r.note
    }

    /** Atualiza só as taxas (chamado ao abrir a tela Enviar), sem refazer o scan da carteira. */
    fun refreshFees() {
        val w = _wallet.value ?: return
        viewModelScope.launch {
            try { fetchFees(NodePrefs.dataSource(getApplication()), w.network) }
            catch (e: CancellationException) { throw e } catch (_: Exception) { }
        }
    }

    fun toggleFrozen(key: String) {
        val now = if (_frozen.value.contains(key)) _frozen.value - key else _frozen.value + key
        _frozen.value = now
        store.saveFrozen(now)
        _selected.value = _selected.value - now // congelado não pode estar selecionado
    }

    fun toggleSelected(key: String) {
        if (_frozen.value.contains(key)) return
        _selected.value = if (_selected.value.contains(key)) _selected.value - key else _selected.value + key
    }

    fun clearSelection() { _selected.value = emptySet() }

    fun consumeMessage() { _message.value = null }
    fun resetSigner() { _signer.value = SignerState.Idle }
    fun resetSend() {
        if (_send.value is SendState.Done || _send.value is SendState.Failed || _send.value is SendState.ExtSigned) {
            _send.value = SendState.Idle
            externalFlow = false
            _signRows.value = emptyList()
        }
    }
    val sendBusy: Boolean get() = _send.value.let { it is SendState.Building || it is SendState.Signing || it is SendState.Broadcasting }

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
        historyStore.clear()
        _history.value = emptyList()
        _utxos.value = emptyList()
        _frozen.value = emptySet()
        _selected.value = emptySet()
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
                    // Scan completo (do índice 0): o saldo é a soma de TODOS os endereços usados.
                    // Começar de nextExternalIndex fazia o endereço que já recebeu sair da conta.
                    WalletScanner.scan(
                        xpub = w.xpub, network = w.network, spendType = w.spendType,
                        dataSource = ds
                    )
                }
                val updated = w.copy(
                    nextExternalIndex = maxOf(w.nextExternalIndex, scan.nextExternalIndex),
                    nextInternalIndex = maxOf(w.nextInternalIndex, scan.nextInternalIndex)
                )
                store.save(updated)
                _wallet.value = updated
                val items = scan.addressesWithFunds
                    .flatMap { a -> a.utxos.map { UtxoItem(a.chain, a.index, a.address, it) } }
                    .sortedByDescending { it.utxo.valueSats }
                _utxos.value = items
                val live = items.map { it.key }.toSet()
                if (!live.containsAll(_selected.value)) _selected.value = _selected.value.intersect(live)
                if (!live.containsAll(_frozen.value)) {
                    _frozen.value = _frozen.value.intersect(live); store.saveFrozen(_frozen.value)
                }
                _balance.value = Balance(
                    confirmedSats = scan.addressesWithFunds.sumOf { it.stats.confirmedSats },
                    pendingSats = scan.addressesWithFunds.sumOf { it.stats.pendingSats }
                )
                _receiveAddress.value = deriveAddress(updated, 0, updated.nextExternalIndex)
                // Histórico: falha aqui não derruba o refresh (mantém o cache e tenta no próximo).
                try {
                    val built = withContext(Dispatchers.IO) {
                        _tipHeight.value = try { ds.getTipHeight(w.network) } catch (_: Exception) { _tipHeight.value }
                        TxHistoryBuilder.build(scan, w.network, ds, _history.value)
                    }
                    _history.value = built
                    historyStore.save(built)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) { }
                fetchFees(ds, w.network)
                // Cotação é só pra exibir o saldo; falhar não atrapalha nada.
                withContext(Dispatchers.IO) { BtcPrice.fetch() }?.let { _prices.value = it }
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
        if (sendBusy) return
        retryNetwork = null
        externalFlow = false
        _signRows.value = emptyList()
        _send.value = SendState.Building("Montando a transação…")
        viewModelScope.launch {
            val client = PokeSignerClient(getApplication())
            var signedHex: String? = null
            try {
                require(feeRateSatPerVbyte >= FeeEstimates.MIN_RATE) { "Taxa mínima é 0,5 sat/vB" }
                val ds = NodePrefs.dataSource(getApplication())

                val built = withContext(Dispatchers.IO) {
                    // Scan completo (do índice 0): nunca confia em saldo em cache pra montar um envio.
                    val scan = WalletScanner.scan(
                        xpub = w.xpub, network = w.network, spendType = w.spendType, dataSource = ds
                    )
                    if (scan.totalSats == 0L) error("Saldo zero — nada para enviar.")
                    val candidates = SpendResolver.candidatesFrom(scan.addressesWithFunds, _frozen.value)
                    if (candidates.isEmpty()) error("Todos os UTXOs estão congelados — descongele algum em UTXOs.")
                    val manual = _selected.value.takeIf { it.isNotEmpty() }
                    val chosen = SpendResolver.chooseUtxos(candidates, amountSats, sweep, manual, feeRateSatPerVbyte, w.spendType)
                    // Confere cada valor contra a tx de origem antes de assinar (anti taxa inflada).
                    chosen.forEach { UtxoValueVerifier.verify(ds, w.network, it.utxo) }
                    val resolved = SpendResolver.resolve(chosen, destination, w.network, amountSats, sweep, feeRateSatPerVbyte, w.spendType)
                    val feeSats = chosen.sumOf { it.utxo.valueSats } - resolved.sendAmount - (resolved.changeValue ?: 0L)
                    _signRows.value = listOf(
                        "Para" to shortAddr(destination),
                        "Valor" to fmtSats(resolved.sendAmount),
                        "Taxa" to fmtSats(feeSats),
                        "Troco" to (resolved.changeValue?.let { fmtSats(it) + " (verificado)" } ?: "nenhum")
                    )
                    val changeIndex = if (resolved.changeValue != null) scan.nextInternalIndex else null
                    PsbtAssembler.build(
                        chosen = resolved.chosen, destSpk = resolved.destSpk, sendAmount = resolved.sendAmount,
                        changeValue = resolved.changeValue, changeIndex = changeIndex,
                        xpub = w.xpub, network = w.network, spendType = w.spendType,
                        masterFingerprint = w.fingerprint.hexToBytes()
                    )
                }

                val rawHex = withContext(Dispatchers.IO) {
                    PokeSignerPsbt.finalizeSigned(
                        signOnBoard(client, java.util.Base64.getDecoder().decode(built.psbtBase64))
                    )
                }

                // Só transmite se a tx assinada for exatamente a que foi montada.
                val actual = parseSignedTxidHex(rawHex)
                if (actual != built.expectedTxid) {
                    error("A tx assinada não bate com a pedida (esperado ${built.expectedTxid}, recebido $actual) — NÃO transmitida.")
                }
                signedHex = rawHex

                activeClient = null
                client.close()
                broadcast(rawHex, w.network, mode)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _send.value = SendState.Failed(errorText(e), retryHex = signedHex)
                retryMode = mode
            } finally {
                activeClient = null
                client.close()
            }
        }
    }

    /** Procura, conecta e manda a PSBT pra placa; devolve a PSBT assinada. */
    private suspend fun signOnBoard(client: PokeSignerClient, psbt: ByteArray): ByteArray {
        _send.value = SendState.Signing("Procurando o PokeSigner…", interactive = false)
        val device = client.findDevice()
        _send.value = SendState.Signing("Conectando… se pedir, digite o código de 6 dígitos da tela da placa", interactive = false)
        client.connect(device)
        _send.value = SendState.Signing(
            "Revise na placa. Na última tela ela mostra um código de 6 dígitos: digite-o aqui " +
                "(ou segure BOOT por 2 s na placa) para aprovar.",
            interactive = true
        )
        activeClient = client
        return client.signPsbt(psbt) { status -> _send.value = SendState.Signing(status, interactive = true) }
    }

    /**
     * Assina uma PSBT montada por outra carteira (BlueWallet, Sparrow…).
     * Não precisa de carteira carregada: a PSBT é da carteira externa.
     * [psbt] já deve estar normalizada (começa com psbt\xff).
     */
    fun signExternal(psbt: ByteArray, summary: ExternalPsbt.Summary, baseName: String) {
        if (sendBusy) return
        externalFlow = true
        extSummary = summary
        extBaseName = baseName
        retryNetwork = null
        _signRows.value = buildList {
            val ext = summary.outputs.filter { !it.isChange }
            add("Para" to (if (ext.size == 1) shortAddr(ext[0].address) else "${ext.size} destinos"))
            add("Valor" to fmtSats(ext.sumOf { it.sats }))
            add("Taxa" to (summary.feeSats?.let { fmtSats(it) } ?: "desconhecida"))
            val change = summary.outputs.filter { it.isChange }.sumOf { it.sats }
            add("Troco" to (if (change > 0) fmtSats(change) else "nenhum"))
        }
        val network = summary.network ?: _wallet.value?.network ?: Network.MAINNET
        _send.value = SendState.Signing("Procurando o PokeSigner…", interactive = false)
        viewModelScope.launch {
            val client = PokeSignerClient(getApplication())
            try {
                val signed = withContext(Dispatchers.IO) { signOnBoard(client, psbt) }
                activeClient = null
                client.close()
                // Finalizar é opcional: se falhar, a PSBT assinada continua sendo entregue.
                var rawHex: String? = null
                var note: String? = null
                try {
                    val hex = withContext(Dispatchers.IO) { PokeSignerPsbt.finalizeSigned(signed) }
                    val actual = parseSignedTxidHex(hex)
                    if (actual == summary.txid) rawHex = hex
                    else note = "A tx finalizada não bate com a PSBT recebida — não será transmitida pelo Signy."
                } catch (e: Exception) {
                    note = "Não consegui finalizar aqui (${e.message}). Compartilhe a PSBT assinada e finalize na outra carteira."
                }
                _send.value = SendState.ExtSigned(signed, summary.txid, rawHex, network, note)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _send.value = SendState.Failed(errorText(e))
            } finally {
                activeClient = null
                client.close()
            }
        }
    }

    /** Transmite a tx finalizada de uma PSBT externa (txid já conferido em [signExternal]). */
    fun broadcastExternal(mode: BroadcastMode) {
        val s = _send.value as? SendState.ExtSigned ?: return
        val hex = s.rawHex ?: return
        viewModelScope.launch {
            try {
                retryMode = mode
                retryNetwork = s.network
                broadcast(hex, s.network, mode)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _send.value = SendState.Failed(errorText(e), retryHex = hex)
            }
        }
    }

    /** Retransmite uma tx já assinada e verificada (quando só o broadcast falhou). */
    fun retryBroadcast() {
        val failed = _send.value as? SendState.Failed ?: return
        val hex = failed.retryHex ?: return
        val net = retryNetwork ?: _wallet.value?.network ?: return
        viewModelScope.launch {
            try {
                broadcast(hex, net, retryMode)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _send.value = SendState.Failed(errorText(e), retryHex = hex)
            }
        }
    }

    private suspend fun broadcast(rawHex: String, network: Network, mode: BroadcastMode) {
        _send.value = SendState.Broadcasting
        val ds = NodePrefs.dataSource(getApplication())
        val txid = withContext(Dispatchers.IO) {
            when (mode) {
                BroadcastMode.Internet -> ds.broadcast(rawHex, network)
                BroadcastMode.Tor -> try {
                    BlockstreamClient.broadcastViaProxy(rawHex, network, TorPrefs.proxy(getApplication()))
                } catch (e: Exception) {
                    throw RuntimeException(
                        "Não foi possível transmitir via Tor — confira se o Orbot está rodando " +
                            "em ${TorPrefs.getHost(getApplication())}:${TorPrefs.getPort(getApplication())}. (${e.message})", e
                    )
                }
            }
        }
        _send.value = SendState.Done(txid)
        _selected.value = emptySet()
        refresh()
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
