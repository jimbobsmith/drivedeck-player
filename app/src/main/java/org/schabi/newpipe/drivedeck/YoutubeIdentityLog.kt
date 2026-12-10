package org.schabi.newpipe.drivedeck

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.schabi.newpipe.App
import org.schabi.newpipe.drivedeck.YoutubeIdentityHistory.Event
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

/**
 * The running app's [YoutubeIdentityHistory], kept in `dd-youtube-identity-history.json` in the
 * app's private files (not backed up with settings, not synced). Every call is safe from any
 * thread and never throws: the history must never get in the way of playback.
 *
 * Settings → Player → YouTube identity history shows it ([YoutubeIdentityHistoryFragment]).
 */
object YoutubeIdentityLog {
    private const val TAG = "YoutubeIdentityLog"
    private const val FILE = "dd-youtube-identity-history.json"

    private val history = YoutubeIdentityHistory()
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "YoutubeIdentityLog").apply { isDaemon = true } }
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    @Volatile
    private var file: File? = null

    /** The last video a play was recorded for, so one load counts once. */
    @Volatile
    private var lastPlayKey: String? = null

    private fun ready(): YoutubeIdentityHistory? {
        if (file != null) return history
        synchronized(this) {
            if (file == null) {
                val context: Context = App.getApp() ?: return null
                val target = File(context.filesDir, FILE)
                history.load(runCatching { target.takeIf(File::exists)?.readText() }.getOrNull())
                file = target
            }
        }
        return history
    }

    fun history(): YoutubeIdentityHistory? = try {
        ready()
    } catch (e: Exception) {
        Log.w(TAG, "could not read the history", e)
        null
    }

    fun addListener(listener: () -> Unit) = listeners.add(listener)

    fun removeListener(listener: () -> Unit) = listeners.remove(listener)

    private fun record(event: Event) {
        try {
            val history = ready() ?: return
            history.record(event) ?: return
            save(history)
        } catch (e: Exception) {
            Log.w(TAG, "could not record ${event.type}", e)
        }
    }

    private fun save(history: YoutubeIdentityHistory) {
        val target = file ?: return
        writer.execute {
            try {
                // Taken when the write runs, on the one writer thread, so an older snapshot can
                // never overwrite a newer one (for example after Clear history).
                val text = history.toJson()
                val temporary = File(target.parentFile, "$FILE.tmp")
                temporary.writeText(text)
                if (!temporary.renameTo(target)) {
                    target.writeText(text)
                    temporary.delete()
                }
            } catch (e: Exception) {
                Log.w(TAG, "could not save the history", e)
            }
        }
        main.post { listeners.forEach { it() } }
    }

    fun clear() {
        val history = ready() ?: return
        history.clear()
        save(history)
    }

    /**
     * YouTube refused this device's address (bot check, 429 or 403 on a stream). [info] is the
     * failing load's resolved stream info when there is one: its links carry the address.
     */
    @JvmOverloads
    fun block(kind: ProtonBlockPolicy.Block, url: String?, info: StreamInfo? = null) = record(
        Event(
            type = YoutubeIdentityHistory.BLOCK,
            at = 0,
            kind = when (kind) {
                ProtonBlockPolicy.Block.IP_BLOCK -> "ip-block"
                ProtonBlockPolicy.Block.RATE_LIMIT -> "rate-limit"
                ProtonBlockPolicy.Block.STREAM_403 -> "stream-403"
            },
            videoId = YoutubeIdentityHistory.videoIdOf(url),
            ip = exitIpOf(info),
        ),
    )

    /** The address YouTube wrote into [info]'s stream links, or "". */
    private fun exitIpOf(info: StreamInfo?): String {
        if (info == null) return ""
        return YoutubeIdentityHistory.exitIpFromUrls(
            sequence<String?> {
                yield(info.dashMpdUrl)
                yield(info.hlsUrl)
                info.videoStreams.take(3).forEach { yield(it.content) }
                info.audioStreams.take(3).forEach { yield(it.content) }
                info.videoOnlyStreams.take(3).forEach { yield(it.content) }
            },
        )
    }

    /** A Quick switch this app asked for finished. [result] is the Proton app's answer. */
    fun switched(result: ProtonQuickSwitch.Result, automatic: Boolean, ms: Long) {
        val (code, message) = when (result) {
            is ProtonQuickSwitch.Result.Switched -> YoutubeIdentityHistory.SWITCHED to result.message
            is ProtonQuickSwitch.Result.Failed -> "failed" to result.message
            ProtonQuickSwitch.Result.NoAnswer -> "no-answer" to ""
            ProtonQuickSwitch.Result.NotInstalled -> "unavailable" to ""
            ProtonQuickSwitch.Result.NoPermission -> "no-permission" to ""
        }
        record(
            Event(
                type = YoutubeIdentityHistory.SWITCH,
                at = 0,
                result = code,
                automatic = automatic,
                // The Fire TV Proton app has no server field; its message usually names it.
                server = YoutubeIdentityHistory.serverFromMessage(message),
                ms = ms,
                message = message,
            ),
        )
    }

    /** The identity reset after a switch ran; [failed] names the steps that failed. */
    fun reset(failed: List<String>) =
        record(Event(type = YoutubeIdentityHistory.RESET, at = 0, failed = failed))

    /**
     * The PO token minter changed: ready (with the visitor id YouTube handed out), rejected by
     * YouTube, dropped after a switch, or failed to start. Only a hash of the visitor id is kept.
     */
    @JvmOverloads
    fun token(action: String, visitorData: String? = null, ageMs: Long? = null, message: String = "") = record(
        Event(
            type = YoutubeIdentityHistory.TOKEN,
            at = 0,
            action = action,
            visitor = YoutubeIdentityHistory.shortHash(visitorData),
            ms = ageMs,
            message = message,
        ),
    )

    /**
     * [info] is playing as queue item [load] (its id is new for every queue item, so reopening a
     * video counts again). Recorded once per item and resolved info, so the reload after a switch
     * (fresh info) counts too, for YouTube only, with the address YouTube wrote into the links.
     */
    fun playing(info: StreamInfo?, load: String?) {
        try {
            if (info == null || info.serviceId != YOUTUBE_SERVICE_ID) return
            val key = "$load@${System.identityHashCode(info)}"
            if (key == lastPlayKey) return
            lastPlayKey = key
            record(
                Event(
                    type = YoutubeIdentityHistory.PLAY,
                    at = 0,
                    videoId = info.id.take(20),
                    ip = exitIpOf(info),
                ),
            )
        } catch (e: Exception) {
            Log.w(TAG, "could not record a play", e)
        }
    }

    const val YOUTUBE_SERVICE_ID = 0
}
