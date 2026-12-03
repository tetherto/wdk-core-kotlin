package to.tether.wdk.core

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import to.tether.wdk.worklet.WdkCore

/**
 * Validates that an error of a real worklet reaches the app with its code, name and message.
 * Each test creates and shuts down its own WdkCore instance.
 */
@RunWith(AndroidJUnit4::class)
class WdkCoreErrorTest {

    private fun createWdkCore(): WdkCore =
        WdkCore(InstrumentationRegistry.getInstrumentation().targetContext)

    @Test
    fun aCallOnANetworkWithoutWallet_throwsTheErrorOfTheWallet() = runBlocking {
        val wdk = createWdkCore()
        try {
            // Arrange: a wallet on ethereum only.
            val secrets = wdk.getSeedAndEntropyFromMnemonic(TEST_MNEMONIC)
            wdk.initializeWDK(
                encryptionKey = secrets.encryptionKey,
                encryptedSeed = secrets.encryptedSeedBuffer,
                config = ETHEREUM_CONFIG
            )

            // Act
            val error = runCatching { wdk.getAddress("solana") }.exceptionOrNull() as WdkError.Worklet

            // Assert
            assertEquals(WdkError.Code.WALLET_ERROR, error.code)
            assertEquals("Error", error.name)
            assertEquals("No wallet registered for blockchain: solana.", error.message)
            assertNull(error.reason)
        } finally {
            wdk.shutdown()
        }
    }

    @Test
    fun aKeyThatDoesNotDecryptTheSeed_throwsDecryptionFailed() = runBlocking {
        val wdk = createWdkCore()
        try {
            // Arrange: the seed of one wallet and the key of another.
            val secrets = wdk.getSeedAndEntropyFromMnemonic(TEST_MNEMONIC)
            val otherKey = wdk.generateEntropyAndEncrypt(wordCount = 12).encryptionKey

            // Act
            val error = runCatching {
                wdk.initializeWDK(
                    encryptionKey = otherKey,
                    encryptedSeed = secrets.encryptedSeedBuffer,
                    config = ETHEREUM_CONFIG
                )
            }.exceptionOrNull() as WdkError.Worklet

            // Assert
            assertEquals(WdkError.Code.DECRYPTION_FAILED, error.code)
        } finally {
            wdk.shutdown()
        }
    }

    @Test
    fun callModule_onABundleWithoutAModule_throwsTheErrorOfTheWorklet() = runBlocking {
        val wdk = createWdkCore()
        try {
            // Act: the bundle of these tests has no module.
            val error = runCatching {
                wdk.callModule(methodName = "list", module = "addressBook")
            }.exceptionOrNull() as WdkError.Worklet

            // Assert
            assertEquals(WdkError.Code.BAD_REQUEST, error.code)
            assertEquals("Error", error.name)
            assertEquals("No modules are bundled in this worklet", error.message)
        } finally {
            wdk.shutdown()
        }
    }

    private companion object {
        const val TEST_MNEMONIC =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

        val ETHEREUM_CONFIG = """
            {
                "networks": {
                    "ethereum": { "blockchain": "ethereum", "config": { "chainId": 1 } }
                }
            }
        """.trimIndent()
    }
}
