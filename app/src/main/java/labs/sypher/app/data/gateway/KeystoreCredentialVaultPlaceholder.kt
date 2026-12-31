package labs.sypher.app.data.gateway

import labs.sypher.app.domain.gateway.CredentialVault
import labs.sypher.app.domain.gateway.CredentialVaultPosture
import labs.sypher.app.domain.gateway.CredentialVaultResult

class KeystoreCredentialVaultPlaceholder : CredentialVault {

    override fun posture(): CredentialVaultPosture = CredentialVaultPosture(
        isKeystoreEnabled = false,
        summary = "Credential storage is disabled in v0.1.0; Android Keystore sealing activates in Phase 2.",
        guarantees = listOf(
            "API keys are never stored in plaintext preferences, files, or logs.",
            "URL validation rejects embedded user:password@ credentials in endpoints.",
            "Phase 2 seals user credentials using hardware-backed Android Keystore AES-GCM.",
        ),
    )

    override suspend fun storeCredential(
        connectionId: String,
        secret: CharArray,
    ): CredentialVaultResult {
        secret.fill('\u0000')
        return CredentialVaultResult.Unavailable(
            reason = "Encrypted Keystore storage is scheduled for Phase 2. Credentials are not stored in v0.1.0.",
        )
    }

    override suspend fun hasCredential(connectionId: String): Boolean = false

    override suspend fun revokeCredential(connectionId: String): CredentialVaultResult =
        CredentialVaultResult.Cleared
}
