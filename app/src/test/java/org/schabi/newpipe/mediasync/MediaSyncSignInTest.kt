package org.schabi.newpipe.mediasync

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.Normalizer
import java.util.UUID

/** Same vector as drivedeck-platform services/accounts/fixtures/sign-in-vector.json (#242, #246). */
class MediaSyncSignInTest {
    private val vector = JSONObject(javaClass.classLoader!!.getResource("media-sync-sign-in-vector.json")!!.readText())
    private fun b(v: String) = MediaSyncConnect.decode(v, 0, 4096)
    private fun e(v: ByteArray) = MediaSyncConnect.encode(v)
    /** The vector writes nonces in hex. */
    private fun hex(v: String) = ByteArray(v.length / 2) { v.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun failure(block: () -> Unit): String? = try { block(); null } catch (x: SyncFailure) { x.code }

    @Test fun vectorDerivesWrapsAndSealsExactlyLikeThePlatform() {
        val password = vector.getString("password")
        assertEquals(vector.getString("passwordNfcHex"), Normalizer.normalize(password, Normalizer.Form.NFC).toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) })
        val s = MediaSyncSignIn.secrets(vector.getString("username"), password)
        assertEquals(vector.getString("masterKey"), e(s.master)); assertEquals(vector.getString("authenticator"), s.authenticator)
        val userId = vector.getString("userId"); val accountKey = b(vector.getString("accountKey"))
        assertEquals(vector.getString("wrappedAccountKey"), MediaSyncSignIn.wrapAccountKey(s.master, userId, accountKey, hex(vector.getString("nonce"))))
        assertEquals(vector.getString("accountKey"), e(MediaSyncSignIn.unwrapAccountKey(s.master, userId, vector.getString("wrappedAccountKey"))))
        val v = vector.getJSONObject("services").getJSONObject("media-sync")
        assertEquals(v.getString("vaultKey"), e(MediaSyncSignIn.vaultKey(accountKey)))
        val keys = JSONObject(v.getString("plaintext"))
        assertEquals(v.getString("vault"), MediaSyncSignIn.sealVault(accountKey, v.getString("ownerId"), keys, hex(v.getString("nonce"))))
        val opened = MediaSyncSignIn.openVault(accountKey, v.getString("ownerId"), v.getString("vault"))
        assertEquals(keys.getString("encryptionKey"), opened.getString("encryptionKey")); assertEquals(keys.getString("routingKey"), opened.getString("routingKey"))
        // The wrong user, owner or key never opens anything.
        assertEquals("account_key_unreadable", failure { MediaSyncSignIn.unwrapAccountKey(s.master, UUID.randomUUID().toString(), vector.getString("wrappedAccountKey")) })
        assertEquals("vault_unreadable", failure { MediaSyncSignIn.openVault(accountKey, UUID.randomUUID().toString(), v.getString("vault")) })
        assertEquals("vault_unreadable", failure { MediaSyncSignIn.openVault(MediaSyncCrypto.bytes(32), v.getString("ownerId"), v.getString("vault")) })
    }

    @Test fun createAccountLinkGoesToTheSiteOnTheSyncServiceHost() {
        assertEquals("https://deathstar.example.ts.net/register", MediaSyncSignIn.registerUrl("https://deathstar.example.ts.net:8443/"))
        assertEquals("verified_transport_required", failure { MediaSyncSignIn.registerUrl("http://192.168.1.10:8443") })
        assertEquals("invalid_username", failure { MediaSyncSignIn.validUsername("x") })
    }

    /** A small stand-in for the platform's /v1/sign-in, /v1/account-key and /v1/vault (#246), answered by an interceptor. */
    private class Fake(val password: String = "sam long password", val legacy: Boolean = false, val mustChange: Boolean = false, val hasRecords: Boolean = false, var keyFingerprint: String? = null, val beforeVaultPut: (Fake) -> Pair<Int, JSONObject>? = { null }) {
        val userId = UUID.randomUUID().toString(); val ownerId = UUID.randomUUID().toString()
        var wrappedAccountKey: String? = null; var vault: JSONObject? = null
        val devices = mutableListOf<String>(); val deviceIds = mutableListOf<String>(); val signedOut = mutableListOf<String>(); val bodies = mutableListOf<String>()
        private val authenticator = MediaSyncSignIn.secrets("sam", password).authenticator
        private fun info() = JSONObject().put("protocol", 1)
            .put("account", JSONObject().put("id", userId).put("scheme", if (legacy) "legacy" else "prehash").put("mustChangePassword", mustChange).put("wrappedAccountKey", wrappedAccountKey ?: JSONObject.NULL))
            .put("keyFingerprint", keyFingerprint ?: JSONObject.NULL).put("vault", vault ?: JSONObject.NULL).put("hasRecords", hasRecords)
        private fun answer(method: String, path: String, auth: String?, body: JSONObject?): Pair<Int, JSONObject> {
            if (path == "/v1/sign-in") {
                assertEquals(setOf("protocol", "username", "authenticator", "label"), body!!.keys().asSequence().toSet())
                if (legacy) return 409 to JSONObject().put("code", "legacy_password")
                if (body.getString("authenticator") != authenticator) return 401 to JSONObject().put("code", "invalid_credentials")
                devices += body.getString("label")
                val credential = JSONObject().put("protocol", 1).put("ownerId", ownerId).put("deviceId", UUID.randomUUID().toString())
                    .put("token", MediaSyncConnect.encode(MediaSyncCrypto.bytes(32))).put("serverGeneration", UUID.randomUUID().toString())
                deviceIds += credential.getString("deviceId")
                return 200 to info().put("credential", credential)
            }
            if (auth == null || !auth.matches(Regex("Bearer [0-9a-f-]{36}\\.[A-Za-z0-9_-]{43}"))) return 401 to JSONObject().put("code", "unauthorized")
            if (path == "/v1/account-key" && method == "PUT") {
                if (wrappedAccountKey != null) return 409 to JSONObject().put("code", "account_key_exists")
                wrappedAccountKey = body!!.getString("wrappedAccountKey"); return 200 to info()
            }
            if (path == "/v1/vault" && method == "GET") return 200 to info()
            if (path == "/v1/device" && method == "DELETE") { signedOut += auth.substring(7, 43); return 200 to JSONObject().put("protocol", 1).put("result", "signed_out") }
            if (path == "/v1/vault" && method == "PUT") {
                beforeVaultPut(this)?.let { return it }
                val replaces = if (body!!.isNull("replaces")) null else body.getString("replaces")
                if (vault?.getString("wrapped") != replaces) return 409 to JSONObject().put("code", "vault_changed")
                val next = body.getJSONObject("vault")
                if (keyFingerprint != null && keyFingerprint != next.getString("fingerprint")) return 409 to JSONObject().put("code", "library_key_mismatch")
                keyFingerprint = next.getString("fingerprint"); vault = next; return 200 to info()
            }
            return 404 to JSONObject().put("code", "not_found")
        }
        val http: OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val raw = request.body?.let { Buffer().also { b -> it.writeTo(b) }.readUtf8() }
            if (raw != null) bodies += raw
            val (status, value) = if (request.header("x-dd-sync-version") != "1") 409 to JSONObject().put("code", "unsupported_protocol")
                else answer(request.method, request.url.encodedPath, request.header("Authorization"), raw?.let { JSONObject(it) })
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("fake")
                .body(value.toString().toResponseBody("application/json".toMediaType())).build()
        }.build()
    }
    private val address = "http://127.0.0.1:8789"

    @Test fun firstPhoneMakesTheAccountKeyAndLibraryKeysAndTheNextOpensThemWithThePasswordAlone() {
        val fake = Fake()
        val first = MediaSyncSignIn.signIn("$address/", "Sam ", "sam long password", "Phone", fake.http)
        assertEquals(MediaSyncCrypto.SCHEMA, first.getString("schema")); assertEquals("$address/", first.getString("endpoint"))
        assertEquals(fake.ownerId, first.getJSONObject("credential").getString("ownerId"))
        // Only the authenticator ever left: no request carries the password.
        assertTrue(fake.bodies.none { it.contains("sam long password") })
        assertNotNull(fake.wrappedAccountKey); assertNotNull(fake.vault)
        assertEquals(fake.keyFingerprint, MediaSyncSignIn.keyFingerprint(first.getJSONObject("keys")))
        val second = MediaSyncSignIn.signIn(address, "sam", "sam long password", "Tablet", fake.http)
        assertEquals(first.getJSONObject("keys").toString(), second.getJSONObject("keys").toString())
        assertEquals(listOf("Phone", "Tablet"), fake.devices); assertEquals(emptyList<String>(), fake.signedOut)
        assertEquals("invalid_credentials", failure { MediaSyncSignIn.signIn(address, "sam", "not the password", "X", fake.http) })
    }

    @Test fun signInExplainsWhatToDoForAnOldAccountATemporaryPasswordOrALibraryFromBefore() {
        assertEquals("legacy_password", failure { MediaSyncSignIn.signIn(address, "sam", "sam long password", "Phone", Fake(legacy = true).http) })
        assertEquals("password_change_required", failure { MediaSyncSignIn.signIn(address, "sam", "sam long password", "Phone", Fake(mustChange = true).http) })
        val old = Fake(hasRecords = true, keyFingerprint = "ab".repeat(32))
        assertEquals("library_needs_unlock", failure { MediaSyncSignIn.signIn(address, "sam", "sam long password", "Phone", old.http) })
        assertNull("nothing is stored for a library this phone cannot open", old.vault)
        assertEquals("invalid_service_address", failure { MediaSyncSignIn.signIn("sync.example.test", "sam", "sam long password", "Phone", old.http) })
    }

    @Test fun aSignInThatFailsAfterTheDeviceWasMadeSignsThatDeviceOut() {
        val dropped = Fake(beforeVaultPut = { 503 to JSONObject().put("code", "unavailable") })
        assertEquals("unavailable", failure { MediaSyncSignIn.signIn(address, "sam", "sam long password", "Phone", dropped.http) })
        assertEquals(dropped.deviceIds, dropped.signedOut)
        val temporary = Fake(mustChange = true)
        assertEquals("password_change_required", failure { MediaSyncSignIn.signIn(address, "sam", "sam long password", "Phone", temporary.http) })
        assertEquals(temporary.deviceIds, temporary.signedOut)
    }

    @Test fun twoPhonesSigningInToANewLibraryAtOnceEndUpWithTheSameKeys() {
        var winner: JSONObject? = null
        // Just before this phone stores its vault, another one with the same account key stores its own.
        val fake = Fake(beforeVaultPut = { f ->
            if (winner == null) {
                val accountKey = MediaSyncSignIn.unwrapAccountKey(MediaSyncSignIn.secrets("sam", f.password).master, f.userId, f.wrappedAccountKey!!)
                val keys = JSONObject().put("encryptionKey", e(MediaSyncCrypto.bytes(32))).put("routingKey", e(MediaSyncCrypto.bytes(32)))
                f.vault = JSONObject().put("v", 1).put("fingerprint", MediaSyncSignIn.keyFingerprint(keys)).put("wrapped", MediaSyncSignIn.sealVault(accountKey, f.ownerId, keys))
                f.keyFingerprint = f.vault!!.getString("fingerprint"); winner = keys
            }
            null
        })
        val config = MediaSyncSignIn.signIn(address, "sam", "sam long password", "Phone", fake.http)
        for (k in listOf("encryptionKey", "routingKey")) assertEquals(winner!!.getString(k), config.getJSONObject("keys").getString(k))
        assertEquals(emptyList<String>(), fake.signedOut)
    }
}
