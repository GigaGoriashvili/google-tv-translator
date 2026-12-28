package ge.gtv.translator.live

/**
 * Exponential backoff policy for transient WebSocket disconnects.
 * Default schedule: 1s -> 2s -> 5s (max 3 attempts).
 */
class ReconnectBackoffPolicy(
    private val delaysMs: LongArray = longArrayOf(1_000L, 2_000L, 5_000L)
) {
    var attemptsUsed: Int = 0
        private set

    val maxAttempts: Int
        get() = delaysMs.size

    fun nextDelayMsOrNull(): Long? {
        if (attemptsUsed >= delaysMs.size) {
            return null
        }
        val delay = delaysMs[attemptsUsed]
        attemptsUsed++
        return delay
    }

    fun reset() {
        attemptsUsed = 0
    }
}
