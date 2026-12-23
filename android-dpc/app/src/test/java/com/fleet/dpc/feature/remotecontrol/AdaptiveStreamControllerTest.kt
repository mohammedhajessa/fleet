package com.fleet.dpc.feature.remotecontrol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveStreamControllerTest {

    @Test
    fun `stepped platform floor settles near 340ms instead of doubling to 500ms`() {
        assertEquals(340L, AdaptiveStreamController.nextPlatformFloorMs(250L))
        assertEquals(420L, AdaptiveStreamController.nextPlatformFloorMs(340L))
        assertEquals(550L, AdaptiveStreamController.nextPlatformFloorMs(420L))
        assertEquals(250L, AdaptiveStreamController.previousPlatformFloorMs(340L))
        assertEquals(340L, AdaptiveStreamController.previousPlatformFloorMs(420L))
    }

    @Test
    fun `deadline pacing subtracts capture and encode work from sleep time`() {
        assertEquals(220L, AdaptiveStreamController.computeSleepMs(340L, 120L))
        assertEquals(0L, AdaptiveStreamController.computeSleepMs(340L, 410L))
        assertEquals(340L, AdaptiveStreamController.computeSleepMs(340L, -5L))
    }

    @Test
    fun `frame pump backpressure leaves newest frame in slot without stalling socket`() {
        val controller = AdaptiveStreamController(AdaptiveStreamController.MODE_AUTO)
        val slot = FrameSlot<EncodedFrame>()
        slot.swap(
            EncodedFrame(
                frameId = 10,
                width = 1080,
                height = 1920,
                capturedAtUnixSeconds = 1_700_000_000,
                codec = EncodedFrame.Codec.WEBP,
                flags = 0,
                data = byteArrayOf(1, 2, 3),
            )
        )

        var queued = AdaptiveStreamController.MAX_QUEUED_BYTES + 1
        var sentCount = 0
        var backpressureCalls = 0
        val pump = FramePump(
            frames = slot,
            isRunning = { true },
            isConnected = { true },
            send = { sentCount++; true },
            onSent = {},
            canSend = { controller.canSendFrame(queued) },
            onBackpressured = {
                backpressureCalls++
                controller.onBackpressured(queued)
            },
        )

        assertEquals(FramePump.Outcome.IDLE, pump.pumpOnce())
        assertEquals(0, sentCount)
        assertEquals(1, backpressureCalls)
        assertTrue("slot must stay occupied while backpressured", slot.isOccupied())

        // Once queue drains, the latest frame sends immediately.
        queued = 0L
        assertEquals(FramePump.Outcome.SENT, pump.pumpOnce())
        assertEquals(1, sentCount)
        assertFalse(slot.isOccupied())
    }

    @Test
    fun `auto mode steps down under slow internet and recovers smoothly once clear`() {
        var now = 10_000L
        val controller = AdaptiveStreamController(AdaptiveStreamController.MODE_AUTO) { now }

        assertEquals("balanced", controller.snapshot().spec.name)
        assertEquals(AdaptiveStreamController.NET_GOOD, controller.snapshot().networkState)

        // Repeated backpressure within 3s steps down one tier (balanced -> medium).
        controller.onBackpressured(AdaptiveStreamController.MAX_QUEUED_BYTES + 1024)
        now += 500L
        controller.onBackpressured(AdaptiveStreamController.MAX_QUEUED_BYTES + 1024)
        assertEquals("medium", controller.snapshot().spec.name)
        assertEquals(AdaptiveStreamController.NET_ADAPTING, controller.snapshot().networkState)

        // Cooldown prevents instant collapse to low within 2.5s.
        now += 1_000L
        controller.onBackpressured(AdaptiveStreamController.SEVERE_QUEUED_BYTES)
        assertEquals("medium", controller.snapshot().spec.name)

        // After cooldown, severe congestion drops to low.
        now += 2_000L
        controller.onBackpressured(AdaptiveStreamController.SEVERE_QUEUED_BYTES)
        assertEquals("low", controller.snapshot().spec.name)
        assertEquals(AdaptiveStreamController.NET_CONGESTED, controller.snapshot().networkState)

        // Healthy queue + low RTT starts recovery timer; recovers one tier every 8s.
        now += 1_000L
        controller.onRttSample(120L)
        controller.tick(0L)
        assertEquals("low", controller.snapshot().spec.name)

        now += AdaptiveStreamController.STEP_UP_STABLE_MS
        controller.tick(0L)
        assertEquals("medium", controller.snapshot().spec.name)
        assertEquals(AdaptiveStreamController.NET_ADAPTING, controller.snapshot().networkState)

        now += AdaptiveStreamController.STEP_UP_STABLE_MS
        controller.tick(0L)
        assertEquals("balanced", controller.snapshot().spec.name)
        assertEquals(AdaptiveStreamController.NET_GOOD, controller.snapshot().networkState)
    }

    @Test
    fun `high RTT triggers step down and live mode switch resets target immediately`() {
        var now = 5_000L
        val controller = AdaptiveStreamController(AdaptiveStreamController.MODE_HIGH) { now }
        assertEquals("high", controller.snapshot().spec.name)

        controller.onRttSample(900L)
        assertEquals("balanced", controller.snapshot().spec.name)
        assertEquals(AdaptiveStreamController.NET_ADAPTING, controller.snapshot().networkState)

        controller.setMode(AdaptiveStreamController.MODE_LOW)
        assertEquals("low", controller.snapshot().spec.name)
        assertFalse(controller.snapshot().adaptive)

        controller.setMode(AdaptiveStreamController.MODE_AUTO)
        assertEquals("balanced", controller.snapshot().spec.name)
        assertTrue(controller.snapshot().adaptive)
    }
}
