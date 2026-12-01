package com.custom.chronosnav

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView

class MainActivity : AppCompatActivity() {

    private enum class LogMode {
        NOTIF,
        SERIAL
    }

    private lateinit var tvStatus: TextView
    private lateinit var viewBleDot: View
    private lateinit var tvLog: TextView
    private lateinit var scrollLog: ScrollView
    private lateinit var layoutLogPanel: LinearLayout
    private lateinit var webViewTci: WebView
    private lateinit var rootContainer: LinearLayout
    private lateinit var cardContent: MaterialCardView
    private lateinit var layoutHeaderControls: LinearLayout
    private lateinit var ivBgImage: ImageView
    private lateinit var viewBgScrim: View
    private lateinit var btnToggleWa: MaterialButton
    private lateinit var btnPickBin: MaterialButton
    private lateinit var btnFlashEsp: MaterialButton
    private lateinit var btnModeNotif: MaterialButton
    private lateinit var btnModeSerial: MaterialButton
    private lateinit var pbFlash: ProgressBar

    private var isWebFullscreen = false
    private var dotPulseAnimator: ObjectAnimator? = null
    private var selectedBinUri: Uri? = null
    private var currentLogMode = LogMode.NOTIF

    private var notifLogBuffer = "Siap memantau navigasi Google Maps & WA ke ESP32-S3..."
    private var serialLogBuffer = "Serial ESP siap (menampilkan output USB & flashing)..."

