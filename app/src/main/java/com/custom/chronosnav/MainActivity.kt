package com.custom.chronosnav

import android.app.Notification
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MapsNotificationListener : NotificationListenerService() {

    private var lastIconCrc: Long = -1L
    private var lastWaSignature: String = ""

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        when (sbn.packageName) {
            "com.google.android.apps.maps" -> handleMapsNotification(sbn)
            "com.whatsapp", "com.whatsapp.w4b" -> handleWhatsAppNotification(sbn)
        }
    }

    private fun handleMapsNotification(sbn: StatusBarNotification) {
        val extras = sbn.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: ""
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim() ?: ""

        if (title.isEmpty() && text.isEmpty()) return

        var distance = ""
        var directions = text
        if (title.contains("·")) {
            val parts = title.split("·", limit = 2)
            distance = parts[0].trim()
            directions = parts[1].trim()
        } else {
            distance = title
        }

        var duration = ""
        var eta = ""
        if (subText.contains("·")) {
            val subParts = subText.split("·")
            duration = subParts.getOrNull(0)?.trim() ?: ""
            eta = subParts.lastOrNull()?.trim() ?: ""
        } else {
            eta = subText
        }

        var hasIcon = false
        val largeIcon: Icon? = sbn.notification.getLargeIcon()
        if (largeIcon != null) {
            val bmp = iconToBitmap(largeIcon)
            if (bmp != null) {
                val (iconBytes, crc) = ChronosProtocol.bitmapToChronosIcon(bmp)
                hasIcon = true
                if (crc != lastIconCrc) {
                    lastIconCrc = crc
                    BleChronosManager.enqueuePacket(ChronosProtocol.buildIconPacket(iconBytes, crc))
                }
            }
        }

        val navPacket = ChronosProtocol.buildNavigationPacket(
            active = true,
            isNav = true,
            hasIcon = hasIcon,
            distance = distance,
            duration = duration,
            eta = eta,
            title = text,
            directions = directions
        )
        BleChronosManager.enqueuePacket(navPacket)
        BleChronosManager.onLog?.invoke("NAV [S3] -> $distance | $directions ($eta)")
    }

    private fun handleWhatsAppNotification(sbn: StatusBarNotification) {
        val isGroupSummary = (sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0
        if (isGroupSummary) return

        val extras = sbn.notification.extras
        val sender = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: ""
        val message = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: ""

        if (sender.isEmpty() || message.isEmpty()) return

        val signature = "$sender|$message"
        if (signature == lastWaSignature) return
        lastWaSignature = signature

        val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(sbn.postTime))
        val waPacket = ChronosProtocol.buildWhatsAppPacket(sender, message, timeStr)
        BleChronosManager.enqueuePacket(waPacket)
        BleChronosManager.onLog?.invoke("WA [S3][$timeStr] $sender: $message")
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.packageName == "com.google.android.apps.maps") {
            lastIconCrc = -1L
            val stopPacket = ChronosProtocol.buildNavigationPacket(
                active = false,
                isNav = false,
                hasIcon = false,
                distance = "",
                duration = "",
                eta = "",
                title = "",
                directions = ""
            )
            BleChronosManager.enqueuePacket(stopPacket)
            BleChronosManager.onLog?.invoke("Navigasi [S3] dihentikan")
        }
    }

    private fun iconToBitmap(icon: Icon): Bitmap? {
        val drawable = icon.loadDrawable(this) ?: return null
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            return drawable.bitmap
        }
        val width = drawable.intrinsicWidth.coerceAtLeast(48)
        val height = drawable.intrinsicHeight.coerceAtLeast(48)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return bitmap
    }
}
