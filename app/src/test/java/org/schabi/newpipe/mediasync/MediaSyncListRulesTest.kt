package org.schabi.newpipe.mediasync

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Personal lists (platform #224): the same version 4 records as DD FreeTube and the portal. */
class MediaSyncListRulesTest {
    private fun channel(n: Int) = "UC" + n.toString().padStart(22, '0')
    private fun kind(records: List<Pair<JSONObject, Boolean>>, kind: String) = records.filter { it.first.getString("kind") == kind }

    @Test fun buildsExactVersion4RecordsFromPipePipeStores() {
        val records = MediaSyncListRules.records(
            listOf("road trip music" to 1700000000000L, " padded " to 1700000000001L, "" to 5L, "never" to 0L),
            setOf(MediaSyncListRules.CHANNEL_PREFIX + channel(1), "BiliBili:12345", "YouTube:not-a-channel"),
            setOf("Clickbait Central", channel(2), "x".repeat(161)),
            setOf("spoiler", "", " trailing "))
        for ((p, _) in records) MediaSyncCrypto.validatePayload(JSONObject(p.toString()))
        val search = kind(records, "search").single().first
        assertEquals(setOf("kind", "provider", "version", "id", "searchedAtMs"), search.keys().asSequence().toSet())
        assertEquals(listOf("search", "youtube", 4, "road trip music", 1700000000000L), listOf(search.get("kind"), search.get("provider"), search.get("version"), search.get("id"), search.get("searchedAtMs")))
        assertEquals(listOf(channel(1), channel(2)), kind(records, "hidden-channel").map { it.first.getString("id") })
        assertTrue(kind(records, "hidden-channel").all { it.first.getString("name") == "" })
        assertEquals(listOf("Clickbait Central"), kind(records, "hidden-name").map { it.first.getString("id") })
        assertEquals(listOf("spoiler"), kind(records, "blocked-word").map { it.first.getString("id") })
    }

    @Test fun offersOnlyTheNewestSearches() {
        val searches = (0 until MediaSyncListRules.SEARCH_WINDOW + 30).map { "search $it" to 1700000000000L - it }.shuffled()
        val records = kind(MediaSyncListRules.records(searches, emptySet(), emptySet(), emptySet()), "search")
        assertEquals(MediaSyncListRules.SEARCH_WINDOW + 30, records.size)
        assertEquals(MediaSyncListRules.SEARCH_WINDOW, records.count { it.second })
        assertEquals("search 0", records.first().first.getString("id"))
        assertFalse(records.first { it.first.getString("id") == "search " + (MediaSyncListRules.SEARCH_WINDOW + 10) }.second)
    }

    @Test fun windowKeepsTheNewestAndAnythingAlreadyShared() {
        val rows = (0 until 10).toList()
        assertEquals(listOf(0, 1, 2, 7), MediaSyncListRules.window(rows, 3) { it == 7 })
        assertEquals(rows, MediaSyncListRules.window(rows, 20) { false })
    }

    @Test fun listConflictsResolveWithoutTheUser() {
        val older = JSONObject().put("kind", "search").put("provider", "youtube").put("version", 4).put("id", "cats").put("searchedAtMs", 1000)
        val newer = JSONObject(older.toString()).put("searchedAtMs", 2000)
        assertTrue(MediaSyncListRules.useRemote(older, "put", newer, "put"))
        assertFalse(MediaSyncListRules.useRemote(newer, "put", older, "put"))
        assertFalse(MediaSyncListRules.useRemote(older, "remove", newer, "put"))
        val word = JSONObject().put("kind", "blocked-word").put("provider", "youtube").put("version", 4).put("id", "spoiler")
        assertFalse(MediaSyncListRules.useRemote(word, "remove", word, "put"))
    }

    @Test fun validatesListTextLikeTheDesktopAndPortal() {
        assertTrue(MediaSyncCrypto.listText("a 🚗 trip", 200))
        assertTrue(MediaSyncCrypto.listText("", 160, empty = true))
        for (bad in listOf("", " a", "a ", "a\u0007b", "a\uD800b", "﻿a", "é".repeat(81))) assertFalse(bad, MediaSyncCrypto.listText(bad, 160))
        val good = JSONObject().put("kind", "hidden-channel").put("provider", "youtube").put("version", 4).put("id", channel(3)).put("name", "Loud Channel")
        MediaSyncCrypto.validatePayload(good)
        for (bad in listOf(JSONObject(good.toString()).put("version", 3), JSONObject(good.toString()).put("id", "UCshort"), JSONObject(good.toString()).put("extra", 1),
            JSONObject().put("kind", "search").put("provider", "youtube").put("version", 4).put("id", "cats").put("searchedAtMs", 0),
            JSONObject().put("kind", "blocked-word").put("provider", "youtube").put("version", 4).put("id", "x".repeat(161)))) {
            try { MediaSyncCrypto.validatePayload(bad); fail(bad.toString()) } catch (_: SyncFailure) { }
        }
    }
}
