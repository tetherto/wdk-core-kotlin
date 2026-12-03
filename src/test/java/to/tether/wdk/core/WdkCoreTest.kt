package to.tether.wdk.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import to.tether.wdk.core.FakeWorklet.Behaviour
import to.tether.wdk.core.FakeWorklet.Request
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class WdkCoreTest {
    private fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        withTimeout(10.seconds) { block() }
    }

    /** A core whose worklets are fakes with this behaviour, kept in [worklets]. */
    private fun core(
        worklets: StartedWorklets,
        behaviour: Behaviour = Behaviour.Answers(),
        holding: Set<ULong> = emptySet()
    ) = WdkCore { register -> worklets.start(behaviour, holding, register) }

    /** Runs [call] and returns the error it throws. */
    private suspend inline fun <reified E : Throwable> failure(call: suspend () -> Unit): E {
        try {
            call()
        } catch (e: Throwable) {
            return e as? E ?: throw e
        }
        throw AssertionError("Expected ${E::class.simpleName}, but the call returned")
    }

    /** Waits until [condition] holds. */
    private suspend fun eventually(condition: () -> Boolean) {
        while (!condition()) delay(10.milliseconds)
    }

    /** Calls a method the fake answers with "pong". */
    private suspend fun ping(core: WdkCore): Any = core.callMethod(methodName = "ping", network = "none")

    /** The value of a JSON document as maps and lists, which compare by content. */
    private fun plain(json: Any?): Any? = when (json) {
        is JSONObject -> json.keys().asSequence().associateWith { plain(json.get(it)) }
        is JSONArray -> List(json.length()) { plain(json.get(it)) }
        else -> json
    }

    private fun assertJsonEquals(expected: String, actual: String) =
        assertEquals(plain(JSONObject(expected)), plain(JSONObject(actual)))

    /** Asserts that one worklet was started and received one request, for [command] with [params]. */
    private fun assertOneRequest(worklets: StartedWorklets, command: ULong, params: String) {
        val requests = worklets[0].requests

        assertEquals(1, worklets.count)
        assertEquals(listOf(command), requests.map(Request::command))
        assertJsonEquals(params, requests.single().params)
    }

    // -- Commands --

    @Test
    fun workletStart_sendsItsCommand() = test {
        val worklets = StartedWorklets()
        val core = core(worklets)

        core.workletStart()

        assertOneRequest(worklets, WORKLET_START, "{}")
    }

    @Test
    fun generateEntropyAndEncrypt_returnsTheSecretsOfTheAnswer() = test {
        val worklets = StartedWorklets()
        val core = core(worklets, Behaviour.Answers(mapOf(GENERATE_ENTROPY_AND_ENCRYPT to SECRETS_REPLY)))

        val result = core.generateEntropyAndEncrypt(wordCount = 12)

        assertOneRequest(worklets, GENERATE_ENTROPY_AND_ENCRYPT, """{"wordCount":12}""")
        assertEquals(EntropyResult("a2V5", "c2VlZA==", "ZW50cm9weQ=="), result)
    }

    @Test
    fun getMnemonicFromEntropy_returnsTheMnemonicOfTheAnswer() = test {
        val worklets = StartedWorklets()
        val core = core(worklets, Behaviour.Answers(mapOf(GET_MNEMONIC_FROM_ENTROPY to """{"mnemonic":"$MNEMONIC"}""")))

        val mnemonic = core.getMnemonicFromEntropy(encryptedEntropy = "ZW50cm9weQ==", encryptionKey = "a2V5")

        assertOneRequest(
            worklets, GET_MNEMONIC_FROM_ENTROPY, """{"encryptedEntropy":"ZW50cm9weQ==","encryptionKey":"a2V5"}"""
        )
        assertEquals(MNEMONIC, mnemonic)
    }

    @Test
    fun getSeedAndEntropyFromMnemonic_returnsTheSecretsOfTheAnswer() = test {
        val worklets = StartedWorklets()
        val core = core(worklets, Behaviour.Answers(mapOf(GET_SEED_AND_ENTROPY_FROM_MNEMONIC to SECRETS_REPLY)))

        val result = core.getSeedAndEntropyFromMnemonic(MNEMONIC)

        assertOneRequest(worklets, GET_SEED_AND_ENTROPY_FROM_MNEMONIC, """{"mnemonic":"$MNEMONIC"}""")
        assertEquals(SeedAndEntropyResult("a2V5", "c2VlZA==", "ZW50cm9weQ=="), result)
    }

    @Test
    fun initializeWDK_sendsTheKeyTheSeedAndTheConfig() = test {
        val worklets = StartedWorklets()
        val core = core(worklets)

        core.initializeWDK(encryptionKey = "a2V5", encryptedSeed = "c2VlZA==", config = CONFIG)

        assertOneRequest(
            worklets,
            INITIALIZE_WDK,
            JSONObject().put("encryptionKey", "a2V5").put("encryptedSeed", "c2VlZA==").put("config", CONFIG).toString()
        )
    }

    @Test
    fun callMethod_returnsTheResultParsedFromItsJsonText() = test {
        val worklets = StartedWorklets()
        val core = core(worklets, Behaviour.Answers(mapOf(CALL_METHOD to """{"result":"{\"hash\":\"0xabc\",\"fee\":21000}"}""")))

        val result = core.callMethod(
            methodName = "sendTransaction",
            network = "sepolia",
            accountIndex = 1,
            args = """[{"to":"0x1","value":"1"}]""",
            options = """{"speed":"fast"}"""
        )

        assertOneRequest(
            worklets,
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
        val worklets = StartedWorklets()
        val core = core(worklets, Behaviour.Answers(mapOf(CALL_METHOD to PONG_REPLY)))

        val result = core.callMethod(methodName = "ping", network = "sepolia")

        assertOneRequest(worklets, CALL_METHOD, """{"methodName":"ping","network":"sepolia","accountIndex":0}""")
        assertEquals("pong", result)
    }

    @Test
    fun getAddress_returnsTheAddressOfTheAnswer() = test {
        val worklets = StartedWorklets()
        val core = core(worklets, Behaviour.Answers(mapOf(CALL_METHOD to """{"result":"\"$ADDRESS\""}""")))

        val address = core.getAddress(network = "sepolia", accountIndex = 2)

        assertOneRequest(worklets, CALL_METHOD, """{"methodName":"getAddress","network":"sepolia","accountIndex":2}""")
        assertEquals(ADDRESS, address)
    }

    @Test
    fun getBalance_returnsTheBalanceOfTheAnswer() = test {
        val worklets = StartedWorklets()
        val core = core(worklets, Behaviour.Answers(mapOf(CALL_METHOD to """{"result":"\"1000000000000000000\""}""")))

        val balance = core.getBalance(network = "sepolia")

        assertOneRequest(worklets, CALL_METHOD, """{"methodName":"getBalance","network":"sepolia","accountIndex":0}""")
        assertEquals("1000000000000000000", balance)
    }

    @Test
    fun registerWallet_returnsTheBlockchainsOfTheAnswer() = test {
        val worklets = StartedWorklets()
        val core = core(worklets, Behaviour.Answers(mapOf(REGISTER_WALLET to """{"blockchains":"[\"polygon\",\"bitcoin\"]"}""")))

        val blockchains = core.registerWallet(CONFIG)

        assertOneRequest(worklets, REGISTER_WALLET, JSONObject().put("config", CONFIG).toString())
        assertEquals(listOf("polygon", "bitcoin"), blockchains)
    }

    @Test
    fun registerProtocol_sendsTheConfig() = test {
        val worklets = StartedWorklets()
        val core = core(worklets)

        core.registerProtocol(CONFIG)

        assertOneRequest(worklets, REGISTER_PROTOCOL, JSONObject().put("config", CONFIG).toString())
    }

    @Test
    fun dispose_withoutBlockchains_sendsNoList() = test {
        val worklets = StartedWorklets()
        val core = core(worklets)

        core.dispose()

        assertOneRequest(worklets, DISPOSE, "{}")
    }

    @Test
    fun dispose_withBlockchains_sendsThem() = test {
        val worklets = StartedWorklets()
        val core = core(worklets)

        core.dispose(listOf("polygon", "bitcoin"))

        assertOneRequest(worklets, DISPOSE, JSONObject().put("blockchains", JSONArray(listOf("polygon", "bitcoin"))).toString())
    }

    @Test
    fun resetWallets_sendsTheConfigWithTheResetCommand() = test {
        val worklets = StartedWorklets()
        val core = core(worklets)

        core.resetWallets(CONFIG)

        assertOneRequest(worklets, RESET_WDK_WALLETS, JSONObject().put("config", CONFIG).toString())
    }

    // -- Answers the core cannot use --

    @Test
    fun anAnswerWithoutItsFields_throwsInvalidResponse() = test {
        val core = core(StartedWorklets())

        val error = failure<WdkError.InvalidResponse> { core.generateEntropyAndEncrypt(wordCount = 12) }

        assertEquals("Invalid Response: Invalid generateEntropyAndEncrypt response", error.message)
    }

    @Test
    fun anAnswerThatIsNotJson_throwsInvalidResponse() = test {
        val core = core(StartedWorklets(), Behaviour.Answers(mapOf(WORKLET_START to "not json")))

        val error = failure<WdkError.InvalidResponse> { core.workletStart() }

        assertEquals("Invalid Response: Missing result in response", error.message)
    }

    @Test
    fun aMethodResultThatIsNotAString_throwsInvalidResponse() = test {
        val core = core(StartedWorklets(), Behaviour.Answers(mapOf(CALL_METHOD to """{"result":7}""")))

        val error = failure<WdkError.InvalidResponse> { core.callMethod(methodName = "ping", network = "sepolia") }

        assertEquals("Invalid Response: Invalid callMethod response", error.message)
    }

    // -- Errors of the worklet --

    @Test
    fun anErrorOfTheWorklet_carriesItsCodeNameMessageAndDetails() = test {
        // Arrange: a worklet that rejects every request with the structured error of a wallet.
        val rejection = """{"code":"WALLET_ERROR","name":"TransactionError","message":"No unspent outputs available.",""" +
            """"details":{"reason":"INSUFFICIENT_BALANCE","status":402,"retryable":false}}"""
        val core = core(StartedWorklets(), Behaviour.Rejects(rejection, code = "WALLET_ERROR"))

        // Act
        val error = failure<WdkError.Worklet> { ping(core) }

        // Assert
        assertEquals(WdkError.Code.WALLET_ERROR, error.code)
        assertEquals("TransactionError", error.name)
        assertEquals("No unspent outputs available.", error.message)
        assertEquals(
            mapOf(
                "reason" to WdkError.Detail.Text("INSUFFICIENT_BALANCE"),
                "status" to WdkError.Detail.Number(402.0),
                "retryable" to WdkError.Detail.Bool(false)
            ),
            error.details
        )
        assertEquals("INSUFFICIENT_BALANCE", error.reason)
    }

    @Test
    fun aRejectionWithoutTheStructuredError_keepsTheCodeAndTheTextOfTheRpcLayer() = test {
        // Arrange: a worklet that rejects every request as bare-rpc rejects an unknown command.
        val core = core(StartedWorklets(), Behaviour.Rejects("Unknown command", code = "UNKNOWN_COMMAND"))

        // Act
        val error = failure<WdkError.Worklet> { ping(core) }

        // Assert
        assertEquals(WdkError.Code("UNKNOWN_COMMAND"), error.code)
        assertEquals("Error", error.name)
        assertEquals("Unknown command", error.message)
        assertEquals(emptyMap<String, WdkError.Detail>(), error.details)
        assertNull(error.reason)
    }

    // -- Modules --

    @Test
    fun callModule_sendsTheModuleTheMethodAndTheArguments_andReturnsTheParsedResult() = test {
        val worklets = StartedWorklets()
        val core = core(worklets, Behaviour.Answers(mapOf(CALL_MODULE to PONG_REPLY)))

        val result = core.callModule(methodName = "list", module = "addressBook", args = "[1]")

        assertOneRequest(worklets, CALL_MODULE, """{"module":"addressBook","method":"list","args":"[1]"}""")
        assertEquals("pong", result)
    }

    @Test
    fun moduleEvents_deliversTheEventsOfTheModules_toEachCollectorThoseOfItsModule() = test {
        // Arrange: a running worklet, a collector of every module and a collector of one module.
        val worklets = StartedWorklets()
        val core = core(worklets)
        core.workletStart()
        val allEvents = async(start = CoroutineStart.UNDISPATCHED) { core.moduleEvents().take(2).toList() }
        val chatEvents = async(start = CoroutineStart.UNDISPATCHED) { core.moduleEvents(module = "chat").first() }

        // Act: the worklet sends an event of each of two modules.
        worklets[0].send(MODULE_EVENT, """{"module":"addressBook","event":"update","payload":"{\"count\":1}"}""")
        worklets[0].send(MODULE_EVENT, """{"module":"chat","event":"message","payload":"null"}""")

        // Assert
        assertEquals(
            listOf(
                WdkModuleEvent(module = "addressBook", event = "update", payload = """{"count":1}"""),
                WdkModuleEvent(module = "chat", event = "message", payload = "null")
            ),
            allEvents.await()
        )
        assertEquals(WdkModuleEvent(module = "chat", event = "message", payload = "null"), chatEvents.await())
    }

    @Test
    fun aCollectorOfModuleEvents_alsoReceivesTheEventsOfTheWorkletThatReplacedTheFirst() = test {
        // Arrange: a collector that started while the first worklet ran, and a second worklet.
        val worklets = StartedWorklets()
        val core = core(worklets)
        core.workletStart()
        val events = async(start = CoroutineStart.UNDISPATCHED) { core.moduleEvents().first() }
        core.shutdown()
        core.workletStart()

        // Act
        worklets[1].send(MODULE_EVENT, """{"module":"chat","event":"message","payload":"null"}""")

        // Assert
        assertEquals(WdkModuleEvent(module = "chat", event = "message", payload = "null"), events.await())
    }

    @Test
    fun anEventTheCoreCannotRead_isDropped_andTheSessionGoesOn() = test {
        // Arrange
        val worklets = StartedWorklets()
        val core = core(worklets, PONG)
        core.workletStart()
        val events = async(start = CoroutineStart.UNDISPATCHED) { core.moduleEvents().first() }

        // Act: an event that is not JSON, one without its module, then a valid one.
        worklets[0].send(MODULE_EVENT, "not json")
        worklets[0].send(MODULE_EVENT, """{"event":"update"}""")
        worklets[0].send(MODULE_EVENT, """{"module":"chat","event":"message"}""")
        val reply = ping(core)

        // Assert
        assertEquals(WdkModuleEvent(module = "chat", event = "message", payload = null), events.await())
        assertEquals("pong", reply)
        assertEquals(1, worklets.count)
    }

    // -- Start --

    @Test
    fun concurrentFirstCalls_startOneWorklet() = test {
        val worklets = StartedWorklets()
        val core = core(worklets)

        List(CONCURRENT_CALLS) { async { core.workletStart() } }.awaitAll()

        assertEquals(1, worklets.count)
        assertEquals(List(CONCURRENT_CALLS) { WORKLET_START }, worklets[0].requests.map(Request::command))
    }

    @Test
    fun aFailedStart_isThrown() = test {
        val core = WdkCore { throw IOException(START_FAILURE) }

        val error = failure<WdkError.WorkletStopped> { core.workletStart() }

        assertEquals("IPC Error: $START_FAILURE", error.message)
        assertNull(error.code)
        assertNull(error.exitCode)
    }

    @Test
    fun aFailedStart_isNotKept_andTheNextCallStartsAgain() = test {
        val worklets = StartedWorklets()
        var attempts = 0
        val core = WdkCore { register ->
            if (attempts++ == 0) throw IOException(START_FAILURE)
            worklets.start(register = register)
        }
        failure<WdkError.WorkletStopped> { core.workletStart() }

        core.workletStart()

        assertEquals(2, attempts)
        assertOneRequest(worklets, WORKLET_START, "{}")
    }

    // -- A worklet that stops --

    @Test
    fun aSessionFailure_isThrown_andTheWorkletIsReplaced() = test {
        // Arrange: a first worklet whose reply is a frame of length zero, which ends the
        // session, and a second one that answers.
        val worklets = StartedWorklets()
        val core = WdkCore { register ->
            worklets.start(if (worklets.count == 0) Behaviour.SendsMalformedFrames else PONG, register = register)
        }

        // Act: the first call is in flight when the session ends, the second is made afterwards.
        val first = failure<WdkError.WorkletStopped> { core.workletStart() }
        val reply = ping(core)
        worklets[0].stopped()

        // Assert: the worklet whose session failed was still running, so it is stopped.
        // The text is the one bare-rpc-kotlin fails the session with for a frame without a type.
        assertEquals("IPC Error: uint needs 1 byte, 0 remain", first.message)
        assertNull(first.code)
        assertEquals("pong", reply)
        assertEquals(2, worklets.count)
        assertTrue(worklets[0].wasStopped)
    }

    @Test
    fun aCrashWithACallInFlight_throws_andTheNextCallGetsANewWorklet() = test {
        // Arrange: a first worklet that answers nothing, and a second one that answers.
        val worklets = StartedWorklets()
        val core = WdkCore { register ->
            worklets.start(if (worklets.count == 0) Behaviour.Silent else PONG, register = register)
        }

        // Act: the worklet crashes while a call waits for its answer.
        val pending = async { failure<WdkError.WorkletStopped> { core.workletStart() } }
        eventually { worklets.count == 1 && worklets[0].requests.size == 1 }
        worklets[0].crash(exitCode = 1)
        val first = pending.await()
        val reply = ping(core)

        // Assert
        assertEquals("WORKER_EXITED", first.code)
        assertEquals(1, first.exitCode)
        assertEquals("IPC Error: Worker exited with code 1", first.message)
        assertEquals("pong", reply)
        assertEquals(2, worklets.count)
    }

    @Test
    fun aCrashWhileIdle_aNewWorkletAnswersWithinTwoCalls() = test {
        // Arrange: a core with a worklet that already answered a call.
        val worklets = StartedWorklets()
        val core = core(worklets, PONG)
        val firstReply = ping(core)

        // Act: a call made in the instant the worklet goes may still reach it and fail; the one
        // after it must not.
        worklets[0].crash(exitCode = 1)
        runCatching { ping(core) }
        val reply = ping(core)

        // Assert
        assertEquals("pong", firstReply)
        assertEquals("pong", reply)
        assertEquals(2, worklets.count)
    }

    // -- Shutdown --

    @Test
    fun shutdown_stopsTheWorklet_andTheNextCallGetsANewOne() = test {
        // Arrange: a core with a running worklet.
        val worklets = StartedWorklets()
        val core = core(worklets, PONG)
        ping(core)

        // Act
        val exitCode = core.shutdown()
        val stoppedBeforeNextCall = worklets[0].wasStopped
        val reply = ping(core)

        // Assert
        assertEquals(FakeWorklet.EXIT_CODE_WHEN_STOPPED, exitCode)
        assertTrue(stoppedBeforeNextCall)
        assertEquals("pong", reply)
        assertEquals(2, worklets.count)
    }

    @Test
    fun shutdown_withoutAWorklet_returnsNull_andStartsNone() = test {
        val worklets = StartedWorklets()
        val core = core(worklets)

        val exitCode = core.shutdown()

        assertNull(exitCode)
        assertEquals(0, worklets.count)
    }

    @Test
    fun shutdown_makesTheCallInFlightThrow() = test {
        // Arrange: a worklet that answers nothing, with a call waiting for its answer.
        val worklets = StartedWorklets()
        val core = core(worklets, Behaviour.Silent)
        val pending = async { failure<WdkError.WorkletStopped> { core.workletStart() } }
        eventually { worklets.count == 1 && worklets[0].requests.size == 1 }

        // Act
        val exitCode = core.shutdown()
        val error = pending.await()

        // Assert
        assertEquals(FakeWorklet.EXIT_CODE_WHEN_STOPPED, exitCode)
        assertEquals("IPC Error: Connection closed", error.message)
    }

    // -- Wallet changes --

    @Test
    fun walletChanges_areSentOneAfterAnother_andOtherCallsAreNotHeldBack() = test {
        // Arrange: a worklet that holds its answer to initializeWDK.
        val worklets = StartedWorklets()
        val core = core(worklets, PONG, holding = setOf(INITIALIZE_WDK))

        // Act: dispose is called while initializeWDK waits for its answer, and so is a read call.
        val initialize = async { core.initializeWDK(encryptionKey = "key", encryptedSeed = "seed", config = "{}") }
        eventually { worklets.count == 1 && worklets[0].requests.size == 1 }
        val dispose = async { core.dispose() }
        val reply = ping(core)
        // Long enough for dispose to reach the worklet if it were not held back.
        delay(200.milliseconds)
        val whileHeld = worklets[0].log
        worklets[0].release(INITIALIZE_WDK)
        initialize.await()
        dispose.await()

        // Assert
        assertEquals("pong", reply)
        assertEquals(listOf("received 6", "received 3", "answered 3"), whileHeld)
        assertEquals(
            listOf("received 6", "received 3", "answered 3", "answered 6", "received 2", "answered 2"),
            worklets[0].log
        )
    }

    @Test
    fun whenTheWorkletStops_theWalletChangesThatWait_throw_andReachNoNewWorklet() = test {
        // Arrange: a worklet that holds its answer to initializeWDK, and a dispose that waits
        // behind it.
        val worklets = StartedWorklets()
        val core = core(worklets, holding = setOf(INITIALIZE_WDK))
        val initialize = async {
            failure<WdkError.WorkletStopped> {
                core.initializeWDK(encryptionKey = "key", encryptedSeed = "seed", config = "{}")
            }
        }
        eventually { worklets.count == 1 && worklets[0].requests.size == 1 }
        val dispose = async { failure<WdkError.WorkletStopped> { core.dispose() } }
        // Long enough for dispose to be queued.
        delay(200.milliseconds)

        // Act
        worklets[0].crash(exitCode = 1)
        val initializeError = initialize.await()
        val disposeError = dispose.await()

        // Assert
        assertEquals("WORKER_EXITED", initializeError.code)
        assertEquals(1, initializeError.exitCode)
        assertEquals("WORKER_EXITED", disposeError.code)
        assertEquals(1, disposeError.exitCode)
        assertEquals(1, worklets.count)
        assertEquals(listOf("received 6"), worklets[0].log)
        assertFalse(worklets[0].wasStopped)
    }

    // -- Deadlines --

    @Test
    fun aCallWithADeadline_throwsATimeout_whenTheWorkletDoesNotAnswerInTime() = test {
        val core = core(StartedWorklets(), Behaviour.Silent)

        val error = failure<WdkError.Timeout> {
            core.callMethod(methodName = "getTokenBalance", network = "ethereum", timeout = SHORT_DEADLINE)
        }

        assertEquals(TIMEOUT_MESSAGE, error.message)
    }

    @Test
    fun getAddressAndGetBalance_giveTheirDeadlineToTheCall() = test {
        val core = core(StartedWorklets(), Behaviour.Silent)

        val addressError = failure<WdkError.Timeout> { core.getAddress(network = "ethereum", timeout = SHORT_DEADLINE) }
        val balanceError = failure<WdkError.Timeout> { core.getBalance(network = "ethereum", timeout = SHORT_DEADLINE) }

        assertEquals(TIMEOUT_MESSAGE, addressError.message)
        assertEquals(TIMEOUT_MESSAGE, balanceError.message)
    }

    @Test
    fun aDeadlineThatIsZeroOrNegative_timesOutAtOnce_andSendsNothing() = test {
        val worklets = StartedWorklets()
        val core = core(worklets, Behaviour.Silent)

        val zeroError = failure<WdkError.Timeout> { core.getAddress(network = "ethereum", timeout = 0.seconds) }
        val negativeError = failure<WdkError.Timeout> { core.getAddress(network = "ethereum", timeout = (-1).seconds) }

        assertEquals(TIMEOUT_MESSAGE, zeroError.message)
        assertEquals(TIMEOUT_MESSAGE, negativeError.message)
        assertEquals(emptyList<Request>(), worklets[0].requests)
    }

    @Test
    fun afterATimeout_theWorkletIsTold_andAnswersTheNextCall() = test {
        // Arrange: a worklet that holds its answer to callMethod.
        val worklets = StartedWorklets()
        val core = core(worklets, holding = setOf(CALL_METHOD))

        // Act: a call times out, then another call is made on the same core.
        val timedOut = failure<WdkError.Timeout> {
            core.callMethod(methodName = "ping", network = "none", timeout = SHORT_DEADLINE)
        }
        eventually { worklets[0].log.size == 2 }
        core.workletStart()

        // Assert
        assertEquals(TIMEOUT_MESSAGE, timedOut.message)
        assertEquals(1, worklets.count)
        assertFalse(worklets[0].wasStopped)
        assertEquals(listOf("received 3", "cancelled 3 TIMEOUT", "received 1", "answered 1"), worklets[0].log)
    }

    @Test
    fun aDeadlineOfTheCaller_isACancellation_notATimeoutOfTheCore() = test {
        // Arrange: a worklet that holds its answer to callMethod, and a call without a deadline.
        val worklets = StartedWorklets()
        val core = core(worklets, holding = setOf(CALL_METHOD))

        // Act: the caller gives up by itself.
        val error = failure<TimeoutCancellationException> { withTimeout(SHORT_DEADLINE) { ping(core) } }
        eventually { worklets[0].log.size == 2 }

        // Assert: the request is cancelled as the caller's own, and the worklet is told so.
        assertEquals("Timed out waiting for 50 ms", error.message)
        assertEquals(listOf("received 3", "cancelled 3 TIMEOUT"), worklets[0].log)
    }

    // -- Cancellation --

    @Test
    fun cancellingACall_throwsACancellation_andKeepsTheWorklet() = test {
        // Arrange: a call that waits for an answer the worklet holds.
        val worklets = StartedWorklets()
        val core = core(worklets, holding = setOf(CALL_METHOD))
        val call = async { ping(core) }
        eventually { worklets.count == 1 && worklets[0].requests.size == 1 }

        // Act: the call is cancelled, then another call is made on the same core.
        call.cancel()
        val error = failure<CancellationException> { call.await() }
        eventually { worklets[0].log.size == 2 }
        core.workletStart()

        // Assert
        assertEquals("DeferredCoroutine was cancelled", error.message)
        assertEquals(1, worklets.count)
        assertEquals(listOf("received 3", "cancelled 3 CANCELLED", "received 1", "answered 1"), worklets[0].log)
    }

    @Test
    fun cancellingACallThatChangesTheWallet_letsTheNextOneThrough() = test {
        // Arrange: initializeWDK waits for an answer the worklet holds.
        val worklets = StartedWorklets()
        val core = core(worklets, holding = setOf(INITIALIZE_WDK))
        val initialize = async { core.initializeWDK(encryptionKey = "key", encryptedSeed = "seed", config = "{}") }
        eventually { worklets.count == 1 && worklets[0].requests.size == 1 }

        // Act: initializeWDK is cancelled, then dispose is called.
        initialize.cancel()
        val error = failure<CancellationException> { initialize.await() }
        eventually { worklets[0].log.size == 2 }
        core.dispose()

        // Assert
        assertEquals("DeferredCoroutine was cancelled", error.message)
        assertEquals(listOf("received 6", "cancelled 6 CANCELLED", "received 2", "answered 2"), worklets[0].log)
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
        const val RESET_WDK_WALLETS: ULong = 10u
        const val CALL_MODULE: ULong = 11u
        const val MODULE_EVENT: ULong = 12u

        const val CONCURRENT_CALLS = 8

        /** A deadline that passes long before a worklet that holds its answer lets it go. */
        val SHORT_DEADLINE = 50.milliseconds

        const val TIMEOUT_MESSAGE = "Timeout: the worklet did not answer within the deadline of the call"

        const val MNEMONIC = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        const val ADDRESS = "0x9858EfFD232B4033E47d90003D41EC34EcaEda94"
        const val CONFIG = """{"networks":{"sepolia":{"blockchain":"ethereum","config":{"chainId":11155111}}}}"""
        const val SECRETS_REPLY =
            """{"encryptionKey":"a2V5","encryptedSeedBuffer":"c2VlZA==","encryptedEntropyBuffer":"ZW50cm9weQ=="}"""

        /** The answer to a method that returns the string "pong": its result is JSON text. */
        const val PONG_REPLY = """{"result":"\"pong\""}"""

        /** A worklet that answers methods with "pong" and every other command with `{}`. */
        val PONG = Behaviour.Answers(mapOf(CALL_METHOD to PONG_REPLY))

        /** The message of the error a failing start throws. */
        const val START_FAILURE = "The worklet could not start"
    }
}
