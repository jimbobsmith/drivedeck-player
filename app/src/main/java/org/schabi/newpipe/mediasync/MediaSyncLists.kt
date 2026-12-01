package org.schabi.newpipe.mediasync

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import org.json.JSONObject
import org.schabi.newpipe.R
import org.schabi.newpipe.database.AppDatabase

/**
 * Personal lists (platform #224, version 4 records): YouTube search history, hidden channels (by channel ID
 * and by name) and blocked title words. PipePipe keeps the filters as string sets in its settings and the
 * searches in the Room search_history table. Records are only built from, and applied to, those stores.
 */
class MediaSyncLists(private val db: AppDatabase, context: Context) {
    private val app = context.applicationContext
    private val prefs: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(app)
    private val idsKey = app.getString(R.string.filter_by_channel_id_key) + "_set"
    private val namesKey = app.getString(R.string.filter_by_channel_key) + "_set"
    private val wordsKey = app.getString(R.string.filter_by_keyword_key) + "_set"
    private val searchKey = app.getString(R.string.enable_search_history_key)
    /** True after a received record changed a filter set; the caller refreshes the extractor filters once. */
    var filtersChanged = false
        private set
    private fun set(key: String): Set<String> = prefs.getStringSet(key, null)?.toSet() ?: emptySet()

    /** Newest first: (search text, last searched time). Only YouTube searches. */
    private fun searches(): List<Pair<String, Long>> {
        val rows = mutableListOf<Pair<String, Long>>()
        db.query("SELECT search,MAX(creation_date) AS t FROM search_history WHERE service_id=0 AND search IS NOT NULL GROUP BY search ORDER BY t DESC", null).use { c ->
            while (c.moveToNext()) if (!c.isNull(1)) rows.add(c.getString(0) to c.getLong(1))
        }
        return rows
    }

    fun snapshot(): List<Pair<JSONObject, Boolean>> = MediaSyncListRules.records(searches(), set(idsKey), set(namesKey), set(wordsKey))

    /** Applies one received list record. Searches are not stored when this device does not keep search history. */
    fun project(record: JSONObject) {
        val p = MediaSyncCrypto.validatePayload(record.getJSONObject("payload")); val remove = record.getString("operation") == "remove"
        val id = p.getString("id")
        when (p.getString("kind")) {
            "search" -> {
                val sql = db.openHelper.writableDatabase
                if (remove) { sql.execSQL("DELETE FROM search_history WHERE service_id=0 AND search=?", arrayOf(id)); return }
                if (!prefs.getBoolean(searchKey, false)) return
                val at = p.getLong("searchedAtMs")
                val found = db.query("SELECT id FROM search_history WHERE service_id=0 AND search=?", arrayOf(id)).use { it.moveToFirst() }
                if (found) sql.execSQL("UPDATE search_history SET creation_date=MAX(IFNULL(creation_date,0),?) WHERE service_id=0 AND search=?", arrayOf(at, id))
                else sql.execSQL("INSERT INTO search_history(creation_date,service_id,search) VALUES (?,0,?)", arrayOf(at, id))
            }
            "hidden-channel" -> {
                edit(idsKey) { if (remove) it.remove(MediaSyncListRules.CHANNEL_PREFIX + id) else it.add(MediaSyncListRules.CHANNEL_PREFIX + id) }
                // A channel ID kept in the names list (the desktop's format) counts as the same entry.
                if (remove) edit(namesKey) { it.remove(id) }
            }
            "hidden-name" -> edit(namesKey) { if (remove) it.remove(id) else it.add(id) }
            "blocked-word" -> edit(wordsKey) { if (remove) it.remove(id) else it.add(id) }
        }
    }
    private fun edit(key: String, change: (MutableSet<String>) -> Unit) {
        if (FilterSets.update(prefs, key, change)) filtersChanged = true
    }
    /** A received search older than this device's: the newer local time to send back, like history. */
    fun newerSearch(p: JSONObject): JSONObject? {
        if (p.optString("kind") != "search") return null
        val latest = db.query("SELECT MAX(creation_date) FROM search_history WHERE service_id=0 AND search=?", arrayOf(p.getString("id"))).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else 0L }
        return if (latest > p.getLong("searchedAtMs")) JSONObject(p.toString()).put("searchedAtMs", latest) else null
    }
}

