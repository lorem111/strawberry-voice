package com.lorem.strawberry.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InstallReferrerParserTest {

    private val allowedPattern = Regex("^[a-zA-Z0-9_-]{1,48}$")

    @Test
    fun `empty or null referrer defaults to organic and unknown`() {
        val fromNull = InstallReferrerParser.parse(null)
        assertEquals("organic", fromNull.utmSource)
        assertEquals("unknown", fromNull.utmMedium)
        assertEquals("unknown", fromNull.utmCampaign)
        assertNull(fromNull.placement)

        val fromBlank = InstallReferrerParser.parse("   ")
        assertEquals(fromNull, fromBlank)
    }

    @Test
    fun `standard Play Store organic referrer parses cleanly`() {
        val parsed = InstallReferrerParser.parse("utm_source=google-play&utm_medium=organic")
        assertEquals("google-play", parsed.utmSource)
        assertEquals("organic", parsed.utmMedium)
        assertEquals("unknown", parsed.utmCampaign)
        assertNull(parsed.placement)
    }

    @Test
    fun `full campaign referrer extracts utm params and landing_page or placement`() {
        val withLanding = InstallReferrerParser.parse(
            "?utm_source=reddit&utm_medium=social&utm_campaign=launch_2026&landing_page=voice-assistant"
        )
        assertEquals("reddit", withLanding.utmSource)
        assertEquals("social", withLanding.utmMedium)
        assertEquals("launch_2026", withLanding.utmCampaign)
        assertEquals("voice-assistant", withLanding.placement)

        val withPlacement = InstallReferrerParser.parse(
            "utm_source=youtube&utm_medium=video&utm_campaign=demo_01&placement=desc_cta"
        )
        assertEquals("youtube", withPlacement.utmSource)
        assertEquals("video", withPlacement.utmMedium)
        assertEquals("demo_01", withPlacement.utmCampaign)
        assertEquals("desc_cta", withPlacement.placement)
    }

    @Test
    fun `url encoded and unsafe characters are sanitized to strict 48-char token`() {
        val longCampaign = "spring_launch_" + "x".repeat(60)
        val parsed = InstallReferrerParser.parse(
            "utm_source=product%20hunt&utm_medium=web/hero!&utm_campaign=$longCampaign&placement=<script>cta</script>"
        )

        assertEquals("product_hunt", parsed.utmSource)
        assertEquals("webhero", parsed.utmMedium)
        assertEquals(48, parsed.utmCampaign.length)
        assertEquals("scriptctascript", parsed.placement)

        assertTrue(allowedPattern.matches(parsed.utmSource))
        assertTrue(allowedPattern.matches(parsed.utmMedium))
        assertTrue(allowedPattern.matches(parsed.utmCampaign))
        assertTrue(allowedPattern.matches(parsed.placement!!))
    }

    @Test
    fun `not-set, punctuation-only, and malformed percent encodings never crash`() {
        val parsed = InstallReferrerParser.parse(
            "utm_source=(not%20set)&utm_medium=!!!---!!!&utm_campaign=%ZZbroken&badpair&&=emptykey"
        )

        assertEquals("organic", parsed.utmSource)
        assertEquals("unknown", parsed.utmMedium)
        assertEquals("ZZbroken", parsed.utmCampaign)
        assertNull(parsed.placement)
    }
}
