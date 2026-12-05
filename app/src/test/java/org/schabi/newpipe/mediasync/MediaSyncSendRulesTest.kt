package org.schabi.newpipe.mediasync

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/** Send to (platform #250): the same version 5 send records as the service and the Vivaldi sync mod. */
class MediaSyncSendRulesTest {
    private val device = "8f14e45f-ceea-467a-9f5e-3b0c6a2b7d10"
    private fun send(edit: JSONObject.() -> Unit = {}) = JSONObject().put("kind", "send").put("provider", "youtube").put("version", 5)
        .put("id", device).put("videoId", "dQw4w9WgXcQ").put("positionMs", 754000L).put("title", "A video")
        .put("fromLabel", "Vivaldi on Windows").put("sentAtMs", 1765000000000L).apply(edit)

    @Test fun acceptsExactSendRecords() {
        MediaSyncCrypto.validatePayload(send())
        MediaSyncCrypto.validatePayload(send { put("fromLabel", JSONObject.NULL); put("title", ""); put("positionMs", 0L) })
    }

    @Test fun refusesMalformedSends() {
        val bad = listOf<JSONObject.() -> Unit>(
            { put("id", "not-a-device") }, { put("videoId", "short") }, { put("version", 4) }, { put("provider", "peertube") },
            { put("title", "x".repeat(401)) }, { put("fromLabel", "") }, { put("sentAtMs", 0L) }, { put("url", "https://x") }, { remove("title") },
        )
        for (edit in bad) try { MediaSyncCrypto.validatePayload(send(edit)); fail("accepted ${send(edit)}") } catch (_: SyncFailure) { }
    }

    @Test fun showsWhereItStartsAndWhoSentIt() {
        assertEquals("0:00", MediaSyncSendRules.clock(0)); assertEquals("12:34", MediaSyncSendRules.clock(754_000)); assertEquals("1:02:03", MediaSyncSendRules.clock(3_723_000))
        val from = { label: String -> "Sent from $label" }; val at = { time: String -> "From $time" }
        assertEquals("From 12:34 · Sent from Vivaldi on Windows", MediaSyncSendRules.detail(send(), from, at))
        assertEquals("", MediaSyncSendRules.detail(send { put("positionMs", 500L); put("fromLabel", JSONObject.NULL) }, from, at))
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", MediaSyncSendRules.url(send()))
    }
}
