package ge.gtv.translator.live

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Stage4ResilienceTest {

    @Test
    fun reconnectBackoffFollowsExponentialScheduleAndResets() {
        val policy = ReconnectBackoffPolicy()
        assertEquals(3, policy.maxAttempts)
        assertEquals(1_000L, policy.nextDelayMsOrNull())
        assertEquals(1, policy.attemptsUsed)
        assertEquals(2_000L, policy.nextDelayMsOrNull())
        assertEquals(2, policy.attemptsUsed)
        assertEquals(5_000L, policy.nextDelayMsOrNull())
        assertEquals(3, policy.attemptsUsed)
        assertNull(policy.nextDelayMsOrNull())

        policy.reset()
        assertEquals(0, policy.attemptsUsed)
        assertEquals(1_000L, policy.nextDelayMsOrNull())
    }

    @Test
    fun handoffAudioGatePassesThroughWhenNotDraining() {
        val gate = HandoffAudioGate()
        val chunk = byteArrayOf(1, 2, 3, 4)
        assertFalse(gate.isDraining)
        assertArrayEquals(chunk, gate.onNewSessionAudio(chunk))
    }

    @Test
    fun handoffAudioGateBuffersDuringDrainAndFlushesFifo() {
        val gate = HandoffAudioGate()
        val c1 = byteArrayOf(1)
        val c2 = byteArrayOf(2)
        val c3 = byteArrayOf(3)

        gate.beginDrain()
        assertTrue(gate.isDraining)
        assertNull(gate.onNewSessionAudio(c1))
        assertNull(gate.onNewSessionAudio(c2))

        val flushed = gate.completeDrain()
        assertFalse(gate.isDraining)
        assertEquals(2, flushed.size)
        assertArrayEquals(c1, flushed[0])
        assertArrayEquals(c2, flushed[1])

        // Resumes immediate pass-through after drain finishes.
        assertArrayEquals(c3, gate.onNewSessionAudio(c3))
    }

    @Test
    fun handoffAudioGateCapsBufferAndDropsOldest() {
        val gate = HandoffAudioGate(maxBufferedChunks = 2)
        gate.beginDrain()
        assertNull(gate.onNewSessionAudio(byteArrayOf(10)))
        assertNull(gate.onNewSessionAudio(byteArrayOf(20)))
        assertNull(gate.onNewSessionAudio(byteArrayOf(30)))

        val flushed = gate.completeDrain()
        assertEquals(2, flushed.size)
        assertArrayEquals(byteArrayOf(20), flushed[0])
        assertArrayEquals(byteArrayOf(30), flushed[1])
    }

    @Test
    fun armedInactivityTimeoutIsFiveMinutes() {
        assertEquals(5L * 60_000L, LiveTranslationController.ARMED_INACTIVITY_TIMEOUT_MS)
    }

    @Test
    fun handoffAudioGateResetClearsState() {
        val gate = HandoffAudioGate()
        gate.beginDrain()
        assertNull(gate.onNewSessionAudio(byteArrayOf(42)))
        gate.reset()
        assertFalse(gate.isDraining)
        assertTrue(gate.completeDrain().isEmpty())
    }
}
