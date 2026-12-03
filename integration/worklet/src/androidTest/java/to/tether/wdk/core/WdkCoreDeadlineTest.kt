package to.tether.wdk.core

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import to.tether.wdk.worklet.WdkCore
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Validates deadlines and cancellation against a real worklet: the call ends, and the worklet
 * keeps running with its wallet.
 * Each test creates and shuts down its own WdkCore instance.
 */
@RunWith(AndroidJUnit4::class)
class WdkCoreDeadlineTest {

    // A provider that never answers: a local port that takes connections and says nothing, so
    // that a balance read waits whatever network the device has.
    private val silentProvider = ServerSocket(0, 50, InetAddress.getByName(LOOPBACK))

    @After
    fun closeTheProvider() = silentProvider.close()

    /** A core with the test wallet on the silent provider. */
    private suspend fun createInitializedWdkCore(): WdkCore {
        val wdk = WdkCore(InstrumentationRegistry.getInstrumentation().targetContext)
        val secrets = wdk.getSeedAndEntropyFromMnemonic(TEST_MNEMONIC)
        wdk.initializeWDK(
            encryptionKey = secrets.encryptionKey,
            encryptedSeed = secrets.encryptedSeedBuffer,
            config = """
                {
                    "networks": {
                        "ethereum": {
                            "blockchain": "ethereum",
                            "config": { "chainId": 1, "provider": "http://$LOOPBACK:${silentProvider.localPort}" }
                        }
                    }
                }
            """.trimIndent()
        )
        return wdk
    }

    @Test
    fun aCallThatTimesOut_throwsATimeout_andTheWorkletKeepsRunningWithItsWallet() = runBlocking {
        val wdk = createInitializedWdkCore()
        try {
            // Act: a call the worklet cannot answer before its deadline, then a call with the
            // default deadline.
            val error = runCatching { wdk.getBalance("ethereum", timeout = DEADLINE) }.exceptionOrNull()
            val address = wdk.getAddress("ethereum")

            // Assert
            assertEquals(TIMEOUT_MESSAGE, (error as WdkError.Timeout).message)
            assertEquals(KNOWN_ADDRESS, address)
        } finally {
            wdk.shutdown()
        }
    }

    @Test
    fun aDeadlineThatHasPassed_timesOutAtOnce_andTheWorkletKeepsRunningWithItsWallet() = runBlocking {
        val wdk = createInitializedWdkCore()
        try {
            val error = runCatching { wdk.getAddress("ethereum", timeout = Duration.ZERO) }.exceptionOrNull()
            val address = wdk.getAddress("ethereum")

            assertEquals(TIMEOUT_MESSAGE, (error as WdkError.Timeout).message)
            assertEquals(KNOWN_ADDRESS, address)
        } finally {
            wdk.shutdown()
        }
    }

    @Test
    fun aCancelledCall_throwsACancellation_andTheWorkletKeepsRunningWithItsWallet() = runBlocking {
        val wdk = createInitializedWdkCore()
        try {
            // Arrange: a call without a deadline that the worklet cannot answer.
            val call = async { wdk.getBalance("ethereum", timeout = null) }
            delay(DEADLINE)

            // Act
            call.cancel()
            val error = runCatching { call.await() }.exceptionOrNull()
            val address = wdk.getAddress("ethereum")

            // Assert
            assertTrue("got $error", error is CancellationException)
            assertEquals(KNOWN_ADDRESS, address)
        } finally {
            wdk.shutdown()
        }
    }

    private companion object {
        /** Long enough for the request to reach the worklet and the provider. */
        val DEADLINE = 500.milliseconds

        /** Named as an IPv4 address: Android's default loopback address is the IPv6 one. */
        const val LOOPBACK = "127.0.0.1"

        const val TIMEOUT_MESSAGE = "Timeout: the worklet did not answer within the deadline of the call"

        const val TEST_MNEMONIC =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

        /** The first Ethereum account of the BIP39 test mnemonic (m/44'/60'/0'/0/0). */
        const val KNOWN_ADDRESS = "0x9858EfFD232B4033E47d90003D41EC34EcaEda94"
    }
}
