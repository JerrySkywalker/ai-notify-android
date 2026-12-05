package io.github.jerryskywalker.ainotify.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class BodyMode {
    @SerialName("full") FULL,
    @SerialName("summary") SUMMARY,
    @SerialName("metadata") METADATA,
}

@Serializable
data class RelayPolicy(
    @SerialName("body_mode") val bodyMode: BodyMode = BodyMode.FULL,
    @SerialName("max_body_bytes") val maxBodyBytes: Long? = null,
    @SerialName("keep_days") val keepDays: Long? = null,
    @SerialName("max_events") val maxEvents: Long? = null,
    @SerialName("max_event_bytes") val maxEventBytes: Long? = null,
    @SerialName("delivery_days") val deliveryDays: Long? = null,
)

@Serializable
data class ManagementStatus(
    val revision: Long,
    val policy: RelayPolicy,
    @SerialName("event_bytes") val eventBytes: Long,
    @SerialName("database_bytes") val databaseBytes: Long? = null,
    @SerialName("wal_bytes") val walBytes: Long? = null,
    @SerialName("pending_deliveries") val pendingDeliveries: Long,
    @SerialName("failed_deliveries") val failedDeliveries: Long,
)

@Serializable
data class PolicyUpdate(
    @SerialName("expected_revision") val revision: Long,
    val policy: RelayPolicy,
    @SerialName("confirm_cleanup") val confirmCleanup: Boolean = false,
)

@Serializable
data class CleanupImpact(
    val events: Long,
    @SerialName("event_bytes") val eventBytes: Long,
    val deliveries: Long,
)

@Serializable
data class ManagedPolicy(val revision: Long, val policy: RelayPolicy)

@Serializable
data class EnrolledDevice(
    val id: String,
    val name: String,
    val role: String,
    @SerialName("expires_at_ms") val expiresAtMs: Long,
)

@Serializable
internal data class DeviceRenewal(@SerialName("expires_at_ms") val expiresAtMs: Long)
