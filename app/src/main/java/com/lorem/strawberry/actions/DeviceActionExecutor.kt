package com.lorem.strawberry.actions

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.provider.AlarmClock
import android.view.KeyEvent
import com.lorem.strawberry.core.AppLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

sealed interface VoiceAction {
    data class SetTimer(val seconds: Int, val label: String) : VoiceAction
    data class SetAlarm(val hour: Int, val minute: Int, val label: String) : VoiceAction
    data class Navigate(val destination: String) : VoiceAction
    data class MediaControl(val command: String) : VoiceAction
    data class OpenApp(val appName: String) : VoiceAction
}

data class ParsedActionResult(
    val displayText: String,
    val actions: List<VoiceAction>
)

/**
 * Pure parser for lightweight `[ACTION:type|arg1|arg2]` directives embedded in assistant replies.
 * Stripped cleanly from visible chat text & TTS so users only see natural prose + executed action pills.
 */
object VoiceActionParser {
    private val ACTION_TAG = Regex("\\[ACTION:([^\\]]+)]", RegexOption.IGNORE_CASE)

    fun parse(rawText: String): ParsedActionResult {
        val actions = mutableListOf<VoiceAction>()
        val cleaned = ACTION_TAG.replace(rawText) { match ->
            val parts = match.groupValues[1].split("|").map { it.trim() }
            parseOne(parts)?.let { actions += it }
            ""
        }
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()

        return ParsedActionResult(displayText = cleaned, actions = actions)
    }

    /** Strips partial/complete `[ACTION:...]` tags during live streaming so users never see raw tags flash. */
    fun stripForStreaming(text: String): String {
        val withoutComplete = ACTION_TAG.replace(text, "")
        // Hide an in-progress trailing `[ACTION:...` or partial prefix like `[ACT` while streaming
        val partialIdx = withoutComplete.lastIndexOf('[')
        if (partialIdx >= 0 && withoutComplete.indexOf(']', partialIdx) == -1) {
            val tail = withoutComplete.substring(partialIdx).uppercase()
            if (tail.startsWith("[ACTION:") || "[ACTION:".startsWith(tail)) {
                return withoutComplete.substring(0, partialIdx).trimEnd()
            }
        }
        return withoutComplete.trimEnd()
    }

    private fun parseOne(parts: List<String>): VoiceAction? {
        val kind = parts.firstOrNull()?.lowercase() ?: return null
        return when (kind) {
            "timer" -> {
                val seconds = parts.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1..86400 } ?: return null
                val label = parts.getOrNull(2).orEmpty().ifBlank { "Strawberry timer" }
                VoiceAction.SetTimer(seconds, label)
            }
            "alarm" -> {
                val hour = parts.getOrNull(1)?.toIntOrNull()?.takeIf { it in 0..23 } ?: return null
                val minute = parts.getOrNull(2)?.toIntOrNull()?.takeIf { it in 0..59 } ?: 0
                val label = parts.getOrNull(3).orEmpty().ifBlank { "Strawberry alarm" }
                VoiceAction.SetAlarm(hour, minute, label)
            }
            "navigate", "maps" -> {
                val dest = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null
                VoiceAction.Navigate(dest)
            }
            "media" -> {
                val cmd = parts.getOrNull(1)?.lowercase()?.takeIf {
                    it in setOf("play", "pause", "toggle", "next", "previous", "stop")
                } ?: return null
                VoiceAction.MediaControl(cmd)
            }
            "open" -> {
                val app = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null
                VoiceAction.OpenApp(app)
            }
            else -> null
        }
    }
}

interface ActionExecutor {
    fun execute(action: VoiceAction): String?
}

