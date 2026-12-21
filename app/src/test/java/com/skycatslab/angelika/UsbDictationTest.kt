package com.skycatslab.angelika

import org.junit.Assert.*
import org.junit.Test

class UsbDictationTest {
    private val idle = UsbDemand.parse("1 0 0 0 0 0")

    @Test fun onlyAConfidentStandaloneNameCanStartVoice() {
        assertTrue(usbNameMatches("джарвис", "Jarvis", 0.30, 0.8))
        assertTrue(usbNameMatches("джарвис", "Джарвис", 0.65, 1.0))
        assertFalse(usbNameMatches("джарвис", "Джарвис", 0.29, 1.0))
        assertFalse(usbNameMatches("джарвис", "Джарвис", 0.60, 0.79))
        for (text in listOf("[unk]", "[unk] джарвис", "джарвис [unk]", "вызови джарвис", "джарвис стоп", "сервис", "")) {
            assertFalse(usbNameMatches(text, "Джарвис", 0.75, 1.0))
        }
    }

    @Test fun idleSurvivesOnlyContinuousStatusOnOneLink() {
        val standby = UsbStandby()
        assertNull(standby.current)
        standby.update(7, idle, 0)
        val first = checkNotNull(standby.current)
        standby.update(7, idle, 400)
        assertSame(first, standby.current)
        standby.update(7, idle, 401)
        val afterGap = checkNotNull(standby.current)
        assertNotSame(first, afterGap)
        standby.update(8, idle, 1)
        assertNotSame(afterGap, standby.current)
        assertEquals(8L, standby.current?.epoch)
    }

    @Test fun briefMicOrCameraRequestsInvalidateEvenQueuedWakeWords() {
        for (busy in listOf("1 0 1 0 0 7", "1 5 0 1 0 0", "1 5 1 1 1 7", "1 5 0 0 0 0", "0 0 0 0 0 0")) {
            val standby = UsbStandby()
            standby.update(3, idle, 0)
            val queued = checkNotNull(standby.current)
            standby.update(3, UsbDemand.parse(busy), 10)
            assertNull(standby.current)
            standby.update(3, idle, 10)
            assertNotSame(queued, checkNotNull(standby.current))
        }
    }

    @Test fun requestDuringLaunchIsNotTheBaseline() {
        val standby = UsbStandby()
        standby.update(3, idle, 0)
        val accepted = checkNotNull(standby.current)
        standby.update(3, UsbDemand.parse("1 0 1 0 0 7"), 10)
        val end = UsbVoiceEnd()
        end.begin(accepted.epoch to 0)
        assertTrue(end.take(3L to 7, 3L to 7))
        assertFalse(end.take(3L to 7, 3L to 7))
    }

    @Test fun onlyANewLiveHostRequestCanEndVoice() {
        val gate = UsbVoiceEnd()
        val previous = 7L to 22
        val next = 7L to 23
        gate.begin(previous)
        assertFalse(gate.isNew(previous))
        assertFalse(gate.isNew(null))
        assertFalse(gate.isNew(7L to 0))
        assertFalse(gate.isNew(8L to 23))
        assertTrue(gate.isNew(next))
        assertFalse(gate.take(next, null))
        assertFalse(gate.take(next, 7L to 24))
        assertTrue(gate.take(next, next))
        assertFalse(gate.take(next, next))
        gate.begin(7L to 0)
        assertTrue(gate.take(next, next))
    }

    @Test fun delayedFrameDoesNotRevokeLiveMicrophone() {
        for (age in listOf(35L, 300L, 899L, 900L))
            assertFalse(needsUsbKeepAlive(1000L, 1000L + age, true))
        assertTrue(needsUsbKeepAlive(1000L, 1901L, true))
        assertTrue(needsUsbKeepAlive(1000L, 1035L, false))
        assertTrue(needsUsbKeepAlive(0L, 35L, true))
    }

    @Test fun buttonReleasesBeforeLaunchAndWaitsForVoiceCompletion() {
        val route = UsbMicRoute().apply { select(42) }
        val ticket = route.ticket
        var opened = false
        handoffPcMic({ route.select(0) }, {
            assertNull(route.ticket)
            opened = true
        }, { opened }, { fail("must wait for completion") })
        assertTrue(opened)
        route.select(42)
        assertFalse(route.accepts(ticket, 42))
    }

