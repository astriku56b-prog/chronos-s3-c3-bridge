package com.custom.chronosnav

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.util.LinkedList
import java.util.Queue
import java.util.UUID

@SuppressLint("MissingPermission")
object BleChronosManager {

    val SERVICE_UUID: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
    val RX_CHAR_UUID: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")

    private var bluetoothGatt: BluetoothGatt? = null
    private var rxCharacteristic: BluetoothGattCharacteristic? = null
    private var isConnected = false
    private var negotiatedMtu = 23

    private val txQueue: Queue<ByteArray> = LinkedList()
    private var isWriting = false
    private val mainHandler = Handler(Looper.getMainLooper())

    var onStatusChanged: ((String) -> Unit)? = null
    var onLog: ((String) -> Unit)? = null

    fun startScanAndConnect(context: Context) {
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = btManager.adapter
        if (adapter == null || !adapter.isEnabled) {
            onStatusChanged?.invoke("Bluetooth nonaktif")
            return
        }
        val scanner = adapter.bluetoothLeScanner ?: return

        onStatusChanged?.invoke("Memindai ESP32-S3...")
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                scanner.stopScan(this)
                onStatusChanged?.invoke("Menghubungkan ke ${result.device.name ?: result.device.address}...")
                connectDevice(context, result.device)
            }

            override fun onScanFailed(errorCode: Int) {
                onStatusChanged?.invoke("Gagal memindai (kode $errorCode)")
            }
        }
        scanner.startScan(listOf(filter), settings, callback)
    }

    private fun connectDevice(context: Context, device: BluetoothDevice) {
        bluetoothGatt?.close()
        bluetoothGatt = device.connectGatt(context, false, object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    isConnected = true
                    onStatusChanged?.invoke("Terhubung ke ${device.name ?: "ESP32-S3"}")
                    gatt.requestMtu(512)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    isConnected = false
                    rxCharacteristic = null
                    txQueue.clear()
                    isWriting = false
                    onStatusChanged?.invoke("Terputus")
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                negotiatedMtu = mtu
                gatt.discoverServices()
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                val service = gatt.getService(SERVICE_UUID)
                rxCharacteristic = service?.getCharacteristic(RX_CHAR_UUID)
                if (rxCharacteristic != null) {
                    onLog?.invoke("BLE ESP32-S3 siap (MTU: $negotiatedMtu)")
                    enqueuePacket(ChronosProtocol.buildTimePacket())
                }
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                isWriting = false
                processQueue()
            }
        }, BluetoothDevice.TRANSPORT_LE)
    }

    fun enqueuePacket(data: ByteArray) {
        if (!isConnected || rxCharacteristic == null) return
        val maxChunk = (negotiatedMtu - 3).coerceAtLeast(20)
        var offset = 0
        while (offset < data.size) {
            val end = (offset + maxChunk).coerceAtMost(data.size)
            txQueue.add(data.copyOfRange(offset, end))
            offset = end
        }
        mainHandler.post { processQueue() }
    }

    private fun processQueue() {
        if (isWriting || txQueue.isEmpty()) return
        val gatt = bluetoothGatt ?: return
        val charac = rxCharacteristic ?: return
        val chunk = txQueue.poll() ?: return

        isWriting = true
        charac.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        charac.value = chunk
        if (!gatt.writeCharacteristic(charac)) {
            isWriting = false
        }
    }
}
