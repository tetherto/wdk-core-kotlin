package to.tether.wdk.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import to.holepunch.bare.rpc.RemoteException

/**
 * Kotlin client for WDK operations.
 *
 * Sends each call to the worklet as a bare-rpc command and returns its answer. Concurrent calls
 * are supported: bare-rpc matches each answer to its request.
 *
 * The worklet starts with the first call made on the instance. If it cannot start, that call
 * throws and the next call tries again. An app that is done with the core calls [shutdown]:
 * nothing else stops the worklet of an instance that is no longer referenced.
 *
 * @param start Starts a worklet and returns its session. It runs once per worklet: on the first
 *   call, and again on the first call after [shutdown].
 */
class WdkCore(private val start: WdkWorkletStart) {
    /** The commands of the worklet, by their bare-rpc id. */
    private enum class Command(val id: ULong) {
        WORKLET_START(1u),
        DISPOSE(2u),
        CALL_METHOD(3u),
        GENERATE_ENTROPY_AND_ENCRYPT(4u),
        GET_MNEMONIC_FROM_ENTROPY(5u),
        INITIALIZE_WDK(6u),
        GET_SEED_AND_ENTROPY_FROM_MNEMONIC(7u),
        REGISTER_WALLET(8u),
        REGISTER_PROTOCOL(9u)
    }

    // Held while a worklet starts, so that calls that race on the first call get the same one.
    private val sessionLock = Mutex()
    private var session: WdkSession? = null

    /** Returns the session of the worklet in use, starting a worklet if there is none. */
    private suspend fun currentSession(): WdkSession = sessionLock.withLock {
        session ?: try {
            start {}
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A failed start is not kept: the next call starts a new one.
            throw WdkError.IpcError(e.message ?: e.toString())
        }.also { session = it }
    }

    // -- Core RPC call --

    /**
     * Sends a command to the worklet and awaits its answer.
     * Multiple concurrent calls are supported: each gets its own answer.
     */
    private suspend fun call(command: Command, params: JSONObject): JSONObject {
        val session = currentSession()

        val response = try {
            session.rpc.request(command.id, params.toString().toByteArray(Charsets.UTF_8))
        } catch (e: CancellationException) {
            throw e
        } catch (e: RemoteException) {
            throw rpcError(e)
        } catch (e: Exception) {
            // Any other error is the one that ended the session.
            throw WdkError.IpcError(e.message ?: e.toString())
        }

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
    private fun rpcError(error: RemoteException): WdkError.RpcError {
        val text = error.message.orEmpty()
        val structured = try { JSONObject(text) } catch (_: JSONException) { null }
        return if (structured != null && structured.has("code")) {
            WdkError.RpcError(code = structured.getString("code"), message = structured.optString("message"))
        } else {
            WdkError.RpcError(code = error.code, message = text)
        }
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

    @Suppress("unused")
    suspend fun workletStart() {
        call(Command.WORKLET_START, JSONObject())
    }

    /**
     * Stops the worklet and waits for it to end.
     *
     * The instance stays usable: the next call starts a new worklet, which has no wallet.
     * To lock or switch a wallet, [dispose] is enough and keeps the worklet running.
     *
     * @return The exit code of the worklet, or null if none was running or it reported none.
     */
    @Suppress("unused")
    suspend fun shutdown(): Int? = sessionLock.withLock {
        session.also { session = null }?.ipc?.terminate()
    }

    @Suppress("unused")
    suspend fun generateEntropyAndEncrypt(wordCount: Int): EntropyResult {
        val result = call(Command.GENERATE_ENTROPY_AND_ENCRYPT, JSONObject().apply {
            put("wordCount", wordCount)
        })

        return EntropyResult(
            encryptionKey = result.optString("encryptionKey")
                .takeIf { it.isNotEmpty() } ?: throw WdkError.InvalidResponse("Invalid generateEntropyAndEncrypt response"),
            encryptedSeedBuffer = result.optString("encryptedSeedBuffer")
                .takeIf { it.isNotEmpty() } ?: throw WdkError.InvalidResponse("Invalid generateEntropyAndEncrypt response"),
            encryptedEntropyBuffer = result.optString("encryptedEntropyBuffer")
                .takeIf { it.isNotEmpty() } ?: throw WdkError.InvalidResponse("Invalid generateEntropyAndEncrypt response")
        )
    }

    @Suppress("unused")
    suspend fun getMnemonicFromEntropy(encryptedEntropy: String, encryptionKey: String): String {
        val result = call(Command.GET_MNEMONIC_FROM_ENTROPY, JSONObject().apply {
            put("encryptedEntropy", encryptedEntropy)
            put("encryptionKey", encryptionKey)
        })

        return result.optString("mnemonic")
            .takeIf { it.isNotEmpty() } ?: throw WdkError.InvalidResponse("Invalid getMnemonicFromEntropy response")
    }

    @Suppress("unused")
    suspend fun getSeedAndEntropyFromMnemonic(mnemonic: String): SeedAndEntropyResult {
        val result = call(Command.GET_SEED_AND_ENTROPY_FROM_MNEMONIC, JSONObject().apply {
            put("mnemonic", mnemonic)
        })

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

    @Suppress("unused")
    suspend fun callMethod(
        methodName: String,
        network: String,
        accountIndex: Int = 0,
        args: String? = null,
        options: String? = null
    ): Any {
        val params = JSONObject().apply {
            put("methodName", methodName)
            put("network", network)
            put("accountIndex", accountIndex)
            if (args != null) put("args", args)
            if (options != null) put("options", options)
        }

        val result = call(Command.CALL_METHOD, params)

        return methodResult(result, "callMethod")
    }

    @Suppress("unused")
    suspend fun getAddress(network: String, accountIndex: Int = 0): String {
        val result = callMethod(
            methodName = "getAddress",
            network = network,
            accountIndex = accountIndex
        )

        return result as? String
            ?: throw WdkError.InvalidResponse("Invalid address format")
    }

    @Suppress("unused")
    suspend fun getBalance(network: String, accountIndex: Int = 0): String {
        val result = callMethod(
            methodName = "getBalance",
            network = network,
            accountIndex = accountIndex
        )

        return result as? String
            ?: throw WdkError.InvalidResponse("Invalid balance format")
    }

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
}