@Singleton
class DeviceActionExecutor @Inject constructor(
    @ApplicationContext private val context: Context,
    private val logger: AppLogger
) : ActionExecutor {

    companion object {
        private const val TAG = "DeviceActionExecutor"
        private val KNOWN_APPS = mapOf(
            "spotify" to "com.spotify.music",
            "youtube" to "com.google.android.youtube",
            "youtube music" to "com.google.android.apps.youtube.music",
            "maps" to "com.google.android.apps.maps",
            "google maps" to "com.google.android.apps.maps",
            "whatsapp" to "com.whatsapp",
            "telegram" to "org.telegram.messenger",
            "chrome" to "com.android.chrome",
            "gmail" to "com.google.android.gm",
            "calendar" to "com.google.android.calendar",
            "clock" to "com.google.android.deskclock",
            "settings" to "com.android.settings",
            "camera" to "com.android.camera",
            "discord" to "com.discord",
            "instagram" to "com.instagram.android"
        )
    }

    override fun execute(action: VoiceAction): String? = try {
        when (action) {
            is VoiceAction.SetTimer -> {
                val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                    putExtra(AlarmClock.EXTRA_LENGTH, action.seconds)
                    putExtra(AlarmClock.EXTRA_MESSAGE, action.label)
                    putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                val hours = action.seconds / 3600
                val mins = (action.seconds % 3600) / 60
                val rem = action.seconds % 60
                val formatted = buildList {
                    if (hours > 0) add("${hours}h")
                    if (mins > 0) add("${mins}m")
                    if (rem > 0) add("${rem}s")
                }.joinToString(" ").ifEmpty { "${action.seconds}s" }
                "Timer set for $formatted"
            }

            is VoiceAction.SetAlarm -> {
                val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                    putExtra(AlarmClock.EXTRA_HOUR, action.hour)
                    putExtra(AlarmClock.EXTRA_MINUTES, action.minute)
                    putExtra(AlarmClock.EXTRA_MESSAGE, action.label)
                    putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                String.format(java.util.Locale.US, "Alarm set for %02d:%02d", action.hour, action.minute)
            }

            is VoiceAction.Navigate -> {
                val navUri = Uri.parse("google.navigation:q=${Uri.encode(action.destination)}")
                val navIntent = Intent(Intent.ACTION_VIEW, navUri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                try {
                    context.startActivity(navIntent)
                } catch (_: Exception) {
                    val geoIntent = Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("geo:0,0?q=${Uri.encode(action.destination)}")
                    ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                    context.startActivity(geoIntent)
                }
                "Navigating to ${action.destination}"
            }

            is VoiceAction.MediaControl -> {
                val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val keyCode = when (action.command) {
                    "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
                    "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
                    "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                    "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                    "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
                    else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                }
                audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
                audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
                when (action.command) {
                    "play" -> "Playing media"
                    "pause" -> "Paused media"
                    "next" -> "Skipped to next track"
                    "previous" -> "Previous track"
                    "stop" -> "Stopped media"
                    else -> "Toggled media playback"
                }
            }

            is VoiceAction.OpenApp -> {
                val query = action.appName.lowercase().trim()
                val pm = context.packageManager
                val knownIntent = KNOWN_APPS[query]?.let { pm.getLaunchIntentForPackage(it) }
                val launchIntent = knownIntent ?: run {
                    val launchable = pm.getInstalledApplications(0).mapNotNull { app ->
                        val intent = pm.getLaunchIntentForPackage(app.packageName) ?: return@mapNotNull null
                        val label = pm.getApplicationLabel(app).toString().lowercase()
                        label to intent
                    }
                    launchable.firstOrNull { it.first == query }?.second
                        ?: launchable.firstOrNull { it.first.startsWith(query) }?.second
                        ?: launchable.firstOrNull { it.first.contains(query) }?.second
                }
                if (launchIntent != null) {
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launchIntent)
                    "Opened ${action.appName}"
                } else {
                    null
                }
            }
        }
    } catch (e: Exception) {
        logger.w(TAG, "Voice action failed (${action::class.simpleName}): ${e.message}")
        null
    }
}
