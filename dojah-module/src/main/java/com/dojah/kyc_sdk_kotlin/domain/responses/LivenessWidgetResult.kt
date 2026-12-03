package com.dojah.kyc_sdk_kotlin.domain.responses

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Result posted by the hosted liveness page. The biometric frame is kept for the
 * existing image check and is not included in logs.
 */
data class LivenessWidgetResult(
    val sessionId: String?,
    val verdict: String?,
    val baseFrame: String?,
    val code: String?,
) {
    companion object {
        fun fromPayload(payload: String): LivenessWidgetResult {
            val root = JsonParser.parseString(payload).asJsonObject
            val nested = root.objectOrNull("result")
            val source = nested ?: root
            return LivenessWidgetResult(
                sessionId = source.stringOrNull("session_id") ?: root.stringOrNull("session_id"),
                verdict = source.stringOrNull("result") ?: root.stringOrNull("result"),
                baseFrame = source.stringOrNull("base_frame"),
                code = source.objectOrNull("details")?.stringOrNull("code")
                    ?: root.stringOrNull("code"),
            )
        }
    }
}

private fun JsonObject.stringOrNull(key: String): String? {
    val value = get(key) ?: return null
    return if (value.isJsonPrimitive && value.asJsonPrimitive.isString) value.asString else null
}

private fun JsonObject.objectOrNull(key: String): JsonObject? {
    val value = get(key) ?: return null
    return if (value.isJsonObject) value.asJsonObject else null
}
