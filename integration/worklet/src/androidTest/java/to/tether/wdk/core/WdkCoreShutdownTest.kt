package to.tether.wdk.core

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import to.tether.wdk.worklet.WdkCore

/**
 * Validates that WdkCore.shutdown() stops the worklet safely, without SIGSEGV, and that the
 * instance works again afterwards.
 * Each test creates and shuts down its own WdkCore instance.
 */
@RunWith(AndroidJUnit4::class)
class WdkCoreShutdownTest {

    private fun createWdkCore(): WdkCore {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        return WdkCore(context)
    }

    @Test
    fun disposeAndShutdown_returnsExitCodeZero() = runBlocking {
        val wdk = createWdkCore()

        wdk.workletStart()
        val entropy = wdk.generateEntropyAndEncrypt(wordCount = 12)
        assertNotNull(entropy)

        wdk.dispose()
        val exitCode = wdk.shutdown()

        assertEquals(0, exitCode)
    }

    @Test
    fun shutdownWithoutDispose_returnsExitCodeZero() = runBlocking {
        val wdk = createWdkCore()

        wdk.workletStart()
        wdk.generateEntropyAndEncrypt(wordCount = 12)

        val exitCode = wdk.shutdown()

        assertEquals(0, exitCode)
    }

    @Test
    fun doubleShutdown_isIdempotent() = runBlocking {
        val wdk = createWdkCore()

        wdk.workletStart()
        wdk.dispose()
        wdk.shutdown()
        val second = wdk.shutdown()

        assertNull(second)
    }

    @Test
    fun shutdownBeforeAnyCall_returnsNull() = runBlocking {
        val wdk = createWdkCore()

        val exitCode = wdk.shutdown()

        assertNull(exitCode)
    }

    /**
     * Regression test for the BoringSSL pthread_key dangling-destructor crash.
     *
     * Before bare-crypto 1.13.7 / bare-tls 3.1.4, terminating the worklet would let V8 unload
     * libbare-crypto.so / libbare-tls.so. BoringSSL's pthread_key destructor (registered via
     * pthread_key_create) then pointed into unmapped memory, and the next thread to exit
     * anywhere in the process crashed inside pthread_key_clean_all with SIGSEGV.
     *
     * This test reproduces that scenario by spawning fresh threads *after* shutdown() and
     * joining them — forcing the kernel to walk pthread keys for those threads. If the
     * destructor pointer is still valid (i.e. the addon stays mapped), the threads exit cleanly.
     * If it's dangling, the JVM dies and this test fails to complete.
     */
    @Test
    fun threadExitAfterShutdown_doesNotCrashFromDanglingDestructor() = runBlocking {
        val wdk = createWdkCore()

        wdk.workletStart()
        wdk.generateEntropyAndEncrypt(wordCount = 12)
        wdk.dispose()
        wdk.shutdown()

        repeat(20) {
            Thread {
                Thread.sleep(5)
            }.apply {
                start()
                join(1000)
            }
        }
    }

    @Test
    fun afterShutdown_theSameInstanceWorksOnANewWorklet() = runBlocking {
        // Arrange: an instance whose worklet was stopped, as an app stops it.
        val wdk = createWdkCore()
        wdk.workletStart()
        wdk.shutdown()

        try {
            // Act: the same instance, on a new worklet, through a full derivation.
            wdk.workletStart()
            val secrets = wdk.getSeedAndEntropyFromMnemonic(TEST_MNEMONIC)
            wdk.initializeWDK(
                encryptionKey = secrets.encryptionKey,
                encryptedSeed = secrets.encryptedSeedBuffer,
                config = ETHEREUM_CONFIG
            )
            val address = wdk.getAddress("ethereum")

            // Assert: the first Ethereum account of the BIP39 test mnemonic (m/44'/60'/0'/0/0).
            assertEquals("0x9858EfFD232B4033E47d90003D41EC34EcaEda94", address)
        } finally {
            wdk.dispose()
            wdk.shutdown()
        }
    }

    private companion object {
        const val TEST_MNEMONIC =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        val ETHEREUM_CONFIG = """
            {
                "networks": {
                    "ethereum": {
                        "blockchain": "ethereum",
                        "config": { "rpcUrl": "https://eth.example.com" }
                    }
                }
            }
        """.trimIndent()
    }
}
