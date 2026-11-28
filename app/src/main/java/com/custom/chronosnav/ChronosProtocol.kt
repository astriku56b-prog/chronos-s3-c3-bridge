package com.custom.chronosnav

import android.graphics.Bitmap
import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Calendar
import java.util.zip.CRC32

object ChronosProtocol {

    fun buildTimePacket(): ByteArray {
        val cal = Calendar.getInstance()
        val year = cal.get(Calendar.YEAR)
        val payload = byteArrayOf(
            0x00,
            0x93.toByte(),
            ((year shr 8) and 0xFF).toByte(),
            (year and 0xFF).toByte(),
            (cal.get(Calendar.MONTH) + 1).toByte(),
            cal.get(Calendar.DAY_OF_MONTH).toByte(),
            cal.get(Calendar.HOUR_OF_DAY).toByte(),
            cal.get(Calendar.MINUTE).toByte(),
            cal.get(Calendar.SECOND).toByte()
        )
        return wrapFrame(payload)
    }

    fun buildNavigationPacket(
        active: Boolean,
        isNav: Boolean,
        hasIcon: Boolean,
        distance: String,
        duration: String,
        eta: String,
        title: String,
        directions: String,
        speed: String = ""
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x00)
        out.write(0xEF)
        out.write(if (active) 1 else 0)
        out.write(if (isNav) 1 else 0)
        out.write(if (hasIcon) 1 else 0)

        writeNullTerminated(out, distance)
        writeNullTerminated(out, duration)
        writeNullTerminated(out, eta)
        writeNullTerminated(out, title)
        writeNullTerminated(out, directions)
        writeNullTerminated(out, speed)

        return wrapFrame(out.toByteArray())
    }

    fun buildWhatsAppPacket(sender: String, message: String, timeStr: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x00)
        out.write(0x32)
        writeNullTerminated(out, "WhatsApp")
        writeNullTerminated(out, sender)
        writeNullTerminated(out, message)
        writeNullTerminated(out, timeStr)
        return wrapFrame(out.toByteArray())
    }

    fun bitmapToChronosIcon(bitmap: Bitmap): Pair<ByteArray, Long> {
        val scaled = Bitmap.createScaledBitmap(bitmap, 48, 48, true)
        val iconBytes = ByteArray(288)
        var byteIndex = 0
        var bitIndex = 0
        var currentByte = 0

        for (y in 0 until 48) {
            for (x in 0 until 48) {
                val pixel = scaled.getPixel(x, y)
                val alpha = Color.alpha(pixel)
                val luminance = (0.299 * Color.red(pixel) + 0.587 * Color.green(pixel) + 0.114 * Color.blue(pixel))
                val isOn = alpha > 128 && luminance > 100

                if (isOn) {
                    currentByte = currentByte or (1 shl (7 - bitIndex))
                }
                bitIndex++
                if (bitIndex == 8) {
                    iconBytes[byteIndex++] = currentByte.toByte()
                    currentByte = 0
                    bitIndex = 0
                }
            }
        }

        val crc = CRC32()
        crc.update(iconBytes)
        return Pair(iconBytes, crc.value)
    }

    fun buildIconPacket(iconBytes: ByteArray, crcValue: Long): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x00)
        out.write(0xEE)
        val crcBuf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(crcValue.toInt()).array()
        out.write(crcBuf)
        out.write(iconBytes)
        return wrapFrame(out.toByteArray())
    }

    private fun writeNullTerminated(out: ByteArrayOutputStream, text: String) {
        out.write(text.toByteArray(Charsets.UTF_8))
        out.write(0x00)
    }

    private fun wrapFrame(payload: ByteArray): ByteArray {
        val length = payload.size
        val frame = ByteArray(length + 3)
        frame[0] = 0xAB.toByte()
        frame[1] = ((length shr 8) and 0xFF).toByte()
        frame[2] = (length and 0xFF).toByte()
        System.arraycopy(payload, 0, frame, 3, length)
        return frame
    }
}
