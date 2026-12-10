package org.schabi.newpipe.drivedeck

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.schabi.newpipe.drivedeck.YoutubeIdentityHistory.Current
import org.schabi.newpipe.drivedeck.YoutubeIdentityHistory.Event
import org.schabi.newpipe.drivedeck.YoutubeIdentityHistory.Verdict

class YoutubeIdentityHistoryTest {
    private class Clock(var now: Long = 1_000_000L) : () -> Long {
        override fun invoke() = now
    }

    private fun event(type: String, at: Long = 0, ip: String = "", server: String = "", since: Long? = null) =
        Event(type = type, at = at, ip = ip, server = server, sinceSwitchMs = since)

    @Test fun aHashIsShortAndNeverTheValue() {
        val hash = YoutubeIdentityHistory.shortHash("CgtWaXNpdG9ySWQ%3D%3D")
        assertTrue(hash.matches(Regex("^[0-9a-f]{8}$")))
        assertEquals("", YoutubeIdentityHistory.shortHash(null))
        assertEquals(hash, YoutubeIdentityHistory.shortHash("CgtWaXNpdG9ySWQ%3D%3D"))
    }

    @Test fun theAddressComesFromYoutubesOwnLinks() {
        assertEquals("198.51.100.4", YoutubeIdentityHistory.exitIpFromUrl("https://rr1---sn-x.googlevideo.com/videoplayback?expire=1&ip=198.51.100.4&id=o"))
        assertEquals("2001:db8::2", YoutubeIdentityHistory.exitIpFromUrl("https://manifest.googlevideo.com/api/manifest/hls_variant/expire/1/ip/2001%3Adb8%3A%3A2/id/x"))
        assertEquals("", YoutubeIdentityHistory.exitIpFromUrl("https://example.com/?ip=not-an-ip"))
        assertEquals("", YoutubeIdentityHistory.exitIpFromUrl(null))
        assertEquals("192.0.2.9", YoutubeIdentityHistory.exitIpFromUrls(sequenceOf(null, "", "https://x.googlevideo.com/v?ip=192.0.2.9")))
    }

    @Test fun theServerComesFromTheProtonMessage() {
        assertEquals("CA#202", YoutubeIdentityHistory.serverFromMessage("Switched. CA#202"))
        assertEquals("US-NY#303", YoutubeIdentityHistory.serverFromMessage("Connected to US-NY#303 (New York)"))
        assertEquals("", YoutubeIdentityHistory.serverFromMessage("Connected"))
    }

    @Test fun videoIds() {
        assertEquals("aqz-KE-bpKQ", YoutubeIdentityHistory.videoIdOf("https://www.youtube.com/watch?v=aqz-KE-bpKQ"))
        assertEquals("aqz-KE-bpKQ", YoutubeIdentityHistory.videoIdOf("https://youtu.be/aqz-KE-bpKQ"))
        assertEquals("", YoutubeIdentityHistory.videoIdOf(null))
    }

    @Test fun onlyKnownFieldsAreKept() {
        val clean = YoutubeIdentityHistory.sanitize(
            Event(type = "play", at = 1, videoId = "abc", visitor = "deadbeefEXTRA", message = "SECRET", result = "x", ip = "evil"),
        )
        assertEquals("", clean.message)
        assertEquals("", clean.result)
        assertEquals("", clean.ip)
        assertEquals("deadbeef", clean.visitor)
        assertNull(YoutubeIdentityHistory().record(Event(type = "nonsense", at = 0)))
    }

