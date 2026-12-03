package to.tether.wdk.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import to.holepunch.bare.rpc.CommandRouter
import to.holepunch.bare.rpc.IncomingRequest
import to.holepunch.bare.rpc.RemoteException
import to.holepunch.bare.rpc.Reply
import to.holepunch.bare.rpc.RequestCancelledException
import to.holepunch.bare.rpc.Rpc
import to.holepunch.bare.rpc.Transport
import to.holepunch.bare.stow.host.Frame
import to.holepunch.bare.stow.host.FrameDecoder
import to.holepunch.bare.stow.host.Ipc
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/** One end of a pipe in memory: what is written here arrives at [peer]. */
private class End {
    private val received = Channel<ByteArray>(Channel.UNLIMITED)

    lateinit var peer: End

    @Volatile
    private var closed = false

    val data: Flow<ByteArray> = received.consumeAsFlow()

    fun write(data: ByteArray) {
        if (closed) throw IOException("Broken pipe")

        peer.received.trySend(data)
    }

    fun close() {
        for (end in listOf(this, peer)) {
            end.closed = true
            end.received.close()
        }
    }
}

/**
 * A stand-in for the worklet that runs in memory, so that a test decides what the worklet
 * answers and when it stops. The core reaches it as it reaches a real one: through an `Ipc` of
 * bare-stow-host-kotlin and a bare-rpc session over it. The fake is the other end of both.
 */
class FakeWorklet private constructor(private val behaviour: Behaviour, holding: Set<ULong>) {
    /** What the fake does with the requests it receives. */
    sealed interface Behaviour {
        /** Answers each request with the JSON of [replies] for its command, or `{}`. */
        class Answers(val replies: Map<ULong, String> = emptyMap()) : Behaviour

        /** Answers no request. */
        object Silent : Behaviour

        /** Rejects every request with this message and code. */
        class Rejects(val message: String, val code: String) : Behaviour

        /**
         * Answers every request with a frame of length zero, which is not a valid bare-rpc
         * frame and ends the session.
         */
        object SendsMalformedFrames : Behaviour
    }

    /** A request the fake received. */
    data class Request(val command: ULong, val params: String)

    private val scope = CoroutineScope(Dispatchers.Default)
    private val host = End()
    private val end = End()
    private val lock = Any()
    private val received = CopyOnWriteArrayList<Request>()
    private val events = CopyOnWriteArrayList<String>()
    private val held = holding.associateWith { CompletableDeferred<Unit>() }
    private val stopRequested = CompletableDeferred<Unit>()

    private lateinit var workletRpc: Rpc

    /** The session of the fake, as the `start` of the generated code returns it. */
    lateinit var session: WdkSession
        private set

    /** The requests received so far. */
    val requests: List<Request> get() = received.toList()

    /** What the fake did so far, in order: "received 6", "answered 6", "cancelled 3 TIMEOUT". */
    val log: List<String> get() = events.toList()

    /** Whether the fake was asked to stop, as `Ipc.terminate()` asks. */
    val wasStopped: Boolean get() = stopRequested.isCompleted

    /** Waits until the fake is asked to stop. */
    suspend fun stopped() = stopRequested.await()

    /** Lets the held answers to [command] go, and answers it at once from now on. */
    fun release(command: ULong) {
        held.getValue(command).complete(Unit)
    }

    /** Sends an event to the host, as the worklet does with the events of its modules. */
    suspend fun send(event: ULong, json: String) = workletRpc.event(event, json.toByteArray(Charsets.UTF_8))

    /**
     * Ends the fake as a worklet that crashed: its pipe closes and it reports an exit code,
     * without having been asked to stop.
     */
    fun crash(exitCode: Int) {
        end.close()
        session.ipc.exited(exitCode)
    }

    private suspend fun answer(request: IncomingRequest, writeUser: suspend (ByteArray) -> Unit): Reply {
        val command = request.command
        synchronized(lock) {
            received += Request(command, String(request.data, Charsets.UTF_8))
            events += "received $command"
        }

        return try {
            held[command]?.await()

            when (behaviour) {
                is Behaviour.Answers -> {
                    events += "answered $command"
                    Reply.Data((behaviour.replies[command] ?: "{}").toByteArray(Charsets.UTF_8))
                }
                is Behaviour.Silent -> awaitCancellation()
                is Behaviour.Rejects -> throw RemoteException(behaviour.message, behaviour.code, 0)
                is Behaviour.SendsMalformedFrames -> {
                    writeUser(ByteArray(4))
                    awaitCancellation()
                }
            }
        } catch (e: RequestCancelledException) {
            // The host told the worklet to stop handling the request.
            events += "cancelled $command ${e.code}"
            throw e
        }
    }

    /** Stops as a worklet that was asked to: reports its exit code and closes its pipe. */
    private fun stop() {
        // Recorded first: the host's terminate() returns as soon as the pipe closes, which can be
        // before this function has ended.
        stopRequested.complete(Unit)
        end.write(Frame.control("exit", mapOf("code" to EXIT_CODE_WHEN_STOPPED)))
        end.close()
        session.ipc.exited(EXIT_CODE_WHEN_STOPPED)
    }

    private suspend fun start(register: CommandRouter.() -> Unit) {
        host.peer = end
        end.peer = host

        val ipc = Ipc(host.data, { host.write(it) }, kill = { host.close() })
        val rpc = Rpc(
            Transport(ipc.data, ipc::write, ipc::close),
            scope,
            CommandRouter().apply(register)
        )
        session = WdkSession(rpc, ipc)

        // The worklet end: the bare-stow control frames, and a bare-rpc session for the rest.
        val userData = Channel<ByteArray>(Channel.UNLIMITED)
        val writeUser: suspend (ByteArray) -> Unit = { end.write(Frame.encode(Frame.USER, it)) }
        workletRpc = Rpc(Transport(userData.consumeAsFlow(), writeUser, {}), scope, onRequest = { answer(it, writeUser) })

        scope.launch {
            val decoder = FrameDecoder()

            end.write(Frame.control("ready"))
            end.data.collect { chunk ->
                for ((tag, payload) in decoder.feed(chunk)) {
                    if (tag == Frame.USER) {
                        userData.trySend(payload)
                    } else if (JSONObject(String(payload, Charsets.UTF_8)).optString("type") == "terminate") {
                        stop()
                    }
                }
            }
            userData.close()
        }

        ipc.ready()
    }

    companion object {
        /** The exit code the fake reports when it is asked to stop. */
        const val EXIT_CODE_WHEN_STOPPED = 0

        /** Starts a fake worklet and waits until it is ready. */
        suspend fun start(
            behaviour: Behaviour = Behaviour.Answers(),
            holding: Set<ULong> = emptySet(),
            register: CommandRouter.() -> Unit
        ): FakeWorklet = FakeWorklet(behaviour, holding).also { it.start(register) }
    }
}

/** The fake worklets a core started, in order. */
class StartedWorklets {
    private val started = CopyOnWriteArrayList<FakeWorklet>()

    /** The number of worklets started so far. */
    val count: Int get() = started.size

    operator fun get(index: Int): FakeWorklet = started[index]

    /** Starts a fake worklet, keeps it, and returns its session. */
    suspend fun start(
        behaviour: FakeWorklet.Behaviour = FakeWorklet.Behaviour.Answers(),
        holding: Set<ULong> = emptySet(),
        register: CommandRouter.() -> Unit
    ): WdkSession = FakeWorklet.start(behaviour, holding, register).also { started += it }.session
}
