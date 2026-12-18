package to.tether.wdk.gradle

import groovy.transform.CompileStatic
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.gradle.process.ExecResult
import org.gradle.work.DisableCachingByDefault

/**
 * Installs the pinned JavaScript toolchain in the work folder of the build, runs the bundler on
 * the configuration of the app, and hands the generated Kotlin code, bundle and addons to the
 * Android build.
 *
 * It runs again when the configuration, the engine, the ABIs or the toolchain of the plugin
 * change. The packages the configuration names are installed by the bundler at their newest
 * version, the first time and whenever the toolchain of the plugin changes.
 */
@CompileStatic
@DisableCachingByDefault(because = 'It installs the packages of the app at their newest version, so its output depends on the day it runs.')
abstract class GenerateWdkWorklet extends DefaultTask {
    /** The Node.js versions the bundler runs on, as its package.json states them. */
    private static final String NODE_VERSIONS = '^22.21.0 or >=24.9.0'

    /** Exits with 0 on a Node.js of [NODE_VERSIONS]. */
    private static final String NODE_VERSION_CHECK = '''
        const [major, minor] = process.versions.node.split('.').map(Number)
        process.exit((major === 22 && minor >= 21) || (major === 24 && minor >= 9) || major > 24 ? 0 : 1)
    '''

    /** The seconds given to the user's shell to print its PATH. */
    private static final int SHELL_TIMEOUT_SECONDS = 20

    /** Mark the PATH the user's shell prints, among what its profile prints around it. */
    private static final String PATH_START = '__WDK_PATH_START__'
    private static final String PATH_END = '__WDK_PATH_END__'

    /** The lines of a log shown when a command fails. */
    private static final int LOG_TAIL_LINES = 40

    /** The folder, inside the work folder, the bundler writes the generated module to. */
    private static final String OUTPUT_NAME = 'wdk-worklet'

    /** The worklet configuration of the app. */
    @InputFile
    @PathSensitive(PathSensitivity.NONE)
    abstract RegularFileProperty getConfig()

    /** The JavaScript engine: `v8` or `quickjs`. */
    @Input
    abstract Property<String> getEngine()

    /** The bare-stow hosts to build for, for example `android-arm64`. */
    @Input
    abstract ListProperty<String> getTargets()

    /** The pinned `package.json` of the plugin. */
    @Input
    abstract Property<String> getPackageJson()

    /** The lockfile of [getPackageJson]. */
    @Input
    abstract Property<String> getPackageLock()

    /** The module the bundler adds the `WdkCore` factory with. */
    @Input
    abstract Property<String> getClientExtension()

    /** The folder of `node` and `npm`, when the build is told where they are. */
    @Internal
    abstract Property<String> getNodeDir()

    /** The folder npm and the bundler work in: `.wdk` at the root of the build. */
    @Internal
    abstract DirectoryProperty getWorkDir()

    /** The generated Kotlin sources. */
    @OutputDirectory
    abstract DirectoryProperty getKotlinDir()

    /** The assets that hold the bundle. */
    @OutputDirectory
    abstract DirectoryProperty getAssetsDir()

    /** The native addons, one folder per ABI. */
    @OutputDirectory
    abstract DirectoryProperty getJniLibsDir()

    @Inject
    abstract ExecOperations getExecOperations()

    @Inject
    abstract FileSystemOperations getFileSystem()

    /**
     * @throws GradleException If Node.js is missing or too old, if npm or the bundler fails, or
     *   if the bundler wrote an addon without content.
     */
    @TaskAction
    void generate() {
        File work = workDir.get().asFile
        work.mkdirs()
        new File(work, '.gitignore').text = '*\n'

        Tools tools = findTools()
        checkNodeVersion(tools)

        writePinnedToolchain(work)
        new File(work, 'client-extension.js').text = clientExtension.get()
        new File(work, 'wdk.config.js').text = wrapperConfig()
        File output = new File(work, OUTPUT_NAME)
        fileSystem.delete { it.delete(output) }

        run(tools, work, 'install.log', [tools.npm, 'install', '--no-audit', '--no-fund', '--loglevel=error'])
        run(tools, work, 'generate.log', [
            tools.node, 'node_modules/.bin/wdk-worklet-bundler', 'generate',
            '--config', 'wdk.config.js', '--install', '--client-extension', 'client-extension.js'
        ])

        File main = new File(output, 'src/main')
        File addons = new File(main, 'addons')
        checkAddons(addons)
        fileSystem.sync { it.from(new File(main, 'kotlin')); it.into(kotlinDir) }
        fileSystem.sync { it.from(new File(main, 'assets')); it.into(assetsDir) }
        fileSystem.sync { it.from(addons); it.into(jniLibsDir) }
    }

    /**
     * Writes the `package.json` and the lockfile of the plugin, unless the work folder already
     * holds this toolchain. The bundler adds the packages of the app to both files, and those
     * additions stay until the toolchain of the plugin changes.
     */
    private void writePinnedToolchain(File work) {
        File packageFile = new File(work, 'package.json')
        File pinned = new File(work, '.pinned')
        String fingerprint = sha256(packageJson.get() + packageLock.get())
        if (packageFile.exists() && pinned.exists() && pinned.text == fingerprint) return

        packageFile.text = packageJson.get()
        new File(work, 'package-lock.json').text = packageLock.get()
        pinned.text = fingerprint
    }