    @Test fun rejectedOrFailedLaunchResumesPcWithoutReplayingOldRequest() {
        for (throws in listOf(false, true)) {
            val route = UsbMicRoute().apply { select(42) }
            val ticket = route.ticket
            val result = runCatching {
                handoffPcMic({ route.select(0) }, {
                    assertNull(route.ticket)
                    if (throws) error("test failure")
                }, { false }, { route.select(42) })
            }
            assertEquals(throws, result.isFailure)
            assertFalse(route.accepts(ticket, 42))
            assertTrue(route.accepts(route.ticket, 42))
        }
    }

    @Test fun expiredHiddenPausedOrVideoSessionCannotGrantMicOnly() {
        val audio = UsbDemand.parse("1 0 1 0 0 42")
        assertEquals(42, audio.micRequestId(true, 900, 400))
        assertEquals(0, audio.micRequestId(false, 0, 0))
        assertEquals(0, audio.micRequestId(true, 901, 0))
        assertEquals(0, audio.micRequestId(true, 0, 401))
        assertEquals(0, UsbDemand.parse("1 8 1 1 1 42").micRequestId(true, 0, 0))
        assertEquals(0, UsbDemand.OFF.micRequestId(true, 0, 0))
    }

    @Test fun standbyHasNoTicketAndNoPreroll() {
        val route = UsbMicRoute()
        assertFalse(route.accepts(null, 0))
        route.select(0)
        assertNull(route.ticket)
        route.select(42)
        val started = route.ticket
        route.select(42)
        assertTrue(route.accepts(started, 42))
        assertFalse(route.accepts(started, 43))
        route.select(0)
        assertNull(route.ticket)
        route.select(42)
        assertFalse(route.accepts(started, 42))
    }

    @Test fun sameHostRequestAfterJarvisNeverReusesOldAudio() {
        val old = UsbMicRoute().apply { select(42) }
        val pending = old.ticket
        old.select(0)
        assertFalse(old.accepts(pending, 42))
        val resumed = UsbMicRoute().apply { select(42) }
        assertFalse(resumed.accepts(pending, 42))
        assertTrue(resumed.accepts(resumed.ticket, 42))
        val before = resumed.ticket
        resumed.select(43)
        assertFalse(resumed.accepts(before, 42))
    }

    @Test fun noRequestWithOldOrUnsignedProfile() {
        assertFalse(UsbDemand.parse("1 0 1 0 0").micOnly)
        assertFalse(UsbDemand.parse("0 0 1 0 0 5").micOnly)
        assertFalse(UsbDemand.parse("1 0 0 0 0 0").micOnly)
    }
    @Test fun audioRequestWithoutCamera() {
        val s = UsbDemand.parse("1 0 1 0 0 42")
        assertTrue(s.micOnly)
        assertFalse(s.video)
        assertEquals(42,s.audioId)
        assertFalse(s.sound)
        assertTrue(UsbDemand.parse("1 0 1 0 1 42").sound)
        assertFalse(UsbDemand.parse("1 5 1 0 0 42").micOnly)
        assertTrue(UsbDemand.parse("1 5 1 1 1 42").sound)
    }
    @Test fun rejectsInconsistentDemand() {
        for (line in listOf("1 0 0 0 0 42", "1 0 1 0 0 0", "1 0 1 0 0 -3"))
            assertTrue(runCatching { UsbDemand.parse(line) }.isFailure)
    }
    @Test fun fixedTenMillisecondPcmBlocksRetainEndpoints() {
        val input = ByteArray(320)
        val output = ByteArray(960)
        for (i in input.indices step 2) {
            input[i] = if (i%4 == 0) 0 else -1
            input[i+1] = if (i%4 == 0) -128 else 127
        }
        UsbUpsampler().convert(input,output)
        for (i in 0 until 160) {
            assertEquals(input[2*i],output[6*i+4])
            assertEquals(input[2*i+1],output[6*i+5])
        }
    }
}
