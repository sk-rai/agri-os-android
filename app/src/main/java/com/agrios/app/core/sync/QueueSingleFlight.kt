package com.agrios.app.core.sync

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.IdentityHashMap

/** One boundary for the application's Room queue, stronger than per-account locking.
 * Does not retain credentials. A new process gets a new coordinator and recovers
 * abandoned SYNCING rows once, before any new submission can start.
 */
class QueueSingleFlight {
    private val mutex = Mutex()
    private val recovered = IdentityHashMap<Any, Boolean>()

    suspend fun <T> run(queue: Any, recover: suspend () -> Unit, block: suspend () -> T): T = mutex.withLock {
        if (recovered[queue] != true) {
            recover()
            recovered[queue] = true
        }
        block()
    }

    /** A rejected admission must not run recovery or consume its once-per-queue slot. */
    internal suspend fun <T : Any> runAdmitted(
        queue: Any, admit: suspend (needsRecovery: Boolean) -> Boolean, block: suspend () -> T,
    ): T? = mutex.withLock {
        if (!admit(recovered[queue] != true)) return@withLock null
        recovered[queue] = true
        block()
    }

    /** Activity-only lock. Deliberately neither reads nor writes generic recovery bookkeeping. */
    internal suspend fun <T> lockedActivity(block: suspend () -> T): T = mutex.withLock { block() }

    companion object { val applicationQueue = QueueSingleFlight() }
}

/** Per-form intent, remembered across recompositions. Successful local transactions
 * are never repeated, even if scheduling throws afterwards. Failed transactions
 * may be explicitly retried; their Room writes have rolled back.
 */
class ProfileSubmissionOnce {
    private val mutex = Mutex()
    private var committedId: String? = null
    suspend fun submit(transaction: suspend () -> String): String = mutex.withLock {
        committedId ?: withContext(NonCancellable) { transaction().also { committedId = it } }
    }
}