/**
 * Every change to a filter set (the filter screens, "Block channel" and received sync records) goes through here, so
 * one writer never replaces the set with a stale copy that drops another writer's entry.
 */
object FilterSets {
    private val lock = Any()
    /** Applies [change] to the current saved set. Returns whether it changed. */
    @JvmStatic fun update(prefs: SharedPreferences, key: String, change: (MutableSet<String>) -> Unit): Boolean = synchronized(lock) {
        val before = prefs.getStringSet(key, null)?.toSet() ?: emptySet(); val after = before.toMutableSet(); change(after)
        if (after == before) return false
        prefs.edit().putStringSet(key, after).commit(); true
    }
    /** Adds and removes entries against the current saved set and returns the saved result. */
    @JvmStatic fun apply(prefs: SharedPreferences, key: String, added: Collection<String>, removed: Collection<String>): Set<String> = synchronized(lock) {
        update(prefs, key) { it.removeAll(removed.toSet()); it.addAll(added) }
        prefs.getStringSet(key, null)?.toSet() ?: emptySet()
    }
}

/** Pure rules for list records, shared by the client and the unit tests. */
object MediaSyncListRules {
    /** Only the newest searches are offered to other devices; one already shared stays shared (no removal for age). */
    const val SEARCH_WINDOW = 200
    /** PipePipe stores blocked channel IDs as "<service name>:<id>". */
    const val CHANNEL_PREFIX = "YouTube:"
    private val channel = Regex("UC[A-Za-z0-9_-]{22}")
    private fun list(kind: String, id: String) = JSONObject().put("kind", kind).put("provider", "youtube").put("version", 4).put("id", id)

    /**
     * Every list record this device holds, newest searches first. The flag says whether the record is inside the
     * window; records outside it are only kept when they were already shared.
     */
    fun records(searches: List<Pair<String, Long>>, ids: Set<String>, names: Set<String>, words: Set<String>): List<Pair<JSONObject, Boolean>> {
        val result = mutableListOf<Pair<JSONObject, Boolean>>()
        var offered = 0
        for ((text, at) in searches.sortedByDescending { it.second }) {
            if (!MediaSyncCrypto.listText(text, 200) || at < 1) continue
            result.add(list("search", text).put("searchedAtMs", at) to (offered++ < SEARCH_WINDOW))
        }
        val channels = sortedSetOf<String>()
        for (entry in ids) if (entry.startsWith(CHANNEL_PREFIX) && channel.matches(entry.removePrefix(CHANNEL_PREFIX))) channels.add(entry.removePrefix(CHANNEL_PREFIX))
        for (name in names.sorted()) {
            if (channel.matches(name)) channels.add(name)
            else if (MediaSyncCrypto.listText(name, 160)) result.add(list("hidden-name", name) to true)
        }
        for (id in channels) result.add(list("hidden-channel", id).put("name", "") to true)
        for (word in words.sorted()) if (MediaSyncCrypto.listText(word, 160)) result.add(list("blocked-word", word) to true)
        return result
    }

    /** Rows sorted newest first: the newest [size], plus any older row that is already shared. */
    fun <T> window(rows: List<T>, size: Int, known: (T) -> Boolean): List<T> = rows.filterIndexed { index, row -> index < size || known(row) }

    /**
     * Lists never wait for the user: the device that changed the entry last wins (this one, since its change was
     * refused), except that a search keeps the newest time, so a newer remote search is taken. Same rule as the desktop.
     */
    fun useRemote(local: JSONObject, localOperation: String, remote: JSONObject, remoteOperation: String): Boolean =
        local.optString("kind") == "search" && localOperation == "put" && remoteOperation == "put" && remote.optLong("searchedAtMs", 0) > local.optLong("searchedAtMs", 0)
}
