package com.custom.chronosnav

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class MapsNotificationListener : NotificationListenerService() {

    private var lastNavSignature: String = ""
    private var lastMsgSignature: String = ""

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val pkg = sbn.packageName ?: return
        val extras = sbn.notification?.extras ?: return

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()

        if (pkg == "com.google.android.apps.maps") {
            handleMapsNotification(sbn.notification, title, text, subText)
        } else {
            handleGenericNotification(pkg, title, text)
        }
    }

    private fun isWaNotificationEnabled(): Boolean {
        val prefs = getSharedPreferences("chronos_s3_c3_prefs", Context.MODE_PRIVATE)
        return prefs.getBoolean("wa_notif_enabled", true)
    }

    private fun handleMapsNotification(
        notification: Notification,
        title: String,
        text: String,
        subText: String
    ) {
        if (title.isEmpty() && text.isEmpty()) return

        var distance = ""
        var duration = ""
        var eta = ""
        var directions = ""

        val combined = listOf(title, text, subText).filter { it.isNotEmpty() }
        for (part in combined) {
            val tokens = part.split("·", "|", "•").map { it.trim() }.filter { it.isNotEmpty() }
            for (tok in tokens) {
                val lower = tok.lowercase()
                when {
                    (lower.endsWith(" m") || lower.endsWith(" km") || lower.matches(Regex("^\\d+[.,]?\\d*\\s*(m|km)$")))
                        && distance.isEmpty() -> distance = tok

                    (lower.contains("min") || lower.contains("jam") || lower.contains("hr") || lower.contains("mnt"))
                        && duration.isEmpty() -> duration = tok

                    (lower.contains("tiba") || lower.contains("eta") || lower.matches(Regex(".*\\d{1,2}[:.]\\d{2}.*")))
                        && eta.isEmpty() -> eta = tok

                    directions.isEmpty() && tok.length > 2 -> directions = tok
                }
            }
        }

        if (directions.isEmpty()) directions = if (text.isNotEmpty()) text else title
        val navTitle = if (title.isNotEmpty()) title else "Google Maps"

        val sig = "$navTitle|$distance|$duration|$eta|$directions"
        if (sig == lastNavSignature) return
        lastNavSignature = sig

        val iconBitmap = extractIconBitmap(notification)
        if (iconBitmap != null) {
            val iconPacket = ChronosProtocol.buildIconPacket(iconBitmap)
            BleChronosManager.sendPacket(iconPacket)
        }

        val navPacket = ChronosProtocol.buildNavigationPacket(
            active = true,
            isNavigation = true,
            hasIcon = iconBitmap != null,
            distance = distance.ifEmpty { "--" },
            duration = duration.ifEmpty { "--" },
            eta = eta.ifEmpty { "--" },
            title = navTitle,
            directions = directions,
            speed = ""
        )
        BleChronosManager.sendPacket(navPacket)
        BleChronosManager.log("NAV [S3] -> $directions ($distance) | $eta")
    }

    private fun handleGenericNotification(pkg: String, title: String, text: String) {
        if (title.isEmpty() && text.isEmpty()) return
        val isWhatsApp = pkg.contains("whatsapp", ignoreCase = true)
        if (isWhatsApp && !isWaNotificationEnabled()) {
            return
        }

        val appLabel = when {
            isWhatsApp -> "WhatsApp"
            pkg.contains("telegram", ignoreCase = true) -> "Telegram"
            pkg.contains("sms", ignoreCase = true) || pkg.contains("messaging", ignoreCase = true) -> "SMS"
            else -> pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() }
        }

        val sig = "$appLabel|$title|$text"
        if (sig == lastMsgSignature) return
        lastMsgSignature = sig

        val timeSec = (System.currentTimeMillis() / 1000L).toInt()
        val msgPacket = ChronosProtocol.buildNotificationPacket(
            msgId = (sig.hashCode() and 0x7FFFFFFF),
            timeSeconds = timeSec,
            appName = appLabel,
            sender = title.ifEmpty { appLabel },
            message = text
        )
        BleChronosManager.sendPacket(msgPacket)
        BleChronosManager.log("NOTIF [S3] [$appLabel] $title: $text")
    }

    private fun extractIconBitmap(notification: Notification): Bitmap? {
        return try {
            val largeIcon = notification.getLargeIcon()
            val drawable: Drawable? = largeIcon?.loadDrawable(this)
            when (drawable) {
                is BitmapDrawable -> drawable.bitmap
                is Drawable -> drawableToBitmap(drawable)
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun drawableToBitmap(drawable: Drawable): Bitmap {
        val w = if (drawable.intrinsicWidth > 0) drawable.intrinsicWidth else 48
        val h = if (drawable.intrinsicHeight > 0) drawable.intrinsicHeight else 48
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return bmp
    }
}
