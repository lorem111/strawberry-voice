package com.lorem.strawberry.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class SpeechLocaleResolverTest {

    @Test
    fun `en-MY promotes en-US before unsupported en-MY`() {
        val candidates = SpeechLocaleResolver.buildCandidates(Locale.forLanguageTag("en-MY"))
        assertEquals("en-US", candidates[0])
        assertEquals("en-GB", candidates[1])
        assertTrue(candidates.contains("en-MY"))
        assertNull(candidates.last())
    }

    @Test
    fun `en-EE promotes en-US before unsupported en-EE`() {
        val candidates = SpeechLocaleResolver.buildCandidates(Locale.forLanguageTag("en-EE"))
        assertEquals("en-US", candidates[0])
        assertEquals("en-GB", candidates[1])
        assertNull(candidates.last())
    }

    @Test
    fun `en-GB stays first for British English devices`() {
        val candidates = SpeechLocaleResolver.buildCandidates(Locale.forLanguageTag("en-GB"))
        assertEquals("en-GB", candidates[0])
        assertEquals("en-US", candidates[1])
        assertNull(candidates.last())
    }

    @Test
    fun `en-MY picks installed en-GB pack when API 33 reports it`() {
        val candidates = SpeechLocaleResolver.buildCandidates(
            deviceLocale = Locale.forLanguageTag("en-MY"),
            installedOnDevice = listOf("en-GB", "ja-JP"),
            onlineSupported = listOf("en-US", "en-GB")
        )
        assertEquals("en-GB", candidates[0])
        assertEquals("en-US", candidates[1])
    }

    @Test
    fun `non-English locale tries exact tag first then canonical then en-US`() {
        val candidates = SpeechLocaleResolver.buildCandidates(Locale.forLanguageTag("et-EE"))
        assertEquals("et-EE", candidates[0])
        assertTrue(candidates.indexOf("en-US") > 0)
        assertNull(candidates.last())
    }

    @Test
    fun `previously verified working locale is reused first`() {
        val candidates = SpeechLocaleResolver.buildCandidates(
            deviceLocale = Locale.forLanguageTag("en-MY"),
            preferredWorking = "en-GB"
        )
        assertEquals("en-GB", candidates[0])
    }

    @Test
    fun `no duplicate entries in candidate list`() {
        val candidates = SpeechLocaleResolver.buildCandidates(
            deviceLocale = Locale.forLanguageTag("en-US"),
            installedOnDevice = listOf("en-US", "en_us"),
            onlineSupported = listOf("en-US", "en-GB"),
            preferredWorking = "en-US"
        )
        assertEquals(candidates.size, candidates.distinct().size)
    }

    @Test
    fun `script subtags resolve to country packs instead of language-script`() {
        val tw = SpeechLocaleResolver.buildCandidates(Locale.forLanguageTag("zh-Hant-TW"))
        assertEquals("zh-TW", tw[0])

        val cn = SpeechLocaleResolver.buildCandidates(Locale.forLanguageTag("zh-Hans-CN"))
        assertEquals("zh-CN", cn[0])

        val hantOnly = SpeechLocaleResolver.buildCandidates(Locale.forLanguageTag("zh-Hant"))
        assertEquals("zh-TW", hantOnly[0])
    }

    @Test
    fun `legacy Java language codes normalize to modern BCP-47`() {
        val hebrew = SpeechLocaleResolver.buildCandidates(Locale.Builder().setLanguage("iw").setRegion("IL").build())
        assertEquals("he-IL", hebrew[0])

        val indonesian = SpeechLocaleResolver.buildCandidates(Locale.Builder().setLanguage("in").setRegion("ID").build())
        assertEquals("id-ID", indonesian[0])
    }
}
