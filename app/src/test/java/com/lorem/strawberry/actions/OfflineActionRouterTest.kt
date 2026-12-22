package com.lorem.strawberry.actions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OfflineActionRouterTest {

    @Test
    fun `set a timer for 5 minutes routes locally to 300 seconds`() {
        assertEquals(
            VoiceAction.SetTimer(300, "Strawberry timer"),
            OfflineActionRouter.tryMatch("Set a timer for 5 minutes")
        )
    }

    @Test
    fun `set a 5 minute timer routes locally to 300 seconds`() {
        assertEquals(
            VoiceAction.SetTimer(300, "Strawberry timer"),
            OfflineActionRouter.tryMatch("Set a 5 minute timer")
        )
    }

    @Test
    fun `start a timer for 30 seconds routes locally to 30 seconds`() {
        assertEquals(
            VoiceAction.SetTimer(30, "Strawberry timer"),
            OfflineActionRouter.tryMatch("Start a timer for 30 seconds")
        )
    }

    @Test
    fun `set a timer for 1 hour and 20 minutes routes locally to 4800 seconds`() {
        assertEquals(
            VoiceAction.SetTimer(4800, "Strawberry timer"),
            OfflineActionRouter.tryMatch("Set a timer for 1 hour and 20 minutes")
        )
    }

    @Test
    fun `set a 5 minute timer for pasta routes locally with label`() {
        assertEquals(
            VoiceAction.SetTimer(300, "pasta"),
            OfflineActionRouter.tryMatch("Set a 5 minute timer for pasta")
        )
    }

    @Test
    fun `set a timer without duration returns null`() {
        assertNull(OfflineActionRouter.tryMatch("Set a timer"))
    }

    @Test
    fun `malformed or out-of-range timer durations return null`() {
        assertNull(OfflineActionRouter.tryMatch("Set a timer for 0 seconds"))
        assertNull(OfflineActionRouter.tryMatch("Set a timer for 25 hours"))
        assertNull(OfflineActionRouter.tryMatch("Set a timer for 99999999999999999999999 minutes"))
    }
}
