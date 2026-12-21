package com.lorem.strawberry.conversation

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.lorem.strawberry.MainActivity
import com.lorem.strawberry.R
import com.lorem.strawberry.core.AppLogger
import com.lorem.strawberry.core.ForegroundController
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Foreground service that anchors the audio pipeline while a conversation is active,
 * so listening/speaking survives the activity being backgrounded (car mode, long sessions).
 * The conversation logic itself lives in the ConversationOrchestrator singleton; this
 * service only keeps the process foregrounded.
 */
class ConversationService : Service() {

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always satisfy Android's startForegroundService() contract BEFORE stopping,
        // preventing ForegroundServiceDidNotStartInTimeException on fast start->stop transitions.
        val startedForeground = try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
            isForegroundActive = true
            true
        } catch (e: Exception) {
            isForegroundActive = false
            false
        }

        if (!startedForeground || intent?.action == ACTION_STOP || !desiredActive) {
            isForegroundActive = false
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isForegroundActive = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        desiredActive = false
        isForegroundActive = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Active conversation",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shown while Strawberry is listening or speaking"
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Strawberry")
            .setContentText("Conversation active")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "conversation"
        private const val NOTIFICATION_ID = 1
        const val ACTION_STOP = "com.lorem.strawberry.action.STOP_CONVERSATION_SERVICE"
        @Volatile
        var isForegroundActive = false
        @Volatile
        var desiredActive = false
    }
}

@Singleton
class ConversationServiceController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val logger: AppLogger
) : ForegroundController {

    private var active = false

    @Synchronized
    override fun setActive(active: Boolean) {
        if (this.active == active) return
        this.active = active
        ConversationService.desiredActive = active

        val intent = Intent(context, ConversationService::class.java)
        try {
            if (active) {
                val hasMicPermission = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (!hasMicPermission) {
                    this.active = false
                    ConversationService.desiredActive = false
                    logger.d(TAG, "Skipping microphone FGS start without RECORD_AUDIO permission")
                    return
                }
                ContextCompat.startForegroundService(context, intent)
            } else {
                // Only call stopService directly if the service has already entered foreground;
                // otherwise desiredActive=false lets its imminent onStartCommand call startForeground()
                // first and then cleanly stopSelf(), avoiding ForegroundServiceDidNotStartInTimeException.
                if (ConversationService.isForegroundActive) {
                    context.stopService(intent)
                }
            }
        } catch (e: Exception) {
            this.active = false
            ConversationService.desiredActive = false
            logger.w(TAG, "Foreground service toggle failed: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "ConversationService"
    }
}
