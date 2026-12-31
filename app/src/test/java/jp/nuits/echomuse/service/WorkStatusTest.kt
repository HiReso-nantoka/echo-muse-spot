package jp.nuits.echomuse.service

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class WorkStatusTest {
    @Test fun parsesWorkingWithDefaultTtlAndSanitizedText() {
        val status = WorkStatusPolicy.fromParams(
            JSONObject().put("working", true).put("text", "  Echoの設定同期を\n実装中  "),
            nowWallMs = 1_000L,
        )
        assertEquals("Echoの設定同期を 実装中", status?.text)
        assertEquals(1_000L + 900_000L, status?.expiresAtWallMs)
        assertTrue(status!!.isActive(1_000L))
        assertFalse(status.isActive(status.expiresAtWallMs))
    }

    @Test fun clearAndCaps() {
        assertNull(WorkStatusPolicy.fromParams(JSONObject().put("working", false), 0L))
        val long = WorkStatusPolicy.fromParams(
            JSONObject().put("working", true).put("text", "あ".repeat(300)).put("ttl_seconds", 3600),
            0L,
        )
        assertEquals(200, long?.text?.length)
        assertEquals(3_600_000L, long?.expiresAtWallMs)
    }

    @Test fun rejectsBadParams() {
        for (params in listOf(
            JSONObject(),
            JSONObject().put("working", "yes"),
            JSONObject().put("working", true).put("text", 3),
            JSONObject().put("working", true).put("ttl_seconds", 0),
            JSONObject().put("working", true).put("ttl_seconds", 3601),
            JSONObject().put("working", true).put("ttl_seconds", 1.5),
        )) {
            try {
                WorkStatusPolicy.fromParams(params, 0L)
                fail("expected IllegalArgumentException for $params")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test fun clipAndScrollSelection() {
        val active = WorkStatus(text = "作業中", expiresAtWallMs = 10_000L)
        assertTrue(WorkStatusPolicy.useWorkingClip(active, 5_000L))
        assertFalse(WorkStatusPolicy.useWorkingClip(active, 10_000L))
        assertFalse(WorkStatusPolicy.useWorkingClip(null, 5_000L))
        assertTrue(WorkStatusPolicy.shouldScroll(400f, 300, nightDim = false))
        assertFalse(WorkStatusPolicy.shouldScroll(200f, 300, nightDim = false))
        assertFalse(WorkStatusPolicy.shouldScroll(400f, 300, nightDim = true))
    }
}
