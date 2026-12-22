package com.lorem.strawberry.audio

import java.util.Locale

/**
 * Resolves an ordered, deduplicated BCP-47 speech recognition locale fallback chain.
 *
 * Google's on-device SODA recognizer (`com.google.android.tts`) rejects non-canonical regional
 * tags such as `en-MY`, `en-EE`, `en-NL`, or `en-150` with `ERROR_LANGUAGE_NOT_SUPPORTED (12)`
 * and immediately closes the mic. Promoting a supported canonical region (or an installed/online
 * pack reported by Android 13+ `checkRecognitionSupport`) avoids the failed first attempt and
 * guarantees a working fallback ladder on every Android locale.
 */
object SpeechLocaleResolver {

    /** English regional tags widely shipped as dedicated SODA/Google Speech packs. */
    private val KNOWN_SUPPORTED_ENGLISH = setOf(
        "en-US", "en-GB", "en-AU", "en-CA", "en-IN",
        "en-IE", "en-NZ", "en-PH", "en-SG", "en-ZA"
    )

    /** Legacy Java ISO-639-1 codes that modern BCP-47 speech recognizers expect under their current codes. */
    private val LEGACY_LANGUAGE_MAP = mapOf(
        "iw" to "he",
        "in" to "id",
        "ji" to "yi"
    )

    /** Canonical primary BCP-47 fallback(s) per ISO-639 language code. */
    private val CANONICAL_BY_LANGUAGE: Map<String, List<String>> = mapOf(
        "en" to listOf("en-US", "en-GB"),
        "es" to listOf("es-US", "es-ES"),
        "fr" to listOf("fr-FR", "fr-CA"),
        "de" to listOf("de-DE"),
        "pt" to listOf("pt-BR", "pt-PT"),
        "it" to listOf("it-IT"),
        "nl" to listOf("nl-NL"),
        "zh" to listOf("zh-CN", "zh-TW"),
        "ja" to listOf("ja-JP"),
        "ko" to listOf("ko-KR"),
        "ru" to listOf("ru-RU"),
        "ar" to listOf("ar-SA"),
        "hi" to listOf("hi-IN"),
        "tr" to listOf("tr-TR"),
        "pl" to listOf("pl-PL"),
        "id" to listOf("id-ID"),
        "he" to listOf("he-IL"),
        "ms" to listOf("ms-MY"),
        "vi" to listOf("vi-VN"),
        "th" to listOf("th-TH"),
        "sv" to listOf("sv-SE"),
        "nb" to listOf("nb-NO"),
        "no" to listOf("nb-NO"),
        "da" to listOf("da-DK"),
        "fi" to listOf("fi-FI"),
        "cs" to listOf("cs-CZ"),
        "uk" to listOf("uk-UA"),
        "et" to listOf("et-EE")
    )

    /**
     * Build an ordered candidate list of BCP-47 tags (ending with `null` = recognizer default).
     */
    fun buildCandidates(
        deviceLocale: Locale,
        installedOnDevice: Collection<String> = emptyList(),
        onlineSupported: Collection<String> = emptyList(),
        preferredWorking: String? = null
    ): List<String?> {
        val out = LinkedHashSet<String?>()
        val rawTag = normalizeLocale(deviceLocale)
        val lang = canonicalLanguage(deviceLocale.language)

        val installedNorm = installedOnDevice.mapNotNull(::normalizeTag)
        val onlineNorm = onlineSupported.mapNotNull(::normalizeTag)
        val allReported = (installedNorm + onlineNorm).distinct()

        // 1. Reuse a locale already proven to work during this session.
        normalizeTag(preferredWorking)?.let { out.add(it) }

        // 2. If Android 13+ reported exact supported/installed languages, prioritize matching packs.
        if (allReported.isNotEmpty()) {
            if (rawTag != null) {
                installedNorm.firstOrNull { it.equals(rawTag, ignoreCase = true) }?.let { out.add(it) }
                onlineNorm.firstOrNull { it.equals(rawTag, ignoreCase = true) }?.let { out.add(it) }
            }
            // Same-language installed on-device pack (e.g. device=en-MY, installed=en-US)
            installedNorm.firstOrNull { languageOf(it) == lang }?.let { out.add(it) }
            onlineNorm.firstOrNull { languageOf(it) == lang }?.let { out.add(it) }
        }

        // 3. Heuristic ordering when support isn't reported yet (or as fallbacks):
        //    For non-canonical English regions (e.g. en-MY, en-EE, en-DE), put en-US/en-GB FIRST
        //    so SODA doesn't waste the first tap failing with ERROR_LANGUAGE_NOT_SUPPORTED (12).
        val isNonCanonicalEnglish = lang == "en" &&
            rawTag != null &&
            KNOWN_SUPPORTED_ENGLISH.none { it.equals(rawTag, ignoreCase = true) }

        if (!isNonCanonicalEnglish && rawTag != null) {
            out.add(rawTag)
        }

        CANONICAL_BY_LANGUAGE[lang]?.forEach { out.add(it) }

        if (isNonCanonicalEnglish) {
            out.add(rawTag)
        }

        // 4. Universal English fallbacks if user's language pack is missing everywhere.
        if (allReported.isNotEmpty()) {
            installedNorm.firstOrNull { languageOf(it) == "en" }?.let { out.add(it) }
        }
        out.add("en-US")
        out.add("en-GB")

        // 5. Final null sentinel lets the recognizer use its own internal default without EXTRA_LANGUAGE.
        out.add(null)

        return out.toList()
    }

    internal fun normalizeLocale(locale: Locale): String? {
        val lang = canonicalLanguage(locale.language)
        if (lang.isBlank() || lang == "und") return null
        val country = locale.country.trim().uppercase(Locale.ROOT)
        if (country.isNotBlank()) {
            return "$lang-$country"
        }
        // Handle script-only tags such as zh-Hant -> zh-TW, zh-Hans -> zh-CN
        val script = locale.script.trim()
        if (lang == "zh") {
            return when {
                script.equals("Hant", ignoreCase = true) -> "zh-TW"
                script.equals("Hans", ignoreCase = true) -> "zh-CN"
                else -> "zh-CN"
            }
        }
        return lang
    }

    internal fun normalizeTag(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim().replace('_', '-')
        if (cleaned.equals("und", ignoreCase = true)) return null
        val parsed = Locale.forLanguageTag(cleaned)
        if (parsed.language.isNotBlank() && !parsed.language.equals("und", ignoreCase = true)) {
            return normalizeLocale(parsed)
        }
        val parts = cleaned.split('-').filter { it.isNotBlank() }
        if (parts.isEmpty()) return null
        val lang = canonicalLanguage(parts[0])
        val region = parts.drop(1).firstOrNull { it.length == 2 || (it.length == 3 && it.all(Char::isDigit)) }
        return if (region != null) "$lang-${region.uppercase(Locale.ROOT)}" else lang
    }

    private fun canonicalLanguage(raw: String): String {
        val lower = raw.trim().lowercase(Locale.ROOT)
        return LEGACY_LANGUAGE_MAP[lower] ?: lower
    }

    private fun languageOf(tag: String): String =
        canonicalLanguage(tag.substringBefore('-'))
}
