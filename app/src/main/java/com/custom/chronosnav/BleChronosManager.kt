package com.custom.chronosnav

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

@SuppressLint("MissingPermission")
object BleChronosManager {

    private val SERVICE_UUID: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
    private val WRITE_CHAR_UUID: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")

    private val mainHandler = Handler(Looper.getMainLooper())
    private val txQueue = ConcurrentLinkedQueue<ByteArray>()

    private var appContext: Context? = null
    private var bluetoothGatt: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var isScanning = false
    private var isConnected = false
    private var isWriting = false
    private var negotiatedMtu = 23
    private var timeSyncedThisSession = false
    private var weatherSyncedThisSession = false

    var onStatusChanged: ((String) -> Unit)? = null
    var onLog: ((String) -> Unit)? = null

    fun log(msg: String) {
        onLog?.invoke(msg)
    }

    private fun setStatus(status: String) {
        onStatusChanged?.invoke(status)
    }

    fun syncTimeOnceIfNeeded() {
        if (timeSyncedThisSession || !isConnected || writeCharacteristic == null) return
        timeSyncedThisSession = true

        val nowMs = System.currentTimeMillis()
        val epochSec = nowMs / 1000L
        val fmt = SimpleDateFormat("dd-MM-yyyy HH:mm:ss", Locale.getDefault())
        val formatted = fmt.format(Date(nowMs))

        val packet = ChronosProtocol.buildTimeSyncPacket(epochSec)
        sendPacket(packet)
        log("TIME [ONCE -> S3] -> $formatted (epoch: $epochSec)")
    }

    fun syncWeatherOnceIfNeeded() {
        val ctx = appContext ?: return
        if (weatherSyncedThisSession || !isConnected || writeCharacteristic == null) return
        weatherSyncedThisSession = true

        WeatherFetcher.fetchAndSendOnce(ctx) { ok ->
            if (!ok) {
                weatherSyncedThisSession = false
            }
        }
    }

    fun startScanAndConnect(context: Context) {
        appContext = context.applicationContext
        val manager = appContext?.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter? = manager?.adapter

        if (adapter == null || !adapter.isEnabled) {
            setStatus("Bluetooth mati")
            log("Aktifkan Bluetooth HP terlebih dahulu.")
            return
        }

        if (isScanning) return
        isScanning = true
        setStatus("Memindai ESP32-S3...")
        log("Memindai perangkat BLE dengan service UART...")

        val scanner = adapter.bluetoothLeScanner
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        scanner?.startScan(listOf(filter), settings, scanCallback)

        mainHandler.postDelayed({
            if (isScanning) {
                stopScan()
                if (!isConnected) {
                    setStatus("Tidak ditemukan")
                    log("ESP32-S3 tidak ditemukan saat scan.")
                }
            }
        }, 10000)
    }

    private fun stopScan() {
        if (!isScanning) return
        isScanning = false
        val manager = appContext?.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        manager?.adapter?.bluetoothLeScanner?.stopScan(scanCallback)
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            val device: BluetoothDevice = result?.device ?: return
            stopScan()
            setStatus("Menghubungkan ke ${device.name ?: "ESP32-S3"}...")
            log("Ditemukan ${device.name ?: device.address}, menghubungkan GATT...")
            bluetoothGatt = device.connectGatt(appContext, false, gattCallback)
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            setStatus("Scan gagal ($errorCode)")
            log("BLE scan error: $errorCode")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                isConnected = true
                timeSyncedThisSession = false
                weatherSyncedThisSession = false
                setStatus("Terhubung")
                log("GATT terhubung, meminta MTU 247...")
                gatt.requestMtu(247)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                isConnected = false
                isWriting = false
                timeSyncedThisSession = false
                weatherSyncedThisSession = false
                writeCharacteristic = null
                setStatus("Terputus")
                log("Koneksi BLE ESP32-S3 terputus.")
                gatt.close()
                if (bluetoothGatt == gatt) bluetoothGatt = null
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            negotiatedMtu = mtu.coerceAtLeast(23)
            log("MTU aktif: $negotiatedMtu byte, menemukan service...")
            gatt.discoverServices()
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val service = gatt.getService(SERVICE_UUID)
            val chara = service?.getCharacteristic(WRITE_CHAR_UUID)
            if (chara != null) {
                writeCharacteristic = chara
                setStatus("Terhubung (Siap)")
                log("Karakteristik BLE siap, mengirim waktu & cuaca ke S3...")
                syncTimeOnceIfNeeded()
                syncWeatherOnceIfNeeded()
            } else {
                setStatus("Service tidak cocok")
                log("Service/Characteristic BLE tidak ditemukan di ESP32-S3.")
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            isWriting = false
            flushQueue()
        }
    }

    fun sendPacket(packet: ByteArray) {
        if (!isConnected || writeCharacteristic == null) return
        val maxChunk = (negotiatedMtu - 3).coerceAtLeast(20)
        var offset = 0
        while (offset < packet.size) {
            val end = (offset + maxChunk).coerceAtMost(packet.size)
            txQueue.offer(packet.copyOfRange(offset, end))
            offset = end
        }
        mainHandler.post { flushQueue() }
    }

    @Suppress("DEPRECATION")
    private fun flushQueue() {
        if (isWriting || !isConnected) return
        val gatt = bluetoothGatt ?: return
        val chara = writeCharacteristic ?: return
        val nextChunk = txQueue.poll() ?: return

        isWriting = true
        chara.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        chara.value = nextChunk
        if (!gatt.writeCharacteristic(chara)) {
            isWriting = false
            txQueue.clear()
        }
    }
}
