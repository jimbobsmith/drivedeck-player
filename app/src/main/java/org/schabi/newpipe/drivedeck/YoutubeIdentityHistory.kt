package org.schabi.newpipe.drivedeck

import com.grack.nanojson.JsonArray
import com.grack.nanojson.JsonObject
import com.grack.nanojson.JsonParser
import com.grack.nanojson.JsonWriter
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest

/**
 * A local history of the YouTube identity events on this device: blocks, Proton Quick switches,
 * identity resets, PO token minters, and videos that started playing. It answers "which servers
 * and addresses does YouTube block, and how fast?", which no public service can: YouTube
 * publishes no reputation for addresses.
 *
 * Pure rules (JVM-tested); [YoutubeIdentityLog] keeps it in a file for the running app.
 *
 * Privacy: kept on the device only (not in backups' settings export or media sync). Visitor ids
 * and tokens are never stored, only an 8-digit hash ([shortHash]); every event has a fixed list
 * of fields. The exit address is the one YouTube wrote into its own stream links (`ip=`), so no
 * third party is asked.
 */
class YoutubeIdentityHistory(
    private val now: () -> Long = System::currentTimeMillis,
    private val max: Int = MAX_EVENTS,
) {
    data class Event(
        val type: String,
        val at: Long,
        val kind: String = "",
        val videoId: String = "",
        val server: String = "",
        val ip: String = "",
        val sinceSwitchMs: Long? = null,
        val visitor: String = "",
        val result: String = "",
        val automatic: Boolean = false,
        val fromServer: String = "",
        val fromIp: String = "",
        val ms: Long? = null,
        val message: String = "",
        val action: String = "",
        val failed: List<String> = emptyList(),
        /** The time on one address: a Quick switch, or a change outside this app, starts a new one. */
        val stint: Int? = null,
    )

    data class Current(
        val server: String = "",
        val ip: String = "",
        val since: Long? = null,
        val visitor: String = "",
        val stint: Int = 0,
    )

    enum class Verdict { GOOD, MIXED, BLOCKED, NEW }

    data class Address(
        val key: String,
        val ip: String,
        val servers: List<String>,
        val plays: Int,
        val blocks: Int,
        val lastAt: Long,
        val lastBlockAt: Long?,
        val worked: Int?,
        val medianTimeToBlockMs: Long?,
        val verdict: Verdict,
    )

    private val events = ArrayList<Event>()
    var current = Current()
        private set

    @Synchronized
    fun events(): List<Event> = events.reversed()

    /**
     * Add an event. Blocks, plays and token events are filled in with where this device is now;
     * a switch remembers where it came from. Returns the stored event, or null when [raw] is not
     * a known type.
     */
    @Synchronized
    fun record(raw: Event): Event? {
        if (raw.type !in TYPES) return null
        val at = now()
        var event = sanitize(raw).copy(at = at)
        // A minter dropped after a switch belongs to the old address: it keeps its own visitor
        // and must not change where the device is now.
        val retired = event.type == TOKEN && event.action == DROPPED
        if (retired) {
            events.add(event)
            while (events.size > max) events.removeAt(0)
            return event
        }
        if (event.type == BLOCK || event.type == PLAY || event.type == TOKEN) {
            if (event.ip.isNotEmpty() && current.ip.isNotEmpty() && event.ip != current.ip) {
                // The address changed without a switch from this app (the VPN was changed by
                // hand): the server we knew no longer applies.
                current = Current(ip = event.ip, stint = current.stint + 1)
            }
            event = event.copy(
                server = event.server.ifEmpty { current.server },
                ip = event.ip.ifEmpty { current.ip },
                sinceSwitchMs = current.since?.let { at - it },
                // The PO token minter's visitor id is the one requests go out with.
                visitor = event.visitor.ifEmpty { current.visitor },
                stint = current.stint,
            )
        }
        if (event.type == SWITCH) event = event.copy(fromServer = current.server, fromIp = current.ip)

        current = if (event.type == SWITCH && event.result == SWITCHED) {
            // A new address: YouTube tells us which one with the next stream link.
            event = event.copy(stint = current.stint + 1)
            Current(server = event.server, since = at, stint = current.stint + 1)
        } else {
            current.copy(
                server = event.server.takeIf { event.type != SWITCH && it.isNotEmpty() } ?: current.server,
                ip = event.ip.ifEmpty { current.ip },
                visitor = event.visitor.ifEmpty { current.visitor },
            )
        }
        events.add(event)
        while (events.size > max) events.removeAt(0)
        return event
    }

    @Synchronized
    fun clear() {
        events.clear()
    }

    @Synchronized
    fun addresses(): List<Address> = summarize(events, now())

    @Synchronized
    fun toJson(): String {
        val list = JsonArray()
        events.forEach { list.add(toJsonObject(it)) }
        val state = JsonObject()
        state["version"] = 1
        state["current"] = JsonObject().apply {
            put("server", current.server)
            put("ip", current.ip)
            current.since?.let { put("since", it) }
            put("visitor", current.visitor)
            put("stint", current.stint)
        }
        state["events"] = list
        return JsonWriter.string(state)
    }

    /** Replace what this holds with saved [text]; a broken file starts an empty history. */
    @Synchronized
    fun load(text: String?) {
        events.clear()
        current = Current()
        if (text.isNullOrBlank()) return
        try {
            val state = JsonParser.`object`().from(text)
            state.getArray("events")?.forEach { item ->
                (item as? JsonObject)?.let(::fromJsonObject)?.let { events.add(sanitize(it)) }
            }
            while (events.size > max) events.removeAt(0)
            state.getObject("current")?.let {
                current = Current(
                    server = clip(it.getString("server", ""), 40),
                    ip = cleanIp(it.getString("ip", "")),
                    since = (it["since"] as? Number)?.toLong(),
                    visitor = clip(it.getString("visitor", ""), 8),
                    stint = (it["stint"] as? Number)?.toInt() ?: 0,
                )
            }
        } catch (e: Exception) {
            events.clear()
            current = Current()
        }
    }

    /**
     * The Proton app said which server it is on. A different one than we knew means the server
     * changed outside this app: the address and the time since the switch are gone too.
     */
    @Synchronized
    fun observeServer(server: String) {
        val name = clip(server, 40)
        if (name.isEmpty() || name == current.server) return
        current = if (current.server.isNotEmpty()) Current(server = name, stint = current.stint + 1) else current.copy(server = name)
    }

    companion object {
        const val MAX_EVENTS = 500
        const val BLOCK = "block"
        const val SWITCH = "switch"
        const val RESET = "reset"
        const val PLAY = "play"
        const val TOKEN = "token"
        const val SWITCHED = "switched"
        const val DROPPED = "dropped"
        private val TYPES = setOf(BLOCK, SWITCH, RESET, PLAY, TOKEN)
        private const val RECENT_BLOCK_MS = 24 * 60 * 60_000L
        private val IPV4 = Regex("""^(?:\d{1,3}\.){3}\d{1,3}$""")
        private val IPV6 = Regex("""^[\da-fA-F:]{2,39}$""")
        private val SERVER = Regex("""\b[A-Z]{2}(?:-[A-Z]{2})?#\d+\b""")

        /** First 8 hex digits of SHA-256: enough to tell two values apart, useless to replay. */
        fun shortHash(value: String?): String {
            if (value.isNullOrEmpty()) return ""
            val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            return digest.take(4).joinToString("") { "%02x".format(it) }
        }

        fun cleanIp(value: String?): String {
            val ip = value.orEmpty().take(39)
            return if (IPV4.matches(ip) || (IPV6.matches(ip) && ip.contains(':'))) ip else ""
        }

        /** The address a YouTube/googlevideo link carries (`ip=` or `/ip/<address>/`), or "". */
        fun exitIpFromUrl(url: String?): String {
            if (url.isNullOrEmpty()) return ""
            return try {
                val uri = URI(url)
                val query = uri.rawQuery.orEmpty().split('&')
                    .firstOrNull { it.startsWith("ip=") }?.substring(3)
                val path = Regex("""/ip/([^/]+)""").find(uri.rawPath.orEmpty())?.groupValues?.get(1)
                cleanIp(URLDecoder.decode(query ?: path ?: "", "UTF-8"))
            } catch (e: Exception) {
                ""
            }
        }

        /** The first address in [urls] that YouTube wrote into a link, or "". */
        fun exitIpFromUrls(urls: Sequence<String?>): String =
            urls.map(::exitIpFromUrl).firstOrNull { it.isNotEmpty() } ?: ""

        /** A Proton server name such as CA#202 or US-NY#303 in the Proton app's message, or "". */
        fun serverFromMessage(message: String?): String = SERVER.find(message.orEmpty())?.value ?: ""

        /** The video id of a YouTube URL, or the URL itself cut short. */
        fun videoIdOf(url: String?): String {
            val text = url.orEmpty()
            val match = Regex("""(?:v=|youtu\.be/|/shorts/|/live/|/embed/)([\w-]{6,20})""").find(text)
            return match?.groupValues?.get(1) ?: text.substringAfterLast('/').take(20)
        }

        private fun clip(value: String?, length: Int) = value.orEmpty().take(length)

        /** A short duration: 45 s, 12 min, 3 h 5 min, 2 d 4 h. "" when unknown. */
        fun formatDuration(ms: Long?): String {
            if (ms == null || ms < 0) return ""
            val seconds = Math.round(ms / 1000.0)
            if (seconds < 60) return "$seconds s"
            val minutes = seconds / 60
            if (minutes < 60) return "$minutes min"
            val hours = minutes / 60
            if (hours < 48) return if (minutes % 60 != 0L) "$hours h ${minutes % 60} min" else "$hours h"
            val days = hours / 24
            return if (hours % 24 != 0L) "$days d ${hours % 24} h" else "$days d"
        }

        /** Only the fields each type may hold, cut to size, so no token or cookie can get in. */
        fun sanitize(event: Event): Event {
            val base = Event(type = event.type, at = event.at)
            val where = base.copy(
                server = clip(event.server, 40),
                ip = cleanIp(event.ip),
                sinceSwitchMs = event.sinceSwitchMs,
                stint = event.stint,
            )
            return when (event.type) {
                BLOCK -> where.copy(kind = clip(event.kind, 20), videoId = clip(event.videoId, 20), visitor = clip(event.visitor, 8))
                PLAY -> where.copy(videoId = clip(event.videoId, 20), visitor = clip(event.visitor, 8))
                TOKEN -> where.copy(action = clip(event.action, 20), visitor = clip(event.visitor, 8), ms = event.ms, message = clip(event.message, 160))
                SWITCH -> base.copy(
                    result = clip(event.result, 20),
                    automatic = event.automatic,
                    fromServer = clip(event.fromServer, 40),
                    fromIp = cleanIp(event.fromIp),
                    server = clip(event.server, 40),
                    ms = event.ms,
                    message = clip(event.message, 160),
                    stint = event.stint,
                )
                RESET -> base.copy(failed = event.failed.map { clip(it, 20) }.filter(String::isNotEmpty))
                else -> base
            }
        }

        private fun addressKey(ip: String, server: String) = when {
            ip.isNotEmpty() -> ip
            server.isNotEmpty() -> "server:$server"
            else -> "unknown"
        }

        private fun median(values: List<Long>): Long? {
            if (values.isEmpty()) return null
            val sorted = values.sorted()
            val middle = sorted.size / 2
            return if (sorted.size % 2 == 1) sorted[middle] else (sorted[middle - 1] + sorted[middle]) / 2
        }

        /**
         * Our own record of each address: plays, blocks, the time from a switch to its first block,
         * and a plain verdict. Newest address first. A block can come before YouTube showed the
         * address (a bot check has no stream links), so events of a stint without an address take
         * the one that stint learned later.
         */
        fun summarize(events: List<Event>, now: Long): List<Address> {
            val sorted = events.sortedBy { it.at }
            // The stored stint, or for events without one, counted from successful switches.
            fun stints(): (Event) -> Int {
                var counted = 0
                return { event ->
                    if (event.type == SWITCH && event.result == SWITCHED) counted++
                    event.stint ?: counted
                }
            }
            val stintOf = stints()
            val stintIp = HashMap<Int, Pair<String, String>>()
            for (event in sorted) {
                val stint = stintOf(event)
                if (event.type != SWITCH && event.ip.isNotEmpty() && stint !in stintIp) stintIp[stint] = event.ip to event.server
            }

            class Entry(val key: String, var ip: String, var lastAt: Long) {
                val servers = mutableListOf<String>()
                var plays = 0
                var blocks = 0
                var lastBlockAt: Long? = null
                var lastPlayAt: Long? = null
                val timesToBlock = mutableListOf<Long>()
            }
            val byKey = LinkedHashMap<String, Entry>()
            val blockedStints = HashSet<Int>()
            val stintAgain = stints()
            for (original in sorted) {
                val stint = stintAgain(original)
                if (original.type != PLAY && original.type != BLOCK) continue
                val learned = stintIp[stint]
                val ip = if (original.ip.isEmpty() && learned != null &&
                    (original.server.isEmpty() || original.server == learned.second)
                ) learned.first else original.ip
                val key = addressKey(ip, original.server)
                val entry = byKey.getOrPut(key) { Entry(key, ip, original.at) }
                if (original.server.isNotEmpty() && original.server !in entry.servers) entry.servers.add(original.server)
                if (entry.ip.isEmpty()) entry.ip = ip
                entry.lastAt = maxOf(entry.lastAt, original.at)
                if (original.type == PLAY) {
                    entry.plays++
                    entry.lastPlayAt = original.at
                } else {
                    entry.blocks++
                    entry.lastBlockAt = original.at
                    val since = original.sinceSwitchMs
                    // Only a stint started by a switch has a time since the switch.
                    if (since != null && blockedStints.add(stint)) entry.timesToBlock.add(since)
                }
            }
            return byKey.values.map { e ->
                val lastBlock = e.lastBlockAt
                val verdict = when {
                    lastBlock != null && lastBlock >= now - RECENT_BLOCK_MS &&
                        (e.lastPlayAt ?: Long.MIN_VALUE) <= lastBlock -> Verdict.BLOCKED
                    e.blocks > 0 -> Verdict.MIXED
                    e.plays >= 3 -> Verdict.GOOD
                    else -> Verdict.NEW
                }
                val total = e.plays + e.blocks
                Address(
                    key = e.key,
                    ip = e.ip,
                    servers = e.servers.toList(),
                    plays = e.plays,
                    blocks = e.blocks,
                    lastAt = e.lastAt,
                    lastBlockAt = e.lastBlockAt,
                    worked = if (total > 0) Math.round(e.plays * 100.0 / total).toInt() else null,
                    medianTimeToBlockMs = median(e.timesToBlock),
                    verdict = verdict,
                )
            }.sortedByDescending { it.lastAt }
        }

        private fun toJsonObject(e: Event) = JsonObject().apply {
            put("type", e.type)
            put("at", e.at)
            if (e.kind.isNotEmpty()) put("kind", e.kind)
            if (e.videoId.isNotEmpty()) put("videoId", e.videoId)
            if (e.server.isNotEmpty()) put("server", e.server)
            if (e.ip.isNotEmpty()) put("ip", e.ip)
            e.sinceSwitchMs?.let { put("sinceSwitchMs", it) }
            if (e.visitor.isNotEmpty()) put("visitor", e.visitor)
            if (e.result.isNotEmpty()) put("result", e.result)
            if (e.automatic) put("automatic", true)
            if (e.fromServer.isNotEmpty()) put("fromServer", e.fromServer)
            if (e.fromIp.isNotEmpty()) put("fromIp", e.fromIp)
            e.ms?.let { put("ms", it) }
            if (e.message.isNotEmpty()) put("message", e.message)
            if (e.action.isNotEmpty()) put("action", e.action)
            if (e.failed.isNotEmpty()) put("failed", JsonArray(e.failed))
            e.stint?.let { put("stint", it) }
        }

        private fun fromJsonObject(o: JsonObject): Event? {
            val type = o.getString("type", "")
            if (type !in TYPES) return null
            fun long(name: String) = (o[name] as? Number)?.toLong()
            return Event(
                type = type,
                at = long("at") ?: return null,
                kind = o.getString("kind", ""),
                videoId = o.getString("videoId", ""),
                server = o.getString("server", ""),
                ip = o.getString("ip", ""),
                sinceSwitchMs = long("sinceSwitchMs"),
                visitor = o.getString("visitor", ""),
                result = o.getString("result", ""),
                automatic = o.getBoolean("automatic", false),
                fromServer = o.getString("fromServer", ""),
                fromIp = o.getString("fromIp", ""),
                ms = long("ms"),
                message = o.getString("message", ""),
                action = o.getString("action", ""),
                failed = o.getArray("failed")?.mapNotNull { it as? String } ?: emptyList(),
                stint = (o["stint"] as? Number)?.toInt(),
            )
        }
    }
}
