package ge.gtv.translator.live

/**
 * Buffers translated audio from the incoming Gemini session while the outgoing
 * session drains its final translated phrase during a GoAway handoff.
 * Guarantees strictly non-overlapping audio playback (no double voice).
 */
class HandoffAudioGate(
    private val maxBufferedChunks: Int = 48
) {
    private val bufferedNewChunks = ArrayDeque<ByteArray>()

    var isDraining: Boolean = false
        private set

    fun beginDrain() {
        isDraining = true
        bufferedNewChunks.clear()
    }

    fun onNewSessionAudio(pcm: ByteArray): ByteArray? {
        if (!isDraining) {
            return pcm
        }
        while (bufferedNewChunks.size >= maxBufferedChunks) {
            bufferedNewChunks.removeFirst()
        }
        bufferedNewChunks.addLast(pcm)
        return null
    }

    fun completeDrain(): List<ByteArray> {
        isDraining = false
        val flushed = bufferedNewChunks.toList()
        bufferedNewChunks.clear()
        return flushed
    }

    fun reset() {
        isDraining = false
        bufferedNewChunks.clear()
    }
}
