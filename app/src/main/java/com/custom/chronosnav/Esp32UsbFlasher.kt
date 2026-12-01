package com.custom.chronosnav

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object Esp32UsbFlasher {

    enum class TargetChip(val label: String) {
        AUTO("Auto (S3 / C3)"),
        ESP32_S3("ESP32-S3"),
        ESP32_C3("ESP32-C3")
    }

    private const val ACTION_USB_PERMISSION = "com.custom.chronosnav.USB_PERMISSION"
    private const val SLIP_END: Byte = 0xC0.toByte()
    private const val SLIP_ESC: Byte = 0xDB.toByte()
    private const val SLIP_ESC_END: Byte = 0xDC.toByte()
    private const val SLIP_ESC_ESC: Byte = 0xDD.toByte()

    private const val CMD_FLASH_BEGIN: Byte = 0x02
    private const val CMD_FLASH_DATA: Byte = 0x03
    private const val CMD_FLASH_END: Byte = 0x04
    private const val CMD_SYNC: Byte = 0x08
    private const val CMD_SPI_ATTACH: Byte = 0x0D

    private const val FLASH_BLOCK_SIZE = 1024

    private val executor = Executors.newSingleThreadExecutor()
    private val isFlashing = AtomicBoolean(false)

    var onProgress: ((percent: Int, statusText: String) -> Unit)? = null
    var onLog: ((String) -> Unit)? = null

    fun findEspUsbDevice(context: Context): UsbDevice? {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return null
        val devices = usbManager.deviceList.values
        if (devices.isEmpty()) return null

        val knownVids = setOf(0x303A, 0x10C4, 0x1A86, 0x0403)
        return devices.firstOrNull { it.vendorId in knownVids } ?: devices.firstOrNull()
    }

    fun describeDevice(device: UsbDevice?): String {
        if (device == null) return "Tidak ada USB"
        val name = device.productName?.takeIf { it.isNotBlank() } ?: device.deviceName
        val vid = device.vendorId.toString(16).uppercase().padStart(4, '0')
        val pid = device.productId.toString(16).uppercase().padStart(4, '0')
        return "$name ($vid:$pid)"
    }

    fun requestUsbPermission(context: Context, device: UsbDevice, onGranted: () -> Unit) {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return
        if (usbManager.hasPermission(device)) {
            onGranted()
            return
        }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == ACTION_USB_PERMISSION) {
                    try {
                        ctx?.unregisterReceiver(this)
                    } catch (_: Exception) {
                    }
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (granted) {
                        onGranted()
                    } else {
                        onLog?.invoke("FLASH [ERR] Izin USB ditolak.")
                    }
                }
            }
        }

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }

        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE
        } else {
            0
        }
        val pi = PendingIntent.getBroadcast(context, 0, Intent(ACTION_USB_PERMISSION), flags)
        usbManager.requestPermission(device, pi)
    }

    fun flashBinFromUri(
        context: Context,
        uri: Uri,
        targetChip: TargetChip = TargetChip.AUTO,
        flashOffset: Long = 0x0L
    ) {
        if (!isFlashing.compareAndSet(false, true)) {
            onLog?.invoke("FLASH [WARN] Proses flash sedang berjalan.")
            return
        }

        executor.execute {
            var connection: UsbDeviceConnection? = null
            var claimedInterface: UsbInterface? = null
            try {
                val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
                val device = findEspUsbDevice(context)
                if (usbManager == null || device == null) {
                    onLog?.invoke("FLASH [ERR] Perangkat USB ESP32-S3 / ESP32-C3 tidak terdeteksi.")
                    return@execute
                }

                val firmwareBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                if (firmwareBytes == null || firmwareBytes.isEmpty()) {
                    onLog?.invoke("FLASH [ERR] File .bin kosong atau gagal dibaca.")
                    return@execute
                }

                val endpointPair = openBulkEndpoints(usbManager, device)
                if (endpointPair == null) {
                    onLog?.invoke("FLASH [ERR] Endpoint USB bulk tidak ditemukan (cek kabel OTG & port data).")
                    return@execute
                }
                connection = endpointPair.connection
                claimedInterface = endpointPair.intf
                val epIn = endpointPair.epIn
                val epOut = endpointPair.epOut

                onLog?.invoke("FLASH [DEV] Target: ${targetChip.label} | USB: ${describeDevice(device)}")
                configureSerialBridge(connection, claimedInterface, device, 115200)

                onProgress?.invoke(5, "Sync ${targetChip.label}...")
                onLog?.invoke("FLASH [SYNC] Menghubungi ROM bootloader (tahan BOOT + tekan RST jika perlu)...")
                if (!syncRomBootloader(connection, epIn, epOut)) {
                    onLog?.invoke("FLASH [ERR] Gagal sync ROM bootloader.")
                    onProgress?.invoke(0, "Sync gagal")
                    return@execute
                }

                onLog?.invoke("FLASH [OK] ROM bootloader siap. Mengirim SPI attach & flash begin...")
                sendCommandNoResponse(connection, epOut, CMD_SPI_ATTACH, ByteArray(8))

                val numBlocks = ((firmwareBytes.size + FLASH_BLOCK_SIZE - 1) / FLASH_BLOCK_SIZE).coerceAtLeast(1)
                val beginPayload = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
                    putInt(firmwareBytes.size)
                    putInt(numBlocks)
                    putInt(FLASH_BLOCK_SIZE)
                    putInt(flashOffset.toInt())
                }.array()

                if (!sendCommandAndWaitAck(connection, epIn, epOut, CMD_FLASH_BEGIN, beginPayload, timeoutMs = 4000)) {
                    onLog?.invoke("FLASH [ERR] FLASH_BEGIN ditolak ROM bootloader.")
                    onProgress?.invoke(0, "Flash begin gagal")
                    return@execute
                }

                onLog?.invoke(
                    "FLASH [WRITE] Mengirim ${firmwareBytes.size} byte ($numBlocks blok) @ 0x${flashOffset.toString(16).uppercase()}..."
                )

                for (seq in 0 until numBlocks) {
                    val start = seq * FLASH_BLOCK_SIZE
                    val end = (start + FLASH_BLOCK_SIZE).coerceAtMost(firmwareBytes.size)
                    val chunk = firmwareBytes.copyOfRange(start, end)
                    val padded = if (chunk.size < FLASH_BLOCK_SIZE) {
                        chunk.copyOf(FLASH_BLOCK_SIZE)
                    } else {
                        chunk
                    }

                    val checksum = calcFlashChecksum(padded)
                    val dataPayload = ByteBuffer.allocate(16 + padded.size).order(ByteOrder.LITTLE_ENDIAN).apply {
                        putInt(padded.size)
                        putInt(seq)
                        putInt(0)
                        putInt(0)
                        put(padded)
                    }.array()

                    if (!sendCommandAndWaitAck(
                            connection,
                            epIn,
                            epOut,
                            CMD_FLASH_DATA,
                            dataPayload,
                            checksum = checksum,
                            timeoutMs = 2500
                        )
                    ) {
                        onLog?.invoke("FLASH [ERR] Gagal menulis blok #$seq.")
                        onProgress?.invoke(0, "Gagal di blok #$seq")
                        return@execute
                    }

                    val pct = 10 + (((seq + 1).toFloat() / numBlocks) * 85f).toInt()
                    onProgress?.invoke(pct.coerceIn(10, 95), "Flashing blok ${seq + 1}/$numBlocks...")
                }

                val endPayload = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(0).array()
                sendCommandNoResponse(connection, epOut, CMD_FLASH_END, endPayload)

                onProgress?.invoke(100, "Flash selesai!")
                onLog?.invoke("FLASH [DONE] Firmware berhasil di-flash ke ${targetChip.label}.")
            } catch (e: Exception) {
                onLog?.invoke("FLASH [ERR] ${e.message ?: "kesalahan tidak diketahui"}")
                onProgress?.invoke(0, "Error")
            } finally {
                try {
                    if (claimedInterface != null) connection?.releaseInterface(claimedInterface)
                    connection?.close()
                } catch (_: Exception) {
                }
                isFlashing.set(false)
            }
        }
    }

    private data class UsbIo(
        val connection: UsbDeviceConnection,
        val intf: UsbInterface,
        val epIn: UsbEndpoint,
        val epOut: UsbEndpoint
    )

    private fun openBulkEndpoints(usbManager: UsbManager, device: UsbDevice): UsbIo? {
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            var bulkIn: UsbEndpoint? = null
            var bulkOut: UsbEndpoint? = null
            for (j in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(j)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN && bulkIn == null) bulkIn = ep
                    if (ep.direction == UsbConstants.USB_DIR_OUT && bulkOut == null) bulkOut = ep
                }
            }
            if (bulkIn != null && bulkOut != null) {
                val conn = usbManager.openDevice(device) ?: continue
                if (conn.claimInterface(intf, true)) {
                    return UsbIo(conn, intf, bulkIn, bulkOut)
                }
                conn.close()
            }
        }
        return null
    }

    private fun configureSerialBridge(
        conn: UsbDeviceConnection,
        intf: UsbInterface,
        device: UsbDevice,
        baud: Int
    ) {
        when (device.vendorId) {
            0x10C4 -> {
                conn.controlTransfer(0x41, 0x00, 1, intf.id, null, 0, 200)
                val baudBytes = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(baud).array()
                conn.controlTransfer(0x41, 0x1E, 0, intf.id, baudBytes, baudBytes.size, 200)
                conn.controlTransfer(0x41, 0x07, 0x0301, intf.id, null, 0, 200)
            }
            0x1A86 -> {
                conn.controlTransfer(0x40, 0xA1, 0, 0, null, 0, 200)
            }
            else -> {
                val lineCoding = ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN).apply {
                    putInt(baud)
                    put(0.toByte())
                    put(0.toByte())
                    put(8.toByte())
                }.array()
                conn.controlTransfer(0x21, 0x20, 0, intf.id, lineCoding, lineCoding.size, 200)
                conn.controlTransfer(0x21, 0x22, 0x01, intf.id, null, 0, 200)
            }
        }
    }

    private fun calcFlashChecksum(data: ByteArray): Int {
        var crc = 0xEF
        for (b in data) {
            crc = crc xor (b.toInt() and 0xFF)
        }
        return crc
    }

    private fun buildSlipRequest(cmd: Byte, payload: ByteArray, checksum: Int = 0): ByteArray {
        val header = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0x00.toByte())
            put(cmd)
            putShort(payload.size.toShort())
            putInt(checksum)
        }.array()

        val raw = ByteArray(header.size + payload.size)
        System.arraycopy(header, 0, raw, 0, header.size)
        System.arraycopy(payload, 0, raw, header.size, payload.size)

        val out = ByteArrayOutputStream(raw.size + 16)
        out.write(SLIP_END.toInt())
        for (b in raw) {
            when (b) {
                SLIP_END -> {
                    out.write(SLIP_ESC.toInt())
                    out.write(SLIP_ESC_END.toInt())
                }
                SLIP_ESC -> {
                    out.write(SLIP_ESC.toInt())
                    out.write(SLIP_ESC_ESC.toInt())
                }
                else -> out.write(b.toInt())
            }
        }
        out.write(SLIP_END.toInt())
        return out.toByteArray()
    }

    private fun syncRomBootloader(
        conn: UsbDeviceConnection,
        epIn: UsbEndpoint,
        epOut: UsbEndpoint
    ): Boolean {
        val syncPayload = ByteArray(36).apply {
            this[0] = 0x07
            this[1] = 0x07
            this[2] = 0x12
            this[3] = 0x20
            for (i in 4 until size) this[i] = 0x55
        }
        val frame = buildSlipRequest(CMD_SYNC, syncPayload)
        val buf = ByteArray(128)

        repeat(15) {
            conn.bulkTransfer(epOut, frame, frame.size, 250)
            val deadline = System.currentTimeMillis() + 250
            while (System.currentTimeMillis() < deadline) {
                val read = conn.bulkTransfer(epIn, buf, buf.size, 80)
                if (read > 0) {
                    for (i in 0 until read) {
                        if (buf[i] == SLIP_END) {
                            return true
                        }
                    }
                }
            }
        }
        return false
    }

    private fun sendCommandNoResponse(
        conn: UsbDeviceConnection,
        epOut: UsbEndpoint,
        cmd: Byte,
        payload: ByteArray
    ) {
        val frame = buildSlipRequest(cmd, payload)
        conn.bulkTransfer(epOut, frame, frame.size, 500)
    }

    private fun sendCommandAndWaitAck(
        conn: UsbDeviceConnection,
        epIn: UsbEndpoint,
        epOut: UsbEndpoint,
        cmd: Byte,
        payload: ByteArray,
        checksum: Int = 0,
        timeoutMs: Int = 1500
    ): Boolean {
        val frame = buildSlipRequest(cmd, payload, checksum)
        val sent = conn.bulkTransfer(epOut, frame, frame.size, 1500)
        if (sent <= 0) return false

        val buf = ByteArray(128)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val read = conn.bulkTransfer(epIn, buf, buf.size, 150)
            if (read > 0) {
                for (i in 0 until read) {
                    if (buf[i] == SLIP_END) {
                        return true
                    }
                }
            }
        }
        return false
    }
}
