# The pinned JavaScript toolchain (`js/`)

This folder holds what the Gradle plugin installs into an app to generate its worklet. An app does not use it directly: the three files are packed into the plugin, which writes them into `.wdk/` at the root of the app's build.

| File | What it is |
| --- | --- |
| `package.json` | The pins: the bundler, the worklet and the Bare runtime packages |
| `package-lock.json` | The exact version of every package those pins bring (141 entries) |
| `client-extension.js` | What the bundler appends to the generated Kotlin client: `WdkCore(context)` and the `WdkCore` type alias |

## What a build does with it

1. The plugin writes `package.json` and `package-lock.json` into `.wdk/`, unless that folder already holds this toolchain (it compares a SHA-256 of the two files).
2. `npm install` there.
3. `wdk-worklet-bundler generate --config wdk.config.js --install --client-extension client-extension.js`, with a configuration that lays `transport: 'bare-rpc'`, `language: 'kotlin'`, the engine and the ABIs over the app's `wdk.config.js`.
4. The generated Kotlin code, the bundle and the addons are handed to the Android build.

`--install` adds the packages the app's configuration names (`@tetherto/wdk`, the wallet modules) at their newest version, together with the packages they depend on. The packages of the lockfile keep their versions. What the wallets bring is not held by this lockfile, native addons included: a new release of a wallet package can add or move one.

## Pins

| Package | Pin |
| --- | --- |
| `@tetherto/wdk-worklet-bundler` | `github:claudiovb/wdk-worklet-bundler#f91bdb9` (bare-stow 0.4.0) |
| `@tetherto/pear-wrk-wdk` | `github:claudiovb/pear-wrk-wdk#fd16558` |
| `bare-stow-runtime` | `0.1.2` |
| `bare-wdk-runtime` | `3.0.2`, also as the override of `bare-node-runtime` |

The two git pins are replaced by published versions before the release is tagged. The versions of bare-kit-kotlin, bare-stow-host-kotlin and bare-rpc-kotlin are in [`gradle.properties`](../gradle.properties) at the root.

## Changing a pin

Edit `package.json`, then run `npm install` in this folder with Node.js `^22.21.0` or `>=24.9.0` and commit `package.json` and `package-lock.json` (`node_modules/` is ignored). Run the tests of [`integration/`](../integration) on both engines afterwards: the lockfile decides the version of every native addon in the app.
