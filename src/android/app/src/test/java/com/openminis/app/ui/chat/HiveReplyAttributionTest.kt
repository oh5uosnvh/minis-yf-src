package com.openminis.app.ui.chat

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HiveReplyAttributionTest {
    @Test fun restoresSnapshotAndKeepsModelNameOutOfBody() {
        val snapshot = HiveReplyAttribution("stable-seat", "Model v1", true)
        val part = JSONObject().also(snapshot::writeTo)
        assertEquals(snapshot to "final answer", HiveReplyAttribution.restore(part, "Model v1:\n\nfinal answer", "Model v2"))
    }

    @Test fun legacyTaggedTextRemainsReadableWithoutReattributingPlainReplies() {
        val legacy = JSONObject().put("hiveMemberId", "legacy-seat")
        val text = "Original model:\n\nsome answer"
        assertEquals(HiveReplyAttribution("legacy-seat", "Original model", false) to "some answer", HiveReplyAttribution.restore(legacy, text, null))
        assertNull(HiveReplyAttribution.restore(JSONObject(), text, "Original model"))
        assertEquals(text, HiveReplyAttribution.restore(legacy, text, "Different name")?.second)
    }
}
