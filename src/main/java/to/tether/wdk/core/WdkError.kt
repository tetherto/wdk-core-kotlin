package to.tether.wdk.core

import to.holepunch.bare.stow.host.WorkerError

sealed class WdkError(message: String) : Exception(message) {
    /**
     * The worklet is not running: it could not start, it stopped, or its session failed.
     *
     * @property code The kind of stop as bare-stow reports it, for example `"WORKER_EXITED"`,
     *   `"WORKER_KILLED"` or `"WORKER_TIMEOUT"`. Null when the stop has none: the session was
     *   closed or failed, or the start function threw an error of its own.
     * @property exitCode The exit code of a worklet that exited.
     */
    class WorkletStopped(val code: String?, message: String, val exitCode: Int? = null) :
        WdkError("IPC Error: $message") {
        /** Converts the error that kept a worklet from starting or ended its session. */
        internal constructor(error: Throwable) : this(
            code = (error as? WorkerError)?.code,
            message = error.message ?: error.toString(),
            exitCode = (error as? WorkerError)?.exitCode
        )
    }

    /**
     * The worklet did not answer within the deadline of the call. Only that call ended: the
     * worklet was told to stop handling it, and keeps running.
     */
    class Timeout : WdkError("Timeout: the worklet did not answer within the deadline of the call")

    class RpcError(val code: String, override val message: String) : WdkError("RPC Error [$code]: $message")
    class InvalidResponse(message: String) : WdkError("Invalid Response: $message")
}
