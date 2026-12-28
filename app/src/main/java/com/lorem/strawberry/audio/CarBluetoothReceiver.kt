package com.lorem.strawberry.audio

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.lorem.strawberry.MainActivity
import com.lorem.strawberry.R
import com.lorem.strawberry.settings.SettingsDataStore
import com.lorem.strawberry.widget.StrawberryWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Pure, unit-testable gating policy for the quiet Car Bluetooth auto-trigger notification.
 */
object CarBluetoothPromptPolicy {
    const val THROTTLE_MS = 30L * 60 * 1000 // 30 minutes

    fun shouldNotify(
        featureEnabled: Boolean,
        isAudioVideoMajorClass: Boolean,
        deviceName: String?,
        savedCarDeviceName: String,
        lastNotifyMs: Long,
        nowMs: Long
    ): Boolean {
        if (!featureEnabled) return false
        val matchesSavedName = savedCarDeviceName.isNotBlank() &&
            !deviceName.isNullOrBlank() &&
            deviceName.trim().equals(savedCarDeviceName.trim(), ignoreCase = true)
        if (!isAudioVideoMajorClass && !matchesSavedName) return false
        if (lastNotifyMs > 0L && (nowMs - lastNotifyMs) < THROTTLE_MS) return false
        return true
    }
}

/**
 * Lightweight receiver that posts a quiet, auto-canceling notification when an audio/car
 * Bluetooth device connects so the driver can launch Strawberry Talk or Voice Note in 1 tap.
 *
 * Strictly guarded for Android 12+ BLUETOOTH_CONNECT and Android 13+ POST_NOTIFICATIONS,
 * and throttled to at most once every 30 minutes.
 */
class CarBluetoothReceiver : BroadcastReceiver() {

    companion object {
        const val CHANNEL_ID = "car_bluetooth_prompt"
        const val NOTIFICATION_ID = 2101
        const val EXTRA_FROM_CAR_BT_NOTIFICATION = "EXTRA_FROM_CAR_BT_NOTIFICATION"
        const val EXTRA_CAR_BT_ACTION = "EXTRA_CAR_BT_ACTION"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != BluetoothDevice.ACTION_ACL_CONNECTED) return

        // Android 12+: require BLUETOOTH_CONNECT before touching BluetoothDevice fields
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        // Android 13+: require POST_NOTIFICATIONS before posting notification
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val device = extractBluetoothDevice(intent) ?: return
        val isAudioVideo = readMajorClass(device) == BluetoothClass.Device.Major.AUDIO_VIDEO
        val deviceName = readDeviceName(device)

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val store = SettingsDataStore(appContext)
                val state = store.getCarBluetoothPromptState()
                val nowMs = System.currentTimeMillis()
                val allowed = CarBluetoothPromptPolicy.shouldNotify(
                    featureEnabled = state.enabled,
                    isAudioVideoMajorClass = isAudioVideo,
                    deviceName = deviceName,
                    savedCarDeviceName = state.savedDeviceName,
                    lastNotifyMs = state.lastNotifyMs,
                    nowMs = nowMs
                )
                if (allowed) {
                    store.recordCarBluetoothPromptShown(nowMs)
                    postCarPromptNotification(appContext, deviceName)
                }
            } catch (_: Exception) {
                // Never crash from a background BroadcastReceiver
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun extractBluetoothDevice(intent: Intent): BluetoothDevice? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }
        }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    private fun readMajorClass(device: BluetoothDevice): Int? {
        return runCatching { device.bluetoothClass?.majorDeviceClass }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    private fun readDeviceName(device: BluetoothDevice): String? {
        return runCatching { device.name?.trim()?.takeIf { it.isNotEmpty() } }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    private fun postCarPromptNotification(context: Context, deviceName: String?) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Car Bluetooth prompt",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Quiet prompt when your car or Bluetooth audio connects"
                setSound(null, null)
                enableVibration(false)
            }
            manager.createNotificationChannel(channel)
        }

        val talkIntent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_ASSIST
            putExtra("AUTO_START_LISTENING", true)
            putExtra(EXTRA_FROM_CAR_BT_NOTIFICATION, true)
            putExtra(EXTRA_CAR_BT_ACTION, "talk")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val talkPendingIntent = PendingIntent.getActivity(
            context,
            2101,
            talkIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val noteIntent = Intent(context, MainActivity::class.java).apply {
            action = StrawberryWidgetProvider.ACTION_START_VOICE_NOTE
            putExtra(StrawberryWidgetProvider.EXTRA_START_VOICE_NOTE, true)
            putExtra(EXTRA_FROM_CAR_BT_NOTIFICATION, true)
            putExtra(EXTRA_CAR_BT_ACTION, "voice_note")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val notePendingIntent = PendingIntent.getActivity(
            context,
            2102,
            noteIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (!deviceName.isNullOrBlank()) {
            "Connected to $deviceName"
        } else {
            "Car Bluetooth connected"
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic_coral)
            .setContentTitle(title)
            .setContentText("Tap to talk or capture a quick voice note")
            .setContentIntent(talkPendingIntent)
            .setAutoCancel(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .addAction(0, "Talk", talkPendingIntent)
            .addAction(0, "Voice Note", notePendingIntent)
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        }
    }
}
