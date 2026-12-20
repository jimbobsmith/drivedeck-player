package org.schabi.newpipe.error

import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.preference.PreferenceManager
import org.schabi.newpipe.R
import org.schabi.newpipe.drivedeck.ProtonBlockPolicy
import org.schabi.newpipe.drivedeck.ProtonQuickSwitch
import org.schabi.newpipe.drivedeck.YoutubeIdentityLog
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.ktx.animate
import org.schabi.newpipe.util.InfoCache

class ErrorPanelHelper(rootView: View, private val listener: ActionListener) {
    fun interface ActionListener {
        fun onAction(action: ErrorAction)
    }

    private val panel: View = rootView.findViewById(R.id.error_panel)
    private val message: TextView = panel.findViewById(R.id.error_message_view)
    private val serviceInfo: TextView = panel.findViewById(R.id.error_message_service_info_view)
    private val explanation: TextView = panel.findViewById(R.id.error_message_service_explanation_view)
    private val buttons = listOf<Button>(
        panel.findViewById(R.id.error_action_button),
        panel.findViewById(R.id.error_retry_button),
        panel.findViewById(R.id.error_report_button)
    )
    private val retry = Runnable { listener.onAction(ErrorAction.Retry) }
    private var automaticRetryUsed = false
    private var dispatchingAutomaticRetry = false
    private val automaticRetry = Runnable {
        dispatchingAutomaticRetry = true
        try {
            retry.run()
        } finally {
            dispatchingAutomaticRetry = false
        }
    }

    // DD: the request a Proton switch is offered for, and a counter so an answer that arrives
    // after the panel moved on (hidden, shown again, disposed) is dropped.
    private var protonRequest: String? = null
    private var protonGeneration = 0

    fun scheduleAutomaticRetry(error: ErrorPresentation): Boolean {
        if (error.retryPolicy != RetryPolicy.AUTOMATIC || automaticRetryUsed) return false
        automaticRetryUsed = panel.postDelayed(automaticRetry, 1_000)
        return automaticRetryUsed
    }

    // On TV the list under the panel otherwise traps D-pad focus inside its bounds.
    private val itemsList: View? = rootView.findViewById(R.id.items_list)
    private val listWasFocusable = itemsList?.isFocusable ?: false

    fun show(error: ErrorPresentation, requestFocus: Boolean) {
        protonGeneration++
        protonRequest = null
        val context = panel.context
        message.text = error.getMessage(context)
        serviceInfo.isVisible = error.explanation != null && error.serviceName != null
        if (serviceInfo.isVisible) {
            serviceInfo.text = context.getString(R.string.service_provides_reason, error.serviceName)
        }
        explanation.text = error.explanation
        explanation.isVisible = error.explanation != null
        showActions(actionsOf(error), requestFocus)
    }

    /**
     * DD: shows [info] like [show], and when YouTube's bot check blocked this address and the
     * Proton app on this device can be asked, offers (or, in automatic mode, starts) a switch to
     * another favorite server followed by a retry.
     */
    fun show(info: ErrorInfo, requestFocus: Boolean) {
        val error = info.presentation
        show(error, requestFocus)
        if (!error.protonBlock) return
        if (info.serviceName == ServiceList.YouTube.serviceInfo.name) {
            YoutubeIdentityLog.block(ProtonBlockPolicy.Block.IP_BLOCK, info.request)
        }
        val context = panel.context
        val mode = ProtonBlockPolicy.Mode.of(
            PreferenceManager.getDefaultSharedPreferences(context)
                .getString(context.getString(R.string.drivedeck_proton_switch_key), null)
        )
        if (mode == ProtonBlockPolicy.Mode.OFF ||
            ProtonQuickSwitch.status(context) !is ProtonQuickSwitch.Status.Ready
        ) {
            return
        }
        protonRequest = info.request
        showActions(listOf(ErrorAction.ProtonSwitch) + actionsOf(error), requestFocus)
        val budget = ProtonQuickSwitch.automaticBudget
        if (mode == ProtonBlockPolicy.Mode.AUTOMATIC &&
            (ProtonQuickSwitch.isSwitching() || budget.allows(info.request))
        ) {
            startProtonSwitch(info.request, automatic = true)
        }
    }

