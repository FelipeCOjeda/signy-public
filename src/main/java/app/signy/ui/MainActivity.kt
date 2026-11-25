package app.signy.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.signy.R
import app.signy.ble.PokeSignerUi
import app.signy.crypto.Network
import app.signy.crypto.SpendType
import com.google.android.material.chip.Chip
import com.google.android.material.textfield.TextInputEditText
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private enum class Screen { CONNECT, HOME, RECEIVE, SEND, SIGN }

    private val vm: SignyViewModel by viewModels()
    private var screen = Screen.CONNECT
    private var sending = false

    private lateinit var screens: Map<Screen, View>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        screens = mapOf(
            Screen.CONNECT to findViewById(R.id.screen_connect),
            Screen.HOME to findViewById(R.id.screen_home),
            Screen.RECEIVE to findViewById(R.id.screen_receive),
            Screen.SEND to findViewById(R.id.screen_send),
            Screen.SIGN to findViewById(R.id.screen_sign)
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
        findViewById<Button>(R.id.btn_receive).setOnClickListener { show(Screen.RECEIVE) }
        findViewById<Button>(R.id.btn_send).setOnClickListener { show(Screen.SEND) }
        findViewById<Button>(R.id.btn_refresh).setOnClickListener { vm.refresh() }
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
        findViewById<Button>(R.id.btn_sign_send).setOnClickListener { startSend() }

        // ── Aprovar ──
        val etCode = findViewById<TextInputEditText>(R.id.et_code)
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
            val done = vm.signer.value is SignerState.Done
            vm.resetSigner()
            sending = false
            show(if (done) Screen.HOME else Screen.SEND)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when (screen) {
                    Screen.RECEIVE, Screen.SEND -> show(Screen.HOME)
                    Screen.SIGN -> if (!(vm.signer.value is SignerState.Working)) {
                        vm.resetSigner(); sending = false; show(Screen.SEND)
                    }
                    else -> { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
                }
            }
        })

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { vm.wallet.collect { w ->
                    if (w == null) show(Screen.CONNECT)
                    else if (screen == Screen.CONNECT) { show(Screen.HOME); vm.refresh() }
                    findViewById<TextView>(R.id.tv_fp).text = w?.let { "fp ${it.fingerprint} · ${it.network.name.lowercase()}" } ?: ""
                } }
                launch { vm.balance.collect { b ->
                    findViewById<TextView>(R.id.tv_balance).text = b?.let { "${it.confirmedSats} sats" } ?: "…"
                    findViewById<TextView>(R.id.tv_pending).text =
                        if (b != null && b.pendingSats != 0L) "pendente: ${b.pendingSats} sats" else ""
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
            else -> fees.halfHour
        }
        val mode = if (findViewById<RadioGroup>(R.id.rg_mode).checkedRadioButtonId == R.id.rb_mode_tor)
            BroadcastMode.Tor else BroadcastMode.Internet

        PokeSignerUi.ensureReady(this) {
            sending = true
            show(Screen.SIGN)
            vm.send(dest, if (sweep) null else amount, sweep, fee, mode)
        }
    }

    private fun renderSigner(s: SignerState) {
        val status = findViewById<TextView>(R.id.tv_sign_status)
        val controls = findViewById<LinearLayout>(R.id.layout_controls)
        val txid = findViewById<TextView>(R.id.tv_txid)
        val back = findViewById<Button>(R.id.btn_sign_back)
        val ink = getColor(R.color.signy_ink)
        val red = getColor(R.color.signy_red)

        controls.visibility = View.GONE
        txid.visibility = View.GONE
        back.visibility = View.GONE

        when (s) {
            is SignerState.Idle -> if (!sending) clearConnectStatus()
            is SignerState.Working -> {
                if (sending) {
                    status.setTextColor(ink); status.text = s.message
                    controls.visibility = if (s.interactive) View.VISIBLE else View.GONE
                } else {
                    setMessage(s.message, error = false)
                }
            }
            is SignerState.Done -> {
                status.setTextColor(ink); status.text = "✅ Assinado e transmitido!"
                txid.text = "txid:\n${s.txid}"; txid.visibility = View.VISIBLE
                back.visibility = View.VISIBLE
            }
            is SignerState.Error -> {
                if (sending) {
                    status.setTextColor(red); status.text = s.message
                    back.text = "Voltar"; back.visibility = View.VISIBLE
                } else {
                    setMessage(s.message, error = true)
                    vm.resetSigner()
                }
            }
        }
        findViewById<Button>(R.id.btn_connect).isEnabled = !(s is SignerState.Working && !sending)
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
        findViewById<TextView>(R.id.tv_title).text = when (target) {
            Screen.CONNECT -> "SIGNY · CONECTAR"
            Screen.HOME -> "SIGNY"
            Screen.RECEIVE -> "SIGNY · RECEBER"
            Screen.SEND -> "SIGNY · ENVIAR"
            Screen.SIGN -> "SIGNY · APROVAR"
        }
        if (target != Screen.SIGN) clearConnectStatusIfIdle()
    }

    private fun clearConnectStatusIfIdle() {
        if (vm.signer.value is SignerState.Idle) clearConnectStatus()
    }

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
