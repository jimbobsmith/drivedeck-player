package org.schabi.newpipe.drivedeck

import android.content.Context
import android.util.Log
import androidx.preference.PreferenceManager
import org.schabi.newpipe.R
import org.schabi.newpipe.error.ChallengeCookies
import org.schabi.newpipe.util.InfoCache
import org.schabi.newpipe.youtube.LocalDomPoTokenProvider

/**
 * Forgets the anonymous YouTube identity built up on the old address once a Proton Quick switch
 * has a new one, so YouTube cannot link the new address to the old one.
 *
 * What is forgotten:
 * - the global PO token minter, which is bound to the visitor data YouTube handed out to the old
 *   address (a new one fetches fresh visitor data from YouTube's home page on first use);
 * - the cookies from solving a CAPTCHA or other challenge on the old address (sent with every
 *   request to that site);
 * - resolved stream info, whose URLs belong to the old address.
 *
 * What is never touched: the YouTube sign-in (cookies and its PO token), restricted mode,
 * subscriptions, history, playlists and every other setting. A signed-in user stays signed in;
 * the account is the identity then, and a reset could only log them out.
 *
 * DD PipePipe keeps no other YouTube identity: requests carry only explicit cookies (no cookie
 * jar), the extractor holds no visitor id between requests, and the WebView runtime that mints
 * tokens has network loads blocked and DOM storage off.
 */
object YoutubeIdentityReset {
    private const val TAG = "YoutubeIdentityReset"

    /** The slice of the app this reset acts on, so the rules can be tested on the JVM. */
    interface Hooks {
        /** Remove the CAPTCHA cookie from the saved settings and the running downloader. */
        fun clearCaptchaCookie()

        /** Drop resolved stream info and other state tied to the old address. */
        fun dropResolvedStreams()

        /** Discard the PO token minter and start one from a fresh visitor id. */
        fun restartAttestation()
    }

    /**
     * Reset with [hooks]. Each step runs even when an earlier one fails; [onError] hears about
     * the failure (the log, in the app).
     *
     * @return the names of the steps that failed, for the YouTube identity history
     */
    fun reset(hooks: Hooks, onError: (Exception) -> Unit = { Log.w(TAG, "a step of the YouTube identity reset failed", it) }): List<String> {
        val failed = mutableListOf<String>()
        listOf<Pair<String, () -> Unit>>(
            "captcha-cookie" to hooks::clearCaptchaCookie,
            "stream-cache" to hooks::dropResolvedStreams,
            "po-token-minter" to hooks::restartAttestation,
        ).forEach { (name, step) ->
            try {
                step()
            } catch (e: Exception) {
                failed.add(name)
                onError(e)
            }
        }
        return failed
    }

    /** The reset for the running app. */
    fun resetAfterAddressChange(context: Context) {
        val app = context.applicationContext
        val failed = reset(object : Hooks {
            override fun clearCaptchaCookie() {
                PreferenceManager.getDefaultSharedPreferences(app).edit()
                    .remove(app.getString(R.string.recaptcha_cookies_key))
                    .apply()
                // Since upstream v5.6.0 solved challenges are kept per domain in ChallengeCookies,
                // not as one recaptcha cookie in the downloader. They are all anonymous and tied
                // to the old address; the YouTube sign-in is kept elsewhere and stays.
                ChallengeCookies.clear()
            }

            override fun dropResolvedStreams() = InfoCache.getInstance().clearCache()

            override fun restartAttestation() = LocalDomPoTokenProvider.resetForNewAddress()
        })
        YoutubeIdentityLog.reset(failed)
    }
}
