// Web: none — a web challenge lives in the page, which a reload ends outright.
// Same: one outcome per attempt.
// Differs: an Android Activity can be recreated under Secure Fields' native challenge; this decides
//          which card coordinator ends the attempt.
package eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds

import kotlinx.coroutines.Job

/**
 * The Purse 3DS challenges card coordinators of this process are awaiting, by session id, each with
 * the [Job] of the coroutine awaiting it. That job is cancelled with its coordinator's composition
 * (an Activity recreated, the form left), even when Secure Fields' `challenge()` ignores the
 * cancellation or never resumes — so "still active" means a live coordinator will end the attempt.
 * Main thread only (the coordinators' scopes and their `LaunchedEffect`s).
 */
internal class LiveChallenges {
    private val awaiting = mutableMapOf<String, Job>()

    fun register(sessionId: String, job: Job) {
        awaiting[sessionId] = job
    }

    fun unregister(sessionId: String, job: Job) {
        if (awaiting[sessionId] === job) awaiting.remove(sessionId)
    }

    /** The coroutine still alive to end [sessionId]'s challenge, other than [self]; `null` if none. */
    fun liveAwaiter(sessionId: String, self: Job?): Job? = awaiting[sessionId]?.takeIf { it.isActive && it !== self }

    /** What a coordinator built over a pending-challenge marker does with it. */
    enum class Interrupted {
        /** No marker, or the coordinator that set it ended the attempt itself. */
        NONE,

        /** A marker from another session, carried over by `setSession`: drop it, no outcome. */
        STALE,

        /** Nobody alive will end this session's attempt: end it here. */
        CONCLUDE,
    }

    /**
     * Decides what a coordinator for [sessionId] does with a pending-challenge marker ([readMarker]
     * reads it fresh). While another coordinator is alive to end that challenge, it waits for it,
     * then reads the marker again: gone means that coordinator reported; still there means it died
     * without reporting, and this one concludes.
     */
    suspend fun interrupted(sessionId: String, self: Job?, readMarker: () -> String?): Interrupted {
        while (true) {
            val marker = readMarker() ?: return Interrupted.NONE
            if (marker != sessionId) return Interrupted.STALE
            val live = liveAwaiter(marker, self) ?: return Interrupted.CONCLUDE
            live.join()
        }
    }
}
