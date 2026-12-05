package io.github.jerryskywalker.ainotify.core

import java.net.URLDecoder
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName

class RelayInvitation private constructor(val relay: String, internal val code: String) {
    companion object {
        fun parse(raw: String, allowLocalHttp: Boolean): RelayInvitation {
            val prefix = "ainotify-enroll:v1?"
            require(raw.length <= 2048 && raw.startsWith(prefix))
            val values = raw.removePrefix(prefix).split('&').map { field ->
                val parts = field.split('=', limit = 2)
                require(parts.size == 2)
                parts[0] to URLDecoder.decode(parts[1], "UTF-8")
            }
            require(values.size == 2 && values.map { it.first }.toSet() == setOf("relay", "code"))
            val fields = values.toMap()
            val code = fields.getValue("code")
            require(code.matches(Regex("[0-9a-f]{64}")))
            val relay = validateSettings(Settings(fields.getValue("relay"), "enrollment-request-placeholder"), allowLocalHttp).relay
            return RelayInvitation(relay, code)
        }
    }
}

@Serializable internal data class EnrollmentRequest(val code: String, val name: String)
@Serializable internal data class EnrollmentGrant(
    val token: String, val role: String, @SerialName("expires_at_ms") val expiresAtMs: Long? = null,
)
