/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.relay.sms.MainActivity
import com.relay.sms.R
import com.relay.sms.system.notifications.NotificationChannelInitializer
import timber.log.Timber

/**
 * Small foreground service held only while a direct
 * (WebRTC) connection is warm — inside its five-minute
 * idle window (Kristin, 2026-12-30, Signal-style
 * background service on GrapheneOS with no Google
 * services). It does no work itself: being a
 * foreground service keeps the process from being
 * frozen or killed while the screen is off or the app
 * is swiped from recents, so the keepalive loop and
 * WebRTC consent checks in [DirectExtrasManager] keep
 * running alongside the bounded wakelock
 * ([DirectWakeLock]).
 *
 * Bounded, not always-on: started when a channel
 * opens, stopped when the last connected peer closes
 * (idle teardown included), so the persistent
 * notification exists only while a conversation is
 * warm — at most the idle window after the last real
 * activity. That is the tradeoff against Signal's
 * permanent notification: no notification at rest, in
 * exchange for the connection still dying on the
 * existing idle bound. An always-on variant would
 * need its own toggle and is deliberately not this.
 *
 * `stopWithTask="false"` in the manifest: swiping the
 * app from recents does not stop the service, so a
 * warm connection survives the swipe until idle.
 * Force-stop still ends everything — nothing can or
 * should survive that; return reconnects through the
 * existing bounded attempt paths.
 *
 * Distinct from the opt-in resistant-mode
 * [com.relay.sms.system.service.KeepAliveService]:
 * separate service and notification, so starting or
 * stopping this one never touches that toggle's
 * state, and vice versa. When sync or resistant mode
 * already keeps the process alive, this service is
 * redundant but harmless for its short window.
 *
 * Starting from the background (responder side: an
 * offer arrived by SMS with the app closed) may be
 * refused by Android 12+ foreground-service start
 * restrictions depending on role/ROM; failure is
 * caught and degrades to wakelock-only behavior,
 * never a crash. `specialUse` for the same reason as
 * the other Relay services: `dataSync` is capped at
 * 6 h/day on Android 15 and cannot start from boot,
 * and neither describes this service.
 */
class DirectConnectionService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                } else {
                    0
                },
            )
        } catch (t: Throwable) {
            Timber.w(
                t,
                "DirectConnectionService.startForeground failed — " +
                    "direct continues wakelock-only.",
            )
            stopSelf()
            return START_NOT_STICKY
        }
        // Not sticky: if the system kills the service,
        // resurrecting a notification with no live
        // connection behind it would be a lie. The next
        // channel open starts it again.
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) {
        Timber.w(
            "DirectConnectionService: foreground-service timeout " +
                "(startId=%d) — stopping",
            startId,
        )
        stopSelf(startId)
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                action = Intent.ACTION_MAIN
                addCategory(Intent.CATEGORY_LAUNCHER)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(
            this,
            NotificationChannelInitializer.CHANNEL_DIRECT_CONNECTION,
        )
            .setSmallIcon(R.drawable.ic_notification_message)
            .setContentTitle(
                getString(R.string.direct_service_notification_title),
            )
            .setContentText(
                getString(R.string.direct_service_notification_text),
            )
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setShowWhen(false)
            .setContentIntent(openIntent)
            .build()
    }

    companion object {
        private const val NOTIFICATION_ID = 0x4443 // 'DC'

        /** Start (idempotent); never throws. */
        fun start(context: Context) {
            try {
                val intent = Intent(context, DirectConnectionService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (t: Throwable) {
                Timber.w(
                    t,
                    "DirectConnectionService.start failed — " +
                        "likely background start restriction; " +
                        "direct continues wakelock-only.",
                )
            }
        }

        /** Stop and remove the notification; never throws. */
        fun stop(context: Context) {
            try {
                context.stopService(
                    Intent(context, DirectConnectionService::class.java),
                )
            } catch (t: Throwable) {
                Timber.w(t, "DirectConnectionService.stop failed.")
            }
        }
    }
}
