package to.tether.wdk.core

/**
 * An event a module of the worklet sent.
 *
 * @property module The module that sent the event.
 * @property event The event name, for example `"update"`. A module that fails to start sends
 *   `"error"` with a payload of `name` and `message`.
 * @property payload The payload as JSON text. The worklet sends `"null"` for an event without
 *   one.
 */
data class WdkModuleEvent(
    val module: String,
    val event: String,
    val payload: String?
)
