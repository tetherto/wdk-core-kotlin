package to.tether.wdk.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import to.holepunch.bare.rpc.RemoteException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Kotlin client for WDK operations.
 *
 * Sends each call to the worklet as a bare-rpc command and returns its answer. Concurrent calls
 * are supported: bare-rpc matches each answer to its request.
 *
 * The worklet starts with the first call made on the instance. If it cannot start, that call
 * throws and the next call tries again.
 *
 * If the worklet dies or its session fails, the calls in flight and the wallet changes that wait
 * for their turn throw [WdkError.WorkletStopped], and the next call starts a new worklet. A new
 * worklet has no wallet: call [initializeWDK] again.
 *
 * An app that is done with the core calls [shutdown]: nothing else stops the worklet of an
 * instance that is no longer referenced.
 *
 * @param start Starts a worklet and returns its session. It runs once per worklet: on the first
 *   call, and again on the first call after a worklet stopped. If it throws, that call throws
 *   [WdkError.WorkletStopped] and the next call runs it again.
 */
class WdkCore(start: WdkWorkletStart) {
    /**
     * The commands of the worklet, by their bare-rpc id.
     *
     * @property changesWallet Whether the command changes the wallet the worklet holds. Such
     *   commands are sent one after another; the others are sent as they come.
     */
    private enum class Command(val id: ULong, val changesWallet: Boolean = false) {
        WORKLET_START(1u),
        DISPOSE(2u, changesWallet = true),
        CALL_METHOD(3u),
        GENERATE_ENTROPY_AND_ENCRYPT(4u),
        GET_MNEMONIC_FROM_ENTROPY(5u),
        INITIALIZE_WDK(6u, changesWallet = true),
        GET_SEED_AND_ENTROPY_FROM_MNEMONIC(7u),
        REGISTER_WALLET(8u, changesWallet = true),
        REGISTER_PROTOCOL(9u, changesWallet = true),
        RESET_WDK_WALLETS(10u, changesWallet = true),
        CALL_MODULE(11u),

        /** Sent by the worklet, as an event. */
        MODULE_EVENT(12u)
    }

