package org.schabi.newpipe.mediasync

import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.preference.PreferenceManager
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.schabi.newpipe.R
import org.schabi.newpipe.database.AppDatabase
import java.io.File
import java.net.URI

/**
 * Real-size library (platform #224) between two synthetic devices through a local platform service. Runs only
 * when given two enrollments on a dedicated emulator:
 * am instrument -e class org.schabi.newpipe.mediasync.LargeLibrarySyncTest -e enrollments /data/local/tmp/dd-large ...
 * Synthetic data only; no provider requests.
 */
@RunWith(AndroidJUnit4::class)
class LargeLibrarySyncTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val history = 6000; private val subscriptions = 400; private val searches = 250
    private fun video(n: Int) = "v" + n.toString().padStart(10, '0')
    private fun channel(n: Int) = "UC" + n.toString().padStart(22, '0')
    private fun count(db: AppDatabase, sql: String) = db.query(sql, null).use { it.moveToFirst(); it.getInt(0) }
    private fun database(name: String): AppDatabase { context.deleteDatabase(name); return Room.databaseBuilder(context, AppDatabase::class.java, name).allowMainThreadQueries().build() }
    private fun report(key: String, value: String) { instrumentation.sendStatus(0, Bundle().apply { putString("stream", "$key: $value\n") }) }

    @Test fun thousandsOfWatchedVideosSyncToASecondDevice() {
        val directory = args.getString("enrollments"); assumeTrue("needs -e enrollments", directory != null)
        assertTrue("Dedicated emulator only", Build.HARDWARE in listOf("ranchu", "goldfish"))
        val one = JSONObject(File(directory!!, "one.json").readText()); val two = JSONObject(File(directory, "two.json").readText())
        require(URI(one.getString("endpoint")).host == "127.0.0.1")
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val ids = context.getString(R.string.filter_by_channel_id_key) + "_set"; val names = context.getString(R.string.filter_by_channel_key) + "_set"; val words = context.getString(R.string.filter_by_keyword_key) + "_set"
        prefs.edit().putBoolean(context.getString(R.string.enable_search_history_key), true)
            .putStringSet(ids, setOf("YouTube:" + channel(1), "YouTube:" + channel(2), "BiliBili:42")).putStringSet(names, setOf("Clickbait Central")).putStringSet(words, setOf("spoiler", "reaction")).commit()

        val first = database("dd-large-one.db")
        val sql = first.openHelper.writableDatabase; val now = System.currentTimeMillis()
        sql.beginTransaction()
        try {
            for (n in 0 until subscriptions) sql.execSQL("INSERT INTO subscriptions(service_id,url,name,avatar_url,subscriber_count,description,notification_mode) VALUES (0,?,?,'',0,'',0)", arrayOf<Any>("https://www.youtube.com/channel/" + channel(n), "Channel $n"))
            for (n in 0 until history) {
                sql.execSQL("INSERT INTO streams(uid,service_id,url,title,stream_type,duration,uploader,is_paid) VALUES (?,0,?,?,'VIDEO_STREAM',600,'',0)", arrayOf<Any>(n + 1, "https://www.youtube.com/watch?v=" + video(n), "Video $n"))
                sql.execSQL("INSERT INTO stream_history(stream_id,access_date,repeat_count) VALUES (?,?,1)", arrayOf<Any>(n + 1, now - n * 60_000L))
                // Every tenth video is part-watched; the rest have a saved position of 0 or none.
                if (n % 10 == 0) sql.execSQL("INSERT INTO stream_state(stream_id,progress_time) VALUES (?,?)", arrayOf<Any>(n + 1, 120_000L + n))
                else if (n % 10 == 1) sql.execSQL("INSERT INTO stream_state(stream_id,progress_time) VALUES (?,0)", arrayOf<Any>(n + 1))
            }
            for (n in 0 until searches) sql.execSQL("INSERT INTO search_history(creation_date,service_id,search) VALUES (?,0,?)", arrayOf<Any>(now - n * 1000L, "search $n"))
            sql.setTransactionSuccessful()
        } finally { sql.endTransaction() }

        val clientOne = MediaSyncClient(first, one, context); clientOne.enableLibrary()
        var started = SystemClock.elapsedRealtime(); val result = clientOne.sync()
        report("first device", "${result.optString("code")} in ${(SystemClock.elapsedRealtime() - started) / 1000.0} s, lists ${result.optBoolean("listsEnabled")}")
        assertEquals(result.toString(), "synced", result.getString("code")); assertEquals(0, result.getInt("pending")); assertTrue(result.getBoolean("listsEnabled"))
        val parts = count(first, "SELECT COUNT(*) FROM dd_media_sync WHERE id>=1000")
        report("saved state parts", parts.toString()); assertTrue("large state is saved in parts", parts > 1)
        started = SystemClock.elapsedRealtime(); val again = clientOne.sync()
        report("second sync, no changes", "${again.optString("code")} in ${(SystemClock.elapsedRealtime() - started) / 1000.0} s")
        assertEquals("synced", again.getString("code"))

        // The second device starts with no filters of its own; everything arrives from the service.
        prefs.edit().remove(ids).remove(names).remove(words).commit()
        val second = database("dd-large-two.db")
        val clientTwo = MediaSyncClient(second, two, context); clientTwo.enableLibrary()
        // A fresh device creates its own empty Watch Later, which conflicts with the shared one; take the shared one.
        started = SystemClock.elapsedRealtime(); clientTwo.sync(); val received = clientTwo.sync("use-remote")
        report("second device", "${received.optString("code")} in ${(SystemClock.elapsedRealtime() - started) / 1000.0} s")
        assertEquals(received.toString(), "synced", received.getString("code"))
        assertEquals(subscriptions, count(second, "SELECT COUNT(*) FROM subscriptions"))
        assertEquals(MediaSyncClient.HISTORY_WINDOW, count(second, "SELECT COUNT(DISTINCT stream_id) FROM stream_history"))
        assertEquals(history / 10, count(second, "SELECT COUNT(*) FROM stream_state WHERE progress_time>0"))
        assertEquals(MediaSyncListRules.SEARCH_WINDOW, count(second, "SELECT COUNT(*) FROM search_history"))
        assertEquals(setOf("YouTube:" + channel(1), "YouTube:" + channel(2)), prefs.getStringSet(ids, null))
        assertEquals(setOf("Clickbait Central"), prefs.getStringSet(names, null))
        assertEquals(setOf("spoiler", "reaction"), prefs.getStringSet(words, null))

        // A newer watch on the first device pushes its oldest shared video out of the window; it is not removed.
        sql.execSQL("INSERT INTO streams(uid,service_id,url,title,stream_type,duration,uploader,is_paid) VALUES (99999,0,?,'New','VIDEO_STREAM',600,'',0)", arrayOf<Any>("https://www.youtube.com/watch?v=" + video(99999)))
        sql.execSQL("INSERT INTO stream_history(stream_id,access_date,repeat_count) VALUES (99999,?,1)", arrayOf<Any>(now + 60_000L))
        assertEquals("synced", clientOne.sync().getString("code")); assertEquals("synced", clientTwo.sync().getString("code"))
        assertEquals(MediaSyncClient.HISTORY_WINDOW + 1, count(second, "SELECT COUNT(DISTINCT stream_id) FROM stream_history"))
        first.close(); second.close()
    }
}
