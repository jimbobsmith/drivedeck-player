package org.schabi.newpipe.settings

import android.os.Bundle
import android.os.Build
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import org.json.JSONObject
import org.schabi.newpipe.NewPipeDatabase
import org.schabi.newpipe.R
import org.schabi.newpipe.mediasync.MediaSyncAuto
import org.schabi.newpipe.mediasync.MediaSyncClient
import org.schabi.newpipe.mediasync.MediaSyncConnect
import org.schabi.newpipe.mediasync.MediaSyncEnrollmentInput
import org.schabi.newpipe.mediasync.MediaSyncCrypto
import org.schabi.newpipe.mediasync.MediaSyncSecrets
import org.schabi.newpipe.mediasync.MediaSyncSignIn
import org.schabi.newpipe.util.external_communication.ShareUtils
import java.util.concurrent.Executors

/** Sign-in, Sync now and Pause/Resume of automatic sync (see MediaSyncAuto). Sync never starts playback. */
class MediaSyncSettingsFragment : BasePreferenceFragment() {
    private var busy = false
    private var autoOn = true
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val field = EditText(requireContext()).apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD; isSaveEnabled = false; maxLines = 1; hint = getString(R.string.media_sync_passphrase) }
            AlertDialog.Builder(requireContext()).setTitle(R.string.media_sync_import).setMessage(R.string.media_sync_import_summary).setView(field)
                .setNegativeButton(R.string.cancel, null).setPositiveButton(R.string.media_sync_import) { _, _ ->
                    val passphrase = field.text.toString(); field.text.clear()
                    perform {
                        val text = requireContext().contentResolver.openInputStream(uri)?.use { input ->
                            String(MediaSyncEnrollmentInput.read(input), Charsets.UTF_8)
                        } ?: throw IllegalStateException()
                        val config = MediaSyncCrypto.unprotect(JSONObject(text), passphrase)
                        val secrets = MediaSyncSecrets(requireContext()); MediaSyncCrypto.check(!secrets.exists(), "disconnect_before_enrollment")
                        val db = NewPipeDatabase.getInstance(requireContext()); MediaSyncCrypto.check(db.mediaSyncStateDAO().read() == null, "disconnect_before_enrollment")
                        secrets.save(config); MediaSyncClient(db, config, requireContext()).status().also { MediaSyncAuto.install(requireContext()) }
                    }
                }.show()
        }
    }
    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResourceRegistry()
        findPreference<Preference>("media_sync_account")!!.setOnPreferenceClickListener {
            if (!busy) showAccountSignIn(); true
        }
        findPreference<Preference>("media_sync_register")!!.setOnPreferenceClickListener {
            if (!busy) showRegister(); true
        }
        findPreference<Preference>("media_sync_connect")!!.setOnPreferenceClickListener {
            if (!busy) showConnect(); true
        }
        findPreference<Preference>("media_sync_import")!!.setOnPreferenceClickListener {
            if (!busy) picker.launch(arrayOf("application/json", "text/plain", "application/octet-stream")); true
        }
        findPreference<Preference>("media_sync_auto")!!.setOnPreferenceClickListener {
            if (!busy) perform {
                val db = NewPipeDatabase.getInstance(requireContext())
                val result = MediaSyncClient(db, MediaSyncSecrets(requireContext()).load(), requireContext()).setAutoSync(!autoOn)
                if (result.optBoolean("autoSync")) MediaSyncAuto.install(requireContext()) else MediaSyncAuto.cancel(requireContext())
                result
            }
            true
        }
        for (action in listOf("sync", "keep-local", "use-remote", "disconnect", "library", "profiles")) {
            findPreference<Preference>("media_sync_$action")!!.setOnPreferenceClickListener {
                val run = {
                    perform {
                        val db = NewPipeDatabase.getInstance(requireContext()); val secrets = MediaSyncSecrets(requireContext())
                        if (action == "disconnect") { MediaSyncAuto.cancel(requireContext()); MediaSyncClient.exclusive { db.runInTransaction { db.mediaSyncStateDAO().clear() }; secrets.delete() }; JSONObject().put("enabled", false).put("code", "disconnected") }
                        else if (action == "library") MediaSyncClient(db, secrets.load(), requireContext()).enableLibrary()
                        else if (action == "profiles") MediaSyncClient(db, secrets.load(), requireContext()).enableProfiles()
                        else MediaSyncClient(db, secrets.load(), requireContext()).sync(if (action == "sync") null else action).also { if (it.optString("code") != "offline") { try { org.schabi.newpipe.mediasync.MediaSyncHydrator.run(db) } catch (_: Exception) { }; org.schabi.newpipe.mediasync.MediaSyncSends.offer(requireContext()) } }
                    }
                }
                if (action == "sync") run()
                else AlertDialog.Builder(requireContext()).setMessage(when(action) { "library" -> R.string.media_sync_library_confirm; "profiles" -> R.string.media_sync_profiles_confirm; else -> R.string.media_sync_confirm }).setNegativeButton(R.string.cancel, null).setPositiveButton(android.R.string.ok) { _, _ -> run() }.show()
                true
            }
        }
        perform {
            val secrets = MediaSyncSecrets(requireContext())
            if (secrets.exists()) MediaSyncClient(NewPipeDatabase.getInstance(requireContext()), secrets.load(), requireContext()).status()
            else if (NewPipeDatabase.getInstance(requireContext()).mediaSyncStateDAO().read() != null) JSONObject().put("enabled", true).put("code", "failed")
            else JSONObject().put("enabled", false).put("code", "disconnected")
        }
    }
    private fun field(hint: Int, type: Int, value: String = "") = EditText(requireContext()).apply { inputType = type; isSaveEnabled = false; maxLines = 1; setHint(hint); setText(value) }
    private fun form(vararg fields: EditText): LinearLayout {
        val padding = (20 * resources.displayMetrics.density).toInt()
        return LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL; setPadding(padding, padding / 2, padding, 0); fields.forEach { addView(it) } }
    }
    /** Saves a new sign-in and turns on everything the account syncs; the same consent as a code. */
    private fun enroll(config: () -> JSONObject): JSONObject {
        val secrets = MediaSyncSecrets(requireContext()); MediaSyncCrypto.check(!secrets.exists(), "disconnect_before_enrollment")
        val db = NewPipeDatabase.getInstance(requireContext()); MediaSyncCrypto.check(db.mediaSyncStateDAO().read() == null, "disconnect_before_enrollment")
        val value = config()
        secrets.save(value)
        val client = MediaSyncClient(db, value, requireContext()); client.enableLibrary(); client.enableProfiles()
        return client.status().also { MediaSyncAuto.install(requireContext()) }
    }
    /** Username and password; the password is turned into keys on this phone and never sent (MediaSyncSignIn). */
    private fun showAccountSignIn() {
        val address = field(R.string.media_sync_address, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val username = field(R.string.media_sync_username, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        val password = field(R.string.media_sync_password, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val label = field(R.string.media_sync_device_name, InputType.TYPE_CLASS_TEXT, getString(R.string.media_sync_device_default))
        AlertDialog.Builder(requireContext()).setTitle(R.string.media_sync_account).setMessage(R.string.media_sync_account_summary).setView(form(address, username, password, label))
            .setNegativeButton(R.string.cancel, null).setPositiveButton(R.string.media_sync_sign_in) { _, _ ->
                val input = listOf(address.text.toString(), username.text.toString(), password.text.toString(), label.text.toString()); password.text.clear()
                perform { enroll { MediaSyncSignIn.signIn(input[0], input[1], input[2], input[3]) } }
            }.show()
    }
    /** Accounts are made on the DriveDeck site of the same server, then used here. */
    private fun showRegister() {
        val address = field(R.string.media_sync_address, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        AlertDialog.Builder(requireContext()).setTitle(R.string.media_sync_register).setMessage(R.string.media_sync_register_summary).setView(form(address))
            .setNegativeButton(R.string.cancel, null).setPositiveButton(R.string.media_sync_register_open) { _, _ ->
                try { ShareUtils.openUrlInBrowser(requireContext(), MediaSyncSignIn.registerUrl(address.text.toString())) }
                catch (_: org.schabi.newpipe.mediasync.SyncFailure) { findPreference<Preference>("media_sync_status")!!.setSummary(R.string.media_sync_address_invalid) }
            }.show()
    }
    private fun showConnect() {
        val context = requireContext()
        val address = field(R.string.media_sync_address, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val code = field(R.string.media_sync_code, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        val label = field(R.string.media_sync_device_name, InputType.TYPE_CLASS_TEXT, getString(R.string.media_sync_device_default))
        AlertDialog.Builder(context).setTitle(R.string.media_sync_connect).setMessage(R.string.media_sync_connect_summary).setView(form(address, code, label))
            .setNegativeButton(R.string.cancel, null).setPositiveButton(R.string.media_sync_sign_in) { _, _ ->
                val input = Triple(address.text.toString(), code.text.toString(), label.text.toString()); code.text.clear()
                // Signing in with a code is the consent to sync everything the portal manages; no further switches.
                perform { enroll { MediaSyncConnect.connect(input.first, input.second, input.third) } }
            }.show()
    }
    private fun perform(operation: () -> JSONObject) {
        if (busy) return
        if (Build.VERSION.SDK_INT < 26) { findPreference<Preference>("media_sync_status")!!.setSummary(R.string.media_sync_requires_android); return }
        busy = true; for (key in listOf("account", "register", "connect", "import", "sync", "auto", "keep-local", "use-remote", "disconnect", "library", "profiles")) findPreference<Preference>("media_sync_$key")!!.isEnabled = false
        val application = requireActivity().application
        executor.execute {
            val result = try { operation() } catch (e: Exception) { JSONObject().put("enabled", MediaSyncSecrets(application).exists()).put("code", if (e is org.schabi.newpipe.mediasync.SyncFailure && e.code in listOf("invalid_credentials", "account_locked", "legacy_password", "password_change_required", "library_needs_unlock", "vault_unreadable", "account_key_unreadable", "invalid_username", "invalid_password", "invalid_connect_code", "invalid_code", "invalid_service_address", "verified_transport_required", "invalid_device_label", "rate_limited", "device_quota", "offline", "restored_service", "library_upgrade_required", "profiles_upgrade_required", "profile_not_portable", "playlist_not_portable", "invalid_playlist_name", "lists_upgrade_required", "unsupported_lists_version", "outbox_full", "record_quota")) e.code else "failed").also { r ->
                // Keep the saved automatic-sync switch and last sync time so a failed action does not change the controls.
                try { val (auto, last) = MediaSyncClient.savedAuto(NewPipeDatabase.getInstance(application)); r.put("autoSync", auto).put("lastSyncAt", last) } catch (_: Exception) { }
            } }
            activity?.runOnUiThread {
                if (!isAdded) return@runOnUiThread
                busy = false
                val enabled = result.optBoolean("enabled")
                val text = when (result.optString("code")) {
                    "disconnected" -> R.string.media_sync_disconnected
                    "ready" -> R.string.media_sync_ready
                    "synced" -> R.string.media_sync_synced
                    "offline" -> R.string.media_sync_offline
                    "pending" -> R.string.media_sync_pending
                    "conflict" -> R.string.media_sync_conflict
                    "library_upgrade_required" -> R.string.media_sync_library_upgrade
                    "profiles_upgrade_required" -> R.string.media_sync_profiles_upgrade
                    "lists_upgrade_required", "unsupported_lists_version" -> R.string.media_sync_lists_upgrade
                    "sync_rate_limited" -> R.string.media_sync_rate_limited
                    "outbox_full" -> R.string.media_sync_outbox_full
                    "record_quota" -> R.string.media_sync_record_quota
                    "profile_not_portable" -> R.string.media_sync_profiles_limit
                    "playlist_not_portable", "invalid_playlist_name" -> R.string.media_sync_library_limit
                    "restored_service" -> R.string.media_sync_restored
                    "invalid_credentials", "account_key_unreadable", "invalid_password" -> R.string.media_sync_wrong_password
                    "account_locked" -> R.string.media_sync_account_locked
                    "legacy_password" -> R.string.media_sync_sign_in_on_site_first
                    "password_change_required" -> R.string.media_sync_choose_password_first
                    "library_needs_unlock", "vault_unreadable" -> R.string.media_sync_unlock_on_portal_first
                    "invalid_username" -> R.string.media_sync_username_invalid
                    "invalid_connect_code" -> R.string.media_sync_code_rejected
                    "invalid_code" -> R.string.media_sync_code_invalid
                    "invalid_service_address", "verified_transport_required" -> R.string.media_sync_address_invalid
                    "invalid_device_label" -> R.string.media_sync_device_name_invalid
                    "rate_limited" -> R.string.media_sync_too_many_attempts
                    "device_quota" -> R.string.media_sync_device_quota
                    else -> R.string.media_sync_failed
                }
                autoOn = result.optBoolean("autoSync", true)
                val last = result.optLong("lastSyncAt", 0)
                val summary = StringBuilder(getString(text))
                if (enabled) {
                    // Which platform account this device belongs to, as the service reports it.
                    val account = result.optString("account").takeIf { !result.isNull("account") && it.isNotEmpty() }
                    val device = result.optString("deviceName").takeIf { !result.isNull("deviceName") && it.isNotEmpty() }
                    if (account != null) summary.append(' ').append(if (device != null) getString(R.string.media_sync_signed_in_device, account, device) else getString(R.string.media_sync_signed_in, account))
                    if (result.optBoolean("libraryEnabled")) summary.append(' ').append(getString(if (result.optBoolean("listsEnabled")) R.string.media_sync_lists_on else R.string.media_sync_lists_waiting))
                    if (last > 0) summary.append(' ').append(getString(R.string.media_sync_last_synced, java.text.DateFormat.getDateTimeInstance().format(java.util.Date(last))))
                    summary.append(' ').append(getString(if (autoOn) R.string.media_sync_auto_on else R.string.media_sync_auto_off))
                }
                findPreference<Preference>("media_sync_status")!!.summary = summary.toString()
                findPreference<Preference>("media_sync_auto")!!.apply { setTitle(if (autoOn) R.string.media_sync_pause_auto else R.string.media_sync_resume_auto); isEnabled = enabled }
                findPreference<Preference>("media_sync_import")!!.isEnabled = !enabled
                findPreference<Preference>("media_sync_connect")!!.isEnabled = !enabled
                findPreference<Preference>("media_sync_account")!!.isEnabled = !enabled
                findPreference<Preference>("media_sync_register")!!.isEnabled = !enabled
                findPreference<Preference>("media_sync_library")!!.isEnabled = enabled && !result.optBoolean("libraryEnabled")
                findPreference<Preference>("media_sync_profiles")!!.isEnabled = enabled && !result.optBoolean("profilesEnabled")
                findPreference<Preference>("media_sync_sync")!!.isEnabled = enabled
                findPreference<Preference>("media_sync_disconnect")!!.isEnabled = enabled
                for (key in listOf("keep-local", "use-remote")) findPreference<Preference>("media_sync_$key")!!.isEnabled = enabled && result.optInt("conflicts") > 0
            }
        }
    }
    companion object { private val executor = Executors.newSingleThreadExecutor() }
}
