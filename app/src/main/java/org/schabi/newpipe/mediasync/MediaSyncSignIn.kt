package org.schabi.newpipe.mediasync

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.text.Normalizer
import java.util.concurrent.TimeUnit
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Sign in with the DriveDeck account: one password, never sent (drivedeck-platform #242, #246;
 * docs/accounts/SIGN_IN.md there). The password becomes an authenticator (the only value sent)
 * and an account key on this phone; the library keys come from the account's vault, which only
 * that key opens. Must match services/accounts/web/sign-in.mjs; the shared vector in the unit
 * tests pins it. Plain JVM code (own PBKDF2 over UTF-8 bytes, own base64url) so the vector runs
 * as a local unit test and does not depend on how a provider turns a char[] into bytes.
 */
object MediaSyncSignIn {
    const val ITERATIONS = 600000
    private const val SALT = "drivedeck.account.v1/"
    private const val AUTH = "drivedeck.account.v1/auth"
    private const val WRAP = "drivedeck.account.v1/account-key-wrap"
    private const val ACCOUNT_KEY_AAD = "drivedeck.account.v1/account-key/"
    private const val SERVICE = "media-sync"
    private val usernamePattern = Regex("[a-z0-9][a-z0-9._-]{2,63}")
    class Secrets(val master: ByteArray, val authenticator: String)
    private fun fail(code: String): Nothing = throw SyncFailure(code)

    private fun mac(key: ByteArray) = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
    /** RFC 8018 PBKDF2-HMAC-SHA256, one 32-byte block. */
    fun pbkdf2(password: ByteArray, salt: ByteArray, iterations: Int): ByteArray {
        val m = mac(password)
        var u = m.doFinal(salt + byteArrayOf(0, 0, 0, 1)); val out = u.copyOf()
        for (i in 2..iterations) { u = m.doFinal(u); for (j in out.indices) out[j] = (out[j].toInt() xor u[j].toInt()).toByte() }
        return out
    }
    /** RFC 5869 HKDF-SHA-256, empty salt, 32 bytes. */
    fun hkdf(key: ByteArray, info: String): ByteArray = mac(mac(ByteArray(32)).doFinal(key)).doFinal(info.toByteArray(UTF_8) + byteArrayOf(1))

