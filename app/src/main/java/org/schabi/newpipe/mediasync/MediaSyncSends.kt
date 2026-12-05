package org.schabi.newpipe.mediasync

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.appcompat.app.AlertDialog
import org.json.JSONObject
import org.schabi.newpipe.NewPipeDatabase
import org.schabi.newpipe.R
import org.schabi.newpipe.database.stream.model.StreamEntity
import org.schabi.newpipe.database.stream.model.StreamStateEntity
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.player.playqueue.SinglePlayQueue
import org.schabi.newpipe.util.NavigationHelper
import java.lang.ref.WeakReference
import java.util.concurrent.Executors

/** Pure parts of Send to, kept free of Android classes so they are unit tested. */
object MediaSyncSendRules {
    /** While the app is in front it asks the service this often whether anything changed (one small request). */
    const val POLL_MS = 20_000L
    /** A position as the player shows it: 12:34, or 1:02:03 past an hour. */
    fun clock(ms: Long): String {
        val s = (ms.coerceAtLeast(0) / 1000); val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }
    fun url(send: JSONObject) = "https://www.youtube.com/watch?v=" + send.getString("videoId")
    /** The line under the title: where it starts and who sent it, leaving out what is unknown. */
    fun detail(send: JSONObject, from: (String) -> String, at: (String) -> String): String {
        val parts = mutableListOf<String>()
        val position = send.optLong("positionMs", 0)
        if (position >= 1000) parts.add(at(clock(position)))
        val label = send.opt("fromLabel")
        if (label is String && label.isNotBlank()) parts.add(from(label))
        return parts.joinToString(" · ")
    }
}

/**
 * Send to (platform #250): a video another device sent here is offered as soon as the app is in front: a dialog
 * with Play (selected, so one remote click plays it) and Not now. Sync itself never starts playback; only Play
 * does, at the sent position, whatever the autoplay setting says. Either answer removes the send; Back or leaving
 * the screen keeps it to be offered again. While the app is in front, the service is asked every POLL_MS whether
 * anything changed, so a send arrives within seconds; in the background the usual 15-minute sync picks it up.
 */
object MediaSyncSends {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var resumed: WeakReference<Activity>? = null
    @Volatile private var showing: AlertDialog? = null
    @Volatile private var showingOn: WeakReference<Activity>? = null
    private var started = 0
    private var installed = false

    /** Called once from App.onCreate, beside MediaSyncAuto.watchForeground. */
    @JvmStatic fun watch(app: Application) {
        if (installed) return
        installed = true
        val poll = object : Runnable {
            override fun run() {
                if (started == 0) return
                io.execute { try { if (MediaSyncSecrets(app).exists() && MediaSyncClient.hasNews(NewPipeDatabase.getInstance(app), MediaSyncSecrets(app).load())) MediaSyncAuto.syncSoon(app, 0) } catch (_: Exception) { } }
                main.postDelayed(this, MediaSyncSendRules.POLL_MS)
            }
        }
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) { if (started++ == 0) main.postDelayed(poll, MediaSyncSendRules.POLL_MS) }
            override fun onActivityStopped(activity: Activity) { if (started > 0) started--; if (started == 0) main.removeCallbacks(poll) }
            override fun onActivityResumed(activity: Activity) { resumed = WeakReference(activity); offer(app) }
            override fun onActivityPaused(activity: Activity) {
                if (resumed?.get() === activity) resumed = null
                // Not answered: the next activity in front offers it again.
                if (showingOn?.get() === activity) { try { showing?.dismiss() } catch (_: Exception) { }; showing = null; showingOn = null }
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    /** After a sync (and when an activity comes to the front): offer the send waiting for this device, if any. */
    @JvmStatic fun offer(context: Context) {
        val app = context.applicationContext
        if (!MediaSyncSecrets(app).exists()) return
        io.execute {
            val send = try { if (MediaSyncClient.hasInbox(NewPipeDatabase.getInstance(app))) client(app)?.inbox() else null } catch (_: Exception) { null } ?: return@execute
            main.post { show(app, send) }
        }
    }

    private fun client(app: Context): MediaSyncClient? {
        val db = NewPipeDatabase.getInstance(app)
        if (db.mediaSyncStateDAO().read() == null) return null
        return MediaSyncClient(db, MediaSyncSecrets(app).load(), app)
    }

    private fun show(app: Context, inbox: JSONObject) {
        val activity = resumed?.get() ?: return
        if (activity.isFinishing || showing?.isShowing == true) return
        val send = inbox.getJSONObject("payload"); val revision = inbox.getLong("revision")
        val title = send.optString("title").ifBlank { app.getString(R.string.media_sync_send_untitled) }
        val detail = MediaSyncSendRules.detail(send, { app.getString(R.string.media_sync_send_from, it) }, { app.getString(R.string.media_sync_send_at, it) })
        val dialog = try {
            AlertDialog.Builder(activity).setTitle(R.string.media_sync_send_title).setMessage(if (detail.isEmpty()) title else "$title\n$detail")
                .setNegativeButton(R.string.media_sync_send_later) { _, _ -> answer(app, send, revision, false) }
                .setPositiveButton(R.string.media_sync_send_play) { _, _ -> answer(app, send, revision, true) }
                .setOnDismissListener { if (showing === it) { showing = null; showingOn = null } }.create()
        } catch (_: Exception) { return }
        showing = dialog; showingOn = WeakReference(activity)
        dialog.show()
        // On a TV remote the first focus is the button that plays.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.requestFocus()
    }

    /**
     * Play or Not now on the send that was shown. Only that send is answered and removed: a newer one that replaced it
     * meanwhile is offered next. Play plays what was shown, from the sent position.
     */
    private fun answer(app: Context, send: JSONObject, revision: Long, play: Boolean) {
        io.execute {
            try { client(app)?.answerSend(revision) } catch (_: Exception) { }
            if (play) {
                val url = MediaSyncSendRules.url(send); val title = send.optString("title"); val position = send.optLong("positionMs", 0)
                try { savePosition(app, url, position, title) } catch (_: Exception) { }
                val queue = SinglePlayQueue(StreamInfoItem(0, url, title.ifBlank { url }, StreamType.VIDEO_STREAM))
                queue.setRecovery(0, position.coerceAtLeast(0))
                main.post { try { NavigationHelper.playNow(app, 0, url, title, queue) } catch (_: Exception) { } }
            }
            offer(app)
        }
    }

    /** The sent position becomes this video's saved position, even 0 (sent from the start). */
    private fun savePosition(app: Context, url: String, positionMs: Long, title: String) {
        val db = NewPipeDatabase.getInstance(app)
        db.runInTransaction {
            var uid = db.query("SELECT uid FROM streams WHERE service_id=0 AND url=?", arrayOf(url)).use { if (it.moveToFirst()) it.getLong(0) else -1L }
            if (uid < 0) uid = db.streamDAO().insert(StreamEntity(serviceId = 0, url = url, title = title.ifBlank { url }, streamType = StreamType.VIDEO_STREAM, duration = -1, uploader = ""))
            db.streamStateDAO().upsert(StreamStateEntity(uid, positionMs.coerceAtLeast(0)))
        }
    }
}
