package to.tether.wdk.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import to.tether.wdk.core.FakeWorklet.Behaviour
import to.tether.wdk.core.FakeWorklet.Request
import kotlin.time.Duration.Companion.seconds

class WdkCoreTest {
    private fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        withTimeout(10.seconds) { block() }
    }

    /** Runs [call] and returns the error it throws. */
    private inline fun <reified E : Throwable> CoroutineScope.failure(crossinline call: suspend () -> Unit): E =
        assertThrows(E::class.java) { runBlocking(coroutineContext) { call() } }

    /** The value of a JSON document as maps and lists, which compare by content. */
    private fun plain(json: Any?): Any? = when (json) {
        is JSONObject -> json.keys().asSequence().associateWith { plain(json.get(it)) }
        is JSONArray -> List(json.length()) { plain(json.get(it)) }
        else -> json
    }

    private fun assertJsonEquals(expected: String, actual: String) =
        assertEquals(plain(JSONObject(expected)), plain(JSONObject(actual)))

    /** Asserts that the fake received one request, for [command] with [params]. */
    private fun assertOneRequest(worklet: FakeWorklet, command: ULong, params: String) {
        val requests = worklet.requests

        assertEquals(listOf(command), requests.map(Request::command))
        assertJsonEquals(params, requests.single().params)
    }

    // -- Commands --

    @Test
    fun workletStart_sendsItsCommand() = test {
        val worklet = FakeWorklet()
        val core = WdkCore(worklet.start)

        core.workletStart()

        assertOneRequest(worklet, WORKLET_START, "{}")
    }

    @Test
    fun generateEntropyAndEncrypt_returnsTheSecretsOfTheAnswer() = test {
        val worklet = FakeWorklet(Behaviour.Answers(mapOf(GENERATE_ENTROPY_AND_ENCRYPT to SECRETS_REPLY)))
        val core = WdkCore(worklet.start)

        val result = core.generateEntropyAndEncrypt(wordCount = 12)

        assertOneRequest(worklet, GENERATE_ENTROPY_AND_ENCRYPT, """{"wordCount":12}""")
        assertEquals(EntropyResult("a2V5", "c2VlZA==", "ZW50cm9weQ=="), result)
    }

    @Test
    fun getMnemonicFromEntropy_returnsTheMnemonicOfTheAnswer() = test {
        val worklet = FakeWorklet(Behaviour.Answers(mapOf(GET_MNEMONIC_FROM_ENTROPY to """{"mnemonic":"$MNEMONIC"}""")))
        val core = WdkCore(worklet.start)

        val mnemonic = core.getMnemonicFromEntropy(encryptedEntropy = "ZW50cm9weQ==", encryptionKey = "a2V5")

        assertOneRequest(
            worklet, GET_MNEMONIC_FROM_ENTROPY, """{"encryptedEntropy":"ZW50cm9weQ==","encryptionKey":"a2V5"}"""
        )
        assertEquals(MNEMONIC, mnemonic)
    }

    @Test
    fun getSeedAndEntropyFromMnemonic_returnsTheSecretsOfTheAnswer() = test {
        val worklet = FakeWorklet(Behaviour.Answers(mapOf(GET_SEED_AND_ENTROPY_FROM_MNEMONIC to SECRETS_REPLY)))
        val core = WdkCore(worklet.start)

        val result = core.getSeedAndEntropyFromMnemonic(MNEMONIC)

        assertOneRequest(worklet, GET_SEED_AND_ENTROPY_FROM_MNEMONIC, """{"mnemonic":"$MNEMONIC"}""")
        assertEquals(SeedAndEntropyResult("a2V5", "c2VlZA==", "ZW50cm9weQ=="), result)
    }

    @Test
    fun initializeWDK_sendsTheKeyTheSeedAndTheConfig() = test {
        val worklet = FakeWorklet()
        val core = WdkCore(worklet.start)

        core.initializeWDK(encryptionKey = "a2V5", encryptedSeed = "c2VlZA==", config = CONFIG)

        assertOneRequest(
            worklet,
            INITIALIZE_WDK,
            JSONObject().put("encryptionKey", "a2V5").put("encryptedSeed", "c2VlZA==").put("config", CONFIG).toString()
        )
    }

    @Test
    fun callMethod_returnsTheResultParsedFromItsJsonText() = test {
        val worklet = FakeWorklet(Behaviour.Answers(mapOf(CALL_METHOD to """{"result":"{\"hash\":\"0xabc\",\"fee\":21000}"}""")))
        val core = WdkCore(worklet.start)

        val result = core.callMethod(
            methodName = "sendTransaction",
            network = "sepolia",
            accountIndex = 1,
            args = """[{"to":"0x1","value":"1"}]""",
            options = """{"speed":"fast"}"""
        )

        assertOneRequest(
            worklet,
            CALL_METHOD,
            JSONObject()
                .put("methodName", "sendTransaction")
                .put("network", "sepolia")
                .put("accountIndex", 1)
                .put("args", """[{"to":"0x1","value":"1"}]""")
                .put("options", """{"speed":"fast"}""")
                .toString()
        )
        assertJsonEquals("""{"hash":"0xabc","fee":21000}""", result.toString())
    }

    @Test
    fun callMethod_withoutArgsAndOptions_leavesThemOut() = test {
        val worklet = FakeWorklet(Behaviour.Answers(mapOf(CALL_METHOD to PONG_REPLY)))
        val core = WdkCore(worklet.start)

        val result = core.callMethod(methodName = "ping", network = "sepolia")

        assertOneRequest(worklet, CALL_METHOD, """{"methodName":"ping","network":"sepolia","accountIndex":0}""")
        assertEquals("pong", result)
    }

    @Test
    fun getAddress_returnsTheAddressOfTheAnswer() = test {
        val worklet = FakeWorklet(Behaviour.Answers(mapOf(CALL_METHOD to """{"result":"\"$ADDRESS\""}""")))
        val core = WdkCore(worklet.start)

        val address = core.getAddress(network = "sepolia", accountIndex = 2)

        assertOneRequest(worklet, CALL_METHOD, """{"methodName":"getAddress","network":"sepolia","accountIndex":2}""")
        assertEquals(ADDRESS, address)
    }

    @Test
    fun getBalance_returnsTheBalanceOfTheAnswer() = test {
        val worklet = FakeWorklet(Behaviour.Answers(mapOf(CALL_METHOD to """{"result":"\"1000000000000000000\""}""")))
        val core = WdkCore(worklet.start)

        val balance = core.getBalance(network = "sepolia")

        assertOneRequest(worklet, CALL_METHOD, """{"methodName":"getBalance","network":"sepolia","accountIndex":0}""")
        assertEquals("1000000000000000000", balance)
    }

    @Test
    fun registerWallet_returnsTheBlockchainsOfTheAnswer() = test {
        val worklet = FakeWorklet(Behaviour.Answers(mapOf(REGISTER_WALLET to """{"blockchains":"[\"polygon\",\"bitcoin\"]"}""")))
        val core = WdkCore(worklet.start)

        val blockchains = core.registerWallet(CONFIG)

        assertOneRequest(worklet, REGISTER_WALLET, JSONObject().put("config", CONFIG).toString())
        assertEquals(listOf("polygon", "bitcoin"), blockchains)
    }

    @Test
    fun registerProtocol_sendsTheConfig() = test {
        val worklet = FakeWorklet()
        val core = WdkCore(worklet.start)

        core.registerProtocol(CONFIG)

        assertOneRequest(worklet, REGISTER_PROTOCOL, JSONObject().put("config", CONFIG).toString())
    }

    @Test
    fun dispose_withoutBlockchains_sendsNoList() = test {
        val worklet = FakeWorklet()
        val core = WdkCore(worklet.start)

        core.dispose()

        assertOneRequest(worklet, DISPOSE, "{}")
    }

    @Test
    fun dispose_withBlockchains_sendsThem() = test {
        val worklet = FakeWorklet()
        val core = WdkCore(worklet.start)

        core.dispose(listOf("polygon", "bitcoin"))

        assertOneRequest(worklet, DISPOSE, JSONObject().put("blockchains", JSONArray(listOf("polygon", "bitcoin"))).toString())
    }

    // -- Answers the core cannot use --

    @Test
    fun anAnswerWithoutItsFields_throwsInvalidResponse() = test {
        val core = WdkCore(FakeWorklet().start)

        val error = failure<WdkError.InvalidResponse> { core.generateEntropyAndEncrypt(wordCount = 12) }

        assertEquals("Invalid Response: Invalid generateEntropyAndEncrypt response", error.message)
    }

    @Test
    fun anAnswerThatIsNotJson_throwsInvalidResponse() = test {
        val core = WdkCore(FakeWorklet(Behaviour.Answers(mapOf(WORKLET_START to "not json"))).start)

        val error = failure<WdkError.InvalidResponse> { core.workletStart() }

        assertEquals("Invalid Response: Missing result in response", error.message)
    }

    @Test
    fun aMethodResultThatIsNotAString_throwsInvalidResponse() = test {
        val core = WdkCore(FakeWorklet(Behaviour.Answers(mapOf(CALL_METHOD to """{"result":7}"""))).start)

        val error = failure<WdkError.InvalidResponse> { core.callMethod(methodName = "ping", network = "sepolia") }

        assertEquals("Invalid Response: Invalid callMethod response", error.message)
    }

    // -- Errors of the worklet --

    @Test
    fun aStructuredRejection_throwsItsCodeAndMessage() = test {
        val rejection = """{"code":"WALLET_ERROR","name":"Error","message":"No wallet registered for blockchain: solana."}"""
        val core = WdkCore(FakeWorklet(Behaviour.Rejects(rejection, code = "")).start)

        val error = failure<WdkError.RpcError> { core.getAddress(network = "solana") }

        assertEquals("WALLET_ERROR", error.code)
        assertEquals("No wallet registered for blockchain: solana.", error.message)
    }

    @Test
    fun aRejectionWithoutStructure_keepsTheCodeAndTheTextOfTheRpcLayer() = test {
        val core = WdkCore(FakeWorklet(Behaviour.Rejects("Unknown command 3", code = "UNKNOWN_COMMAND")).start)

        val error = failure<WdkError.RpcError> { core.getAddress(network = "sepolia") }

        assertEquals("UNKNOWN_COMMAND", error.code)
        assertEquals("Unknown command 3", error.message)
    }

    // -- Lifecycle --

    @Test
    fun concurrentFirstCalls_startOneWorklet() = test {
        val worklet = FakeWorklet()
        val core = WdkCore(worklet.start)

        List(CONCURRENT_CALLS) { async { core.workletStart() } }.awaitAll()

        assertEquals(1, worklet.starts)
        assertEquals(List(CONCURRENT_CALLS) { WORKLET_START }, worklet.requests.map(Request::command))
    }

    @Test
    fun aFailedStart_throws_andTheNextCallStartsAgain() = test {
        val worklet = FakeWorklet().apply { failingStarts = 1 }
        val core = WdkCore(worklet.start)

        val error = failure<WdkError.IpcError> { core.workletStart() }
        core.workletStart()

        assertEquals("IPC Error: ${FakeWorklet.START_FAILURE}", error.message)
        assertEquals(1, worklet.starts)
        assertOneRequest(worklet, WORKLET_START, "{}")
    }

    @Test
    fun aMalformedFrame_failsTheCallAndTheCallsAfterIt() = test {
        val core = WdkCore(FakeWorklet(Behaviour.SendsMalformedFrames).start)

        val first = failure<WdkError.IpcError> { core.workletStart() }
        val second = failure<WdkError.IpcError> { core.workletStart() }

        // The text is the one bare-rpc-kotlin fails the session with for a frame without a type.
        assertEquals("IPC Error: uint needs 1 byte, 0 remain", first.message)
        assertEquals("IPC Error: uint needs 1 byte, 0 remain", second.message)
    }

    @Test
    fun shutdown_returnsTheExitCode_andTheNextCallStartsANewWorklet() = test {
        val worklet = FakeWorklet()
        val core = WdkCore(worklet.start)
        core.workletStart()

        val exitCode = core.shutdown()
        core.workletStart()

        assertEquals(FakeWorklet.EXIT_CODE_WHEN_STOPPED, exitCode)
        assertEquals(2, worklet.starts)
    }

    @Test
    fun shutdown_withoutAWorklet_returnsNull() = test {
        val worklet = FakeWorklet()
        val core = WdkCore(worklet.start)

        val exitCode = core.shutdown()

        assertNull(exitCode)
        assertEquals(0, worklet.starts)
    }

    @Test
    fun shutdown_afterAMalformedFrame_letsTheNextCallStartANewWorklet() = test {
        val worklets = listOf(FakeWorklet(Behaviour.SendsMalformedFrames), FakeWorklet())
        var started = 0
        val core = WdkCore { register -> worklets[started++].start(register) }
        failure<WdkError.IpcError> { core.workletStart() }

        core.shutdown()
        core.workletStart()

        assertEquals(listOf(Request(WORKLET_START, "{}")), worklets[1].requests)
    }

    private companion object {
        // The bare-rpc ids of the commands of the worklet.
        const val WORKLET_START: ULong = 1u
        const val DISPOSE: ULong = 2u
        const val CALL_METHOD: ULong = 3u
        const val GENERATE_ENTROPY_AND_ENCRYPT: ULong = 4u
        const val GET_MNEMONIC_FROM_ENTROPY: ULong = 5u
        const val INITIALIZE_WDK: ULong = 6u
        const val GET_SEED_AND_ENTROPY_FROM_MNEMONIC: ULong = 7u
        const val REGISTER_WALLET: ULong = 8u
        const val REGISTER_PROTOCOL: ULong = 9u

        const val CONCURRENT_CALLS = 8

        const val MNEMONIC = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        const val ADDRESS = "0x9858EfFD232B4033E47d90003D41EC34EcaEda94"
        const val CONFIG = """{"networks":{"sepolia":{"blockchain":"ethereum","config":{"chainId":11155111}}}}"""
        const val SECRETS_REPLY =
            """{"encryptionKey":"a2V5","encryptedSeedBuffer":"c2VlZA==","encryptedEntropyBuffer":"ZW50cm9weQ=="}"""

        /** The answer to a method that returns the string "pong": its result is JSON text. */
        const val PONG_REPLY = """{"result":"\"pong\""}"""
    }
}
