package to.tether.wdk.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import to.holepunch.bare.rpc.CommandRouter

/** A worklet, by its start, which is running or has ended. */
internal typealias Starting = Deferred<WdkSession>

/**
 * The worklet of one core: started by the first call that needs it, and replaced by the next
 * call once it was stopped or its session has ended.
 *
 * @param start Starts a worklet and returns its session. It runs once per worklet.
 * @param register Registers the handlers of the core on the router of each session.
 */
internal class CurrentWorklet(
    private val start: WdkWorkletStart,
    private val register: CommandRouter.() -> Unit
) {
    // A start and a queued wallet change outlive the call that asked for them: a caller that is
    // cancelled must not take the worklet of the other callers with it.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Any()
    private var starting: Starting? = null
    private var lastWalletChange: Job? = null

    /**
     * Returns the worklet in use, starting one if there is none.
     * Callers that race on the first call get the same worklet.
     */
    fun current(): Starting = synchronized(lock) {
        starting ?: scope.async { start(register) }.also { started ->
            starting = started

            // When its session ends, because the worklet died or sent what is not a valid
            // message, the worklet is forgotten, so that the next call starts a new one. It
            // needs no stop here: bare-rpc closes its transport when a session ends, which stops
            // the worklet.
            scope.launch {
                val session = runCatching { started.await() }.getOrNull() ?: return@launch
                runCatching { session.rpc.wait() }
                forget(started)
            }
        }
    }

    /** Forgets this worklet, unless a newer one already replaced it. */
    fun forget(ended: Starting) {
        synchronized(lock) {
            if (starting === ended) starting = null
        }
    }

    /**
     * Stops the worklet in use and waits for it to end.
     * Through the IPC handle, which lets the worklet stop by itself and only kills it if it
     * does not. A start that is still running is waited for, so its worklet is stopped too.
     *
     * @return The exit code of the worklet, or null if there was none or it reported none.
     */
    suspend fun stop(): Int? {
        val stopping = synchronized(lock) { starting.also { starting = null } } ?: return null
        val session = runCatching { stopping.await() }.getOrNull() ?: return null

        return session.ipc.terminate()
    }

    /**
     * Runs [change] once the wallet changes queued before it have ended, whether they succeeded
     * or not.
     * [change] gets the worklet in use now, not the one in use when its turn comes: if that
     * worklet stops while the change waits, the change fails with the stop instead of reaching
     * a new worklet, which has no wallet.
     */
    fun <T> queue(change: suspend (Starting) -> T): Deferred<T> = synchronized(lock) {
        val worklet = current()
        val earlier = lastWalletChange

        scope.async {
            earlier?.join()
            change(worklet)
        }.also { lastWalletChange = it }
    }
}
