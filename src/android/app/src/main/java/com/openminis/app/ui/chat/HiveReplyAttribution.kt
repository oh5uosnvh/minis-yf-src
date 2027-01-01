package com.openminis.app.ui.chat

import org.json.JSONObject

/** Attribution is a send-time snapshot; it never resolves against the current Hive roster. */
internal data class HiveReplyAttribution(
    val memberId: String?,
    val modelLabel: String?,
    val review: Boolean,
    val discussion: String? = null,
    val turnId: String? = null,
) {
    fun writeTo(part: JSONObject) {
        part.put("hiveMemberId", memberId)
        part.put("hiveModelLabel", modelLabel)
        if (review) part.put("hiveReview", true)
        discussion?.let { part.put("hiveDiscussion", it) }
        turnId?.let { part.put("hiveTurnId", it) }
    }

    companion object {
        fun isDiscussionOnly(role: String, partsJson: String): Boolean {
            if (role != "assistant" || !partsJson.contains("\"hiveDiscussion\"")) return false
            return runCatching {
                val parts = org.json.JSONArray(partsJson)
                parts.length() == 1 && parts.getJSONObject(0).let { part ->
                    part.optString("type") == "text" && part.optString("hiveMemberId").isNotBlank() &&
                        part.optString("hiveDiscussion") in setOf("plan", "challenge", "defense", "check")
                }
            }.getOrDefault(false)
        }

        fun restore(part: JSONObject, raw: String, historicalLabel: String?): Pair<HiveReplyAttribution, String>? {
            fun field(key: String): String? = (part.opt(key) as? String)?.takeIf { it.isNotBlank() }
            val memberId = field("hiveMemberId")
            val labelSnapshot = field("hiveModelLabel")
            val review = part.optBoolean("hiveReview", false)
            if (memberId == null && labelSnapshot == null && !review) return null

            // Previous Android writers saved the attribution as the first paragraph of
            // the text. Only a tagged Hive part may use that fallback. A known label
            // must match exactly; never remove a free-form first line on mismatch.
            val prefixEnd = raw.indexOf(":\n\n")
            val legacyLabel = if (prefixEnd > 0) raw.substring(0, prefixEnd)
                .takeIf { it.isNotBlank() && '\n' !in it && '\r' !in it } else null
            val knownLabel = labelSnapshot ?: historicalLabel?.takeIf { it.isNotBlank() }
            val label = knownLabel ?: legacyLabel
            val body = if (label != null && raw.startsWith("$label:\n\n")) raw.drop(label.length + 3) else raw
            return HiveReplyAttribution(memberId, label, review, field("hiveDiscussion"), field("hiveTurnId")) to body
        }
    }
}
