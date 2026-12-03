# wdk-core-kotlin

An Android library for the [Tether WDK](https://github.com/Tetherto/wdk) (Wallet Development Kit). It gives an app a coroutine API for wallet operations, key management and multi-chain calls. The wallet code runs in a JavaScript worklet inside your app; `WdkCore` starts it, talks to it and replaces it when it stops.

For the broader WDK ecosystem, see the [WDK documentation](https://docs.wdk.tether.io/).

## How it fits together

| Part | Where it comes from | What it holds |
| --- | --- | --- |
| The library, `to.tether.wdk.core` | this repository, by version | The API, the errors, the worklet lifecycle |
| The Gradle plugin, `to.tether.wdk.core` | this repository, same version | Runs npm and the [bundler](https://github.com/tetherto/wdk-worklet-bundler) during your build |
| The generated code, `to.tether.wdk.worklet` | generated into your module from `wdk.config.js` | The worklet bundle, the code that starts it, the native addons |

You apply the plugin and write `wdk.config.js`. The plugin adds the library, [Bare Kit](https://github.com/holepunchto/bare-kit-kotlin) and the generated code to your module, and your code creates the client with `WdkCore(context)`.

## Requirements

- Android `minSdk` 29 and `compileSdk` 36. The Holepunch libraries the worklet runs on require both.
- Android Gradle Plugin 8.12 or newer. Run with 8.12.0 (Gradle 8.14.3, with the Kotlin Gradle plugin) and with 9.3.0 (Gradle 9.8.1, built-in Kotlin).
- Kotlin 2.4.20 is what ran. The libraries are compiled with Kotlin 2.4, which a compiler older than 2.3 cannot read.
- JDK 17 or newer for Gradle. The app builds ran on 21.
- On the machine that builds: Node.js `^22.21.0` or `>=24.9.0` with npm, git, and network access on the first build. macOS or Linux; on Windows, build inside WSL.
- ABIs: `arm64-v8a` and `x86_64`. See [Known limitations](#known-limitations).

## Setup

### 1. Add JitPack and the plugin

The library and the plugin are published on [JitPack](https://jitpack.io/#tetherto/wdk-core-kotlin). JitPack serves the plugin under the coordinates of this repository, not under the plugin id, so `settings.gradle` names both:

```groovy
// settings.gradle
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
        maven { url = 'https://jitpack.io' }
    }
    resolutionStrategy {
        eachPlugin {
            if (requested.id.id == 'to.tether.wdk.core') {
                useModule("com.github.tetherto.wdk-core-kotlin:plugin:${requested.version}")
            }
        }
    }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = 'https://jitpack.io' }
    }
}
```

```groovy
// app/build.gradle
plugins {
    id 'com.android.application'
    id 'to.tether.wdk.core' version 'v1.0.0-beta.1'
}
```

There is no dependency line to write: the plugin adds the library and the Bare libraries with the versions this release was tested with.

### 2. Describe your networks

Create `wdk.config.js` at the root of your build, next to `settings.gradle`:

```javascript
module.exports = {
  networks: {
    ethereum: { package: '@tetherto/wdk-wallet-evm' },
    bitcoin: { package: '@tetherto/wdk-wallet-btc' }
  }
}
```

Each key is a network name you use in the API, and `package` is the [wallet module](https://docs.wdk.tether.io/sdk/wallet-modules/) that serves it. The file is a CommonJS module. The other sections of the bundler's configuration are passed on as you write them; the plugin sets `transport`, `language`, `output`, `options.engine` and `options.targets` itself.

### 3. Build

```bash
./gradlew assembleDebug
```

The first build installs the JavaScript toolchain into `.wdk/` at the root of your build, runs the bundler and adds the result to your module. It took 33 to 72 s on the machines it ran on. Later builds skip the generation unless `wdk.config.js`, the engine, the ABIs or the version of the plugin change. `.wdk/` ignores itself in git; its `install.log` and `generate.log` hold the output of npm and of the bundler.

### Options

```groovy
// app/build.gradle
wdk {
    engine = 'v8'                    // or 'quickjs'; also -Pwdk.engine=quickjs
    nodeDir = '/path/to/node/bin'    // only if the build does not find Node.js; also -Pwdk.nodeDir=
    bareKitVersion = 'v0.2.9'        // the defaults are the versions this release was tested with
    bareStowHostVersion = 'v0.2.2'
    bareRpcVersion = 'v0.6.0'
}
```

- **Node.js** is looked for in `nodeDir`, then on the `PATH` of the build, then on the `PATH` of your login shell. The last one covers an IDE that was not started from a terminal while Node.js comes from a version manager such as nvm.
- **Engine.** V8 and QuickJS are both supported and give the same results. QuickJS makes the app about 43 MB smaller per ABI before compression (its `libbare-kit.so` is 2.7 MB against 45.7 MB for `arm64-v8a`), is slower on the two seed calls and keeps more memory when a worklet stops, see [Known limitations](#known-limitations). Switching needs no clean build.
- **ABIs.** The worklet is built for the ABIs in `android.defaultConfig.ndk.abiFilters` of the module. With none set, the plugin sets `arm64-v8a` and `x86_64`. To ship one ABI only, set it there.
- **A library module** can apply the plugin instead of the app. The generated code, the bundle and the addons then travel in its AAR. Apply the plugin in one module of an app only, and set `ndk { abiFilters 'arm64-v8a', 'x86_64' }` in the app module yourself: otherwise the APK also packs Bare Kit for the 32-bit ABIs, which have no addons.
- **The wallet packages are not pinned.** The bundler installs the packages your configuration names at their newest version, the first time and whenever the version of the plugin changes. Everything else comes from the lockfile of this release. The versions a build used are in `.wdk/package-lock.json`: keep a copy with every release you ship.
- **If your app already ships `libc++_shared.so`** from another library, add `packaging { jniLibs { pickFirsts += '**/libc++_shared.so' } }`. The library carries the NDK's copy because a native addon of the worklet needs it. This case has not been run.

## Quick start

```kotlin
import to.tether.wdk.worklet.WdkCore

val wdk = WdkCore(context)

// Create a wallet and show the mnemonic for backup
val entropy = wdk.generateEntropyAndEncrypt(wordCount = 12)
val mnemonic = wdk.getMnemonicFromEntropy(
    encryptedEntropy = entropy.encryptedEntropyBuffer,
    encryptionKey = entropy.encryptionKey
)

// Initialize the wallet with your networks
val config = """
{
    "networks": {
        "ethereum": {
            "blockchain": "ethereum",
            "config": { "chainId": 1, "provider": "https://eth-mainnet.example.com" }
        }
    }
}
"""
wdk.initializeWDK(
    encryptionKey = entropy.encryptionKey,
    encryptedSeed = entropy.encryptedSeedBuffer,
    config = config
)

val address = wdk.getAddress(network = "ethereum")
val balance = wdk.getBalance(network = "ethereum")

// Lock the wallet: wipes the seed, keeps the worklet running
wdk.dispose()
```

`import to.tether.wdk.worklet.WdkCore` brings the type and the function that creates it. The errors and the result types are in `to.tether.wdk.core`. The import resolves after the first build, which generates the code.

## API

One instance can be shared between coroutines and threads. The worklet starts with the first call. Keep one instance for the life of your process.

| Method | Description |
| --- | --- |
| `WdkCore(context, startTimeout)` | Creates the client. `startTimeout` is how long a worklet may take to start (default 20 s) |
| `workletStart()` | Starts the worklet now instead of on the first call |
| `shutdown()` | Stops the worklet and returns its exit code. The next call starts a new one |
| `generateEntropyAndEncrypt(wordCount)` | New mnemonic (12 or 24 words). Returns an `EntropyResult`: `encryptionKey`, `encryptedSeedBuffer`, `encryptedEntropyBuffer` |
| `getMnemonicFromEntropy(encryptedEntropy, encryptionKey)` | Decrypts the entropy to the mnemonic phrase |
| `getSeedAndEntropyFromMnemonic(mnemonic)` | Converts an existing mnemonic to the same three encrypted values |
| `initializeWDK(encryptionKey, encryptedSeed, config)` | Initializes the wallet with keys and network configuration |
| `registerWallet(config)` | Adds wallets to an initialized wallet. Returns the blockchains registered |
| `registerProtocol(config)` | Adds a protocol to an initialized wallet |
| `resetWallets(config)` | Registers some networks again with a new configuration, keeping the seed |
| `dispose(blockchains)` | Wipes the seed and the wallets, or only the named blockchains. The worklet keeps running |
| `getAddress(network, accountIndex, timeout)` | The account address, as a string |
| `getBalance(network, accountIndex, timeout)` | The account balance, as a string |
| `callMethod(methodName, network, accountIndex, args, options, timeout)` | Calls any method of an account |
| `callModule(methodName, module, args, timeout)` | Calls a method of a module bundled with the worklet |
| `moduleEvents(module)` | A `Flow` of the events the modules send, of one module or of all |

Every method apart from `WdkCore(…)` and `moduleEvents` is a `suspend` function. `config`, `args` and `options` are JSON strings. `callMethod` and `callModule` return the result as parsed JSON: a `String`, a number, a `Boolean`, an `org.json.JSONObject` or an `org.json.JSONArray`.

Nothing stops the worklet of an instance your code no longer references: call `shutdown()` when your app is done with the core. A flow of `moduleEvents` never completes; cancel its collection.

### Deadlines

| Calls | Deadline |
| --- | --- |
| `workletStart`, `generateEntropyAndEncrypt`, `getMnemonicFromEntropy`, `getSeedAndEntropyFromMnemonic` | 30 s (`WdkCore.DEFAULT_READ_TIMEOUT`) |
| `getAddress`, `getBalance` | `timeout`, 30 s by default |
| `callMethod`, `callModule` | `timeout`, none by default |
| `initializeWDK`, `registerWallet`, `registerProtocol`, `resetWallets`, `dispose` | none |

`callMethod` has no default because the core cannot tell a read from a send by the method name. Pass `timeout` yourself for reads, and leave it out for anything that signs or sends.

`timeout` is a `kotlin.time.Duration`. `null` waits without a deadline; zero or a negative value times out at once and sends nothing. The deadline counts from the moment the request is sent: a first call also waits for the worklet to start, which has its own limit (`startTimeout`).

A call that runs out of time throws `WdkError.Timeout` and the worklet keeps running. **A send that timed out can still go out**: check the account before sending again.

For a call without a deadline, such as `initializeWDK` on a restore screen, bring your own: `withTimeout` around the call, then `dispose()` before you initialize again.

### Cancelling a call

There is no cancel method: cancel the coroutine that awaits the call.

```kotlin
val balance = scope.async { wdk.getBalance(network = "ethereum") }

// later, for example when the user leaves the screen
balance.cancel()
```

The call throws a `CancellationException`, not a `WdkError`, and the worklet is told to stop handling the request. A method that already started may still finish, so the rule for sends is the same as for a timeout. Your own `withTimeout` around a call is a cancellation too: it throws `TimeoutCancellationException`, not `WdkError.Timeout`. A call made in `viewModelScope` is cancelled this way when its view model is cleared.

## Errors

```kotlin
sealed class WdkError : Exception {
    class Worklet(code, name, message, details)        // the worklet answered with an error
    class Timeout                                      // no answer within the deadline
    class WorkletStopped(code, message, exitCode)      // the worklet could not start, died or was shut down
    class InvalidResponse(message)                     // an answer the core cannot read
}
```

A `WdkError.Worklet` carries `code`, `name`, `message`, `details` and `reason`, so you can branch without reading the message:

```kotlin
try {
    wdk.callMethod(methodName = "sendTransaction", network = "bitcoin", args = args)
} catch (e: WdkError.Worklet) {
    when {
        e.reason == "INSUFFICIENT_BALANCE" -> { /* e.code == WdkError.Code.WALLET_ERROR, e.name == "TransactionError" */ }
        e.code == WdkError.Code.WDK_MANAGER_INIT -> { /* no wallet in the worklet: call initializeWDK again */ }
        else -> throw e
    }
}
```

The codes are `INTERNAL_ERROR`, `WDK_MANAGER_INIT`, `BAD_REQUEST`, `METHOD_NOT_ALLOWED`, `DECRYPTION_FAILED`, `WALLET_ERROR`, `PROTOCOL_ERROR` and `MODULE_ERROR`, as constants of `WdkError.Code`; a later worklet can send others, and `code.value` is the string. `details` holds the simple properties of the thrown error as `WdkError.Detail.Text`, `Number` or `Bool`. Whether an error has a `name` other than `"Error"` and a `reason` depends on the wallet package: a fee quote on an empty Bitcoin wallet answered `TransactionError` with `INSUFFICIENT_BALANCE`, the same on Ethereum answered the text of the provider with neither.

A `WdkError.WorkletStopped` carries `message`, and where bare-stow reports them a `code` such as `"WORKER_EXITED"` and the `exitCode`.

## When the worklet stops

- **It is replaced on the next call**, not at once. The calls that were waiting, and the wallet changes queued behind them, throw `WorkletStopped`.
- **A new worklet has no wallet.** Every wallet call answers `WDK_MANAGER_INIT` until you call `initializeWDK` again. The core does not keep your keys to do it for you.
- **The first call after a death either throws once or is already answered by the new worklet.** Handle both: treat `WorkletStopped` and `WDK_MANAGER_INIT` as "initialize again". Initialize once for all the calls that are waiting.
- **To lock or switch a wallet, use `dispose()`**, which keeps the worklet. `shutdown()` is for releasing the worklet itself, and each worklet that stops leaves memory behind, see [Known limitations](#known-limitations).
- **Wallet changes run in order.** `initializeWDK`, `registerWallet`, `registerProtocol`, `resetWallets` and `dispose` made on one instance are sent one after another. Other calls run concurrently.
- **An `initializeWDK` that fails while it registers a network leaves a wallet behind.** Call `dispose()` before you initialize again.

## Known limitations

- **A worklet that has read from the network leaves memory behind when it stops:** about 1 MB on V8 and about 40 MB on QuickJS (Pixel 9 emulator, 60 worklets in a row, linear). While one worklet runs, its memory does not grow with the number of calls on V8; on QuickJS it grew by about 0.1 MB per balance read over 40 reads. Thirty QuickJS worklets in a row in one process ended with the system stopping the process. Keep one instance for the life of your process, and use `dispose()`, not `shutdown()`, to lock or switch a wallet. A worklet that did not use the network leaves nothing behind.
- **QuickJS is slower on the seed calls:** `generateEntropyAndEncrypt` and `getSeedAndEntropyFromMnemonic` took about 1.5 s against 0.2 s on V8. Every other call was within a few milliseconds, and the results were the same in every test.
- **No 32-bit ABIs.** The build refuses `armeabi-v7a` and `x86`: the bundler writes two native addons without content for 32-bit ARM.
- **The wallet packages are not pinned**, see [Options](#options). Two builds of the same commit on different days can ship different wallet code.
- **JitPack needs the `resolutionStrategy` block** of [step 1](#1-add-jitpack-and-the-plugin): it serves the plugin under the coordinates of this repository, not under the plugin id.
- **Module events have not been run against a real module.** `callModule` and `moduleEvents` are tested against a stand-in worklet. A collector receives the events sent while it collects.
- **A worklet that fails while loading ends the app.** A damaged bundle aborts the process before Kotlin can catch anything. Errors in a running worklet do not.
- **Spark:** `getAddress` on Android is an open issue ([#11](https://github.com/tetherto/wdk-core-kotlin/issues/11)) and has not been tried on this release.
- **Not run yet:** a physical device, Android below 16 (API 36), an `x86_64` device or emulator, a release build with code shrinking, a consumer on Kotlin 2.3, Android Studio started outside a terminal, an app that already ships `libc++_shared.so`.

## Running the tests

```bash
./gradlew testDebugUnitTest                                   # the core against a worklet in memory, no device
./gradlew -p integration connectedDebugAndroidTest            # a real worklet on a connected device or emulator
./gradlew -p integration connectedDebugAndroidTest -Pwdk.engine=quickjs
```

[`integration/`](integration) is a build of its own that takes the plugin and the library from this folder: a library module that applies the plugin and holds the worklet tests, and an app module that takes the worklet from it. Building the library needs an Android NDK, version 27 or newer, in the Android SDK: it takes `libc++_shared.so` from there. The pinned toolchain is described in [`js/README.md`](js/README.md).

## License

Apache-2.0