    private fun actionsOf(error: ErrorPresentation): List<ErrorAction> {
        val context = panel.context
        val reportAll = PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(context.getString(R.string.report_all_panel_errors_key), false)
        return if (reportAll && !error.reportable) error.actions + ErrorAction.Report else error.actions
    }

    private fun startProtonSwitch(request: String, automatic: Boolean) {
        if (automatic && !ProtonQuickSwitch.isSwitching()) {
            ProtonQuickSwitch.automaticBudget.record(request)
        }
        val generation = ++protonGeneration
        val context = panel.context
        // Only the status while it runs: nothing else can be done until it answers.
        showActions(emptyList(), false)
        explanation.setText(R.string.drivedeck_proton_switch_switching)
        explanation.isVisible = true
        ProtonQuickSwitch.requestSwitch(context, automatic) { result ->
            if (generation != protonGeneration) return@requestSwitch
            when (result) {
                is ProtonQuickSwitch.Result.Switched -> {
                    explanation.setText(R.string.drivedeck_proton_switch_continuing)
                    // Resolved stream URLs belong to the old address.
                    InfoCache.getInstance().clearCache()
                    retry.run()
                }
                else -> {
                    explanation.text = when (result) {
                        is ProtonQuickSwitch.Result.Failed -> context.getString(
                            R.string.drivedeck_proton_switch_failed,
                            result.message.ifBlank { context.getString(R.string.drivedeck_proton_switch_no_reason) },
                        )
                        ProtonQuickSwitch.Result.NoAnswer ->
                            context.getString(R.string.drivedeck_proton_switch_no_answer)
                        else -> context.getString(R.string.drivedeck_proton_switch_status_missing)
                    }
                    protonRequest = request
                    showActions(listOf(ErrorAction.ProtonSwitch, ErrorAction.Retry), true)
                }
            }
        }
    }

    fun showTextError(text: String) {
        protonGeneration++
        protonRequest = null
        message.text = text
        serviceInfo.isVisible = false
        explanation.isVisible = false
        showActions(emptyList(), false)
    }

    private fun showActions(actions: List<ErrorAction>, requestFocus: Boolean) {
        panel.removeCallbacks(automaticRetry)
        panel.removeCallbacks(retry)
        buttons.forEachIndexed { index, button ->
            val action = actions.getOrNull(index)
            button.isVisible = action != null
            if (action == null) {
                button.setOnClickListener(null)
            } else {
                button.setText(action.label)
                button.setOnClickListener {
                    if (action == ErrorAction.Retry) {
                        automaticRetryUsed = false
                        panel.removeCallbacks(retry)
                        panel.postDelayed(retry, 300)
                    } else if (action == ErrorAction.ProtonSwitch) {
                        protonRequest?.let { startProtonSwitch(it, automatic = false) }
                    } else {
                        listener.onAction(action)
                    }
                }
            }
        }
        itemsList?.isFocusable = actions.isEmpty() && listWasFocusable
        panel.animate(true, 300)
        // An offscreen tab must not steal focus from the current fragment.
        if (requestFocus && actions.isNotEmpty()) buttons.first().requestFocus()
    }

    fun hide() {
        // Starting the automatic retry also hides the panel, but isn't a new request.
        if (!dispatchingAutomaticRetry) automaticRetryUsed = false
        dispose()
        panel.animate(false, 150)
    }

    fun isVisible(): Boolean = panel.isVisible

    fun dispose() {
        protonGeneration++
        protonRequest = null
        panel.removeCallbacks(automaticRetry)
        panel.removeCallbacks(retry)
        buttons.forEach { it.setOnClickListener(null) }
        itemsList?.isFocusable = listWasFocusable
    }
}