    fun validUsername(name: String): String = name.takeIf { usernamePattern.matches(it) } ?: fail("invalid_username")
    fun secrets(username: String, password: String): Secrets {
        validUsername(username); if (password.isEmpty()) fail("invalid_password")
        val master = pbkdf2(Normalizer.normalize(password, Normalizer.Form.NFC).toByteArray(UTF_8), (SALT + username).toByteArray(UTF_8), ITERATIONS)
        return Secrets(master, MediaSyncConnect.encode(hkdf(master, AUTH)))
    }
    fun seal(key: ByteArray, plain: ByteArray, aad: String, nonce: ByteArray = MediaSyncCrypto.bytes(12)): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce)); cipher.updateAAD(aad.toByteArray(UTF_8))
        return MediaSyncConnect.encode(nonce + cipher.doFinal(plain))
    }
    fun unseal(key: ByteArray, value: String, aad: String, code: String): ByteArray {
        val bytes = try { MediaSyncConnect.decode(value, 12 + 16 + 1, 4096) } catch (_: SyncFailure) { fail(code) }
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, bytes.copyOfRange(0, 12))); cipher.updateAAD(aad.toByteArray(UTF_8))
            cipher.doFinal(bytes, 12, bytes.size - 12)
        } catch (_: AEADBadTagException) { fail(code) }
    }
    fun wrapAccountKey(master: ByteArray, userId: String, accountKey: ByteArray, nonce: ByteArray = MediaSyncCrypto.bytes(12)) =
        seal(hkdf(master, WRAP), accountKey, ACCOUNT_KEY_AAD + userId, nonce)
    fun unwrapAccountKey(master: ByteArray, userId: String, wrapped: String): ByteArray =
        unseal(hkdf(master, WRAP), wrapped, ACCOUNT_KEY_AAD + userId, "account_key_unreadable").takeIf { it.size == 32 } ?: fail("account_key_unreadable")
    fun vaultKey(accountKey: ByteArray) = hkdf(accountKey, "drivedeck.$SERVICE.v1/vault")
    private fun vaultAad(ownerId: String) = "drivedeck.$SERVICE.v1/vault/$ownerId"
    /** Same bytes as JSON.stringify({encryptionKey, routingKey}) on the page and desktop. */
    fun sealVault(accountKey: ByteArray, ownerId: String, keys: JSONObject, nonce: ByteArray = MediaSyncCrypto.bytes(12)) =
        seal(vaultKey(accountKey), "{\"encryptionKey\":\"${keys.getString("encryptionKey")}\",\"routingKey\":\"${keys.getString("routingKey")}\"}".toByteArray(UTF_8), vaultAad(ownerId), nonce)
    fun openVault(accountKey: ByteArray, ownerId: String, wrapped: String): JSONObject {
        val text = String(unseal(vaultKey(accountKey), wrapped, vaultAad(ownerId), "vault_unreadable"), UTF_8)
        val keys = try { JSONObject(text) } catch (_: Exception) { fail("vault_unreadable") }
        if (keys.keys().asSequence().toSet() != setOf("encryptionKey", "routingKey") || keys.opt("encryptionKey") !is String || keys.opt("routingKey") !is String) fail("vault_unreadable")
        return keys
    }
    /** The library key fingerprint the service binds: SHA-256 over both raw keys, hex. */
    fun keyFingerprint(keys: JSONObject): String {
        val raw = try { MediaSyncConnect.decode(keys.getString("encryptionKey"), 32, 32) + MediaSyncConnect.decode(keys.getString("routingKey"), 32, 32) } catch (_: SyncFailure) { fail("vault_unreadable") }
        return MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") { "%02x".format(it) }
    }

    private fun JSONObject.text(key: String): String? = if (isNull(key)) null else opt(key) as? String
    private fun request(http: OkHttpClient, origin: String, method: String, path: String, data: JSONObject? = null, token: String? = null): JSONObject {
        val builder = Request.Builder().url(origin + path).header("x-dd-sync-version", "1")
        if (token != null) builder.header("Authorization", "Bearer $token")
        builder.method(method, data?.toString()?.toRequestBody("application/json".toMediaType()))
        val (status, value) = try {
            http.newCall(builder.build()).execute().use { response ->
                if (response.code in 300..399) fail("redirect_rejected")
                // Read at most one byte past the limit, so an oversized body is refused without buffering it all.
                val source = response.body?.source() ?: fail("invalid_response")
                if (source.request(16385)) fail("invalid_response")
                response.code to (try { JSONObject(String(source.buffer.readByteArray(), UTF_8)) } catch (_: Exception) { fail("invalid_response") })
            }
        } catch (_: IOException) { fail("offline") }
        if (status != 200) fail(value.text("code")?.takeIf { it.matches(Regex("[a-z_]{1,64}")) } ?: "sign_in_failed")
        return value
    }

    /**
     * Signs this phone in with the account and returns the same config an enrollment file holds
     * (MediaSyncSecrets.save runs the full validateConfig before anything is stored). The first
     * device makes the account key; an empty library gets its keys here. A library from before
     * password unlock must be unlocked once on the sync page first.
     */
    fun signIn(address: String, username: String, password: String, label: String, http: OkHttpClient = client): JSONObject {
        val origin = MediaSyncConnect.serviceOrigin(address); val name = MediaSyncConnect.validLabel(label)
        val user = validUsername(username.trim().lowercase())
        val secrets = secrets(user, password)
        try {
            val answer = request(http, origin, "POST", "/v1/sign-in", JSONObject().put("protocol", 1).put("username", user).put("authenticator", secrets.authenticator).put("label", name))
            val credential = answer.optJSONObject("credential") ?: fail("invalid_response")
            val valid = try {
                credential.keys().asSequence().toSet() == setOf("protocol", "ownerId", "deviceId", "token", "serverGeneration") && credential.opt("protocol") == 1 &&
                    listOf("ownerId", "deviceId", "serverGeneration").all { MediaSyncCrypto.uuid(credential.opt(it)) } && MediaSyncConnect.decode(credential.getString("token"), 32, 32).size == 32
            } catch (_: Exception) { false }
            if (!valid) fail("invalid_response")
            val ownerId = credential.getString("ownerId"); val token = "${credential.getString("deviceId")}.${credential.getString("token")}"
            val keys = try { libraryKeys(http, origin, token, secrets.master, ownerId, answer) } catch (e: Exception) {
                // The device exists but cannot sync: sign it out, so a failed attempt leaves no working credential.
                try { request(http, origin, "DELETE", "/v1/device", token = token) } catch (_: Exception) { }
                throw e
            }
            return JSONObject().put("schema", MediaSyncCrypto.SCHEMA).put("endpoint", "$origin/").put("credential", credential).put("keys", keys)
        } finally { secrets.master.fill(0) }
    }

    /** The account key, then the library keys from the vault (or new ones for an empty library). */
    private fun libraryKeys(http: OkHttpClient, origin: String, token: String, master: ByteArray, ownerId: String, answer: JSONObject): JSONObject {
        var info = answer
        var account = info.optJSONObject("account") ?: fail("invalid_response")
        if (account.optBoolean("mustChangePassword")) fail("password_change_required")
        val userId = account.text("id") ?: fail("invalid_response")
        val wrapped = account.text("wrappedAccountKey")
        val accountKey = if (wrapped != null) unwrapAccountKey(master, userId, wrapped) else {
            val made = MediaSyncCrypto.bytes(32)
            try {
                info = request(http, origin, "PUT", "/v1/account-key", JSONObject().put("protocol", 1).put("wrappedAccountKey", wrapAccountKey(master, userId, made)), token)
                made
            } catch (e: SyncFailure) {
                // Another device made it at the same moment: use that one.
                if (e.code != "account_key_exists") throw e
                info = request(http, origin, "GET", "/v1/vault", token = token)
                account = info.optJSONObject("account") ?: fail("invalid_response")
                unwrapAccountKey(master, account.text("id") ?: fail("invalid_response"), account.text("wrappedAccountKey") ?: fail("invalid_response"))
            }
        }
        try {
            fun vaultOf(value: JSONObject) = if (value.isNull("vault")) null else value.optJSONObject("vault")
            fun open(vault: JSONObject) = openVault(accountKey, ownerId, vault.text("wrapped") ?: fail("vault_unreadable"))
                .also { if (keyFingerprint(it) != vault.text("fingerprint")) fail("vault_unreadable") }
            val vault = vaultOf(info)
            if (vault != null) return open(vault)
            if (info.text("keyFingerprint") != null || info.optBoolean("hasRecords")) fail("library_needs_unlock")
            // A new, empty library: its keys are made here and stored sealed before anything syncs.
            val keys = JSONObject().put("encryptionKey", MediaSyncConnect.encode(MediaSyncCrypto.bytes(32))).put("routingKey", MediaSyncConnect.encode(MediaSyncCrypto.bytes(32)))
            val sealed = JSONObject().put("v", 1).put("fingerprint", keyFingerprint(keys)).put("wrapped", sealVault(accountKey, ownerId, keys))
            return try {
                request(http, origin, "PUT", "/v1/vault", JSONObject().put("protocol", 1).put("vault", sealed).put("replaces", JSONObject.NULL), token); keys
            } catch (e: SyncFailure) {
                // Another device stored its vault first: use that one.
                if (e.code != "vault_changed") throw e
                open(vaultOf(request(http, origin, "GET", "/v1/vault", token = token)) ?: throw e)
            }
        } finally { accountKey.fill(0) }
    }

    /** Where to create an account: the DriveDeck site on the same host as the sync service. */
    fun registerUrl(address: String): String {
        val u = URI(MediaSyncConnect.serviceOrigin(address))
        return "${u.scheme}://${u.host}/register"
    }
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(5, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).callTimeout(15, TimeUnit.SECONDS).build()
}
