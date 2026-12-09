package org.schabi.newpipe.settings

import android.os.Bundle
import android.text.format.DateUtils
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import org.schabi.newpipe.R
import org.schabi.newpipe.drivedeck.YoutubeIdentityHistory
import org.schabi.newpipe.drivedeck.YoutubeIdentityHistory.Event
import org.schabi.newpipe.drivedeck.YoutubeIdentityHistory.Verdict
import org.schabi.newpipe.drivedeck.YoutubeIdentityLog

/**
 * DD: Settings → Player → YouTube identity history. Status first (where the device is now and
 * how that address has done), then one row per address with a verdict, then the events, then
 * Clear history (only when there is history). Every row is focusable so a TV remote can scroll
 * through all of it.
 */
class YoutubeIdentityHistoryFragment : BasePreferenceFragment() {
    private val refresh: () -> Unit = { if (isAdded) build() }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceScreen = preferenceManager.createPreferenceScreen(requireContext()).apply {
            setTitle(R.string.drivedeck_identity_history_title)
        }
        build()
    }

    override fun onStart() {
        super.onStart()
        YoutubeIdentityLog.addListener(refresh)
        build()
    }

    override fun onStop() {
        YoutubeIdentityLog.removeListener(refresh)
        super.onStop()
    }

    private fun row(title: CharSequence, summary: CharSequence? = null) = Preference(requireContext()).apply {
        this.title = title
        this.summary = summary
        isSingleLineTitle = false
        isIconSpaceReserved = false
        // Selectable so the D-pad can reach (and scroll to) every row; a click does nothing.
        isSelectable = true
        isPersistent = false
    }

    private fun build() {
        val screen = preferenceScreen ?: return
        screen.removeAll()
        val history = YoutubeIdentityLog.history()
        val events = history?.events().orEmpty()
        val addresses = history?.addresses().orEmpty()
        val current = history?.current ?: YoutubeIdentityHistory.Current()
        val now = System.currentTimeMillis()

        // 1. Status.
        if (events.isEmpty() && current.server.isEmpty() && current.ip.isEmpty()) {
            screen.addPreference(row(getString(R.string.drivedeck_identity_history_empty)))
        } else {
            val parts = mutableListOf<String>()
            current.since?.let {
                parts.add(getString(R.string.drivedeck_identity_history_since_switch, YoutubeIdentityHistory.formatDuration(now - it)))
            }
            val mine = addresses.firstOrNull { if (current.ip.isNotEmpty()) it.ip == current.ip else current.server.isNotEmpty() && it.key == "server:${current.server}" }
            if (mine != null) {
                parts.add(
                    if (mine.blocks > 0) {
                        getString(R.string.drivedeck_identity_history_current_blocked, mine.plays, mine.blocks, verdictText(mine.verdict))
                    } else {
                        getString(R.string.drivedeck_identity_history_current_clean, mine.plays)
                    },
                )
            }
            screen.addPreference(
                row(getString(R.string.drivedeck_identity_history_now, where(current.server, current.ip)), parts.joinToString(" ")),
            )
        }

        // 2. Addresses.
        if (addresses.isNotEmpty()) {
            val category = PreferenceCategory(requireContext()).apply {
                setTitle(R.string.drivedeck_identity_history_addresses)
                isIconSpaceReserved = false
            }
            screen.addPreference(category)
            addresses.forEach { item ->
                category.addPreference(
                    row(
                        "${VERDICT_MARKS.getValue(item.verdict)} ${verdictText(item.verdict)} · ${where(item.servers.joinToString(", "), item.ip)}",
                        getString(
                            R.string.drivedeck_identity_history_address_summary,
                            item.plays,
                            item.blocks,
                            item.worked?.let { "$it%" } ?: DASH,
                            YoutubeIdentityHistory.formatDuration(item.medianTimeToBlockMs).ifEmpty { DASH },
                            item.lastBlockAt?.let(::time) ?: DASH,
                        ),
                    ),
                )
            }
        }

        // 3. Events.
        if (events.isNotEmpty()) {
            val category = PreferenceCategory(requireContext()).apply {
                setTitle(R.string.drivedeck_identity_history_events)
                isIconSpaceReserved = false
            }
            screen.addPreference(category)
            events.take(EVENTS_SHOWN).forEach { event ->
                category.addPreference(row("${EVENT_MARKS[event.type] ?: ""} ${time(event.at)}", describe(event)))
            }
            if (events.size > EVENTS_SHOWN) {
                category.addPreference(row(getString(R.string.drivedeck_identity_history_more, events.size - EVENTS_SHOWN)))
            }

            // 4. The one action, only when there is something to clear.
            screen.addPreference(
                row(
                    getString(R.string.drivedeck_identity_history_clear),
                    getString(R.string.drivedeck_identity_history_clear_summary, events.size),
                ).apply {
                    setOnPreferenceClickListener {
                        AlertDialog.Builder(requireContext())
                            .setMessage(R.string.drivedeck_identity_history_clear_question)
                            .setNegativeButton(R.string.cancel, null)
                            .setPositiveButton(R.string.drivedeck_identity_history_clear) { _, _ -> YoutubeIdentityLog.clear() }
                            .show()
                        true
                    }
                },
            )
        }
    }

    private fun time(at: Long): String = DateUtils.formatDateTime(
        requireContext(),
        at,
        DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_NUMERIC_DATE,
    )

    private fun where(server: String, ip: String): String =
        listOf(server, ip).filter(String::isNotEmpty).joinToString(" · ")
            .ifEmpty { getString(R.string.drivedeck_identity_history_unknown_address) }

    private fun verdictText(verdict: Verdict) = getString(
        when (verdict) {
            Verdict.GOOD -> R.string.drivedeck_identity_history_verdict_good
            Verdict.BLOCKED -> R.string.drivedeck_identity_history_verdict_blocked
            Verdict.MIXED -> R.string.drivedeck_identity_history_verdict_mixed
            Verdict.NEW -> R.string.drivedeck_identity_history_verdict_new
        },
    )

    private fun describe(event: Event): String {
        val after = event.sinceSwitchMs?.let {
            " " + getString(R.string.drivedeck_identity_history_after_switch, YoutubeIdentityHistory.formatDuration(it))
        }.orEmpty()
        val visitor = event.visitor.takeIf(String::isNotEmpty)
            ?.let { " " + getString(R.string.drivedeck_identity_history_visitor, it) }.orEmpty()
        val video = event.videoId.ifEmpty { DASH }
        return when (event.type) {
            YoutubeIdentityHistory.BLOCK -> getString(
                R.string.drivedeck_identity_history_event_block,
                video,
                when (event.kind) {
                    "ip-block" -> getString(R.string.drivedeck_identity_history_kind_bot_check)
                    "rate-limit" -> getString(R.string.drivedeck_identity_history_kind_rate_limit)
                    "stream-403" -> getString(R.string.drivedeck_identity_history_kind_stream_403)
                    else -> event.kind
                },
                where(event.server, event.ip),
            ) + after + visitor
            YoutubeIdentityHistory.PLAY ->
                getString(R.string.drivedeck_identity_history_event_play, video, where(event.server, event.ip)) + after + visitor
            YoutubeIdentityHistory.SWITCH -> {
                val how = getString(if (event.automatic) R.string.drivedeck_identity_history_automatic else R.string.drivedeck_identity_history_by_hand)
                when (event.result) {
                    YoutubeIdentityHistory.SWITCHED -> getString(
                        R.string.drivedeck_identity_history_event_switched,
                        where(event.fromServer, event.fromIp),
                        event.server.ifEmpty { getString(R.string.drivedeck_identity_history_new_server) },
                        how,
                        YoutubeIdentityHistory.formatDuration(event.ms).ifEmpty { DASH },
                    )
                    "failed" -> getString(
                        R.string.drivedeck_identity_history_event_switch_failed,
                        how,
                        event.message.ifEmpty { getString(R.string.drivedeck_proton_switch_no_reason) },
                    )
                    "no-answer" -> getString(R.string.drivedeck_identity_history_event_switch_no_answer, how)
                    else -> getString(R.string.drivedeck_identity_history_event_switch_other, how, event.result)
                }
            }
            YoutubeIdentityHistory.RESET -> getString(R.string.drivedeck_identity_history_event_reset) +
                event.failed.takeIf { it.isNotEmpty() }
                    ?.let { " " + getString(R.string.drivedeck_identity_history_reset_failed, it.joinToString(", ")) }.orEmpty()
            YoutubeIdentityHistory.TOKEN -> when (event.action) {
                "ready" -> getString(R.string.drivedeck_identity_history_event_token_ready, event.message)
                "rejected" -> getString(R.string.drivedeck_identity_history_event_token_rejected)
                "dropped" -> getString(R.string.drivedeck_identity_history_event_token_dropped)
                "expired" -> getString(R.string.drivedeck_identity_history_event_token_expired)
                else -> getString(R.string.drivedeck_identity_history_event_token_failed, event.message.ifEmpty { DASH })
            } + after + visitor
            else -> event.type
        }
    }

    companion object {
        private const val EVENTS_SHOWN = 100
        private const val DASH = "–"
        private val VERDICT_MARKS = mapOf(Verdict.GOOD to "✓", Verdict.MIXED to "▲", Verdict.BLOCKED to "✕", Verdict.NEW to "○")
        private val EVENT_MARKS = mapOf(
            YoutubeIdentityHistory.BLOCK to "✕",
            YoutubeIdentityHistory.SWITCH to "⇄",
            YoutubeIdentityHistory.RESET to "↺",
            YoutubeIdentityHistory.PLAY to "▶︎",
            YoutubeIdentityHistory.TOKEN to "◆",
        )
    }
}
