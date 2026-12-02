'use strict'

// What wdk-core-kotlin adds to the code the bundler generates: the WdkCore factory that starts
// the worklet of the app. Passed to `wdk-worklet-bundler generate --client-extension` by the
// Gradle plugin. The source is appended to the generated Client.kt, after its imports, so every
// name outside the package of that file is written in full.

/** The time the generated factory waits for the worklet to be ready, by default. */
const DEFAULT_START_TIMEOUT = '20s'

const source = `
/**
 * The core, under the package of its factory: \`import to.tether.wdk.worklet.WdkCore\` brings
 * both. The errors and the result types are in \`to.tether.wdk.core\`.
 */
typealias WdkCore = to.tether.wdk.core.WdkCore

/**
 * Creates a core that runs the worklet of this app.
 *
 * The worklet starts with the first call made on the instance.
 *
 * @param context A context of the app. The core keeps its application context.
 * @param startTimeout The time to wait for the worklet to be ready.
 */
fun WdkCore(
  context: android.content.Context,
  startTimeout: kotlin.time.Duration = kotlin.time.Duration.parse("${DEFAULT_START_TIMEOUT}"),
): to.tether.wdk.core.WdkCore {
  val appContext = context.applicationContext

  return to.tether.wdk.core.WdkCore { register ->
    val started = start(appContext, timeout = startTimeout, handlers = register)

    to.tether.wdk.core.WdkSession(started.rpc, started.ipc)
  }
}
`

module.exports = {
  name: 'wdk-core-kotlin',
  languages: {
    kotlin: {
      /**
       * @returns {{ source: string, dependencies: Record<string, string> }} The Kotlin source
       *   appended to the generated client, and the Gradle dependencies it needs. The plugin adds
       *   the library to the app itself, so none is listed here.
       */
      generate () {
        return { source, dependencies: {} }
      }
    }
  }
}
