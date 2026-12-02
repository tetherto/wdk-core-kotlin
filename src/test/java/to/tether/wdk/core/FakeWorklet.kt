package to.tether.wdk.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import to.holepunch.bare.rpc.CommandRouter
import to.holepunch.bare.rpc.RemoteException
import to.holepunch.bare.rpc.Reply
import to.holepunch.bare.rpc.Rpc
import to.holepunch.bare.rpc.Transport
import to.holepunch.bare.stow.host.Frame
import to.holepunch.bare.stow.host.FrameDecoder
import to.holepunch.bare.stow.host.Ipc
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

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
class FakeWorklet(private val behaviour: Behaviour = Behaviour.Answers()) {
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

    private val received = CopyOnWriteArrayList<Request>()
    private val started = AtomicInteger(0)

    /** The requests received so far, by every worklet this fake started. */
    val requests: List<Request> get() = received.toList()

    /** The number of worklets started so far. */
    val starts: Int get() = started.get()

    /** The number of starts that fail before the fake starts a worklet. */
    @Volatile
    var failingStarts = 0

    /** Starts a worklet in memory. Give it to a `WdkCore`. */
    val start: WdkWorkletStart = { register ->
        if (failingStarts > 0) {
            failingStarts--
            throw IOException(START_FAILURE)
        }
        started.incrementAndGet()

        val scope = CoroutineScope(Dispatchers.Default)
        val host = End()
        val worklet = End()
        host.peer = worklet
        worklet.peer = host

        val ipc = Ipc(host.data, { host.write(it) }, kill = { host.close() })
        val rpc = Rpc(
            Transport(ipc.data, ipc::write, ipc::close),
            scope,
            CommandRouter().apply(register)
        )

        run(worklet, scope)

        ipc.ready()
        WdkSession(rpc, ipc)
    }

    /** Runs the worklet end: the bare-stow control frames, and a bare-rpc session for the rest. */
    private fun run(end: End, scope: CoroutineScope) {
        val userData = Channel<ByteArray>(Channel.UNLIMITED)
        val writeUser: suspend (ByteArray) -> Unit = { end.write(Frame.encode(Frame.USER, it)) }

        Rpc(Transport(userData.consumeAsFlow(), writeUser, {}), scope, onRequest = { request ->
            received += Request(request.command, String(request.data, Charsets.UTF_8))

            when (behaviour) {
                is Behaviour.Answers ->
                    Reply.Data((behaviour.replies[request.command] ?: "{}").toByteArray(Charsets.UTF_8))
                is Behaviour.Silent -> awaitCancellation()
                is Behaviour.Rejects -> throw RemoteException(behaviour.message, behaviour.code, 0)
                is Behaviour.SendsMalformedFrames -> {
                    writeUser(ByteArray(4))
                    awaitCancellation()
                }
            }
        })

        scope.launch {
            val decoder = FrameDecoder()

            end.write(Frame.control("ready"))
            end.data.collect { chunk ->
                for ((tag, payload) in decoder.feed(chunk)) {
                    if (tag == Frame.USER) {
                        userData.trySend(payload)
                    } else if (JSONObject(String(payload, Charsets.UTF_8)).optString("type") == "terminate") {
                        end.write(Frame.control("exit", mapOf("code" to EXIT_CODE_WHEN_STOPPED)))
                        end.close()
                    }
                }
            }
            userData.close()
        }
    }

    companion object {
        /** The exit code the fake reports when it is asked to stop. */
        const val EXIT_CODE_WHEN_STOPPED = 0

        /** The message of the error a failing start throws. */
        const val START_FAILURE = "The worklet could not start"
    }
}