    /** The configuration of the app, with what the Android build decides laid over it. */
    private String wrapperConfig() {
        String hosts = targets.get().collect { quote(it) }.join(', ')
        """\
const config = require(${quote(config.get().asFile.absolutePath)})

module.exports = {
  ...config,
  transport: 'bare-rpc',
  language: 'kotlin',
  output: './${OUTPUT_NAME}',
  options: { ...(config.options || {}), engine: ${quote(engine.get())}, targets: [${hosts}] }
}
"""
    }

    /** bare-stow 0.3.9 writes some addons without content for ABIs it cannot link them for. */
    private static void checkAddons(File addons) {
        List<String> empty = []
        addons.eachFileRecurse { File file ->
            if (file.file && file.length() == 0) empty.add("${file.parentFile.name}/${file.name}".toString())
        }
        if (empty) {
            throw new GradleException("The bundler wrote these addons without content: ${empty.join(', ')}. " +
                'Remove their ABI from ndk.abiFilters.')
        }
    }

    // -- Node.js --

    /** The executables the task runs, and the PATH they run with. */
    private static class Tools {
        String node
        String npm
        String path
    }

    /**
     * Finds `node` and `npm`: in `nodeDir` if it is set, then on the PATH of the build, then on
     * the PATH of the user's shell. A build started by an IDE that was not opened from a terminal
     * does not have the PATH a version manager such as nvm sets in the shell profile.
     */
    private Tools findTools() {
        List<String> paths = []
        if (nodeDir.present) paths.add([nodeDir.get(), System.getenv('PATH')].findAll().join(File.pathSeparator))
        paths.add(System.getenv('PATH'))
        paths.add(shellPath())

        for (String path in paths.findAll()) {
            String node = executable('node', path)
            String npm = executable('npm', path)
            if (node && npm) return new Tools(node: node, npm: npm, path: path)
        }
        throw new GradleException('Node.js was not found. The WDK worklet is generated with Node.js ' +
            "${NODE_VERSIONS} and npm. Install it, or name its folder with wdk { nodeDir = '/path/to/bin' } " +
            'or -Pwdk.nodeDir=/path/to/bin.')
    }

    private static String executable(String name, String path) {
        path.split(File.pathSeparator).findAll().collect { new File(it, name) }.find { it.canExecute() }?.absolutePath
    }

    /** The PATH of a login shell of the user, or null if the shell does not say. */
    private static String shellPath() {
        String shell = System.getenv('SHELL') ?: '/bin/bash'
        try {
            Process process = new ProcessBuilder(shell, '-l', '-i', '-c', "echo ${PATH_START}\${PATH}${PATH_END}")
                .redirectErrorStream(true)
                .redirectInput(ProcessBuilder.Redirect.from(new File('/dev/null')))
                .start()
            String printed = process.inputStream.getText('UTF-8')
            if (!process.waitFor(SHELL_TIMEOUT_SECONDS, TimeUnit.SECONDS)) process.destroyForcibly()
            int start = printed.indexOf(PATH_START)
            int end = printed.indexOf(PATH_END)
            start >= 0 && end > start ? printed.substring(start + PATH_START.length(), end) : null
        } catch (IOException ignored) {
            null
        }
    }

    private void checkNodeVersion(Tools tools) {
        ByteArrayOutputStream version = new ByteArrayOutputStream()
        execOperations.exec { it.commandLine(tools.node, '--version'); it.standardOutput = version }
        ExecResult check = execOperations.exec {
            it.commandLine(tools.node, '-e', NODE_VERSION_CHECK)
            it.ignoreExitValue = true
        }
        if (check.exitValue != 0) {
            throw new GradleException("Node.js ${version.toString().trim()} (${tools.node}) cannot run the WDK bundler, " +
                "which needs ${NODE_VERSIONS}.")
        }
    }

    /** Runs a command in the work folder, with its output in `log` there. */
    private void run(Tools tools, File work, String log, List<String> command) {
        File logFile = new File(work, log)
        ExecResult result
        OutputStream stream = new FileOutputStream(logFile)
        try {
            result = execOperations.exec {
                it.workingDir = work
                it.commandLine(command)
                it.environment('PATH', tools.path)
                // npm reaches some git dependencies over ssh, which needs a key on GitHub.
                it.environment('GIT_CONFIG_COUNT', '1')
                it.environment('GIT_CONFIG_KEY_0', 'url.https://github.com/.insteadOf')
                it.environment('GIT_CONFIG_VALUE_0', 'ssh://git@github.com/')
                it.standardOutput = stream
                it.errorOutput = stream
                it.ignoreExitValue = true
            }
        } finally {
            stream.close()
        }
        if (result.exitValue != 0) {
            String tail = logFile.readLines().takeRight(LOG_TAIL_LINES).join('\n')
            throw new GradleException("wdk: `${command.drop(1).join(' ')}` failed with exit code ${result.exitValue} " +
                "(full log: ${logFile}).\n${tail}")
        }
    }

    private static String sha256(String text) {
        MessageDigest.getInstance('SHA-256').digest(text.getBytes('UTF-8')).encodeHex().toString()
    }

    /** A JavaScript string literal. */
    private static String quote(String text) {
        "'" + text.replace('\\', '\\\\').replace("'", "\\'") + "'"
    }
}
