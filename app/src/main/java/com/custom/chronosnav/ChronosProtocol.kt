package com.custom.chronosnav

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

object ChronosProtocol {

    private const val HEADER_BYTE: Byte = 0xAB.toByte()
    private const val CMD_NAV: Byte = 0xEF.toByte()
    private const val CMD_ICON: Byte = 0xEE.toByte()
    private const val CMD_NOTIFY: Byte = 0x32.toByte()
    private const val CMD_TIME: Byte = 0x93.toByte()
    private const val CMD_WEATHER: Byte = 0xC5.toByte()

    private fun wrapPacket(cmd: Byte, payload: ByteArray): ByteArray {
        val totalLen = 1 + payload.size
        val out = ByteArrayOutputStream(3 + totalLen)
        out.write(HEADER_BYTE.toInt())
        out.write((totalLen ushr 8) and 0xFF)
        out.write(totalLen and 0xFF)
        out.write(0x00)
        out.write(cmd.toInt())
        out.write(payload)
        return out.toByteArray()
    }

    private fun writeCrc32(out: ByteArrayOutputStream, data: ByteArray) {
        val crc = CRC32()
        crc.update(data)
        val value = crc.value.toInt()
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeNullTerminatedUtf8(out: ByteArrayOutputStream, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        out.write(bytes)
        out.write(0x00)
    }

    fun buildNavigationPacket(
        active: Boolean,
        isNavigation: Boolean,
        hasIcon: Boolean,
        distance: String,
        duration: String,
        eta: String,
        title: String,
        directions: String,
        speed: String
    ): ByteArray {
        val payload = ByteArrayOutputStream()
        payload.write(if (active) 0x01 else 0x00)
        payload.write(if (isNavigation) 0x01 else 0x00)
        payload.write(if (hasIcon) 0x01 else 0x00)
        writeNullTerminatedUtf8(payload, distance)
        writeNullTerminatedUtf8(payload, duration)
        writeNullTerminatedUtf8(payload, eta)
        writeNullTerminatedUtf8(payload, title)
        writeNullTerminatedUtf8(payload, directions)
        writeNullTerminatedUtf8(payload, speed)
        return wrapPacket(CMD_NAV, payload.toByteArray())
    }

    fun buildIconPacket(source: Bitmap): ByteArray {
        val scaled = Bitmap.createScaledBitmap(source, 48, 48, true)
        val pixels = IntArray(48 * 48)
        scaled.getPixels(pixels, 0, 48, 0, 0, 48, 48)

        val rgb565 = ByteArray(48 * 48 * 2)
        var idx = 0
        for (px in pixels) {
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            val value = ((r and 0xF8) shl 8) or ((g and 0xFC) shl 3) or (b ushr 3)
            rgb565[idx++] = ((value ushr 8) and 0xFF).toByte()
            rgb565[idx++] = (value and 0xFF).toByte()
        }

        val payload = ByteArrayOutputStream()
        writeCrc32(payload, rgb565)
        payload.write(rgb565)
        return wrapPacket(CMD_ICON, payload.toByteArray())
    }

    fun buildNotificationPacket(
        msgId: Int,
        timeSeconds: Int,
        appName: String,
        sender: String,
        message: String
    ): ByteArray {
        val payload = ByteArrayOutputStream()
        val buf = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(msgId)
        buf.putInt(timeSeconds)
        payload.write(buf.array())
        writeNullTerminatedUtf8(payload, appName)
        writeNullTerminatedUtf8(payload, sender)
        writeNullTerminatedUtf8(payload, message)
        return wrapPacket(CMD_NOTIFY, payload.toByteArray())
    }

    fun buildTimeSyncPacket(epochSeconds: Long): ByteArray {
        val payload = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        payload.putLong(epochSeconds)
        return wrapPacket(CMD_TIME, payload.toByteArray())
    }

    fun buildWeatherPacket(
        tempC: Double,
        weatherCode: Int,
        windSpeedKmh: Double,
        conditionLabel: String
    ): ByteArray {
        val payload = ByteArrayOutputStream()
        val tempTenths = Math.round(tempC * 10.0)
            .toInt()
            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            .toShort()
        val windTenths = Math.round(windSpeedKmh * 10.0)
            .toInt()
            .coerceIn(0, 65535)

        val buf = ByteBuffer.allocate(5).order(ByteOrder.BIG_ENDIAN)
        buf.putShort(tempTenths)
        buf.put((weatherCode and 0xFF).toByte())
        buf.putShort(windTenths.toShort())
        payload.write(buf.array())
        writeNullTerminatedUtf8(payload, conditionLabel)
        return wrapPacket(CMD_WEATHER, payload.toByteArray())
    }
}
