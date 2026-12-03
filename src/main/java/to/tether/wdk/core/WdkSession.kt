package to.tether.wdk.core

import to.holepunch.bare.rpc.CommandRouter
import to.holepunch.bare.rpc.Rpc
import to.holepunch.bare.stow.host.Ipc

/**
 * What the core needs from a started worklet.
 *
 * @property rpc The session that carries the commands. It must run over [ipc], as the session of
 *   the generated code does: bare-rpc closes its transport when a session ends, and that is what
 *   stops a worklet whose session failed.
 * @property ipc The handle that stops the worklet and reports its exit.
 */
class WdkSession(val rpc: Rpc, val ipc: Ipc)

/**
 * Starts a worklet and returns its session.
 *
 * Its parameter registers the handlers of the core on the router of the session: pass it to the
 * `handlers` argument of the `start` function of the generated code.
 */
typealias WdkWorkletStart = suspend (register: CommandRouter.() -> Unit) -> WdkSession