    @Test fun aSwitchStartsANewAddressAndPlaysAndBlocksAreFilledIn() {
        val clock = Clock()
        val history = YoutubeIdentityHistory(clock)
        history.record(event("play", ip = "192.0.2.1"))
        history.record(Event(type = "token", at = 0, action = "ready", visitor = "aaaaaaaa"))
        history.record(event("block"))
        clock.now += 60_000
        history.record(Event(type = "switch", at = 0, result = "switched", server = "CA#12", automatic = true, ms = 9000))
        clock.now += 5_000
        history.record(Event(type = "reset", at = 0, failed = listOf("stream-cache")))
        clock.now += 10_000
        history.record(event("play", ip = "192.0.2.50"))
        clock.now += 3_600_000
        history.record(event("block"))

        val events = history.events()
        val newest = events.first()
        assertEquals("block", newest.type)
        assertEquals("192.0.2.50", newest.ip)
        assertEquals("CA#12", newest.server)
        assertEquals(3_615_000L, newest.sinceSwitchMs)
        assertEquals("aaaaaaaa", events.last { it.type == "block" }.visitor)
        val switch = events.first { it.type == "switch" }
        assertEquals("192.0.2.1", switch.fromIp)
        assertTrue(switch.automatic)
        assertEquals(Current(server = "CA#12", ip = "192.0.2.50", since = 1_060_000L, stint = 1), history.current)

        val (now, before) = history.addresses()
        assertEquals("192.0.2.50", now.ip)
        assertEquals(listOf("CA#12"), now.servers)
        assertEquals(1, now.plays)
        assertEquals(1, now.blocks)
        assertEquals(3_615_000L, now.medianTimeToBlockMs)
        assertEquals(Verdict.BLOCKED, now.verdict)
        assertEquals("192.0.2.1", before.ip)
        assertNull("no switch before it, so no time to block", before.medianTimeToBlockMs)
    }

    @Test fun savedAndReadBack() {
        val clock = Clock()
        val history = YoutubeIdentityHistory(clock)
        history.record(Event(type = "switch", at = 0, result = "switched", server = "CA#1", ms = 4000, message = "Switched. CA#1"))
        history.record(Event(type = "reset", at = 0, failed = listOf("captcha-cookie")))
        history.record(event("play", ip = "192.0.2.1"))
        val again = YoutubeIdentityHistory(clock)
        again.load(history.toJson())
        assertEquals(history.events(), again.events())
        assertEquals(history.current, again.current)
        assertEquals(listOf("captcha-cookie"), again.events().first { it.type == "reset" }.failed)
    }

    @Test fun aBrokenFileStartsEmpty() {
        val history = YoutubeIdentityHistory()
        history.load("{not json")
        assertTrue(history.events().isEmpty())
        history.load(null)
        assertTrue(history.events().isEmpty())
    }

    @Test fun anAddressChangeWithoutASwitchForgetsTheServer() {
        val history = YoutubeIdentityHistory(Clock())
        history.record(Event(type = "switch", at = 0, result = "switched", server = "CA#1"))
        history.record(event("play", ip = "192.0.2.1"))
        history.record(event("play", ip = "192.0.2.2"))
        assertEquals(Current(ip = "192.0.2.2", stint = 2), history.current)
        assertEquals("", history.events().first().server)
    }

    @Test fun aServerReportedByTheProtonAppReplacesADifferentOne() {
        val history = YoutubeIdentityHistory(Clock())
        history.record(event("play", ip = "192.0.2.1"))
        history.observeServer("US#5")
        assertEquals(Current(server = "US#5", ip = "192.0.2.1"), history.current)
        history.observeServer("CH#3")
        assertEquals(Current(server = "CH#3", stint = 1), history.current)
    }

    @Test fun aServerChangedByHandStartsItsOwnStint() {
        val history = YoutubeIdentityHistory(Clock())
        history.observeServer("A#1")
        history.record(event("play", ip = "192.0.2.1"))
        history.observeServer("B#2")
        history.record(event("block"))
        history.record(event("play", ip = "192.0.2.2"))
        val byKey = history.addresses().associateBy { it.key }
        assertEquals(1, byKey.getValue("192.0.2.2").blocks)
        assertEquals(1, byKey.getValue("192.0.2.2").plays)
        assertEquals(0, byKey.getValue("192.0.2.1").blocks)
        assertNull(byKey["server:B#2"])
        assertNull("no Quick switch, so no time since one", byKey.getValue("192.0.2.2").medianTimeToBlockMs)
    }

