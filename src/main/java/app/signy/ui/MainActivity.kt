package app.signy.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.annotation.DrawableRes
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.signy.R
import app.signy.ble.PokeSignerUi
import app.signy.crypto.ExternalPsbt
import app.signy.crypto.Network
import app.signy.crypto.SpendType
import app.signy.network.FeeEstimates
import com.google.android.material.chip.Chip
import com.google.android.material.textfield.TextInputEditText
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private companion object {
        private const val MAX_PSBT_BYTES = 1_000_000
        const val HINT_CONNECT = "Conecte o seu PokeSigner por Bluetooth. A chave privada nunca sai da placa: o Signy só lê a chave pública."
        const val SAY_WELCOME = "Oi! A chave fica no PokeSigner e ele só assina com o seu OK. ▼"
        const val SAY_PAIRING = "Prazer! Só leio a chave pública do PokeSigner. ▼"
        const val SAY_HOME = "Confira sempre os dados na tela do PokeSigner. ▼"
        const val SAY_RECEIVE = "Confira este endereço também na tela do PokeSigner. ▼"
        const val SAY_SEND = "Confira bem o destino e o valor. ▼"
        const val SAY_WORKING = "Só um instante, estou montando tudo. ▼"
        const val SAY_REVIEW = "Só assino depois que você confere tudo. ▼"
        const val SAY_DONE = "Prontinho! A chave privada nunca saiu do PokeSigner. ▼"
        const val SAY_ERROR = "Ops! Não consegui. Veja o aviso e tente de novo. ▼"
    }

    private enum class Screen { CONNECT, HOME, RECEIVE, SEND, SIGN, HISTORY, UTXOS }

    private val vm: SignyViewModel by viewModels()
    private var screen = Screen.CONNECT

    private lateinit var screens: Map<Screen, View>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Sem capturas de tela nem miniatura em "recentes": a tela mostra endereços, saldo e dados de envio.
        // Exceção: builds debug (APK de teste) permitem captura, pra revisar o layout.
        val debuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable) {
            window.setFlags(
                android.view.WindowManager.LayoutParams.FLAG_SECURE,
                android.view.WindowManager.LayoutParams.FLAG_SECURE
            )
        }
        setContentView(R.layout.activity_main)

        screens = mapOf(
            Screen.CONNECT to findViewById(R.id.screen_connect),
            Screen.HOME to findViewById(R.id.screen_home),
            Screen.RECEIVE to findViewById(R.id.screen_receive),
            Screen.SEND to findViewById(R.id.screen_send),
            Screen.SIGN to findViewById(R.id.screen_sign),
            Screen.HISTORY to findViewById(R.id.screen_history),
            Screen.UTXOS to findViewById(R.id.screen_utxos)
        )

        val tvMessage = findViewById<TextView>(R.id.tv_message)
        val btnConnect = findViewById<Button>(R.id.btn_connect)

        // ── Conectar ──
        btnConnect.setOnClickListener {
            val network = if (findViewById<Chip>(R.id.chip_testnet).isChecked) Network.TESTNET else Network.MAINNET
            val type = if (findViewById<Chip>(R.id.chip_taproot).isChecked) SpendType.BIP86 else SpendType.BIP84
            PokeSignerUi.ensureReady(this) { vm.connectSigner(network, type) }
        }

        // ── Início ──
        findViewById<com.google.android.material.chip.ChipGroup>(R.id.cg_unit).setOnCheckedStateChangeListener { _, ids ->
            vm.setUnit(when (ids.firstOrNull()) { R.id.chip_u_btc -> "BTC"; R.id.chip_u_usd -> "USD"; R.id.chip_u_brl -> "BRL"; else -> "SATS" })
        }
        findViewById<Button>(R.id.btn_receive).setOnClickListener { show(Screen.RECEIVE) }
        findViewById<Button>(R.id.btn_send).setOnClickListener { show(Screen.SEND) }
        findViewById<Button>(R.id.btn_refresh).setOnClickListener { vm.refresh() }
        findViewById<Button>(R.id.btn_history).setOnClickListener { show(Screen.HISTORY) }
        findViewById<Button>(R.id.btn_utxos).setOnClickListener { show(Screen.UTXOS) }
        findViewById<Button>(R.id.btn_utxo_clear).setOnClickListener { vm.clearSelection() }
        findViewById<Button>(R.id.btn_utxo_send).setOnClickListener {
            if (vm.selected.value.isEmpty()) toast("Marque \"Usar\" em ao menos uma moeda, ou volte e use Enviar para seleção automática.")
            else show(Screen.SEND)
        }
        findViewById<TextView>(R.id.tv_send_sel).setOnClickListener { vm.clearSelection() }
        val pasteExternal = View.OnClickListener { pasteExternalPsbt() }
        findViewById<Button>(R.id.btn_ext_psbt).setOnClickListener(pasteExternal)
        findViewById<Button>(R.id.btn_ext_psbt_connect).setOnClickListener(pasteExternal)
        findViewById<Button>(R.id.btn_ext_share).setOnClickListener { shareSignedPsbt() }
        findViewById<Button>(R.id.btn_ext_copy).setOnClickListener {
            val st = vm.send.value as? SendState.ExtSigned ?: return@setOnClickListener
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(
                ClipData.newPlainText("PSBT assinada", android.util.Base64.encodeToString(st.signedPsbt, android.util.Base64.NO_WRAP))
            )
            toast("PSBT assinada copiada (base64).")
        }
        findViewById<Button>(R.id.btn_ext_broadcast).setOnClickListener { confirmBroadcastExternal() }
        findViewById<Button>(R.id.btn_ext_back).setOnClickListener { leaveExternal() }
        findViewById<Button>(R.id.btn_forget).setOnClickListener {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Desconectar o PokeSigner?")
                .setMessage("O Signy esquece a chave pública. Seus bitcoins continuam seguros no PokeSigner; é só conectar de novo.")
                .setPositiveButton("Desconectar") { _, _ -> vm.forgetWallet() }
                .setNegativeButton("Cancelar", null)
                .show()
        }

        // ── Receber ──
        findViewById<Button>(R.id.btn_copy_address).setOnClickListener {
            val addr = vm.receiveAddress.value ?: return@setOnClickListener
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("endereço", addr))
            Toast.makeText(this, "Endereço copiado.", Toast.LENGTH_SHORT).show()
        }

        // ── Enviar ──
        val rgFee = findViewById<RadioGroup>(R.id.rg_fee)
        rgFee.setOnCheckedChangeListener { _, id ->
            findViewById<View>(R.id.til_fee).visibility = if (id == R.id.rb_fee_manual) View.VISIBLE else View.GONE
        }
        findViewById<Button>(R.id.btn_sign_send).setOnClickListener { startSend() }

        // ── Aprovar ──
        val etCode = findViewById<android.widget.EditText>(R.id.et_code)
        val codeBoxes = listOf(R.id.code_0, R.id.code_1, R.id.code_2, R.id.code_3, R.id.code_4, R.id.code_5)
            .map { findViewById<TextView>(it) }
        etCode.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(e: android.text.Editable?) {
                val t = e?.toString().orEmpty()
                codeBoxes.forEachIndexed { i, box -> box.text = t.getOrNull(i)?.toString() ?: "" }
            }
        })
        findViewById<Button>(R.id.btn_prev).setOnClickListener { vm.prevPage() }
        findViewById<Button>(R.id.btn_next).setOnClickListener { vm.nextPage() }
        findViewById<Button>(R.id.btn_cancel_sign).setOnClickListener { vm.cancelSigning() }
        findViewById<Button>(R.id.btn_confirm_code).setOnClickListener {
            val code = etCode.text?.toString()?.trim().orEmpty()
            if (code.length != 6) {
                Toast.makeText(this, "Digite os 6 dígitos que aparecem na tela da placa.", Toast.LENGTH_SHORT).show()
            } else {
                vm.confirmCode(code)
                etCode.text?.clear()
            }
        }
        findViewById<Button>(R.id.btn_sign_back).setOnClickListener {
            if (vm.externalFlow) leaveExternal() else { vm.resetSend(); show(Screen.SEND) }
        }
        findViewById<Button>(R.id.btn_retry).setOnClickListener { vm.retryBroadcast() }
        findViewById<Button>(R.id.btn_done_back).setOnClickListener {
            vm.resetSend()
            show(Screen.HOME)
        }
        findViewById<Button>(R.id.btn_copy_txid).setOnClickListener {
            val txid = (vm.send.value as? SendState.Done)?.txid ?: return@setOnClickListener
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("txid", txid))
            Toast.makeText(this, "txid copiado.", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btn_explorer).setOnClickListener {
            val txid = (vm.send.value as? SendState.Done)?.txid ?: return@setOnClickListener
            val base = if (vm.wallet.value?.network == Network.MAINNET) "https://mempool.space/tx/"
                else "https://mempool.space/testnet/tx/"
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(base + txid)))
        }
        findViewById<TextView>(R.id.tv_back).setOnClickListener { onBackPressedDispatcher.onBackPressed() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when (screen) {
                    Screen.RECEIVE, Screen.SEND, Screen.HISTORY, Screen.UTXOS -> show(Screen.HOME)
                    Screen.SIGN -> if (!vm.sendBusy) {
                        if (vm.externalFlow) leaveExternal()
                        else {
                            val done = vm.send.value is SendState.Done
                            vm.resetSend(); show(if (done) Screen.HOME else Screen.SEND)
                        }
                    }
                    else -> { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
                }
            }
        })

        if (savedInstanceState == null) handleIncoming(intent)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { vm.wallet.collect { w ->
                    if (w == null) show(Screen.CONNECT)
                    else if (screen == Screen.CONNECT) { show(Screen.HOME); vm.refresh() }
                    findViewById<TextView>(R.id.tv_fp).text = w?.let {
                        (if (it.network == Network.MAINNET) "" else "TESTNET · ") + "PokeSigner · ID ${it.fingerprint.uppercase()}"
                    } ?: ""
                    findViewById<TextView>(R.id.tv_vault_info).text = w?.let {
                        val kind = if (it.spendType == SpendType.BIP86) "bc1p" else "bc1q"
                        "on-chain · $kind · ${it.network.name.lowercase()}"
                    } ?: ""
                } }
                launch { vm.balance.collect { renderBalance() } }
                launch { vm.prices.collect { renderBalance() } }
                launch { vm.unit.collect { u ->
                    val id = when (u) { "BTC" -> R.id.chip_u_btc; "USD" -> R.id.chip_u_usd; "BRL" -> R.id.chip_u_brl; else -> R.id.chip_u_sats }
                    findViewById<Chip>(id).isChecked = true
                    renderBalance()
                } }
                launch { vm.signRows.collect { rows ->
                    val box = findViewById<LinearLayout>(R.id.layout_summary)
                    box.removeAllViews()
                    rows.forEach { (k, v) ->
                        val row = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 4, 0, 4) }
                        row.addView(TextView(this@MainActivity).apply {
                            setTextAppearance(R.style.Body); textSize = 13f; text = k
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        })
                        row.addView(TextView(this@MainActivity).apply {
                            setTextAppearance(R.style.Body); textSize = 13f; text = v
                            setTypeface(typeface, android.graphics.Typeface.BOLD); gravity = android.view.Gravity.END
                        })
                        box.addView(row)
                    }
                    box.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
                } }
                launch { vm.receiveAddress.collect { addr ->
                    findViewById<TextView>(R.id.tv_receive_address).text = addr ?: ""
                    findViewById<ImageView>(R.id.img_receive_qr).setImageBitmap(addr?.let { qr(it) })
                } }
                launch { vm.refreshing.collect { r ->
                    findViewById<Button>(R.id.btn_refresh).apply { isEnabled = !r; text = if (r) "Atualizando…" else "Atualizar saldo" }
                } }
                launch { vm.message.collect { m ->
                    if (m != null) { setMessage(m, error = true); vm.consumeMessage() }
                } }
                launch { vm.signer.collect { renderSigner(it) } }
                launch { vm.send.collect { renderSend(it) } }
                launch { vm.history.collect { renderHistory() } }
                launch { vm.tipHeight.collect { renderHistory(); renderUtxos() } }
                launch { vm.utxos.collect { renderUtxos() } }
                launch { vm.frozen.collect { renderUtxos() } }
                launch { vm.selected.collect { renderUtxos() } }
                launch { vm.feeNote.collect { findViewById<TextView>(R.id.tv_fee_hint).text = it } }
                launch { vm.fees.collect { f ->
                    findViewById<android.widget.RadioButton>(R.id.rb_fee_fast).text = "Rápida · ${fmtFee(f.fastest)} sat/vB"
                    findViewById<android.widget.RadioButton>(R.id.rb_fee_half).text = "Média · ${fmtFee(f.halfHour)} sat/vB"
                    findViewById<android.widget.RadioButton>(R.id.rb_fee_slow).text = "Econômica · ${fmtFee(f.hour)} sat/vB"
                } }
            }
        }
    }

    private fun startSend() {
        val dest = findViewById<TextInputEditText>(R.id.et_dest).text?.toString()?.trim().orEmpty()
        val sweep = findViewById<CheckBox>(R.id.cb_sweep).isChecked
        val amount = findViewById<TextInputEditText>(R.id.et_amount).text?.toString()?.trim()?.toLongOrNull()
        if (dest.isEmpty()) { toast("Informe o endereço de destino."); return }
        if (!sweep && (amount == null || amount <= 0)) { toast("Informe o valor em sats (ou marque \"Enviar tudo\")."); return }

        val fees = vm.fees.value
        val fee = when (findViewById<RadioGroup>(R.id.rg_fee).checkedRadioButtonId) {
            R.id.rb_fee_fast -> fees.fastest
            R.id.rb_fee_slow -> fees.hour
            R.id.rb_fee_manual -> {
                val manual = findViewById<TextInputEditText>(R.id.et_fee).text?.toString()
                    ?.trim()?.replace(',', '.')?.toDoubleOrNull()
                if (manual == null || manual < FeeEstimates.MIN_RATE) { toast("Taxa manual: mínimo 0,5 sat/vB."); return }
                if (manual > 1000) { toast("Taxa manual alta demais (máx. 1000 sat/vB)."); return }
                manual
            }
            else -> fees.halfHour
        }
        val mode = if (findViewById<RadioGroup>(R.id.rg_mode).checkedRadioButtonId == R.id.rb_mode_tor)
            BroadcastMode.Tor else BroadcastMode.Internet

        val net = vm.wallet.value?.network
        val warnings = mutableListOf<String>()
        if (sweep) warnings += "▶ Vai esvaziar o cofre."
        if (fee > fees.fastest * 2) warnings += "▶ Taxa mais de 2x a Rápida."
        if (net != Network.MAINNET) warnings += "▶ Rede de TESTE, não são bitcoins reais."
        if (vm.selected.value.isNotEmpty()) warnings += "▶ Usando ${vm.selected.value.size} moeda(s) escolhida(s) por você."

        val v = layoutInflater.inflate(R.layout.dialog_review, null)
        v.findViewById<TextView>(R.id.tv_rv_net).text = if (net == Network.MAINNET) "MAINNET" else "TESTNET"
        v.findViewById<TextView>(R.id.tv_rv_dest).text = dest.chunked(4).joinToString(" ")
        v.findViewById<TextView>(R.id.tv_rv_amount).text = if (sweep) "TUDO" else "${btc(amount!!)} ₿"
        v.findViewById<TextView>(R.id.tv_rv_fee).text = "${fmtFee(fee)} sat/vB · ${mode.name.uppercase()}"
        v.findViewById<TextView>(R.id.tv_rv_warn).apply {
            if (warnings.isNotEmpty()) { text = warnings.joinToString("\n"); visibility = View.VISIBLE }
        }
        val dlg = androidx.appcompat.app.AlertDialog.Builder(this).setView(v).create()
        dlg.window?.setBackgroundDrawableResource(android.R.color.transparent)
        v.findViewById<Button>(R.id.btn_rv_cancel).setOnClickListener { dlg.dismiss() }
        v.findViewById<Button>(R.id.btn_rv_ok).setOnClickListener {
            dlg.dismiss()
            PokeSignerUi.ensureReady(this) {
                show(Screen.SIGN)
                vm.send(dest, if (sweep) null else amount, sweep, fee, mode)
            }
        }
        dlg.show()
    }

    /** Saldo na unidade escolhida (sats, BTC, USD ou BRL). */
    private fun renderBalance() {
        val b = vm.balance.value
        val tv = findViewById<TextView>(R.id.tv_balance)
        val sub = findViewById<TextView>(R.id.tv_pending)
        if (b == null) { tv.text = "…"; sub.text = ""; return }
        val br = java.util.Locale("pt", "BR")
        val sats = b.confirmedSats
        val satsText = java.text.NumberFormat.getIntegerInstance(br).format(sats)
        val pend = if (b.pendingSats != 0L) " · pendente: ${b.pendingSats} sats" else ""
        val prices = vm.prices.value
        fun small(main: String, unit: String) = android.text.SpannableString("$main $unit").apply {
            setSpan(android.text.style.RelativeSizeSpan(0.6f), main.length, length, 0)
        }
        when (val u = vm.unit.value) {
            "BTC" -> { tv.text = small(btc(sats).replace('.', ','), "BTC"); sub.text = "$satsText sats$pend" }
            "USD", "BRL" -> {
                if (prices == null) {
                    tv.text = small(satsText, "sats")
                    sub.text = "Cotação indisponível agora. Mostrando em sats.$pend"
                } else {
                    val rate = if (u == "USD") prices.usd else prices.brl
                    val fiat = sats / 1e8 * rate
                    val nf = java.text.NumberFormat.getNumberInstance(br).apply { minimumFractionDigits = 2; maximumFractionDigits = 2 }
                    tv.text = small(nf.format(fiat), if (u == "USD") "US$" else "R$")
                    sub.text = "$satsText sats · 1 BTC = ${(if (u == "USD") "US$ " else "R$ ") + java.text.NumberFormat.getIntegerInstance(br).format(rate)}$pend"
                }
            }
            else -> { tv.text = small(satsText, "sats"); sub.text = "${btc(sats).replace('.', ',')} BTC$pend" }
        }
    }

    private fun btc(sats: Long) = String.format(java.util.Locale.US, "%d.%08d", sats / 100_000_000L, sats % 100_000_000L)

    /** Conexão com o PokeSigner (tela Conectar). */
    private fun renderSigner(s: SignerState) {
        setConnectHero(R.drawable.signy_welcome, "OLÁ!", HINT_CONNECT)
        when (s) {
            is SignerState.Idle -> {
                clearConnectStatus()
                if (screen == Screen.CONNECT) say(R.drawable.signy_welcome, SAY_WELCOME)
            }
            is SignerState.Working -> {
                setConnectHero(R.drawable.signy_paired, "PROCURANDO...", s.message)
                say(R.drawable.signy_paired, SAY_PAIRING)
            }
            is SignerState.Error -> {
                setMessage(s.message, error = true)
                say(R.drawable.signy_error, SAY_ERROR)
                vm.resetSigner()
            }
        }
        findViewById<Button>(R.id.btn_connect).isEnabled = s !is SignerState.Working
    }

    /** Envio: reflete a máquina de estados do ViewModel (sobrevive a rotação). */
    private fun renderSend(s: SendState) {
        val status = findViewById<TextView>(R.id.tv_sign_status)
        val controls = findViewById<LinearLayout>(R.id.layout_controls)
        val back = findViewById<Button>(R.id.btn_sign_back)
        val retry = findViewById<Button>(R.id.btn_retry)
        val flow = findViewById<View>(R.id.card_sign_flow)
        val done = findViewById<View>(R.id.card_done)
        val extDone = findViewById<View>(R.id.card_ext_done)
        extDone.visibility = View.GONE
        val ink = getColor(R.color.signy_ink)
        val red = getColor(R.color.signy_red)

        controls.visibility = View.GONE
        back.visibility = View.GONE
        retry.visibility = View.GONE
        done.visibility = View.GONE
        flow.visibility = View.VISIBLE
        if (s !is SendState.Idle && screen != Screen.SIGN) show(Screen.SIGN)

        when (s) {
            is SendState.Idle -> Unit
            is SendState.Building -> {
                status.setTextColor(ink); status.text = s.message
                say(R.drawable.signy_review, SAY_WORKING)
            }
            is SendState.Signing -> {
                status.setTextColor(ink); status.text = s.message
                controls.visibility = if (s.interactive) View.VISIBLE else View.GONE
                say(R.drawable.signy_review, if (s.interactive) SAY_REVIEW else SAY_WORKING)
            }
            is SendState.Broadcasting -> {
                status.setTextColor(ink); status.text = "Assinada e verificada. Transmitindo para a rede…"
                say(R.drawable.signy_review, SAY_WORKING)
            }
            is SendState.Done -> {
                flow.visibility = View.GONE
                done.visibility = View.VISIBLE
                findViewById<TextView>(R.id.tv_txid).text = "txid\n${s.txid}"
                setTitle("ASSINADO!", "transação enviada", backArrow = false)
                say(R.drawable.signy_happy, SAY_DONE)
            }
            is SendState.ExtSigned -> {
                flow.visibility = View.GONE
                extDone.visibility = View.VISIBLE
                renderExtSigned(s)
                setTitle("ASSINADA!", "PSBT externa", backArrow = false)
                say(R.drawable.signy_happy, SAY_DONE)
            }
            is SendState.Failed -> {
                status.setTextColor(red)
                status.text = if (s.retryHex != null)
                    "A transação foi assinada e verificada, mas NÃO foi transmitida: ${s.message}"
                else s.message
                // PSBT externa: um novo envio exige reabrir a PSBT, então "Voltar" sai do fluxo
                back.visibility = View.VISIBLE
                retry.visibility = if (s.retryHex != null) View.VISIBLE else View.GONE
                say(R.drawable.signy_error, SAY_ERROR)
            }
        }
    }

    // ── PSBT externa (BlueWallet → Signy → PokeSigner) ──

    private fun leaveExternal() {
        vm.resetSend()
        show(if (vm.wallet.value == null) Screen.CONNECT else Screen.HOME)
    }

    /** Intent de compartilhar / abrir arquivo .psbt. */
    private fun handleIncoming(intent: Intent?) {
        intent ?: return
        val uri: Uri? = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND ->
                if (android.os.Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
            else -> return
        }
        val text = if (intent.action == Intent.ACTION_SEND) intent.getStringExtra(Intent.EXTRA_TEXT) else null
        setIntent(Intent()) // não reprocessa em rotação
        try {
            when {
                uri != null -> {
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readNBytesLimited(MAX_PSBT_BYTES) }
                        ?: error("Não consegui abrir o arquivo.")
                    reviewExternal(ExternalPsbt.normalize(bytes), baseNameOf(uri))
                }
                !text.isNullOrBlank() -> reviewExternal(ExternalPsbt.normalize(text), "signy")
                else -> Unit
            }
        } catch (e: Exception) {
            setMessage(e.message ?: "Não consegui ler a PSBT.", error = true)
        }
    }

    private fun pasteExternalPsbt() {
        val clip = (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        if (text.isNullOrBlank()) {
            toast("Copie a PSBT (base64 ou hex) na outra carteira e toque de novo. Ou use Compartilhar → Signy.")
            return
        }
        try {
            reviewExternal(ExternalPsbt.normalize(text), "signy")
        } catch (e: Exception) {
            setMessage(e.message ?: "Não consegui ler a PSBT.", error = true)
        }
    }

    private fun baseNameOf(uri: Uri): String {
        var name: String? = null
        try {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) name = it.getString(0)
            }
        } catch (_: Exception) { }
        val n = (name ?: uri.lastPathSegment ?: "signy").substringAfterLast('/')
            .removeSuffix(".psbt").removeSuffix("-signed")
        val clean = n.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(40)
        return clean.ifEmpty { "signy" }
    }

    private fun reviewExternal(psbt: ByteArray, baseName: String) {
        if (vm.sendBusy) { toast("Já existe uma assinatura em andamento."); return }
        val sum = ExternalPsbt.summarize(psbt, vm.wallet.value?.network)
        val net = sum.network
        val unit = if (net == null || net == Network.MAINNET) "" else "TESTNET · "
        val sb = StringBuilder()
        sb.append("$unit${sum.inputCount} ${if (sum.inputCount == 1) "entrada" else "entradas"} · ${sum.outputs.size} saídas\n\n")
        sum.outputs.forEach {
            sb.append(if (it.isChange) "TROCO (seu): " else "ENVIA: ").append(btc(it.sats)).append(" ₿\n")
                .append(short(it.address)).append("\n\n")
        }
        val fee = sum.feeSats
        if (fee != null) {
            sb.append("TAXA: $fee sats (≈ ${fmtFee(fee.toDouble() / sum.vbytes)} sat/vB)\n")
        } else sb.append("TAXA: não dá pra calcular (a PSBT não traz o valor das entradas).\n")
        if (sum.zeroFingerprint) {
            sb.append("\nATENÇÃO: as derivações estão sem fingerprint (00000000) ou ausentes. O PokeSigner vai recusar. " +
                "Importe a carteira externa pelo QR do menu XPUB do PokeSigner e gere a PSBT de novo.\n")
        }
        if (sum.signedInputs > 0) sb.append("\nJá há ${sum.signedInputs} entrada(s) assinada(s) nesta PSBT.\n")
        sb.append("\nA placa mostra tudo de novo e só assina com o seu OK.")
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Assinar PSBT externa?")
            .setMessage(sb.toString())
            .setPositiveButton("Enviar ao PokeSigner") { _, _ ->
                PokeSignerUi.ensureReady(this) { vm.signExternal(psbt, sum, baseName) }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun renderExtSigned(s: SendState.ExtSigned) {
        val sum = vm.extSummary
        val info = StringBuilder("txid\n${s.unsignedTxid}")
        if (sum != null) {
            sum.outputs.filter { !it.isChange }.forEach { info.append("\n\n${btc(it.sats)} ₿ →\n${short(it.address)}") }
            sum.feeSats?.let { info.append("\n\nTaxa: $it sats") }
        }
        findViewById<TextView>(R.id.tv_ext_info).text = info.toString()
        findViewById<TextView>(R.id.tv_ext_note).apply {
            text = s.note.orEmpty(); visibility = if (s.note != null) View.VISIBLE else View.GONE
        }
        findViewById<View>(R.id.btn_ext_broadcast).visibility = if (s.rawHex != null) View.VISIBLE else View.GONE
    }

    private fun shareSignedPsbt() {
        val st = vm.send.value as? SendState.ExtSigned ?: return
        try {
            val dir = java.io.File(cacheDir, "psbt").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
            val file = java.io.File(dir, "${vm.extBaseName}-signed.psbt").apply { writeBytes(st.signedPsbt) }
            val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", file)
            startActivity(Intent.createChooser(
                Intent(Intent.ACTION_SEND).apply {
                    type = "application/octet-stream"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }, "Compartilhar PSBT assinada"
            ))
        } catch (e: Exception) {
            setMessage("Não consegui compartilhar: ${e.message}", error = true)
        }
    }

    private fun confirmBroadcastExternal() {
        val st = vm.send.value as? SendState.ExtSigned ?: return
        val sum = vm.extSummary
        val dests = sum?.outputs?.filter { !it.isChange }?.joinToString("\n\n") {
            "${btc(it.sats)} ₿ →\n${short(it.address)}"
        } ?: st.unsignedTxid
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Transmitir agora?")
            .setMessage("$dests\n\nO txid da tx assinada bate com o da PSBT recebida. Depois de transmitida, não dá pra desfazer.")
            .setPositiveButton("Transmitir") { _, _ -> vm.broadcastExternal(BroadcastMode.Internet) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun java.io.InputStream.readNBytesLimited(max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            require(out.size() <= max) { "Arquivo grande demais para ser uma PSBT." }
        }
        return out.toByteArray()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncoming(intent)
    }

    private fun inflateRow(layout: Int, parent: LinearLayout): View =
        layoutInflater.inflate(layout, parent, false)

    private fun confText(height: Long): String {
        if (height <= 0) return "pendente (na mempool)"
        val tip = vm.tipHeight.value
        val conf = if (tip >= height) tip - height + 1 else 1
        return "$conf ${if (conf == 1L) "confirmação" else "confirmações"} · bloco $height"
    }

    private fun short(s: String) = if (s.length > 20) s.take(10) + "…" + s.takeLast(10) else s

    private fun explorerUrl(txid: String): String {
        val base = if (vm.wallet.value?.network == Network.MAINNET) "https://mempool.space/tx/"
            else "https://mempool.space/testnet/tx/"
        return base + txid
    }

    private fun renderHistory() {
        val list = findViewById<LinearLayout>(R.id.list_history)
        val empty = findViewById<TextView>(R.id.tv_history_empty)
        val txs = vm.history.value
        list.removeAllViews()
        empty.visibility = if (txs.isEmpty()) View.VISIBLE else View.GONE
        val fmt = java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.getDefault())
        for (t in txs.take(200)) {
            val row = inflateRow(R.layout.item_tx, list)
            val amount = row.findViewById<TextView>(R.id.tv_tx_amount)
            val sign = if (t.netSats >= 0) "+" else "−"
            amount.text = "$sign${btc(kotlin.math.abs(t.netSats))} ₿"
            amount.setTextColor(getColor(if (t.netSats >= 0) R.color.signy_green else R.color.signy_red))
            row.findViewById<TextView>(R.id.tv_tx_status).text =
                confText(t.height) + (t.feeSats?.let { " · taxa $it sats" } ?: "") + "\nvisto em ${fmt.format(java.util.Date(t.firstSeen))}"
            row.findViewById<TextView>(R.id.tv_tx_id).text = short(t.txid)
            row.setOnClickListener { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(explorerUrl(t.txid)))) }
            list.addView(row)
        }
    }

    private fun renderUtxos() {
        val list = findViewById<LinearLayout>(R.id.list_utxos)
        val summary = findViewById<TextView>(R.id.tv_utxo_summary)
        val frozenInfo = findViewById<TextView>(R.id.tv_frozen)
        val sendSel = findViewById<TextView>(R.id.tv_send_sel)
        val items = vm.utxos.value
        val frozen = vm.frozen.value
        val selected = vm.selected.value

        val total = items.sumOf { it.utxo.valueSats }
        val frozenSum = items.filter { frozen.contains(it.key) }.sumOf { it.utxo.valueSats }
        val selSum = items.filter { selected.contains(it.key) }.sumOf { it.utxo.valueSats }
        summary.text = "${items.size} moeda(s) · ${btc(total)} ₿" +
            (if (frozen.isNotEmpty()) "\ncongeladas: ${items.count { frozen.contains(it.key) }} (${btc(frozenSum)} ₿)" else "") +
            (if (selected.isNotEmpty()) "\nselecionadas: ${selected.size} (${btc(selSum)} ₿)" else "\nseleção automática")
        frozenInfo.visibility = if (frozenSum > 0) View.VISIBLE else View.GONE
        frozenInfo.text = "congelado: ${btc(frozenSum)} ₿ (fora dos envios)"
        sendSel.visibility = if (selected.isNotEmpty()) View.VISIBLE else View.GONE
        sendSel.text = "Usando ${selected.size} moeda(s) escolhida(s): ${btc(selSum)} ₿. Toque aqui para voltar à seleção automática."

        list.removeAllViews()
        for (u in items) {
            val row = inflateRow(R.layout.item_utxo, list)
            val isFrozen = frozen.contains(u.key)
            row.findViewById<TextView>(R.id.tv_u_amount).apply {
                text = "${btc(u.utxo.valueSats)} ₿"
                setTextColor(getColor(if (isFrozen) R.color.signy_ink_soft else R.color.signy_green))
            }
            row.findViewById<TextView>(R.id.tv_u_info).text =
                (if (isFrozen) "CONGELADA · " else "") + confText(if (u.utxo.confirmed) (u.utxo.blockHeight ?: 1).toLong() else 0L)
            row.findViewById<TextView>(R.id.tv_u_addr).text =
                "${short(u.address)}\n${short(u.utxo.txid)}:${u.utxo.vout}"
            row.findViewById<android.widget.CheckBox>(R.id.cb_u_use).apply {
                setOnCheckedChangeListener(null)
                isChecked = selected.contains(u.key)
                isEnabled = !isFrozen
                setOnCheckedChangeListener { _, _ -> vm.toggleSelected(u.key) }
            }
            row.findViewById<Button>(R.id.btn_u_freeze).apply {
                text = if (isFrozen) "Descongelar" else "Congelar"
                setOnClickListener { vm.toggleFrozen(u.key) }
            }
            list.addView(row)
        }
    }

    private fun say(@DrawableRes pose: Int, text: String) {
        findViewById<ImageView>(R.id.img_mascot).setImageResource(pose)
        findViewById<TextView>(R.id.tv_mascot).text = text
    }

    private fun setConnectHero(@DrawableRes pose: Int, title: String, hint: String) {
        findViewById<ImageView>(R.id.img_connect).setImageResource(pose)
        findViewById<TextView>(R.id.tv_connect_title).text = title
        findViewById<TextView>(R.id.tv_connect_hint).text = hint
    }

    private fun setTitle(title: String, sub: String, backArrow: Boolean) {
        findViewById<TextView>(R.id.tv_title).text = title
        findViewById<TextView>(R.id.tv_sub).text = sub
        findViewById<View>(R.id.tv_back).visibility = if (backArrow) View.VISIBLE else View.GONE
        findViewById<View>(R.id.img_header).visibility = if (backArrow) View.GONE else View.VISIBLE
        findViewById<TextView>(R.id.tv_title).textSize = if (backArrow) 13f else 16f
    }

    private fun clearConnectStatus() {
        findViewById<TextView>(R.id.tv_message).visibility = View.GONE
    }

    private fun setMessage(text: String, error: Boolean) {
        findViewById<TextView>(R.id.tv_message).apply {
            this.text = text
            setTextColor(getColor(if (error) R.color.signy_red else R.color.signy_ink_soft))
            visibility = View.VISIBLE
        }
    }

    private fun show(target: Screen) {
        screen = target
        screens.forEach { (k, v) -> v.visibility = if (k == target) View.VISIBLE else View.GONE }
        when (target) {
            Screen.CONNECT -> { setTitle("SIGNY", "conectar o PokeSigner", false); say(R.drawable.signy_welcome, SAY_WELCOME) }
            Screen.HOME -> { setTitle("CARTEIRA", "on-chain · Signy", false); say(R.drawable.signy_happy, SAY_HOME) }
            Screen.RECEIVE -> { setTitle("RECEBER", "endereço do cofre", true); say(R.drawable.signy_vault, SAY_RECEIVE) }
            Screen.SEND -> { vm.refreshFees(); setTitle("ENVIAR", "do cofre", true); say(R.drawable.signy_normal, SAY_SEND) }
            Screen.SIGN -> { setTitle("APROVAR", "no PokeSigner", true); say(R.drawable.signy_review, SAY_REVIEW) }
            Screen.HISTORY -> { setTitle("HISTÓRICO", "transações do cofre", true); say(R.drawable.signy_normal, "Tudo que entrou e saiu do cofre. ▼") }
            Screen.UTXOS -> { setTitle("MOEDAS", "gestão de UTXOs", true); say(R.drawable.signy_vault, "Você decide quais moedas eu posso gastar. ▼") }
        }
        findViewById<View>(R.id.tv_fp).visibility = if (target == Screen.HOME) View.VISIBLE else View.GONE
        if (target != Screen.SIGN) clearConnectStatusIfIdle()
    }

    private fun clearConnectStatusIfIdle() {
        if (vm.signer.value is SignerState.Idle) clearConnectStatus()
    }

    private fun fmtFee(v: Double) = if (v == Math.floor(v)) v.toLong().toString() else String.format(java.util.Locale.US, "%.1f", v)

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun qr(text: String): Bitmap {
        val size = 512
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        for (x in 0 until size) for (y in 0 until size) {
            bmp.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
        }
        return bmp
    }
}
