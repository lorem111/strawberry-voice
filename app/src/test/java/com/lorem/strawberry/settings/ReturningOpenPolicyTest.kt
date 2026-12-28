package com.lorem.strawberry.settings

import com.lorem.strawberry.audio.CarBluetoothPromptPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReturningOpenPolicyTest {

    @Test
    fun `day 0 install does not emit app_open_returning`() {
        assertFalse(
            ReturningOpenPolicy.shouldEmitReturningOpen(
                firstOpenDayEpoch = 20_500L,
                lastReturningOpenDayEpoch = null,
                todayEpochDay = 20_500L
            )
        )
        assertFalse(
            ReturningOpenPolicy.shouldEmitReturningOpen(
                firstOpenDayEpoch = null,
                lastReturningOpenDayEpoch = null,
                todayEpochDay = 20_500L
            )
        )
    }

    @Test
    fun `day 2 plus open emits once per utc day immediately`() {
        // Day 2 first open -> emit
        assertTrue(
            ReturningOpenPolicy.shouldEmitReturningOpen(
                firstOpenDayEpoch = 20_500L,
                lastReturningOpenDayEpoch = null,
                todayEpochDay = 20_501L
            )
        )
        // Day 2 second open -> deduped
        assertFalse(
            ReturningOpenPolicy.shouldEmitReturningOpen(
                firstOpenDayEpoch = 20_500L,
                lastReturningOpenDayEpoch = 20_501L,
                todayEpochDay = 20_501L
            )
        )
        // Day 3 open -> emits again
        assertTrue(
            ReturningOpenPolicy.shouldEmitReturningOpen(
                firstOpenDayEpoch = 20_500L,
                lastReturningOpenDayEpoch = 20_501L,
                todayEpochDay = 20_502L
            )
        )
    }

    @Test
    fun `car bluetooth prompt enforces feature toggle, audio class or saved name, and 30-min throttle`() {
        val now = 1_800_000_000_000L

        assertFalse(
            CarBluetoothPromptPolicy.shouldNotify(
                featureEnabled = false,
                isAudioVideoMajorClass = true,
                deviceName = "My Car",
                savedCarDeviceName = "",
                lastNotifyMs = 0L,
                nowMs = now
            )
        )

        assertTrue(
            CarBluetoothPromptPolicy.shouldNotify(
                featureEnabled = true,
                isAudioVideoMajorClass = true,
                deviceName = "Civic HandsFree",
                savedCarDeviceName = "",
                lastNotifyMs = 0L,
                nowMs = now
            )
        )

        // Non-audio device ignored unless matching saved car device name
        assertFalse(
            CarBluetoothPromptPolicy.shouldNotify(
                featureEnabled = true,
                isAudioVideoMajorClass = false,
                deviceName = "Smart Watch",
                savedCarDeviceName = "Tesla Model 3",
                lastNotifyMs = 0L,
                nowMs = now
            )
        )
        assertTrue(
            CarBluetoothPromptPolicy.shouldNotify(
                featureEnabled = true,
                isAudioVideoMajorClass = false,
                deviceName = "tesla model 3",
                savedCarDeviceName = "Tesla Model 3",
                lastNotifyMs = 0L,
                nowMs = now
            )
        )

        // 30-minute throttle enforced
        assertFalse(
            CarBluetoothPromptPolicy.shouldNotify(
                featureEnabled = true,
                isAudioVideoMajorClass = true,
                deviceName = "Civic HandsFree",
                savedCarDeviceName = "",
                lastNotifyMs = now - (CarBluetoothPromptPolicy.THROTTLE_MS - 1_000L),
                nowMs = now
            )
        )
        assertTrue(
            CarBluetoothPromptPolicy.shouldNotify(
                featureEnabled = true,
                isAudioVideoMajorClass = true,
                deviceName = "Civic HandsFree",
                savedCarDeviceName = "",
                lastNotifyMs = now - CarBluetoothPromptPolicy.THROTTLE_MS,
                nowMs = now
            )
        )
    }
}
