package to.tether.wdk.core

import to.holepunch.bare.stow.host.WorkerError

/** What a call on [WdkCore] throws, next to a `CancellationException`. */
sealed class WdkError(message: String) : Exception(message) {
    /**
     * The worklet answered the call with an error.
     *
     * @property code Which kind of call failed.
     * @property name The name of the thrown error, for example `"TransactionError"`.
     * @property message The message of the thrown error.
     * @property details The simple properties of the thrown error.
     */
    class Worklet(
        val code: Code,
        val name: String,
        override val message: String,
        val details: Map<String, Detail> = emptyMap()
    ) : WdkError(message) {
        /**
         * The reason a wallet error carries, for example `"INSUFFICIENT_BALANCE"`: the string in
         * `details["reason"]`.
         */
        val reason: String? get() = (details["reason"] as? Detail.Text)?.value
    }

    /** The code of a worklet error. More codes can appear in later worklets. */
    @JvmInline
    value class Code(val value: String) {
        companion object {
            /** An unexpected failure in the worklet's own code. */
            val INTERNAL_ERROR = Code("INTERNAL_ERROR")

            /** The WDK is not initialized, or it failed to initialize. */
            val WDK_MANAGER_INIT = Code("WDK_MANAGER_INIT")

            /** The request is missing or not valid. */
            val BAD_REQUEST = Code("BAD_REQUEST")

            /** The method is not in the list of allowed methods. */
            val METHOD_NOT_ALLOWED = Code("METHOD_NOT_ALLOWED")

            /** The seed or the entropy could not be decrypted with the given key. */
            val DECRYPTION_FAILED = Code("DECRYPTION_FAILED")

            /** A wallet threw. */
            val WALLET_ERROR = Code("WALLET_ERROR")

            /** A protocol threw. */
            val PROTOCOL_ERROR = Code("PROTOCOL_ERROR")

            /** A module threw. */
            val MODULE_ERROR = Code("MODULE_ERROR")
        }
    }

    /** A simple property of an error. */
    sealed interface Detail {
        data class Text(val value: String) : Detail
        data class Number(val value: Double) : Detail
        data class Bool(val value: Boolean) : Detail
    }

    /**
     * The worklet did not answer within the deadline of the call. Only that call ended: the
     * worklet was told to stop handling it, and keeps running.
     */
    class Timeout : WdkError("Timeout: the worklet did not answer within the deadline of the call")

    /**
     * The worklet is not running: it could not start, it died, or it was shut down while the
     * call was waiting.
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

    /** The worklet answered with something the core cannot read. */
    class InvalidResponse(message: String) : WdkError("Invalid Response: $message")
}