    @Test fun aDroppedMinterKeepsItsOwnVisitorAndDoesNotMoveTheDevice() {
        val history = YoutubeIdentityHistory(Clock())
        history.record(Event(type = "token", at = 0, action = "ready", visitor = "aaaaaaaa"))
        history.record(Event(type = "switch", at = 0, result = "switched", server = "CA#1"))
        history.record(Event(type = "token", at = 0, action = "dropped", visitor = "aaaaaaaa"))
        val dropped = history.events().first()
        assertEquals("aaaaaaaa", dropped.visitor)
        assertEquals("", dropped.server)
        assertEquals("", history.current.visitor)
        assertEquals("CA#1", history.current.server)
    }

    @Test fun onlyTheNewestEventsAreKept() {
        val history = YoutubeIdentityHistory(Clock(), max = 3)
        listOf("a", "b", "c", "d", "e").forEach { history.record(Event(type = "play", at = 0, videoId = it)) }
        assertEquals(listOf("e", "d", "c"), history.events().map { it.videoId })
        history.clear()
        assertTrue(history.events().isEmpty())
    }

    @Test fun verdictsAndTimeToFirstBlock() {
        val day = 24 * 3_600_000L
        val now = 10 * day
        val events = listOf(
            Event(type = "switch", at = day, result = "switched", server = "A"),
            event("play", day + 1, "192.0.2.1", "A"),
            event("play", day + 2, "192.0.2.1", "A"),
            event("play", day + 3, "192.0.2.1", "A"),
            Event(type = "switch", at = 2 * day, result = "switched", server = "B"),
            event("block", 2 * day + 600_000, "192.0.2.2", "B", 600_000),
            event("block", 2 * day + 900_000, "192.0.2.2", "B", 900_000),
            event("play", 3 * day, "192.0.2.2", "B"),
            Event(type = "switch", at = now - 3_600_000, result = "switched", server = "C"),
            event("block", now - 1_800_000, "192.0.2.3", "C", 1_800_000),
            event("play", now - 10, server = "D"),
        )
        val byKey = YoutubeIdentityHistory.summarize(events, now).associateBy { it.key }
        assertEquals(Verdict.GOOD, byKey.getValue("192.0.2.1").verdict)
        assertEquals(100, byKey.getValue("192.0.2.1").worked)
        assertEquals(Verdict.MIXED, byKey.getValue("192.0.2.2").verdict)
        assertEquals("only the first block of a stint counts", 600_000L, byKey.getValue("192.0.2.2").medianTimeToBlockMs)
        assertEquals(33, byKey.getValue("192.0.2.2").worked)
        assertEquals(Verdict.BLOCKED, byKey.getValue("192.0.2.3").verdict)
        assertEquals(Verdict.NEW, byKey.getValue("server:D").verdict)
    }

    @Test fun aBlockBeforeTheAddressWasKnownCountsForTheAddressTheStintLearned() {
        val events = listOf(
            Event(type = "switch", at = 0, result = "switched", server = "CH#4"),
            event("block", 10, server = "CH#4", since = 10),
            event("play", 20, "192.0.2.20", "CH#4"),
        )
        val all = YoutubeIdentityHistory.summarize(events, 30)
        assertEquals(1, all.size)
        assertEquals("192.0.2.20", all[0].ip)
        assertEquals(1, all[0].blocks)
        assertEquals(10L, all[0].medianTimeToBlockMs)
    }

    @Test fun durations() {
        assertEquals("45 s", YoutubeIdentityHistory.formatDuration(45_000))
        assertEquals("12 min", YoutubeIdentityHistory.formatDuration(12 * 60_000L))
        assertEquals("3 h 5 min", YoutubeIdentityHistory.formatDuration(185 * 60_000L))
        assertEquals("2 d 4 h", YoutubeIdentityHistory.formatDuration(52 * 3_600_000L))
        assertEquals("", YoutubeIdentityHistory.formatDuration(null))
    }

    @Test fun theResetSaysWhichStepsFailed() {
        val failed = YoutubeIdentityReset.reset(
            object : YoutubeIdentityReset.Hooks {
                override fun clearCaptchaCookie() = Unit
                override fun dropResolvedStreams() {
                    throw IllegalStateException("busy")
                }
                override fun restartAttestation() = Unit
            },
            onError = {},
        )
        assertEquals(listOf("stream-cache"), failed)
        assertNotNull(failed)
        assertFalse(failed.contains("captcha-cookie"))
    }
}
