package to.tether.wdk.gradle

import org.gradle.api.provider.Property

/** The `wdk { }` block of a module that applies the plugin. */
abstract class WdkExtension {
    /**
     * The JavaScript engine the worklet runs on: `'v8'` (the default) or `'quickjs'`. The
     * Gradle property `wdk.engine` sets it for one build.
     */
    abstract Property<String> getEngine()

    /** The version of bare-kit-kotlin the module depends on. */
    abstract Property<String> getBareKitVersion()

    /** The version of bare-stow-host-kotlin the module depends on. */
    abstract Property<String> getBareStowHostVersion()

    /** The version of bare-rpc-kotlin the module depends on. */
    abstract Property<String> getBareRpcVersion()

    /**
     * The folder that holds the `node` and `npm` executables, for a build that does not find
     * them by itself. The Gradle property `wdk.nodeDir` sets it too.
     */
    abstract Property<String> getNodeDir()
}
