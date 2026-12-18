package to.tether.wdk.integration

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import to.tether.wdk.worklet.WdkCore

/**
 * Runs the worklet in an app that does not apply the plugin: the generated code, the bundle and
 * the addons reach it through the library module that does.
 */
@RunWith(AndroidJUnit4::class)
class WorkletFromLibraryTest {

    @Test
    fun theAppDerivesTheKnownAddress_onTheWorkletOfTheLibrary() = runBlocking {
        val wdk = WdkCore(InstrumentationRegistry.getInstrumentation().targetContext)

        try {
            val secrets = wdk.getSeedAndEntropyFromMnemonic(TEST_MNEMONIC)
            wdk.initializeWDK(
                encryptionKey = secrets.encryptionKey,
                encryptedSeed = secrets.encryptedSeedBuffer,
                config = BITCOIN_CONFIG
            )
            val address = wdk.getAddress("bitcoin")

            // The first native SegWit account of the BIP39 test mnemonic on testnet (m/84'/1'/0'/0/0).
            assertEquals("tb1q6rz28mcfaxtmd6v789l9rrlrusdprr9pqcpvkl", address)
        } finally {
            wdk.shutdown()
        }
    }

    private companion object {
        const val TEST_MNEMONIC =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        val BITCOIN_CONFIG = """
            {
                "networks": {
                    "bitcoin": {
                        "blockchain": "bitcoin",
                        "config": {
                            "network": "testnet",
                            "client": {
                                "type": "blockbook-http",
                                "clientConfig": { "url": "https://blockbook.tbtc-1.zelcore.io/api" }
                            }
                        }
                    }
                }
            }
        """.trimIndent()
    }
}
