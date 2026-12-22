package com.lorem.strawberry.actions

/**
 * Deterministic <5ms on-device fast-path router for common Android voice actions.
 * Works even completely offline (airplane mode, tunnels) and saves an LLM round-trip.
 */
object OfflineActionRouter {

    private val TIMER_REGEX = Regex(
        """^(?:please\s+)?(?:set|start)\s+(?:a\s+)?(?:(\d+)\s*(?:hour|hours|hr|hrs)\s*)?(?:(?:and\s+)?(\d+)\s*(?:minute|minutes|min|mins)\s*)?(?:(?:and\s+)?(\d+)\s*(?:second|seconds|sec|secs)\s*)?timer(?:\s+(?:for|named|called)\s+(.+))?$""",
        RegexOption.IGNORE_CASE
    )
    private val TIMER_ALT_REGEX = Regex(
        """^(?:please\s+)?(?:set|start)\s+(?:a\s+)?timer\s+for\s+(?:(\d+)\s*(?:hour|hours|hr|hrs)\s*)?(?:(?:and\s+)?(\d+)\s*(?:minute|minutes|min|mins)\s*)?(?:(?:and\s+)?(\d+)\s*(?:second|seconds|sec|secs)\s*)?(?:(?:for|named|called)\s+(.+))?$""",
        RegexOption.IGNORE_CASE
    )
    private val ALARM_REGEX = Regex(
        """^(?:please\s+)?set\s+(?:an?\s+)?alarm\s+(?:for|at)\s+(\d{1,2})(?::(\d{2}))?\s*(am|pm|a\.m\.|p\.m\.)?(?:\s+(?:for|named|called)\s+(.+))?$""",
        RegexOption.IGNORE_CASE
    )
    private val NAVIGATE_REGEX = Regex(
        """^(?:please\s+)?(?:navigate|directions|take\s+me|drive)\s+to\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )
    private val OPEN_APP_REGEX = Regex(
        """^(?:please\s+)?(?:open|launch)\s+([a-zA-Z0-9][a-zA-Z0-9\s]{1,28})$""",
        RegexOption.IGNORE_CASE
    )
    private val MEDIA_MAP = mapOf(
        "pause music" to "pause",
        "pause" to "pause",
        "stop music" to "stop",
        "play music" to "play",
        "resume music" to "play",
        "next song" to "next",
        "next track" to "next",
        "skip song" to "next",
        "skip track" to "next",
        "previous song" to "previous",
        "previous track" to "previous"
    )

    private fun parseOptionalDurationUnit(raw: String): Long? {
        if (raw.isEmpty()) return 0L
        return raw.toLongOrNull()
    }

    fun tryMatch(rawInput: String): VoiceAction? {
        val text = rawInput.trim().trimEnd('.', '!', '?').trim()
        if (text.isBlank()) return null

        MEDIA_MAP[text.lowercase()]?.let { return VoiceAction.MediaControl(it) }

        for (pattern in listOf(TIMER_ALT_REGEX, TIMER_REGEX)) {
            val m = pattern.matchEntire(text) ?: continue
            val h = parseOptionalDurationUnit(m.groupValues[1]) ?: continue
            val min = parseOptionalDurationUnit(m.groupValues[2]) ?: continue
            val sec = parseOptionalDurationUnit(m.groupValues[3]) ?: continue
            if (h > 24L || min > 1440L || sec > 86400L) continue
            val totalSec = h * 3600L + min * 60L + sec
            if (totalSec !in 1L..86400L) continue
            val label = m.groupValues[4].trim().ifBlank { "Strawberry timer" }
            return VoiceAction.SetTimer(totalSec.toInt(), label)
        }

        ALARM_REGEX.matchEntire(text)?.let { m ->
            var hour = m.groupValues[1].toIntOrNull() ?: return null
            val minute = m.groupValues[2].toIntOrNull() ?: 0
            val meridiem = m.groupValues[3].lowercase().replace(".", "")
            if (meridiem == "pm" && hour in 1..11) hour += 12
            if (meridiem == "am" && hour == 12) hour = 0
            if (hour in 0..23 && minute in 0..59) {
                val label = m.groupValues[4].trim().ifBlank { "Strawberry alarm" }
                return VoiceAction.SetAlarm(hour, minute, label)
            }
        }

        NAVIGATE_REGEX.matchEntire(text)?.let { m ->
            val dest = m.groupValues[1].trim()
            if (dest.length >= 2) return VoiceAction.Navigate(dest)
        }

        OPEN_APP_REGEX.matchEntire(text)?.let { m ->
            val target = m.groupValues[1].trim()
            // Avoid hijacking conversational questions like "open a discussion about..."
            val lower = target.lowercase()
            if (!lower.startsWith("a ") && !lower.startsWith("the ") && !lower.contains(" about ")) {
                return VoiceAction.OpenApp(target)
            }
        }

        return null
    }
}