    private val events = MutableSharedFlow<WdkModuleEvent>(
        extraBufferCapacity = MODULE_EVENT_BUFFER_SIZE,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    private val worklet = CurrentWorklet(start) {
        onEvent(Command.MODULE_EVENT.id) { event ->
            // An event the core cannot read is dropped: an error thrown here would end the
            // session.
            moduleEvent(event.data)?.let { events.emit(it) }
        }
    }

    // -- Core RPC call --

    /**
     * Sends a request to [starting], the worklet the call was made on, and returns the bytes of
     * the answer.
     * A failed start is not kept: the callers that were waiting for it receive its error, and
     * the next call starts a new one.
     * The deadline counts from the moment the request is sent: the start of the worklet has its
     * own.
     */
    private suspend fun request(command: Command, data: ByteArray, timeout: Duration?, starting: Starting): ByteArray {
        val session = try {
            starting.await()
        } catch (e: Exception) {
            // A cancellation is the caller's own only if the caller is cancelled.
            currentCoroutineContext().ensureActive()
            worklet.forget(starting)
            throw WdkError.WorkletStopped(e)
        }

        val answer = try {
            // A deadline that passes cancels the request as any cancellation does, and bare-rpc
            // tells the worklet to stop handling it. A deadline that is zero or negative has
            // already passed: the call times out at once.
            if (timeout == null) session.rpc.request(command.id, data)
            else withTimeoutOrNull(timeout) { session.rpc.request(command.id, data) }
        } catch (e: RemoteException) {
            throw workletError(e)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            // Any other error is the one that ended the session. The worklet is forgotten here
            // too, not only when the end of its session is noticed, so that the call made right
            // after this one already gets a new worklet.
            worklet.forget(starting)
            throw WdkError.WorkletStopped(e)
        }

        // Only this request ended: the worklet keeps running.
        return answer ?: throw WdkError.Timeout()
    }

    /**
     * Sends a request that changes the wallet, once the answers of the ones made before it on
     * this instance have arrived. Two of them sent at the same time would be handled by the
     * worklet at the same time, with a wallet in a state nobody knows.
     * If the worklet stops while the request waits for its turn, it throws
     * [WdkError.WorkletStopped] and is not sent to a new worklet.
     */
    private suspend fun requestInOrder(command: Command, data: ByteArray): ByteArray {
        val queued = worklet.queue { starting -> request(command, data, timeout = null, starting) }

        return try {
            queued.await()
        } catch (e: CancellationException) {
            queued.cancel()
            throw e
        }
    }

    /**
     * Sends a command to the worklet and awaits its answer.
     * Multiple concurrent calls are supported: each gets its own answer.
     *
     * @param timeout The time to wait for the answer of a command that does not change the
     *   wallet. Null waits without a deadline.
     */
    private suspend fun call(command: Command, params: JSONObject, timeout: Duration? = null): JSONObject {
        val data = params.toString().toByteArray(Charsets.UTF_8)

        val response =
            if (command.changesWallet) requestInOrder(command, data)
            else request(command, data, timeout, worklet.current())

        return try {
            JSONObject(String(response, Charsets.UTF_8))
        } catch (_: JSONException) {
            throw WdkError.InvalidResponse("Missing result in response")
        }
    }

    /**
     * Converts the error the worklet rejected a request with. Its message is the JSON of a
     * structured error. A rejection of the RPC layer itself, for example of an unknown command,
     * keeps the code and the text of that layer.
     */
    private fun workletError(error: RemoteException): WdkError.Worklet {
        val text = error.message.orEmpty()
        val structured = try { JSONObject(text) } catch (_: JSONException) { null }
        val code = structured?.opt("code") as? String
        val name = structured?.opt("name") as? String
        val message = structured?.opt("message") as? String
        if (structured == null || code == null || name == null || message == null) {
            return WdkError.Worklet(WdkError.Code(error.code), DEFAULT_ERROR_NAME, text)
        }

        val properties = structured.optJSONObject("details") ?: JSONObject()
        val details = properties.keys().asSequence().mapNotNull { key ->
            when (val value = properties.get(key)) {
                is String -> key to WdkError.Detail.Text(value)
                is Boolean -> key to WdkError.Detail.Bool(value)
                is Number -> key to WdkError.Detail.Number(value.toDouble())
                else -> null
            }
        }.toMap()

        return WdkError.Worklet(WdkError.Code(code), name, message, details)
    }

    /** Reads an event of a module, or returns null if it is not one the core can read. */
    private fun moduleEvent(data: ByteArray): WdkModuleEvent? {
        val json = try { JSONObject(String(data, Charsets.UTF_8)) } catch (_: JSONException) { return null }
        val module = json.opt("module") as? String ?: return null
        val event = json.opt("event") as? String ?: return null

        return WdkModuleEvent(module, event, json.opt("payload") as? String)
    }

    /** Reads the result of a method, which the worklet sends as JSON text. */
    private fun methodResult(response: JSONObject, call: String): Any {
        val resultJson = response.opt("result") as? String
            ?: throw WdkError.InvalidResponse("Invalid $call response")
        return try {
            JSONTokener(resultJson).nextValue()
        } catch (_: JSONException) {
            throw WdkError.InvalidResponse("Invalid $call response")
        }
    }

    // -- Public API --

    /**
     * Starts the worklet. This happens by itself on first use; call it to have the worklet
     * running before other operations.
     *
     * @throws WdkError.Timeout If the worklet does not answer within [DEFAULT_READ_TIMEOUT].
     */
    @Suppress("unused")
    suspend fun workletStart() {
        call(Command.WORKLET_START, JSONObject(), DEFAULT_READ_TIMEOUT)
    }

    /**
     * Stops the worklet and waits for it to end.
     *
     * The calls that wait for an answer throw [WdkError.WorkletStopped]. The instance stays
     * usable: the next call starts a new worklet, which has no wallet.
     * To lock or switch a wallet, [dispose] is enough and keeps the worklet running.
     *
     * @return The exit code of the worklet, or null if none was running or it reported none.
     */
    @Suppress("unused")
    suspend fun shutdown(): Int? = worklet.stop()

    /**
     * Generates entropy and encrypts it, for a new wallet.
     *
     * @param wordCount The number of words of the mnemonic: 12 or 24.
     * @throws WdkError.Timeout If the worklet does not answer within [DEFAULT_READ_TIMEOUT].
     */
    @Suppress("unused")
    suspend fun generateEntropyAndEncrypt(wordCount: Int): EntropyResult {
        val result = call(Command.GENERATE_ENTROPY_AND_ENCRYPT, JSONObject().apply {
            put("wordCount", wordCount)
        }, DEFAULT_READ_TIMEOUT)

        return EntropyResult(
            encryptionKey = result.optString("encryptionKey")
                .takeIf { it.isNotEmpty() } ?: throw WdkError.InvalidResponse("Invalid generateEntropyAndEncrypt response"),
            encryptedSeedBuffer = result.optString("encryptedSeedBuffer")
                .takeIf { it.isNotEmpty() } ?: throw WdkError.InvalidResponse("Invalid generateEntropyAndEncrypt response"),
            encryptedEntropyBuffer = result.optString("encryptedEntropyBuffer")
                .takeIf { it.isNotEmpty() } ?: throw WdkError.InvalidResponse("Invalid generateEntropyAndEncrypt response")
        )
    }

    /**
     * Decrypts entropy and returns its mnemonic.
     *
     * @throws WdkError.Timeout If the worklet does not answer within [DEFAULT_READ_TIMEOUT].
     */
    @Suppress("unused")
    suspend fun getMnemonicFromEntropy(encryptedEntropy: String, encryptionKey: String): String {
        val result = call(Command.GET_MNEMONIC_FROM_ENTROPY, JSONObject().apply {
            put("encryptedEntropy", encryptedEntropy)
            put("encryptionKey", encryptionKey)
        }, DEFAULT_READ_TIMEOUT)

        return result.optString("mnemonic")
            .takeIf { it.isNotEmpty() } ?: throw WdkError.InvalidResponse("Invalid getMnemonicFromEntropy response")
    }

    /**
     * Derives the encrypted seed and entropy of a mnemonic, for an imported wallet.
     *
     * @throws WdkError.Timeout If the worklet does not answer within [DEFAULT_READ_TIMEOUT].
     */
    @Suppress("unused")
    suspend fun getSeedAndEntropyFromMnemonic(mnemonic: String): SeedAndEntropyResult {
        val result = call(Command.GET_SEED_AND_ENTROPY_FROM_MNEMONIC, JSONObject().apply {
            put("mnemonic", mnemonic)
        }, DEFAULT_READ_TIMEOUT)

        return SeedAndEntropyResult(
            encryptionKey = result.optString("encryptionKey")
                .takeIf { it.isNotEmpty() } ?: throw WdkError.InvalidResponse("Invalid getSeedAndEntropyFromMnemonic response"),
            encryptedSeedBuffer = result.optString("encryptedSeedBuffer")
                .takeIf { it.isNotEmpty() } ?: throw WdkError.InvalidResponse("Invalid getSeedAndEntropyFromMnemonic response"),
            encryptedEntropyBuffer = result.optString("encryptedEntropyBuffer")
                .takeIf { it.isNotEmpty() } ?: throw WdkError.InvalidResponse("Invalid getSeedAndEntropyFromMnemonic response")
        )
    }

    @Suppress("unused")
    suspend fun initializeWDK(encryptionKey: String, encryptedSeed: String, config: String) {
        call(Command.INITIALIZE_WDK, JSONObject().apply {
            put("encryptionKey", encryptionKey)
            put("encryptedSeed", encryptedSeed)
            put("config", config)
        })
    }

    /**
     * Calls a method of the wallet account of a network.
     *
     * @param methodName The method of the account.
     * @param network The network name of the configuration.
     * @param accountIndex The index of the account.
     * @param args The arguments, as a JSON string.
     * @param options The options, as a JSON string.
     * @param timeout The time to wait for the answer. Null waits without a deadline, which is
     *   the default because the method can be one that moves funds. A value that is zero or
     *   negative times out at once.
     * @return The result, parsed from the JSON the worklet answers with.
     * @throws WdkError.Timeout If the worklet does not answer within [timeout]. The worklet is
     *   told to stop handling the call, but a method that already started may still finish:
     *   after a send that timed out, check the account before sending again.
     */
    @Suppress("unused")
    suspend fun callMethod(
        methodName: String,
        network: String,
        accountIndex: Int = 0,
        args: String? = null,
        options: String? = null,
        timeout: Duration? = null
    ): Any {
        val params = JSONObject().apply {
            put("methodName", methodName)
            put("network", network)
            put("accountIndex", accountIndex)
            if (args != null) put("args", args)
            if (options != null) put("options", options)
        }

        val result = call(Command.CALL_METHOD, params, timeout)

        return methodResult(result, "callMethod")
    }

    /**
     * Returns the address of an account.
     *
     * @param timeout The time to wait for the answer. Null waits without a deadline. A value
     *   that is zero or negative times out at once.
     * @throws WdkError.Timeout If the worklet does not answer within [timeout].
     */
    @Suppress("unused")
    suspend fun getAddress(
        network: String,
        accountIndex: Int = 0,
        timeout: Duration? = DEFAULT_READ_TIMEOUT
    ): String {
        val result = callMethod(
            methodName = "getAddress",
            network = network,
            accountIndex = accountIndex,
            timeout = timeout
        )

        return result as? String
            ?: throw WdkError.InvalidResponse("Invalid address format")
    }

    /**
     * Returns the balance of an account.
     *
     * @param timeout The time to wait for the answer. Null waits without a deadline. A value
     *   that is zero or negative times out at once.
     * @throws WdkError.Timeout If the worklet does not answer within [timeout].
     */
    @Suppress("unused")
    suspend fun getBalance(
        network: String,
        accountIndex: Int = 0,
        timeout: Duration? = DEFAULT_READ_TIMEOUT
    ): String {
        val result = callMethod(
            methodName = "getBalance",
            network = network,
            accountIndex = accountIndex,
            timeout = timeout
        )

        return result as? String
            ?: throw WdkError.InvalidResponse("Invalid balance format")
    }

    // -- Modules --

    /**
     * Calls a method of a module hosted in the worklet.
     *
     * @param methodName The method of the module.
     * @param module The module name of the configuration, for example `"addressBook"`.
     * @param args The arguments, as a JSON array string. A value that is not an array is passed
     *   as the only argument.
     * @param timeout The time to wait for the answer. Null waits without a deadline. A value
     *   that is zero or negative times out at once.
     * @return The result, parsed from the JSON the worklet answers with. Binary values arrive
     *   as hex strings.
     * @throws WdkError.Worklet With the code `BAD_REQUEST` if the module is not bundled or not
     *   initialized or has no such method, `METHOD_NOT_ALLOWED` for a method outside the allowed
     *   list, `WDK_MANAGER_INIT` if the module failed to start, `MODULE_ERROR` if the method
     *   throws.
     * @throws WdkError.Timeout If the worklet does not answer within [timeout].
     */
    @Suppress("unused")
    suspend fun callModule(
        methodName: String,
        module: String,
        args: String? = null,
        timeout: Duration? = null
    ): Any {
        val params = JSONObject().apply {
            put("module", module)
            put("method", methodName)
            if (args != null) put("args", args)
        }

        val result = call(Command.CALL_MODULE, params, timeout)

        return methodResult(result, "callModule")
    }

    /**
     * The events the modules send.
     *
     * A collector receives the events sent while it collects, also after the worklet was
     * replaced. A collector that falls behind keeps the newest [MODULE_EVENT_BUFFER_SIZE] events
     * and loses older ones. The flow never completes: cancel its collection to stop.
     *
     * @param module The module to listen to. With null, every module.
     */
    @Suppress("unused")
    fun moduleEvents(module: String? = null): Flow<WdkModuleEvent> =
        if (module == null) events.asSharedFlow() else events.filter { it.module == module }

    @Suppress("unused")
    suspend fun registerWallet(config: String): List<String> {
        val result = call(Command.REGISTER_WALLET, JSONObject().apply {
            put("config", config)
        })

        val blockchainsString = result.optString("blockchains")
            .takeIf { it.isNotEmpty() } ?: throw WdkError.InvalidResponse("Invalid registerWallet response")

        return try {
            val blockchainsArray = JSONArray(blockchainsString)
            (0 until blockchainsArray.length()).map { blockchainsArray.getString(it) }
        } catch (_: JSONException) {
            throw WdkError.InvalidResponse("Invalid blockchains format")
        }
    }

    @Suppress("unused")
    suspend fun registerProtocol(config: String) {
        call(Command.REGISTER_PROTOCOL, JSONObject().apply {
            put("config", config)
        })
    }

    /**
     * Disposes the wallets of some networks and registers them again with a new configuration,
     * on an already initialized WDK instance. The seed, the other wallets and the modules are
     * kept.
     *
     * @param config WDK configuration JSON string, holding only the networks to reset.
     */
    @Suppress("unused")
    suspend fun resetWallets(config: String) {
        call(Command.RESET_WDK_WALLETS, JSONObject().apply {
            put("config", config)
        })
    }

    /**
     * Disposes and unregisters wallets, erasing sensitive data from memory.
     *
     * The worklet keeps running, ready for [initializeWDK]; [shutdown] stops it.
     *
     * @param blockchains The blockchains to dispose. When null or empty (the default), the seed
     *   and every registered wallet are wiped. When a list is supplied, only those wallets are
     *   unregistered.
     */
    @Suppress("unused")
    suspend fun dispose(blockchains: List<String>? = null) {
        call(Command.DISPOSE, JSONObject().apply {
            if (!blockchains.isNullOrEmpty()) {
                put("blockchains", JSONArray(blockchains))
            }
        })
    }

    companion object {
        /**
         * The time a read call waits for its answer unless the call says otherwise.
         * The calls that change the wallet have no deadline, and neither has [callMethod] unless
         * it is given one: a method can move funds, and then it is safer to wait, or to cancel
         * and check the account, than to report a failure that may not be one.
         */
        val DEFAULT_READ_TIMEOUT: Duration = 30.seconds

        /** The number of events a collector of [moduleEvents] keeps while it falls behind. */
        const val MODULE_EVENT_BUFFER_SIZE = 256

        /** The name reported for an error the worklet sent without its description. */
        private const val DEFAULT_ERROR_NAME = "Error"
    }
}
