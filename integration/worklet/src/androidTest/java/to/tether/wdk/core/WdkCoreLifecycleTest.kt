package to.tether.wdk.core

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import to.holepunch.bare.kit.Worklet
import to.tether.wdk.worklet.WdkCore
import to.tether.wdk.worklet.start
import java.io.File

/**
 * Validates what the core does around the life of a real worklet: a worklet that dies is
 * replaced, stopping and starting leaves nothing behind, and the wallets of an initialized WDK
 * can be reset.
 * Each test creates and shuts down its own WdkCore instance.
 */
@RunWith(AndroidJUnit4::class)
class WdkCoreLifecycleTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    /** A value of /proc/self/status, which counts the native threads too. */
    private fun processStatus(key: String): Int =
        File("/proc/self/status").readLines().first { it.startsWith("$key:") }
            .substringAfter(":").trim().substringBefore(" ").toInt()

    private suspend fun initializeEthereum(wdk: WdkCore, config: String = ETHEREUM_CONFIG) {
        val secrets = wdk.getSeedAndEntropyFromMnemonic(TEST_MNEMONIC)
        wdk.initializeWDK(
            encryptionKey = secrets.encryptionKey,
            encryptedSeed = secrets.encryptedSeedBuffer,
            config = config
        )
    }

    @Test
    fun aKilledWorklet_isReplaced_andTheNewOneDerivesTheKnownAddress() = runBlocking {
        // Arrange: a core that keeps the Bare Kit worklet of each start, with a wallet on the first.
        val worklets = mutableListOf<Worklet>()
        val wdk = to.tether.wdk.core.WdkCore { register ->
            val started = start(context, handlers = register)
            worklets += started.worklet
            WdkSession(started.rpc, started.ipc)
        }
        try {
            initializeEthereum(wdk)

            // Act: the worklet is killed without the core being told, and has ended. The first
            // call after that may still meet the dead worklet and fail; the one after it must not.
            // Without the wait a slow device still answers the first call from the dying worklet,
            // and it is the second call that meets its end.
            worklets[0].terminate()
            worklets[0].wait()
            val firstError = runCatching { wdk.workletStart() }.exceptionOrNull()
            wdk.workletStart()
            val withoutWallet = runCatching { wdk.getAddress("ethereum") }.exceptionOrNull()
            initializeEthereum(wdk)
            val address = wdk.getAddress("ethereum")

            // Assert: the call that met the dead worklet says so, the new worklet has no wallet,
            // and after initializeWDK it derives the first Ethereum account of the test mnemonic.
            assertTrue("got $firstError", firstError == null || firstError is WdkError.WorkletStopped)
            assertEquals(2, worklets.size)
            assertEquals(WdkError.Code.WDK_MANAGER_INIT, (withoutWallet as WdkError.Worklet).code)
            assertEquals(KNOWN_ADDRESS, address)
        } finally {
            wdk.shutdown()
        }
    }

    @Test
    fun twoHundredStopAndStartCycles_leaveNoThreadBehind() = runBlocking {
        // Arrange: one cycle first, so that what a process loads once is loaded.
        val wdk = WdkCore(context)
        wdk.workletStart()
        wdk.shutdown()
        delay(SETTLE_MS)
        val threadsBefore = processStatus("Threads")
        val memoryBefore = processStatus("VmRSS")

        // Act
        val exitCodes = (1..CYCLES).map {
            wdk.workletStart()
            wdk.shutdown()
        }
        delay(SETTLE_MS)
        val threadsAfter = processStatus("Threads")
        val memoryAfter = processStatus("VmRSS")
        Log.i(
            "WdkCoreLifecycleTest",
            "$CYCLES cycles: threads $threadsBefore -> $threadsAfter, VmRSS $memoryBefore kB -> $memoryAfter kB, " +
                "${exitCodes.count { it == null }} stops reported no exit code"
        )

        // Assert: no worklet exited with a code other than 0, and no worklet thread is left.
        // A stop reports no code at all now and then (3 of about 1800 on V8): the generated
        // harness closes the IPC as soon as the worklet has ended, and the exit message of the
        // worklet can still be in it.
        assertEquals(emptyList<Int>(), exitCodes.filterNotNull().filter { it != 0 })
        assertTrue(
            "threads $threadsBefore -> $threadsAfter, VmRSS $memoryBefore kB -> $memoryAfter kB",
            threadsAfter <= threadsBefore + THREAD_TOLERANCE
        )
    }

    @Test
    fun resetWallets_registersANetworkAgain_andKeepsTheSeedAndTheOtherNetworks() = runBlocking {
        // Arrange: a wallet with two networks.
        val wdk = WdkCore(context)
        try {
            initializeEthereum(wdk, TWO_NETWORKS_CONFIG)

            // Act: only ethereum is reset.
            wdk.resetWallets(ETHEREUM_CONFIG)
            val ethereumAddress = wdk.getAddress("ethereum")
            val polygonAddress = wdk.getAddress("polygon")

            // Assert: both networks derive the same address from the seed.
            assertEquals(KNOWN_ADDRESS, ethereumAddress)
            assertEquals(KNOWN_ADDRESS, polygonAddress)
        } finally {
            wdk.shutdown()
        }
    }

    @Test
    fun resetWallets_withoutAnInitializedWdk_throwsTheErrorOfTheWorklet() = runBlocking {
        // Arrange: a worklet without a wallet.
        val wdk = WdkCore(context)
        try {
            wdk.workletStart()

            // Act
            val error = runCatching { wdk.resetWallets(ETHEREUM_CONFIG) }.exceptionOrNull()

            // Assert
            assertEquals(WdkError.Code.WDK_MANAGER_INIT, (error as WdkError.Worklet).code)
        } finally {
            wdk.shutdown()
        }
    }

    private companion object {
        const val CYCLES = 200

        /** The time given to the threads of a stopped worklet to end. */
        const val SETTLE_MS = 2_000L

        /** Threads of the runtime of the test itself that may come and go between two counts. */
        const val THREAD_TOLERANCE = 4

        const val TEST_MNEMONIC =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

        /** The first Ethereum account of the BIP39 test mnemonic (m/44'/60'/0'/0/0). */
        const val KNOWN_ADDRESS = "0x9858EfFD232B4033E47d90003D41EC34EcaEda94"

        val ETHEREUM_CONFIG = """
            {
                "networks": {
                    "ethereum": { "blockchain": "ethereum", "config": { "chainId": 1 } }
                }
            }
        """.trimIndent()

        val TWO_NETWORKS_CONFIG = """
            {
                "networks": {
                    "ethereum": { "blockchain": "ethereum", "config": { "chainId": 1 } },
                    "polygon": { "blockchain": "polygon", "config": { "chainId": 137 } }
                }
            }
        """.trimIndent()
    }
}
