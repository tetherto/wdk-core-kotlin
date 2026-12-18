package to.tether.wdk.gradle

import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.provider.ListProperty

/**
 * Generates the WDK worklet of an Android module from the `wdk.config.js` at the root of its
 * build, and adds the generated Kotlin code, the bundle and the native addons to the module,
 * together with the libraries they need.
 *
 * It applies to an application or a library module. One module of an app applies it: the
 * generated code has a fixed package.
 */
class WdkCorePlugin implements Plugin<Project> {
    /** The Android plugins the plugin works with. */
    private static final List<String> ANDROID_PLUGINS = ['com.android.application', 'com.android.library']

    /** The bare-stow host of each ABI the worklet can be built for. */
    private static final Map<String, String> HOSTS = ['arm64-v8a': 'android-arm64', 'x86_64': 'android-x64']

    private static final String ENGINE_V8 = 'v8'
    private static final String ENGINE_QUICKJS = 'quickjs'

    private static final String CORE_GROUP = 'com.github.tetherto.wdk-core-kotlin'
    private static final String HOLEPUNCH_GROUP = 'com.github.holepunchto'

    @Override
    void apply(Project project) {
        Properties release = resourceProperties('plugin.properties')

        WdkExtension wdk = project.extensions.create('wdk', WdkExtension)
        wdk.engine.convention(project.providers.gradleProperty('wdk.engine').orElse(ENGINE_V8))
        wdk.nodeDir.convention(project.providers.gradleProperty('wdk.nodeDir'))
        wdk.bareKitVersion.convention(release.getProperty('bareKitVersion'))
        wdk.bareStowHostVersion.convention(release.getProperty('bareStowHostVersion'))
        wdk.bareRpcVersion.convention(release.getProperty('bareRpcVersion'))

        boolean configured = false
        ANDROID_PLUGINS.each { id ->
            project.pluginManager.withPlugin(id) {
                configured = true
                configure(project, wdk, release.getProperty('version'))
            }
        }
        project.afterEvaluate {
            if (!configured) {
                throw new GradleException("The plugin 'to.tether.wdk.core' needs one of ${ANDROID_PLUGINS.join(', ')} in ${project.path}.")
            }
        }
    }

    private static void configure(Project project, WdkExtension wdk, String coreVersion) {
        def engine = wdk.engine.map { String name ->
            if (!(name in [ENGINE_V8, ENGINE_QUICKJS])) {
                throw new GradleException("wdk.engine is '${name}'. It must be '${ENGINE_V8}' or '${ENGINE_QUICKJS}'.")
            }
            name
        }

        // The worklet is built for the ABIs of the module, so that the two never differ.
        ListProperty<String> targets = project.objects.listProperty(String)
        def components = project.extensions.getByName('androidComponents')
        components.finalizeDsl { android ->
            Set<String> abis = android.defaultConfig.ndk.abiFilters
            if (abis.empty) abis.addAll(HOSTS.keySet())

            List<String> unsupported = abis.findAll { !HOSTS.containsKey(it) }.toList()
            if (unsupported) {
                throw new GradleException("ndk.abiFilters of ${project.path} names ${unsupported.join(', ')}. " +
                    "This release builds the WDK worklet for ${HOSTS.keySet().join(' and ')} only.")
            }
            targets.set(abis.toList().sort().collect { HOSTS[it] })
        }

        def root = project.rootProject.layout.projectDirectory
        def generate = project.tasks.register('generateWdkWorklet', GenerateWdkWorklet) { task ->
            task.group = 'build'
            task.description = 'Generates the WDK worklet from wdk.config.js.'
            task.config.set(root.file('wdk.config.js'))
            task.engine.set(engine)
            task.targets.set(targets)
            task.nodeDir.set(wdk.nodeDir)
            task.packageJson.set(resourceText('js/package.json'))
            task.packageLock.set(resourceText('js/package-lock.json'))
            task.clientExtension.set(resourceText('js/client-extension.js'))
            task.workDir.set(root.dir('.wdk'))
        }

        components.onVariants(components.selector().all()) { variant ->
            // With the Kotlin Gradle plugin applied (AGP 8, or AGP 9 with android.builtInKotlin=false)
            // the Kotlin compilation reads the generated folders of the java source set; the
            // built-in Kotlin of AGP 9 reads the ones of the kotlin source set.
            def kotlinSources = project.pluginManager.hasPlugin('org.jetbrains.kotlin.android')
                ? variant.sources.java
                : variant.sources.kotlin
            kotlinSources.addGeneratedSourceDirectory(generate, { it.kotlinDir })
            variant.sources.assets.addGeneratedSourceDirectory(generate, { it.assetsDir })
            variant.sources.jniLibs.addGeneratedSourceDirectory(generate, { it.jniLibsDir })
        }

        // The generated code names types of all four libraries, also in the signatures a library
        // module passes on to its app. They are declared lazily: the engine decides which Bare Kit
        // build the module ships, and it can still change in the build script.
        def dependencies = project.dependencies
        project.configurations.named('api').configure { api ->
            api.dependencies.addLater(engine.zip(wdk.bareKitVersion) { String name, String version ->
                String artifact = name == ENGINE_QUICKJS ? 'bare-kit-kotlin-quickjs' : 'bare-kit-kotlin'
                dependencies.create("${HOLEPUNCH_GROUP}.bare-kit-kotlin:${artifact}:${version}")
            })
            api.dependencies.addLater(wdk.bareStowHostVersion.map {
                dependencies.create("${HOLEPUNCH_GROUP}.bare-stow-host-kotlin:bare-stow-host-kotlin:${it}")
            })
            api.dependencies.addLater(wdk.bareRpcVersion.map {
                dependencies.create("${HOLEPUNCH_GROUP}.bare-rpc-kotlin:bare-rpc-kotlin:${it}")
            })
            api.dependencies.add(dependencies.create("${CORE_GROUP}:wdk-core-kotlin:${coreVersion}"))
        }
    }

    private static InputStream resource(String path) {
        WdkCorePlugin.getResourceAsStream(path)
    }

    private static String resourceText(String path) {
        resource(path).getText('UTF-8')
    }

    private static Properties resourceProperties(String path) {
        Properties properties = new Properties()
        resource(path).withCloseable { properties.load(it) }
        properties
    }
}