    private val prefs by lazy {
        getSharedPreferences("chronos_s3_c3_prefs", Context.MODE_PRIVATE)
    }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        BleChronosManager.startScanAndConnect(this)
    }

    private val pickBinLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            selectedBinUri = uri
            val fileName = getDisplayFileName(uri)
            btnPickBin.text = fileName
            appendSerialLog("FILE -> $fileName")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        viewBleDot = findViewById(R.id.viewBleDot)
        tvLog = findViewById(R.id.tvLog)
        scrollLog = findViewById(R.id.scrollLog)
        layoutLogPanel = findViewById(R.id.layoutLogPanel)
        webViewTci = findViewById(R.id.webViewTci)
        rootContainer = findViewById(R.id.rootContainer)
        cardContent = findViewById(R.id.cardContent)
        layoutHeaderControls = findViewById(R.id.layoutHeaderControls)
        ivBgImage = findViewById(R.id.ivBgImage)
        viewBgScrim = findViewById(R.id.viewBgScrim)
        btnToggleWa = findViewById(R.id.btnToggleWa)
        btnPickBin = findViewById(R.id.btnPickBin)
        btnFlashEsp = findViewById(R.id.btnFlashEsp)
        btnModeNotif = findViewById(R.id.btnModeNotif)
        btnModeSerial = findViewById(R.id.btnModeSerial)
        pbFlash = findViewById(R.id.pbFlash)

        val waEnabled = prefs.getBoolean("wa_notif_enabled", true)
        updateWaToggleUi(waEnabled)

        setupWebView()
        setupInteractiveEffects()
        setupFlasherCallbacks()
        setLogMode(LogMode.NOTIF)
        updateBleIndicator("Belum terhubung")

        BleChronosManager.onStatusChanged = { status ->
            runOnUiThread { updateBleIndicator(status) }
        }
        BleChronosManager.onLog = { msg ->
            runOnUiThread {
                if (msg.startsWith("FLASH", ignoreCase = true) || msg.startsWith("SERIAL", ignoreCase = true)) {
                    appendSerialLog(msg)
                } else {
                    appendNotifLog(msg)
                }
            }
        }

        btnModeNotif.setOnClickListener { setLogMode(LogMode.NOTIF) }
        btnModeSerial.setOnClickListener { setLogMode(LogMode.SERIAL) }

        findViewById<TextView>(R.id.btnClearLog).setOnClickListener {
            if (currentLogMode == LogMode.SERIAL) {
                serialLogBuffer = "Serial ESP dibersihkan."
                tvLog.text = serialLogBuffer
            } else {
                notifLogBuffer = "Notif log dibersihkan."
                tvLog.text = notifLogBuffer
            }
        }

        findViewById<Button>(R.id.btnNotifPerm).setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        findViewById<Button>(R.id.btnConnect).setOnClickListener {
            checkBleAndConnect()
        }

        btnPickBin.setOnClickListener {
            pickBinLauncher.launch(arrayOf("application/octet-stream", "*/*"))
        }

        btnFlashEsp.setOnClickListener {
            startFlashFlow()
        }

        findViewById<Button>(R.id.btnOpenMaps).setOnClickListener {
            val intent = packageManager.getLaunchIntentForPackage("com.google.android.apps.maps")
            if (intent != null) {
                startActivity(intent)
            } else {
                Toast.makeText(this, "Google Maps tidak ditemukan", Toast.LENGTH_SHORT).show()
            }
        }

        btnToggleWa.setOnClickListener {
            val nextState = !prefs.getBoolean("wa_notif_enabled", true)
            prefs.edit().putBoolean("wa_notif_enabled", nextState).apply()
            updateWaToggleUi(nextState)
            val label = if (nextState) "AKTIF" else "NONAKTIF"
            Toast.makeText(this, "Notif WA: $label", Toast.LENGTH_SHORT).show()
            appendNotifLog("Notifikasi WhatsApp ke S3: $label")
        }

        // Klik icon ungu langsung buka Web Server Tuning di http://192.168.4.1
        findViewById<Button>(R.id.btnTuningMode).setOnClickListener {
            openC3WebView("http://192.168.4.1")
        }
    }

    private fun setLogMode(mode: LogMode) {
        currentLogMode = mode
        val isSerial = mode == LogMode.SERIAL

        btnModeNotif.backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(if (!isSerial) "#1F6FEB" else "#80101824")
        )
        btnModeNotif.setTextColor(Color.parseColor(if (!isSerial) "#FFFFFF" else "#CBD5E1"))

        btnModeSerial.backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(if (isSerial) "#D97706" else "#80101824")
        )
        btnModeSerial.setTextColor(Color.parseColor(if (isSerial) "#FFFFFF" else "#CBD5E1"))

        tvLog.text = if (isSerial) serialLogBuffer else notifLogBuffer
        tvLog.setTextColor(Color.parseColor(if (isSerial) "#79C0FF" else "#3FB950"))
        scrollLog.post { scrollLog.fullScroll(View.FOCUS_UP) }
    }

    private fun appendNotifLog(msg: String) {
        notifLogBuffer = "$msg\n$notifLogBuffer".take(3000)
        if (currentLogMode == LogMode.NOTIF) {
            tvLog.text = notifLogBuffer
            scrollLog.post { scrollLog.fullScroll(View.FOCUS_UP) }
        }
    }

    private fun appendSerialLog(msg: String) {
        serialLogBuffer = "$msg\n$serialLogBuffer".take(4000)
        if (currentLogMode == LogMode.SERIAL) {
            tvLog.text = serialLogBuffer
            scrollLog.post { scrollLog.fullScroll(View.FOCUS_UP) }
        }
    }

    private fun setupFlasherCallbacks() {
        Esp32UsbFlasher.onLog = { msg ->
            runOnUiThread { appendSerialLog(msg) }
        }
        Esp32UsbFlasher.onProgress = { percent, statusText ->
            runOnUiThread {
                pbFlash.visibility = View.VISIBLE
                pbFlash.progress = percent
                btnFlashEsp.text = if (percent in 1..99) "$percent%" else "Flash"
                if (percent in 1..99 && currentLogMode != LogMode.SERIAL) {
                    setLogMode(LogMode.SERIAL)
                }
                if (percent >= 100 || percent == 0) {
                    btnFlashEsp.isEnabled = true
                    if (percent >= 100) {
                        Toast.makeText(this, statusText, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun startFlashFlow() {
        val uri = selectedBinUri
        if (uri == null) {
            Toast.makeText(this, "Pilih file firmware .bin dulu", Toast.LENGTH_SHORT).show()
            pickBinLauncher.launch(arrayOf("application/octet-stream", "*/*"))
            return
        }

        val device = Esp32UsbFlasher.findEspUsbDevice(this)
        if (device == null) {
            Toast.makeText(this, "Colokkan ESP32-S3 / ESP32-C3 via USB OTG", Toast.LENGTH_SHORT).show()
            appendSerialLog("FLASH [ERR] Tidak ada perangkat USB OTG terdeteksi.")
            setLogMode(LogMode.SERIAL)
            return
        }

        val options = arrayOf(
            "ESP32-S3 — Full Binary (0x0000)",
            "ESP32-S3 — App Only (0x10000)",
            "ESP32-C3 — Full Binary (0x0000)",
            "ESP32-C3 — App Only (0x10000)"
        )

        AlertDialog.Builder(this)
            .setTitle("Target & Offset Flash (${Esp32UsbFlasher.describeDevice(device)})")
            .setItems(options) { _, which ->
                val (target, offset) = when (which) {
                    0 -> Esp32UsbFlasher.TargetChip.ESP32_S3 to 0x0L
                    1 -> Esp32UsbFlasher.TargetChip.ESP32_S3 to 0x10000L
                    2 -> Esp32UsbFlasher.TargetChip.ESP32_C3 to 0x0L
                    else -> Esp32UsbFlasher.TargetChip.ESP32_C3 to 0x10000L
                }
                Esp32UsbFlasher.requestUsbPermission(this, device) {
                    btnFlashEsp.isEnabled = false
                    pbFlash.visibility = View.VISIBLE
                    pbFlash.progress = 2
                    setLogMode(LogMode.SERIAL)
                    Esp32UsbFlasher.flashBinFromUri(this, uri, targetChip = target, flashOffset = offset)
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun getDisplayFileName(uri: Uri): String {
        var name = "firmware.bin"
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) {
                name = cursor.getString(idx) ?: name
            }
        }
        return name
    }

    private fun setupInteractiveEffects() {
        val tactileViews = listOf<View>(
            btnPickBin,
            btnFlashEsp,
            btnModeNotif,
            btnModeSerial,
            findViewById(R.id.btnNotifPerm),
            findViewById(R.id.btnConnect),
            btnToggleWa,
            findViewById(R.id.btnOpenMaps),
            findViewById(R.id.btnTuningMode)
        )
        tactileViews.forEach { view ->
            apply3dPressEffect(
                view,
                haptic = (view == btnToggleWa || view == btnFlashEsp || view.id == R.id.btnTuningMode)
            )
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun apply3dPressEffect(view: View, haptic: Boolean = false) {
        val baseElevation = view.elevation
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate()
                        .scaleX(0.95f)
                        .scaleY(0.95f)
                        .translationZ((baseElevation * 0.4f).coerceAtLeast(1f))
                        .setDuration(80)
                        .start()
                    if (haptic) {
                        v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    }
                }
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> {
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .translationZ(baseElevation)
                        .setDuration(110)
                        .start()
                }
            }
            false
        }
    }

    private fun updateDotPulse(animate: Boolean) {
        dotPulseAnimator?.cancel()
        dotPulseAnimator = null

        if (!animate) {
            viewBleDot.scaleX = 1f
            viewBleDot.scaleY = 1f
            viewBleDot.alpha = 1f
            return
        }

        val scaleX = PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.35f, 1f)
        val scaleY = PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.35f, 1f)
        val alpha = PropertyValuesHolder.ofFloat(View.ALPHA, 1f, 0.55f, 1f)
        dotPulseAnimator = ObjectAnimator.ofPropertyValuesHolder(viewBleDot, scaleX, scaleY, alpha).apply {
            duration = 950L
            repeatCount = ObjectAnimator.INFINITE
            start()
        }
    }

    private fun updateWaToggleUi(enabled: Boolean) {
        btnToggleWa.backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(if (enabled) "#238636" else "#30363D")
        )
        btnToggleWa.iconTint = ColorStateList.valueOf(
            Color.parseColor(if (enabled) "#FFFFFF" else "#8B949E")
        )
        btnToggleWa.contentDescription = if (enabled) "Notif WA Aktif" else "Notif WA Nonaktif"
    }

    private fun updateBleIndicator(status: String) {
        tvStatus.text = "ESP32-S3: $status"
        val connected = status.startsWith("Terhubung", ignoreCase = true)
        val scanningOrConnecting = status.contains("Memindai", ignoreCase = true) ||
            status.contains("Menghubungkan", ignoreCase = true)

        viewBleDot.background = ContextCompat.getDrawable(
            this,
            if (connected) android.R.drawable.presence_online else android.R.drawable.presence_offline
        )
        tvStatus.setTextColor(
            Color.parseColor(
                when {
                    connected -> "#3FB950"
                    scanningOrConnecting -> "#D29922"
                    else -> "#79C0FF"
                }
            )
        )
        updateDotPulse(animate = connected || scanningOrConnecting)
    }

    private fun openC3WebView(url: String) {
        if (url.isEmpty()) return
        webViewTci.visibility = View.VISIBLE
        layoutLogPanel.visibility = View.GONE
        setWebFullscreen(true)
        webViewTci.loadUrl(url)
    }

    private fun exitWebToLog() {
        webViewTci.visibility = View.GONE
        layoutLogPanel.visibility = View.VISIBLE
        setWebFullscreen(false)
    }

    private fun dpToPx(dp: Float): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp,
            resources.displayMetrics
        ).toInt()
    }

    private fun setWebFullscreen(enabled: Boolean) {
        isWebFullscreen = enabled && webViewTci.visibility == View.VISIBLE
        layoutHeaderControls.visibility = if (isWebFullscreen) View.GONE else View.VISIBLE
        ivBgImage.visibility = if (isWebFullscreen) View.GONE else View.VISIBLE
        viewBgScrim.visibility = if (isWebFullscreen) View.GONE else View.VISIBLE

        if (isWebFullscreen) {
            rootContainer.setPadding(0, 0, 0, 0)
            cardContent.radius = 0f
            cardContent.strokeWidth = 0
            (cardContent.layoutParams as? LinearLayout.LayoutParams)?.let { params ->
                params.topMargin = 0
                cardContent.layoutParams = params
            }
        } else {
            val pad14 = dpToPx(14f)
            rootContainer.setPadding(pad14, pad14, pad14, pad14)
            cardContent.radius = dpToPx(18f).toFloat()
            cardContent.strokeWidth = dpToPx(1f)
            (cardContent.layoutParams as? LinearLayout.LayoutParams)?.let { params ->
                params.topMargin = dpToPx(10f)
                cardContent.layoutParams = params
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        webViewTci.setBackgroundColor(Color.parseColor("#0D1117"))
        val settings = webViewTci.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        webViewTci.webViewClient = WebViewClient()
        webViewTci.webChromeClient = WebChromeClient()
    }

    private fun checkBleAndConnect() {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (missing.isEmpty()) {
            BleChronosManager.startScanAndConnect(this)
        } else {
            permLauncher.launch(missing.toTypedArray())
        }
    }

    override fun onDestroy() {
        dotPulseAnimator?.cancel()
        dotPulseAnimator = null
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webViewTci.visibility == View.VISIBLE && webViewTci.canGoBack()) {
            webViewTci.goBack()
        } else if (isWebFullscreen || webViewTci.visibility == View.VISIBLE) {
            exitWebToLog()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }
}
