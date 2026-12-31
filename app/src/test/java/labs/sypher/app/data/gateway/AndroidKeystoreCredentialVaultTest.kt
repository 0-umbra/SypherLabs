package labs.sypher.app.data.gateway

import android.security.keystore.KeyPermanentlyInvalidatedException
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import labs.sypher.app.domain.gateway.CredentialRecordStatus
import labs.sypher.app.domain.gateway.CredentialUseResult
import labs.sypher.app.domain.gateway.CredentialVaultResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyStoreException
import java.util.Base64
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
    fun `uses distinct randomized ivs across repeated encryptions of identical secret`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val store = InMemoryEncryptedCredentialStore()
        val vault = AndroidKeystoreCredentialVault(
            keyProvider = FakeKeyMaterialProvider(),
            encryptedStore = store,
            ioDispatcher = dispatcher,
        )

        vault.storeCredential("conn-1", "sk-identical".toCharArray())
        val first = store.readRecord("conn-1")!!
        vault.storeCredential("conn-1", "sk-identical".toCharArray())
        val second = store.readRecord("conn-1")!!

        assertNotEquals(first.ivBase64, second.ivBase64)
        assertNotEquals(first.ciphertextBase64, second.ciphertextBase64)
        assertEquals(12, Base64.getDecoder().decode(second.ivBase64).size)
    }

    @Test
    fun `binds aad to connection id so transplanted ciphertext fails integrity check and status`() = runTest {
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

        assertEquals(CredentialRecordStatus.INVALIDATED, vault.credentialStatus("conn-2"))
        assertFalse(vault.hasCredential("conn-2"))
        val useResult = vault.withCredential("conn-2") { String(it) }
        assertTrue(useResult is CredentialUseResult.Invalidated)
    }

    @Test
    fun `tampered ciphertext gcm tag iv or truncated payload fails closed in status and read`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val store = InMemoryEncryptedCredentialStore()
        val vault = AndroidKeystoreCredentialVault(
            keyProvider = FakeKeyMaterialProvider(),
            encryptedStore = store,
            ioDispatcher = dispatcher,
        )

        vault.storeCredential("conn-1", "sk-authentic".toCharArray())
        val original = store.readRecord("conn-1")!!
        assertEquals(CredentialRecordStatus.SEALED, vault.credentialStatus("conn-1"))

        // 1. Tamper first ciphertext byte
        val tamperedBody = Base64.getDecoder().decode(original.ciphertextBase64)
        tamperedBody[0] = (tamperedBody[0].toInt() xor 0xFF).toByte()
        store.writeRecord(
            "conn-1",
            original.copy(ciphertextBase64 = Base64.getEncoder().encodeToString(tamperedBody)),
        )
        assertEquals(CredentialRecordStatus.INVALIDATED, vault.credentialStatus("conn-1"))
        assertFalse(vault.hasCredential("conn-1"))
        assertTrue(vault.withCredential("conn-1") { String(it) } is CredentialUseResult.Invalidated)

        // 2. Tamper GCM authentication tag byte (last byte)
        val tamperedTag = Base64.getDecoder().decode(original.ciphertextBase64)
        tamperedTag[tamperedTag.lastIndex] = (tamperedTag[tamperedTag.lastIndex].toInt() xor 0x01).toByte()
        store.writeRecord(
            "conn-1",
            original.copy(ciphertextBase64 = Base64.getEncoder().encodeToString(tamperedTag)),
        )
        assertEquals(CredentialRecordStatus.INVALIDATED, vault.credentialStatus("conn-1"))
        assertTrue(vault.withCredential("conn-1") { String(it) } is CredentialUseResult.Invalidated)

        // 3. Tamper IV byte
        val tamperedIv = Base64.getDecoder().decode(original.ivBase64)
        tamperedIv[0] = (tamperedIv[0].toInt() xor 0xFF).toByte()
        store.writeRecord(
            "conn-1",
            original.copy(ivBase64 = Base64.getEncoder().encodeToString(tamperedIv)),
        )
        assertEquals(CredentialRecordStatus.INVALIDATED, vault.credentialStatus("conn-1"))
        assertTrue(vault.withCredential("conn-1") { String(it) } is CredentialUseResult.Invalidated)

        // 4. Truncated ciphertext (< GCM tag size) also fails status + read checks
        store.writeRecord(
            "conn-1",
            original.copy(ciphertextBase64 = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))),
        )
        assertEquals(CredentialRecordStatus.INVALIDATED, vault.credentialStatus("conn-1"))
        assertTrue(vault.withCredential("conn-1") { String(it) } is CredentialUseResult.Invalidated)
    }

    @Test
    fun `malformed base64 stored record fails closed as invalidated`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val store = InMemoryEncryptedCredentialStore()
        val vault = AndroidKeystoreCredentialVault(
            keyProvider = FakeKeyMaterialProvider(),
            encryptedStore = store,
            ioDispatcher = dispatcher,
        )
        vault.storeCredential("conn-seed", "sk-seed".toCharArray())
        store.writeRecord("conn-bad", EncryptedCredentialRecord(ivBase64 = "!!!", ciphertextBase64 = "???"))

        assertEquals(CredentialRecordStatus.INVALIDATED, vault.credentialStatus("conn-bad"))
        assertTrue(vault.withCredential("conn-bad") { String(it) } is CredentialUseResult.Invalidated)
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
        assertNull(store.readRecord("conn-1"))
    }

    @Test
    fun `blank secret is rejected and wiped without persisting record`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val store = InMemoryEncryptedCredentialStore()
        val vault = AndroidKeystoreCredentialVault(
            keyProvider = FakeKeyMaterialProvider(),
            encryptedStore = store,
            ioDispatcher = dispatcher,
        )

        val blank = "   ".toCharArray()
        val result = vault.storeCredential("conn-1", blank)
        assertTrue(result is CredentialVaultResult.Unavailable)
        assertTrue(blank.all { it == '\u0000' })
        assertNull(store.readRecord("conn-1"))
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
