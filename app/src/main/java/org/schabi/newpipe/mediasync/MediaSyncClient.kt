package org.schabi.newpipe.mediasync

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.schabi.newpipe.database.AppDatabase
import org.schabi.newpipe.database.stream.model.StreamEntity
import org.schabi.newpipe.database.stream.model.StreamStateEntity
import org.schabi.newpipe.database.subscription.SubscriptionEntity
import org.schabi.newpipe.extractor.stream.StreamType
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.schabi.newpipe.mediasync.MediaSyncCrypto.check
import org.schabi.newpipe.mediasync.MediaSyncCrypto.number

/** Real Room adapter. No network calls inside transactions and no player commands. Scheduling lives in MediaSyncAuto. */
class MediaSyncClient(private val db: AppDatabase, config: JSONObject, context: Context) {
    private val config = MediaSyncCrypto.validateConfig(config)
    private val credential = config.getJSONObject("credential")
    private val keys = config.getJSONObject("keys")
    private val endpoint = config.getString("endpoint").trimEnd('/')
    private val owner = credential.getString("ownerId")
    private var state: JSONObject
    private var syncBase: JSONObject? = null
    init {
        val saved = readState(db)
        state = if (saved == null) JSONObject().put("protocol", 1).put("ownerId", owner).put("deviceId", credential.getString("deviceId"))
            .put("keyFingerprint", MediaSyncCrypto.fingerprint(keys)).put("generation", credential.getString("serverGeneration"))
            .put("cursor", 0).put("epoch", 0).put("remote", JSONObject()).put("local", JSONObject()).put("baseline", JSONObject())
            .put("pending", JSONArray()).put("conflicts", JSONObject()).put("blocked", false).put("sessionId", UUID.randomUUID().toString()).put("checkpointSeq", 0)
        else JSONObject(saved)
        check(state.getInt("protocol") == 1 && state.getString("ownerId") == owner && state.getString("deviceId") == credential.getString("deviceId") && state.getString("keyFingerprint") == MediaSyncCrypto.fingerprint(keys), "client_state_mismatch")
        // Only a new enrollment writes here; an existing row is never rewritten from a possibly stale snapshot.
        if (saved == null) atomic { }
    }
    /** Re-read the saved state at the start of every locked operation so a client built earlier never works from a stale snapshot. */
    private fun reload() { readState(db)?.let { state = JSONObject(it) } }
    private fun atomic(block: () -> Unit) {
        val previous = state.toString()
        try { db.runInTransaction { block(); writeState(db, state) } }
        catch (e: Exception) { state = JSONObject(previous); throw e }
    }
    private fun map(name: String) = state.getJSONObject(name)
    private fun pending() = state.getJSONArray("pending")
    private fun list(a: JSONArray) = (0 until a.length()).map { a.getJSONObject(it) }
    /** Record keys depend only on kind and ID, so the HMAC is computed once per identity (large libraries). */
    private val keyMemo = HashMap<String, String>()
    private fun key(p: JSONObject): String { MediaSyncCrypto.validatePayload(p); return keyMemo.getOrPut(p.getString("kind") + "\n" + p.getString("id")) { MediaSyncCrypto.recordKey(keys, p) } }
    /** Pending entries carry their record key, so the outbox is never re-hashed entry by entry. */
    private fun keyOf(entry: JSONObject): String = entry.optString("key").ifEmpty { key(entry.getJSONObject("payload")).also { entry.put("key", it) } }
    private val library = MediaSyncLibrary(db)
    private val profiles = MediaSyncProfiles(db)
    private val lists = MediaSyncLists(db, context)
    private val appContext = context.applicationContext
    private var offlineCode = "offline"
    /** Records already shared: everything in the baseline and every local put. They stay shared when they leave a window. */
    private fun known(): Set<String> {
        val result = map("baseline").keys().asSequence().toHashSet()
        for (k in map("local").keys()) if (map("local").getJSONObject(k).optString("operation") == "put") result.add(k)
        return result
    }
    private fun same(a: JSONObject?, b: JSONObject?) = a?.optString("kind") == b?.optString("kind") && a?.optString("id") == b?.optString("id") && a?.optLong("positionMs", -1) == b?.optLong("positionMs", -1) && a?.optLong("watchedAtMs", -1) == b?.optLong("watchedAtMs", -1) && a?.optLong("searchedAtMs", -1) == b?.optLong("searchedAtMs", -1) && a?.optString("name") == b?.optString("name") && a?.optJSONArray("items")?.toString() == b?.optJSONArray("items")?.toString() && a?.optString("bgColor") == b?.optString("bgColor") && a?.optString("textColor") == b?.optString("textColor") && a?.optJSONArray("subscriptions")?.toString() == b?.optJSONArray("subscriptions")?.toString()
    private fun snapshot(): JSONObject {
        val result = JSONObject(); val known = known()
        db.query("SELECT url FROM subscriptions WHERE service_id=0", null).use { c ->
            while (c.moveToNext()) {
                val id = Regex("https://www\\.youtube\\.com/channel/(UC[A-Za-z0-9_-]{22})").matchEntire(c.getString(0))?.groupValues?.get(1) ?: continue
                val p = JSONObject().put("kind", "subscription").put("provider", "youtube").put("id", id); result.put(key(p), p)
            }
        }
        // Saved positions, most recently watched first. A position of 0 is no position: it is not offered, and one
        // already shared is removed on the other devices. Only the newest are offered, like history (#224).
        val resumes = mutableListOf<JSONObject>()
        db.query("SELECT s.url,p.progress_time,MAX(h.access_date) AS t FROM streams s JOIN stream_state p ON s.uid=p.stream_id LEFT JOIN stream_history h ON h.stream_id=s.uid WHERE s.service_id=0 AND p.progress_time>0 GROUP BY s.uid ORDER BY t DESC", null).use { c ->
            while (c.moveToNext()) {
                val id = Regex("https://www\\.youtube\\.com/watch\\?v=([A-Za-z0-9_-]{11})").matchEntire(c.getString(0))?.groupValues?.get(1) ?: continue
                val position = c.getLong(1); if (position !in 1..31536000000L) continue
                resumes.add(JSONObject().put("kind", "resume").put("provider", "youtube").put("id", id).put("positionMs", position).put("sessionId", state.getString("sessionId")).put("checkpointSeq", number(state, "checkpointSeq")))
            }
        }
        for (p in MediaSyncListRules.window(resumes, HISTORY_WINDOW) { key(it) in known }) result.put(key(p), p)
        if (state.optBoolean("libraryEnabled")) for (p in library.snapshot(HISTORY_WINDOW) { key(it) in known }) result.put(key(p), p)
        if (state.optBoolean("listsEnabled")) for ((p, offered) in lists.snapshot()) { val k = key(p); if (offered || k in known) result.put(k, p) }
        if (state.optBoolean("profilesEnabled")) {
            // Compare global memberships before reading deferred profile members. Local global
            // deletion wins even if the user made it while offline or before restarting the app.
            for (k in map("baseline").keys().asSequence().toList()) {
                val old = map("baseline").getJSONObject(k)
                if (old.getString("kind") == "subscription" && !result.has(k)) profiles.removeChannel(old.getString("id"))
            }
            for (p in profiles.snapshot()) result.put(key(p), p)
        }
        return result
    }
    /** The newest pending change per record key, so a new change can name its predecessor without a scan. */
    private fun lastIntents(): HashMap<String, String> { val result = HashMap<String, String>(); for (entry in list(pending())) result[keyOf(entry)] = entry.getString("intentId"); return result }
    private fun enqueue(p: JSONObject, operation: String, base: Long? = null, last: HashMap<String, String> = lastIntents()) {
        check(pending().length() < OUTBOX, "outbox_full")
        val k = key(p); val predecessor = last[k]; val intent = UUID.randomUUID().toString()
        val epoch = if (p.getString("kind") == "resume") number(state, "epoch") else 0L
        map("local").put(k, JSONObject().put("payload", p).put("operation", operation).put("epoch", epoch))
        pending().put(JSONObject().put("intentId", intent).put("key", k).put("payload", p).put("operation", operation).put("epoch", epoch)
            .put("baseRevision", base ?: map("remote").optJSONObject(k)?.optLong("revision", 0) ?: 0L).put("predecessor", predecessor ?: JSONObject.NULL).put("wire", JSONObject.NULL))
        last[k] = intent
    }
    private fun capture() {
        val current = snapshot(); val old = map("baseline"); val last = lastIntents()
        for (k in (current.keys().asSequence().toSet() + old.keys().asSequence().toSet())) {
            val p = current.optJSONObject(k); val before = old.optJSONObject(k)
            if (!same(p, before)) {
                val value = p ?: before!!
                if (value.getString("kind") == "resume") { state.put("checkpointSeq", number(state, "checkpointSeq") + 1); value.put("checkpointSeq", number(state, "checkpointSeq")) }
                enqueue(value, if (p == null) "remove" else "put", syncBase?.optJSONObject(k)?.optLong("revision", 0) ?: if (syncBase != null) 0L else null, last)
            }
        }
        state.put("baseline", current)
    }
    private fun request(path: String, mutation: JSONObject? = null): Pair<Int, JSONObject> {
        val builder = Request.Builder().url(endpoint + path).header("Authorization", "Bearer ${credential.getString("deviceId")}.${credential.getString("token")}").header("x-dd-sync-version", "1")
        if (state.optBoolean("libraryEnabled")) builder.header("x-dd-sync-library", "2")
        if (state.optBoolean("profilesEnabled")) builder.header("x-dd-sync-profiles", "1")
        if (state.optBoolean("listsEnabled")) builder.header("x-dd-sync-lists", "1")
        // This app takes sends (platform #250); a service without them ignores the header.
        builder.header("x-dd-sync-sends", "1")
        if (mutation != null) builder.post(mutation.toString().toRequestBody("application/json".toMediaType()))
        val result = http.newCall(builder.build()).execute().use { response ->
            check(response.code !in 300..399, "redirect_rejected")
            val bytes = ByteArrayOutputStream(); val input = response.body?.byteStream() ?: throw SyncFailure("invalid_response")
            val buffer = ByteArray(4096)
            while (true) { val n = input.read(buffer); if (n < 0) break; check(bytes.size() + n <= 1048576, "response_too_large"); bytes.write(buffer, 0, n) }
            // Too many requests: wait and try again later, like being offline (automatic sync backs off).
            if (response.code == 429) { offlineCode = "sync_rate_limited"; throw IOException("rate_limited") }
            response.code to JSONObject(bytes.toString("UTF-8"))
        }
        check(result.second.get("protocol") == 1, "unsupported_protocol")
        check(result.second.optString("code") != "library_upgrade_required", "library_upgrade_required")
        check(result.second.optString("code") != "profiles_upgrade_required", "profiles_upgrade_required")
        check(result.second.optString("code") != "lists_upgrade_required", "lists_upgrade_required")
        if (result.second.optString("code") == "server_generation_changed") { atomic { state.put("blocked", true) }; throw SyncFailure("restored_service") }
        return result
    }
    private fun seal(entry: JSONObject) {
        val header = JSONObject().put("serverGeneration", state.getString("generation")).put("mutationId", entry.getString("intentId")).put("operation", entry.getString("operation"))
            .put("baseRevision", number(entry, "baseRevision")).put("resumeEpoch", number(entry, "epoch"))
        entry.put("wire", MediaSyncCrypto.seal(keys, owner, header, entry.getJSONObject("payload")))
    }
    /**
     * Sends the outbox in order. Every change is sealed and saved before it is sent, so a retry sends the same bytes
     * and the service answers it from its receipt. Acknowledgements are saved in batches (every 50, or every 5 seconds on a slow connection; a large state is megabytes, so it is not rewritten per change):
     * after a crash the unsaved ones are simply sent again and answered from their receipts (#224).
     */
    private fun flush(): Boolean {
        // A change that waits for an earlier change to the same record is sealed once that one is acknowledged.
        if (list(pending()).any { it.isNull("wire") && it.isNull("predecessor") }) atomic { for (entry in list(pending())) if (entry.isNull("wire") && entry.isNull("predecessor")) seal(entry) }
        val successor = HashMap<String, JSONObject>()
        for (entry in list(pending())) if (!entry.isNull("predecessor")) successor[entry.getString("predecessor")] = entry
        var unsaved = 0; var savedAt = System.currentTimeMillis()
        try {
            while (pending().length() > 0) {
                val entry = pending().getJSONObject(0); val p = entry.getJSONObject("payload"); val k = keyOf(entry)
                if (map("conflicts").has(k)) return true
                if (entry.isNull("wire")) { atomic { seal(entry) }; unsaved = 0; savedAt = System.currentTimeMillis() }
                val (status, r) = try { request("/v1/mutations", entry.getJSONObject("wire")) } catch (_: IOException) { return false }
                if (status == 409) { atomic { map("conflicts").put(k, JSONObject().put("revision", r.optLong("revision", -1)).put("code", r.optString("code"))) }; unsaved = 0; return true }
                check(status != 423 || r.optString("code") !in listOf("record_quota", "change_quota"), "record_quota")
                check(status == 200 && r.getString("serverGeneration") == state.getString("generation"), if (status == 401) "unauthorized" else "sync_rejected")
                val revision = number(r, "revision")
                map("remote").put(k, JSONObject().put("payload", p).put("operation", entry.getString("operation")).put("epoch", number(entry, "epoch")).put("revision", revision))
                pending().remove(0)
                successor.remove(entry.getString("intentId"))?.put("baseRevision", revision)?.put("predecessor", JSONObject.NULL)
                unsaved += 1
                if (unsaved >= 50 || System.currentTimeMillis() - savedAt >= 5000) { atomic { }; unsaved = 0; savedAt = System.currentTimeMillis() }
            }
            return true
        } finally { if (unsaved > 0) atomic { } }
    }
    private fun project(record: JSONObject) {
        val p = record.getJSONObject("payload"); val id = p.getString("id"); val remove = record.getString("operation") == "remove"
        if (p.getString("kind") in listOf("profile", "profile-member")) {
            check(state.optBoolean("profilesEnabled"), "profiles_upgrade_required")
            profiles.project(record, explicitlyUnsubscribed = { channel ->
                val subscription = JSONObject().put("kind", "subscription").put("provider", "youtube").put("id", channel)
                map("local").optJSONObject(key(subscription))?.optString("operation") == "remove"
            }, profileDeleted = { profile ->
                val metadata = JSONObject().put("kind", "profile").put("provider", "youtube").put("version", 3).put("id", profile)
                    .put("name", "Profile").put("bgColor", "#333333").put("textColor", "#FFFFFF")
                map("local").optJSONObject(key(metadata))?.optString("operation") == "remove"
            })
            return
        }
        if (p.getString("kind") in MediaSyncCrypto.libraryKinds) { check(state.optBoolean("libraryEnabled"), "library_upgrade_required"); library.project(record); return }
        if (p.getString("kind") in MediaSyncCrypto.listKinds) { check(state.optBoolean("listsEnabled"), "lists_upgrade_required"); lists.project(record); return }
        if (p.getString("kind") == "subscription") {
            val url = "https://www.youtube.com/channel/$id"
            if (remove) { db.subscriptionDAO().deleteSubscription(0, url); profiles.removeChannel(id) }
            else {
                val exists = db.query("SELECT uid FROM subscriptions WHERE service_id=0 AND url=?", arrayOf(url)).use { it.moveToFirst() }
                if (!exists) { val row = SubscriptionEntity(); row.serviceId = 0; row.url = url; row.name = id; row.avatarUrl = ""; row.notificationMode = 0; db.subscriptionDAO().insert(row) }
            }
        } else {
            val url = "https://www.youtube.com/watch?v=$id"
            var uid = db.query("SELECT uid FROM streams WHERE service_id=0 AND url=?", arrayOf(url)).use { if (it.moveToFirst()) it.getLong(0) else -1L }
            if (remove) { if (uid > 0) db.streamStateDAO().deleteState(uid) }
            else {
                if (uid < 0) uid = db.streamDAO().insert(StreamEntity(serviceId = 0, url = url, title = "Synced resume: $id", streamType = StreamType.VIDEO_STREAM, duration = -1, uploader = ""))
                db.streamStateDAO().upsert(StreamStateEntity(uid, number(p, "positionMs")))
            }
        }
    }
    private fun pull() {
        var watermark: Long? = null
        repeat(10001) {
            val path = "/v1/changes?generation=${state.getString("generation")}&after=${number(state, "cursor")}&limit=100" + (watermark?.let { "&until=$it" } ?: "")
            val (status, r) = request(path); check(status == 200, if (status == 401) "unauthorized" else "pull_rejected")
            val cursor = number(r, "cursor"); val high = number(r, "watermark"); val epoch = number(r, "resumeEpoch")
            check(r.getString("serverGeneration") == state.getString("generation") && cursor >= number(state, "cursor") && cursor <= high && (watermark == null || watermark == high) && epoch >= number(state, "epoch"))
            val changes = r.getJSONArray("changes"); check(changes.length() <= 100)
            var last = number(state, "cursor")
            val records = mutableListOf<Pair<Long, JSONObject>>()
            for (change in list(changes)) {
                val seq = number(change, "sequence"); check(seq > last && seq <= cursor); last = seq
                if (change.getString("kind") == "reset" && change.isNull("mutation")) continue
                val m = change.getJSONObject("mutation"); check(change.getString("kind") == m.getString("kind"))
                val p = MediaSyncCrypto.open(keys, owner, m)
                records.add(seq to JSONObject().put("payload", p).put("operation", m.getString("operation")).put("epoch", number(m, "resumeEpoch")).put("revision", seq))
            }
            check(if (changes.length() > 0) cursor == last else cursor == high)
            atomic {
                capture() // Catch edits made while HTTP was in flight, before acknowledging remote revisions.
                if (epoch > number(state, "epoch")) {
                    val old = map("baseline")
                    for (k in old.keys().asSequence().toList()) if (old.getJSONObject(k).getString("kind") == "resume") project(JSONObject().put("payload", old.getJSONObject(k)).put("operation", "remove"))
                    state.put("pending", JSONArray(list(pending()).filter { it.getJSONObject("payload").getString("kind") != "resume" || number(it, "epoch") >= epoch }))
                    for (name in listOf("local", "remote")) for (k in map(name).keys().asSequence().toList()) if (map(name).getJSONObject(k).getJSONObject("payload").getString("kind") == "resume") { map(name).remove(k); map("conflicts").remove(k) }
                    state.put("epoch", epoch)
                }
                // Built after an epoch reset dropped old resume changes, so new checkpoints for those videos still apply.
                val waiting = list(pending()).map { keyOf(it) }.toHashSet()
                for ((seq, record) in records) {
                    val p = record.getJSONObject("payload")
                    // A send is not part of the library: only the one for this device is kept, to be offered.
                    if (p.getString("kind") == "send") { receiveSend(seq, record); continue }
                    val k = key(p)
                    if (p.getString("kind") == "resume" && number(record, "epoch") < epoch) continue
                    if ((map("remote").optJSONObject(k)?.optLong("revision", 0) ?: 0) >= seq) continue
                    map("remote").put(k, record)
                    if (k !in waiting) {
                        project(record); map("local").put(k, record)
                        if (p.getString("kind") == "history" && record.getString("operation") == "put") {
                            library.newerHistory(p)?.let { enqueue(it, "put", seq); waiting.add(k) }
                        }
                        // A search keeps its newest time: send this device's newer time back.
                        if (p.getString("kind") == "search" && record.getString("operation") == "put") {
                            lists.newerSearch(p)?.let { enqueue(it, "put", seq); waiting.add(k) }
                        }
                    }
                }
                state.put("baseline", snapshot()).put("cursor", cursor)
            }
            watermark = high; if (cursor == high) return
        }
        throw SyncFailure("page_limit")
    }
    /** Keeps the send addressed to this device (its inbox record), unless it was already answered. Inside the pull transaction. */
    private fun receiveSend(seq: Long, record: JSONObject) {
        val p = record.getJSONObject("payload")
        if (p.getString("id") != credential.getString("deviceId")) return
        if (seq <= state.optLong("sendAnswered", 0)) return
        if (record.getString("operation") == "remove") { if (state.optJSONObject("inbox")?.optLong("revision", 0) ?: Long.MAX_VALUE <= seq) { state.remove("inbox"); state.remove("inboxRevision") }; return }
        // inboxRevision is a plain value, so it is in the small head row that hasInbox reads.
        state.put("inbox", JSONObject().put("payload", p).put("revision", seq)).put("inboxRevision", seq)
    }
    /** The send waiting for this device and not yet answered ({payload, revision}), or null. */
    fun inbox(): JSONObject? = synchronized(LOCK) { reload(); state.optJSONObject("inbox")?.let { JSONObject(it.toString()) } }
    /**
     * The user answered the send (played it or chose Not now): it is not offered again, and its record is removed from
     * the service so other devices see the inbox empty. A removal that fails is tried again after the next sync; one
     * refused because a newer send arrived meanwhile leaves that newer one to be offered. Only the send that was shown
     * (its revision) is answered: if a newer one replaced it meanwhile, that one stays to be offered next.
     */
    fun answerSend(revision: Long): Boolean = synchronized(LOCK) {
        reload()
        val inbox = state.optJSONObject("inbox") ?: return false
        if (number(inbox, "revision") != revision) return false
        atomic { state.remove("inbox"); state.remove("inboxRevision"); state.put("sendAnswered", number(inbox, "revision")).put("sendRemoval", inbox) }
        removeAnsweredSend()
        true
    }
    private fun removeAnsweredSend() {
        val removal = state.optJSONObject("sendRemoval") ?: return
        val header = JSONObject().put("serverGeneration", state.getString("generation")).put("mutationId", UUID.randomUUID().toString())
            .put("operation", "remove").put("baseRevision", number(removal, "revision")).put("resumeEpoch", 0)
        val status = try { request("/v1/mutations", MediaSyncCrypto.seal(keys, owner, header, removal.getJSONObject("payload"))).first } catch (_: IOException) { return }
        if (status == 200 || status == 409) atomic { state.remove("sendRemoval") }
    }
    /** Manual sync (Sync now, conflict choices): the user acted, so a recorded needs-user error is cleared first. */
    fun sync(choice: String? = null): JSONObject = synchronized(LOCK) { reload(); if (state.has("needsUser")) atomic { state.remove("needsUser") }; syncLocked(choice) }
    /** Background sync: returns null when automatic sync is paused, blocked, has conflicts, needs the user, or the enrollment is gone. */
    fun syncIfAllowed(): JSONObject? = synchronized(LOCK) {
        if (db.mediaSyncStateDAO().read() == null) return null
        reload(); if (!autoSyncAllowed()) return null
        try { syncLocked(null) } catch (e: SyncFailure) { atomic { state.put("needsUser", e.code) }; throw e }
    }
    private fun syncLocked(choice: String?): JSONObject {
        check(!state.getBoolean("blocked"), "restored_service")
        check(choice == null || choice in listOf("keep-local", "use-remote"))
        checkAccount(); offlineCode = "offline"
        syncBase = JSONObject(map("remote").toString())
        try {
            atomic { capture() }; if (!flush()) return status().put("code", offlineCode)
            pull()
            if (choice != null) {
                atomic {
                    for (k in map("conflicts").keys().asSequence().toList()) {
                        val remote = map("remote").optJSONObject(k) ?: throw SyncFailure("pull_before_resolution")
                        check(number(remote, "revision") >= map("conflicts").getJSONObject(k).getLong("revision"), "pull_before_resolution")
                        val local = map("local").getJSONObject(k)
                        state.put("pending", JSONArray(list(pending()).filter { keyOf(it) != k })); map("conflicts").remove(k)
                        if (choice == "use-remote") {
                            project(remote); map("local").put(k, remote)
                            val p = remote.getJSONObject("payload")
                            if (p.getString("kind") == "history" && remote.getString("operation") == "put") {
                                library.newerHistory(p)?.let { enqueue(it, "put", number(remote, "revision")) }
                            }
                        }
                        else enqueue(local.getJSONObject("payload"), local.getString("operation"), number(remote, "revision"))
                    }; state.put("baseline", snapshot())
                }
                if (!flush()) return status().put("code", offlineCode)
            }
            if (choice == null && resolveResumeConflicts() > 0 && !flush()) return status().put("code", offlineCode)
            if (!flush()) return status().put("code", offlineCode)
            removeAnsweredSend()
            atomic { state.put("lastSyncComplete", true).put("lastSyncAt", System.currentTimeMillis()) }; return status()
        } catch (_: IOException) { return status().put("code", offlineCode) } finally {
            syncBase = null
            // Received hidden channels or blocked words apply to the next lists the app loads.
            if (lists.filtersChanged) try { org.schabi.newpipe.util.ServiceHelper.initServices(appContext) } catch (_: Exception) { }
        }
    }
    /**
     * Asks the service which account this device belongs to (shown in settings), at most every six hours once known.
     * A service that answers also understands personal lists, so they switch on with the library (#224). An older
     * service answers 404 and lists stay off until it is updated. Network errors leave everything as it was.
     */
    private fun checkAccount() {
        if (state.has("account") && state.optBoolean("listsEnabled") && System.currentTimeMillis() - state.optLong("accountCheckedAt", 0) in 0 until 21_600_000L) return
        val answer = try {
            val (status, r) = request("/v1/account")
            if (status == 404) null
            else {
                check(status == 200, if (status == 401) "unauthorized" else "invalid_response")
                val account = r.opt("account"); val device = r.opt("device")
                check((account == JSONObject.NULL || account is String) && (device == JSONObject.NULL || device is String), "invalid_response")
                JSONObject().put("account", account).put("device", device)
            }
        } catch (e: SyncFailure) { if (e.code == "unauthorized" || e.code == "restored_service") throw e; return }
        catch (_: IOException) { return } catch (_: JSONException) { return }
        atomic {
            if (answer != null) { state.put("account", answer); if (state.optBoolean("libraryEnabled")) state.put("listsEnabled", true) } else state.remove("account")
            state.put("accountCheckedAt", System.currentTimeMillis())
        }
    }
    /**
     * A resume conflict means two devices played the same video between syncs. The checkpoint made on
     * this device is re-sent on top of the newer remote revision (the device used last wins), so automatic
     * sync never stops for a playback position. Only conflicts whose remote revision has been pulled are
     * resolved; other kinds still wait for the user.
     */
    private fun resolveResumeConflicts(): Int {
        var resolved = 0
        atomic {
            var projected = false
            for (k in map("conflicts").keys().asSequence().toList()) {
                val local = map("local").optJSONObject(k) ?: continue
                if (!resolvesItself(local.getJSONObject("payload").getString("kind"))) continue
                val remote = map("remote").optJSONObject(k) ?: continue
                if (number(remote, "revision") < map("conflicts").getJSONObject(k).getLong("revision")) continue
                state.put("pending", JSONArray(list(pending()).filter { keyOf(it) != k })); map("conflicts").remove(k)
                // Personal lists (#224): the device that changed the entry last wins, except that a search keeps its newest time.
                if (MediaSyncListRules.useRemote(local.getJSONObject("payload"), local.getString("operation"), remote.getJSONObject("payload"), remote.getString("operation"))) {
                    project(remote); map("local").put(k, remote); projected = true
                } else enqueue(local.getJSONObject("payload"), local.getString("operation"), number(remote, "revision"))
                resolved += 1
            }
            if (projected) state.put("baseline", snapshot())
        }
        return resolved
    }
    private fun resolvesItself(kind: String) = kind == "resume" || kind in MediaSyncCrypto.listKinds
    /** Conflicts that need the user: resume and personal list conflicts resolve themselves during a sync. */
    private fun blockingConflicts() = map("conflicts").keys().asSequence().count { k ->
        !resolvesItself(map("local").optJSONObject(k)?.optJSONObject("payload")?.optString("kind") ?: "")
    }
    fun enableLibrary(): JSONObject = synchronized(LOCK) { reload(); atomic { state.put("libraryEnabled", true) }; status() }
    fun enableProfiles(): JSONObject = synchronized(LOCK) { reload(); atomic { state.put("profilesEnabled", true) }; status() }
    /** Automatic sync is on unless the user paused it (default for new and existing enrollments). */
    fun setAutoSync(on: Boolean): JSONObject = synchronized(LOCK) { reload(); atomic { state.put("autoSync", on); state.remove("needsUser") }; status() }
    fun autoSyncAllowed() = MediaSyncAutoPolicy.shouldRun(state.optBoolean("autoSync", true), state.getBoolean("blocked"), blockingConflicts()) && !state.has("needsUser")
    fun status(): JSONObject = JSONObject().put("enabled", true).put("autoSync", state.optBoolean("autoSync", true)).put("lastSyncAt", state.optLong("lastSyncAt", 0)).put("libraryEnabled", state.optBoolean("libraryEnabled")).put("profilesEnabled", state.optBoolean("profilesEnabled")).put("pending", pending().length()).put("conflicts", map("conflicts").length())
        .put("listsEnabled", state.optBoolean("listsEnabled")).put("account", state.optJSONObject("account")?.opt("account") ?: JSONObject.NULL).put("deviceName", state.optJSONObject("account")?.opt("device") ?: JSONObject.NULL)
        .put("code", if (state.getBoolean("blocked")) "restored_service" else if (map("conflicts").length() > 0) "conflict" else if (state.has("needsUser")) state.getString("needsUser") else if (pending().length() > 0) "pending" else if (state.optBoolean("lastSyncComplete")) "synced" else "ready")
    companion object {
        /** Changes waiting to be sent (the service accepts 50,000 records per account). */
        const val OUTBOX = 20_000
        /** Only the most recently watched videos (history and saved positions) are offered; one already shared stays shared. */
        const val HISTORY_WINDOW = 2_000
        /**
         * Android reads a database row through a 2 MB window, so a large sync state is saved in parts: row 1 keeps the
         * small settings (read by savedAuto) and the part count, rows from 1000 the text. No schema change.
         */
        private const val PART = 200_000
        private const val FIRST_PART = 1000
        /** Header and parts are read in one transaction, so a sync saving meanwhile cannot mix two versions. */
        fun readState(db: AppDatabase): String? = db.runInTransaction(java.util.concurrent.Callable<String?> {
            val head = db.mediaSyncStateDAO().read() ?: return@Callable null
            val parts = try { JSONObject(head).optInt("parts", 0) } catch (_: JSONException) { 0 }
            if (parts == 0) return@Callable head
            val body = db.mediaSyncStateDAO().parts(FIRST_PART); check(body.size == parts, "client_state_mismatch")
            body.joinToString("")
        })
        private fun writeState(db: AppDatabase, state: JSONObject) {
            val body = state.toString(); val dao = db.mediaSyncStateDAO()
            dao.clearParts(FIRST_PART)
            if (body.length <= PART) { dao.write(MediaSyncState(body = body)); return }
            val chunks = body.chunked(PART)
            chunks.forEachIndexed { i, chunk -> dao.write(MediaSyncState(id = FIRST_PART + i, body = chunk)) }
            val head = JSONObject().put("parts", chunks.size)
            for (k in state.keys()) { val v = state.get(k); if (v !is JSONObject && v !is JSONArray) head.put(k, v) }
            dao.write(MediaSyncState(body = head.toString()))
        }
        /** Changes waiting in the outbox, for the library importer's limit. */
        fun pendingCount(db: AppDatabase): Int = readState(db)?.let { JSONObject(it).optJSONArray("pending")?.length() } ?: 0
        /** One sync at a time per process, whichever client instance (settings or the background worker) runs it. */
        private val LOCK = Any()
        /** Run settings or worker work that must not interleave with a sync (disconnect, enrollment checks). */
        fun <T> exclusive(block: () -> T): T = synchronized(LOCK) { block() }
        /** The saved automatic-sync switch and last sync time, for results that have no client state (errors) and for scheduling. */
        fun savedAuto(db: AppDatabase): Pair<Boolean, Long> {
            val saved = db.mediaSyncStateDAO().read() ?: return true to 0L
            val body = JSONObject(saved); return body.optBoolean("autoSync", true) to body.optLong("lastSyncAt", 0)
        }
        /**
         * Whether the service holds changes this device has not read yet: one small request (the change feed after the
         * saved cursor, at most one change), reading only the small head of the saved state. Used every few seconds
         * while the app is in front, so a video sent here (Send to) arrives quickly. False when unsure or offline.
         */
        /** Whether a send waits for this device, read from the small head of the saved state only. */
        fun hasInbox(db: AppDatabase): Boolean = try { db.mediaSyncStateDAO().read()?.let { JSONObject(it).has("inboxRevision") } ?: false } catch (_: JSONException) { false }
        fun hasNews(db: AppDatabase, config: JSONObject): Boolean {
            val head = JSONObject(db.mediaSyncStateDAO().read() ?: return false)
            if (head.optBoolean("blocked") || !head.optBoolean("autoSync", true) || head.has("needsUser")) return false
            val c = MediaSyncCrypto.validateConfig(config); val credential = c.getJSONObject("credential")
            if (head.optString("deviceId") != credential.getString("deviceId")) return false
            val builder = Request.Builder().url(c.getString("endpoint").trimEnd('/') + "/v1/changes?generation=${head.getString("generation")}&after=${head.optLong("cursor", 0)}&limit=1")
                .header("Authorization", "Bearer ${credential.getString("deviceId")}.${credential.getString("token")}").header("x-dd-sync-version", "1").header("x-dd-sync-sends", "1")
            if (head.optBoolean("libraryEnabled")) builder.header("x-dd-sync-library", "2")
            if (head.optBoolean("profilesEnabled")) builder.header("x-dd-sync-profiles", "1")
            if (head.optBoolean("listsEnabled")) builder.header("x-dd-sync-lists", "1")
            return try {
                http.newCall(builder.build()).execute().use { response ->
                    if (response.code != 200) return false
                    val body = response.body?.string() ?: return false
                    if (body.length > 65536) return false
                    val r = JSONObject(body)
                    r.getJSONArray("changes").length() > 0 || r.optLong("watermark", 0) > head.optLong("cursor", 0)
                }
            } catch (_: Exception) { false }
        }
        private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).callTimeout(10, TimeUnit.SECONDS).build()
    }
}
