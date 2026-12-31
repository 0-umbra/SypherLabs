package labs.sypher.app.data.gateway

import android.security.keystore.KeyPermanentlyInvalidatedException
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import labs.sypher.app.domain.gateway.CredentialRecordStatus
import labs.sypher.app.domain.gateway.CredentialUseResult
import labs.sypher.app.domain.gateway.CredentialVaultResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyStoreException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class AndroidKeystoreCredentialVaultTest {

    private class FakeKeyMaterialProvider : KeyMaterialProvider {
        private val keys = mutableMapOf<String, SecretKey>()
        var failNextWithInvalidated = false
        var failAllWithUnavailable = false

        override fun getOrCreateKey(alias: String): SecretKey {
            if (failAllWithUnavailable) throw KeyStoreException("Keystore hardware unavailable")
            if (failNextWithInvalidated) {
                failNextWithInvalidated = false
                throw KeyPermanentlyInvalidatedException("Lock screen changed")
            }
            return keys.getOrPut(alias) {
                KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            }
        }

        override fun getExistingKey(alias: String): SecretKey? {
            if (failAllWithUnavailable) throw KeyStoreException("Keystore hardware unavailable")
            if (failNextWithInvalidated) {
                throw KeyPermanentlyInvalidatedException("Lock screen changed")
            }
            return keys[alias]
        }

        override fun deleteKey(alias: String) {
            keys.remove(alias)
        }
    }

    @Test
    fun `encrypts decrypts in scoped boundary and zeroes secret buffers`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val store = InMemoryEncryptedCredentialStore()
        val keyProvider = FakeKeyMaterialProvider()
        val vault = AndroidKeystoreCredentialVault(
            keyProvider = keyProvider,
            encryptedStore = store,
            ioDispatcher = dispatcher,
        )

        val inputSecret = "sk-sypher-test-987654321".toCharArray()
        val storeResult = vault.storeCredential("conn-1", inputSecret)

        assertEquals(CredentialVaultResult.Stored, storeResult)
        assertTrue(inputSecret.all { it == '\u0000' })
        assertTrue(vault.hasCredential("conn-1"))
        assertEquals(CredentialRecordStatus.SEALED, vault.credentialStatus("conn-1"))

        val storedBlob = store.readRecord("conn-1")
        assertNotNull(storedBlob)
        assertFalse(storedBlob!!.ciphertextBase64.contains("sk-sypher"))

        var leakedRef: CharArray? = null
        val useResult = vault.withCredential("conn-1") { chars ->
            leakedRef = chars
            String(chars)
        }

        assertTrue(useResult is CredentialUseResult.Success)
        assertEquals("sk-sypher-test-987654321", (useResult as CredentialUseResult.Success).value)
        assertNotNull(leakedRef)
        assertTrue(leakedRef!!.all { it == '\u0000' })
    }

    @Test
    fun `binds aad to connection id so transplanted ciphertext fails integrity check`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val store = InMemoryEncryptedCredentialStore()
        val keyProvider = FakeKeyMaterialProvider()
        val vault = AndroidKeystoreCredentialVault(
            keyProvider = keyProvider,
            encryptedStore = store,
            ioDispatcher = dispatcher,
        )

        vault.storeCredential("conn-1", "sk-secret-alpha".toCharArray())
        val record = store.readRecord("conn-1")!!
        store.writeRecord("conn-2", record)

        val useResult = vault.withCredential("conn-2") { String(it) }
        assertTrue(useResult is CredentialUseResult.Invalidated)
    }

    @Test
    fun `missing keystore key reports invalidated and never falls back to plaintext`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val store = InMemoryEncryptedCredentialStore()
        val keyProvider = FakeKeyMaterialProvider()
        val vault = AndroidKeystoreCredentialVault(
            keyProvider = keyProvider,
            encryptedStore = store,
            ioDispatcher = dispatcher,
        )

        vault.storeCredential("conn-1", "sk-secret-123".toCharArray())
        keyProvider.deleteKey(AndroidKeystoreCredentialVault.DEFAULT_MASTER_KEY_ALIAS)

        assertEquals(CredentialRecordStatus.INVALIDATED, vault.credentialStatus("conn-1"))
        assertFalse(vault.hasCredential("conn-1"))

        val useResult = vault.withCredential("conn-1") { String(it) }
        assertTrue(useResult is CredentialUseResult.Invalidated)
    }

    @Test
    fun `permanently invalidated key fails read cleanly and rotates on new store`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val store = InMemoryEncryptedCredentialStore()
        val keyProvider = FakeKeyMaterialProvider()
        val vault = AndroidKeystoreCredentialVault(
            keyProvider = keyProvider,
            encryptedStore = store,
            ioDispatcher = dispatcher,
        )

        vault.storeCredential("conn-old", "sk-old-key".toCharArray())
        keyProvider.failNextWithInvalidated = true

        val readFailed = vault.withCredential("conn-old") { String(it) }
        assertTrue(readFailed is CredentialUseResult.Invalidated)
        assertEquals(CredentialRecordStatus.INVALIDATED, vault.credentialStatus("conn-old"))

        val reStored = vault.storeCredential("conn-new", "sk-new-key".toCharArray())
        assertEquals(CredentialVaultResult.Stored, reStored)

        // Orphaned blob from invalidated key was wiped during master-key rotation.
        assertEquals(CredentialRecordStatus.MISSING, vault.credentialStatus("conn-old"))
        val newRead = vault.withCredential("conn-new") { String(it) }
        assertEquals("sk-new-key", (newRead as CredentialUseResult.Success).value)
    }

    @Test
    fun `unavailable keystore fails closed without plaintext storage`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val store = InMemoryEncryptedCredentialStore()
        val keyProvider = FakeKeyMaterialProvider().apply {
            failAllWithUnavailable = true
        }
        val vault = AndroidKeystoreCredentialVault(
            keyProvider = keyProvider,
            encryptedStore = store,
            ioDispatcher = dispatcher,
        )

        val secret = "sk-never-plaintext".toCharArray()
        val result = vault.storeCredential("conn-1", secret)

        assertTrue(result is CredentialVaultResult.Unavailable)
        assertTrue(secret.all { it == '\u0000' })
        assertEquals(null, store.readRecord("conn-1"))
    }

    @Test
    fun `revoke removes encrypted credential record`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val store = InMemoryEncryptedCredentialStore()
        val keyProvider = FakeKeyMaterialProvider()
        val vault = AndroidKeystoreCredentialVault(
            keyProvider = keyProvider,
            encryptedStore = store,
            ioDispatcher = dispatcher,
        )

        vault.storeCredential("conn-1", "sk-temp".toCharArray())
        assertTrue(vault.hasCredential("conn-1"))

        vault.revokeCredential("conn-1")
        assertFalse(vault.hasCredential("conn-1"))
        assertEquals(CredentialRecordStatus.MISSING, vault.credentialStatus("conn-1"))
        assertTrue(vault.withCredential("conn-1") { String(it) } is CredentialUseResult.Missing)
    }
}
