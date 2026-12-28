package io.github.lionelsy.zoteroreader.data.prefs

enum class SecretReadHealth { HEALTHY, UNKNOWN }
enum class OneDriveSessionMaterialState { NONE, PRESENT, UNKNOWN }
enum class SecretBatchCommitOutcome { PERSISTED, APPLIED_VOLATILE_ONLY, NOT_PERSISTED, STORAGE_DEGRADED, PARTIAL_UNKNOWN }
sealed interface SecretMutation {
    data class PutString(val key: String, val value: String?) : SecretMutation
    data class PutLong(val key: String, val value: Long?) : SecretMutation
    data class Remove(val key: String) : SecretMutation
}
data class SecretWriteBatch(val mutations: List<SecretMutation> = emptyList())
data class GeneralPrefsWrite(
    val strings: Map<String, String?> = emptyMap(),
    val booleans: Map<String, Boolean?> = emptyMap(),
    val longs: Map<String, Long?> = emptyMap()
)
enum class ZoteroIdentityCommitOutcome { COMMITTED, NOT_COMMITTED, RECOVERY_REQUIRED }
internal data class OneDriveSessionSnapshot(
    val complete: Boolean, val accessToken: String?, val refreshToken: String?, val expiresAtMillis: Long,
    val accountEmail: String?, val accountDisplayName: String?, val scopeStatus: OneDriveScopeStatus,
    val issuerClientId: String?, val commitId: String?, val configuredClientId: String?,
    val issuerMismatch: Boolean, val commitPendingMarker: String? = null
)
internal data class ZoteroIdentitySnapshot(
    val complete: Boolean, val apiKey: String?, val userId: String?, val username: String?, val readOnlyVerified: Boolean,
    val pendingCommitId: String? = null, val recoveryRequired: Boolean = false, val applyPending: Boolean = false
)
