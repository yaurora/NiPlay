package com.shilapi.ntda3widi

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Bench-test Activity for stock NTDA3 Wi-Fi Direct (Wi-Di): prepares STA+P2P via HSAE/Framework,
 * exposes Autonomous GO and P2P Peer Discovery/Connect controls, and surfaces 4-layer verification
 * (radio/P2P, control-plane group + F46 warning, kernel IPv4/ARP neighbors, HTTP probe hits).
 */
class WidiTestActivity : Activity() {
    private lateinit var controller: StockWidiController

    private lateinit var phaseText: TextView
    private lateinit var errorBanner: TextView
    private lateinit var channelAutoButton: Button
    private lateinit var channel24Button: Button
    private lateinit var channel5Button: Button
    private lateinit var startGoButton: Button
    private lateinit var discoverButton: Button
    private lateinit var refreshButton: Button
    private lateinit var stopButton: Button
    private lateinit var resetPersistentButton: Button

    private lateinit var radioBody: TextView
    private lateinit var groupBody: TextView
    private lateinit var peersContainer: LinearLayout
    private lateinit var peersEmptyText: TextView
    private lateinit var probeBody: TextView
    private lateinit var logsBody: TextView

    private var renderedPeersKey: List<String>? = null

    private val stateListener: (WidiUiState) -> Unit = { state ->
        renderState(state)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controller = StockWidiController(this)
        setContentView(buildContentView())
    }

    override fun onStart() {
        super.onStart()
        controller.addListener(stateListener)
    }

    override fun onStop() {
        controller.removeListener(stateListener)
        super.onStop()
    }

    override fun onDestroy() {
        controller.close()
        super.onDestroy()
    }

    private fun buildContentView(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(COLOR_BG)
            isFillViewport = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(16)
            setPadding(pad, pad, pad, pad)
        }

        root.addView(
            TextView(this).apply {
                text = getString(R.string.widi_app_name)
                setTextColor(COLOR_TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                setTypeface(Typeface.DEFAULT_BOLD)
            },
        )
        root.addView(
            TextView(this).apply {
                text = getString(R.string.widi_subtitle)
                setTextColor(COLOR_TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(0, dp(2), 0, dp(8))
            },
        )

        phaseText = TextView(this).apply {
            setTextColor(COLOR_ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(Typeface.MONOSPACE)
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(phaseText)

        errorBanner = TextView(this).apply {
            setTextColor(COLOR_ERROR_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = cardBackground(COLOR_ERROR_BG, COLOR_ERROR_BORDER)
            val p = dp(10)
            setPadding(p, p, p, p)
            visibility = View.GONE
        }
        root.addView(errorBanner, verticalMarginParams(bottomDp = 10))

        root.addView(
            TextView(this).apply {
                text = getString(R.string.widi_channel_label)
                setTextColor(COLOR_TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, 0, 0, dp(4))
            },
        )

        channelAutoButton = actionButton(getString(R.string.widi_channel_auto)) {
            controller.setSelectedChannel(0)
        }
        channel24Button = actionButton(getString(R.string.widi_channel_24g)) {
            controller.setSelectedChannel(6)
        }
        channel5Button = actionButton(getString(R.string.widi_channel_5g)) {
            controller.setSelectedChannel(36)
        }
        root.addView(
            buttonRow(channelAutoButton, channel24Button, channel5Button),
            verticalMarginParams(bottomDp = 8),
        )

        startGoButton = actionButton(getString(R.string.widi_btn_start_go)) {
            controller.startAutonomousGo(selectedChannelFromUi())
        }
        discoverButton = actionButton(getString(R.string.widi_btn_discover)) {
            controller.startPeerDiscovery()
        }
        root.addView(
            buttonRow(startGoButton, discoverButton),
            verticalMarginParams(bottomDp = 8),
        )

        refreshButton = actionButton(getString(R.string.widi_btn_refresh)) {
            controller.refreshNow()
        }
        stopButton = actionButton(getString(R.string.widi_btn_stop)) {
            controller.stopAll(deletePersistent = false)
        }
        resetPersistentButton = actionButton(getString(R.string.widi_btn_reset_persistent)) {
            controller.stopAll(deletePersistent = true)
        }
        root.addView(
            buttonRow(refreshButton, stopButton, resetPersistentButton),
            verticalMarginParams(bottomDp = 12),
        )

        radioBody = monospaceBody()
        root.addView(createCard(getString(R.string.widi_card_radio_title), radioBody))

        val f46Banner = TextView(this).apply {
            text = getString(R.string.widi_f46_notice)
            setTextColor(COLOR_WARN_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            background = cardBackground(COLOR_WARN_BG, COLOR_WARN_BORDER)
            val p = dp(8)
            setPadding(p, p, p, p)
        }
        groupBody = monospaceBody()
        root.addView(createCard(getString(R.string.widi_card_group_title), f46Banner, groupBody))

        peersEmptyText = monospaceBody()
        peersContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(createCard(getString(R.string.widi_card_peers_title), peersEmptyText, peersContainer))

        probeBody = monospaceBody()
        root.addView(createCard(getString(R.string.widi_card_probe_title), probeBody))

        logsBody = monospaceBody().apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        }
        root.addView(createCard(getString(R.string.widi_card_logs_title), logsBody))

        scroll.addView(root)
        return scroll
    }

    private fun selectedChannelFromUi(): Int {
        return (channelAutoButton.tag as? Int) ?: 0
    }

    private fun renderState(state: WidiUiState) {
        channelAutoButton.tag = state.selectedChannel
        updateChannelStyles(state.selectedChannel)

        val idle = state.phase == WidiActionPhase.IDLE
        startGoButton.isEnabled = idle
        discoverButton.isEnabled = idle
        resetPersistentButton.isEnabled = idle
        stopButton.isEnabled = true
        refreshButton.isEnabled = true

        phaseText.text = "Phase: ${state.phase} | Selected: ch=${state.selectedChannel}"

        if (state.lastError.isNullOrBlank()) {
            errorBanner.visibility = View.GONE
        } else {
            errorBanner.visibility = View.VISIBLE
            errorBanner.text = state.lastError
        }

        radioBody.text = buildString {
            appendLine("Radio Prepared: ${state.radioReady} (driver=${state.radioDriverName})")
            appendLine("Radio Detail  : ${state.radioDetail}")
            appendLine("P2P Enabled   : ${state.p2pEnabled ?: "unknown"}")
            appendLine("Discovery On  : ${state.discoveryActive ?: "unknown"}")
            appendLine("Persistent Grp: ${state.persistentGroupCount ?: "unknown"}")
            append("This Device   : ${state.thisDeviceName.ifBlank { "<unknown>" }} " +
                "[${state.thisDeviceAddress.ifBlank { "<no addr>" }}] (${state.thisDeviceStatus})")
        }

        val g = state.group
        groupBody.text = buildString {
            appendLine("NetworkInfo   : connected=${state.networkConnected ?: "unknown"} (${state.networkDetail})")
            if (g == null) {
                append("Active Group  : none")
            } else {
                appendLine("Group Formed  : ${g.groupFormed} | isGO=${g.isGroupOwner} | netId=${g.networkId}")
                appendLine("GO SSID       : ${g.networkName.ifBlank { "<empty>" }}")
                appendLine("GO Passphrase : ${g.passphrase.ifBlank { "<empty>" }}")
                appendLine("Interface     : ${g.interfaceName.ifBlank { "<empty>" }} | GO IP=${g.groupOwnerAddress.ifBlank { "<none>" }}")
                appendLine("Live IPv4s    : ${g.liveIpv4Addresses.joinToString(", ").ifBlank { "<none assigned>" }}")
                appendLine("Clients (${g.clients.size})   : " +
                    g.clients.joinToString("; ") { "${it.deviceName}[${it.deviceAddress}](${it.statusLabel})" }.ifBlank { "none" })
                append("ARP (${g.arpNeighbors.size})       : " +
                    g.arpNeighbors.joinToString("; ") { "${it.ipAddress}->${it.macAddress}(${it.flags})" }.ifBlank { "none" })
            }
        }

        renderPeers(state.peers)

        probeBody.text = buildString {
            appendLine("Probe URL     : ${state.probeUrl ?: "<not listening>"}")
            appendLine("Hits Count    : ${state.probeHits}")
            append("Last Event    : ${state.lastProbeSummary}")
        }

        logsBody.text = if (state.logs.isEmpty()) {
            "<no events yet>"
        } else {
            state.logs.asReversed().joinToString("\n")
        }
    }

    private fun renderPeers(peers: List<WidiPeerSummary>) {
        if (peers.isEmpty()) {
            peersEmptyText.visibility = View.VISIBLE
            peersEmptyText.text = "No P2P peers discovered yet. Tap P2P Discover/Listen."
        } else {
            peersEmptyText.visibility = View.GONE
        }

        val newKey = peers.map { "${it.deviceAddress}|${it.statusCode}|${it.deviceName}|${it.isGroupOwner}" }
        if (renderedPeersKey == newKey) {
            return
        }
        renderedPeersKey = newKey
        peersContainer.removeAllViews()

        for (peer in peers) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = cardBackground(COLOR_PEER_BG, COLOR_BORDER)
                val p = dp(10)
                setPadding(p, p, p, p)
            }
            val info = monospaceBody().apply {
                text = "${peer.deviceName} [${peer.deviceAddress}]\n" +
                    "status=${peer.statusLabel} | isGO=${peer.isGroupOwner} | wps=${peer.wpsSummary}"
            }
            val clientBtn = actionButton(getString(R.string.widi_peer_connect_client)) {
                controller.connectToPeer(peer.deviceAddress, groupOwnerIntent = 0)
            }
            val goBtn = actionButton(getString(R.string.widi_peer_connect_go)) {
                controller.connectToPeer(peer.deviceAddress, groupOwnerIntent = 15)
            }
            row.addView(info, verticalMarginParams(bottomDp = 6))
            row.addView(buttonRow(clientBtn, goBtn))
            peersContainer.addView(row, verticalMarginParams(bottomDp = 8))
        }
    }

    private fun updateChannelStyles(selectedChannel: Int) {
        styleChannelButton(channelAutoButton, selectedChannel == 0)
        styleChannelButton(channel24Button, selectedChannel == 6)
        styleChannelButton(channel5Button, selectedChannel == 36)
    }

    private fun styleChannelButton(button: Button, selected: Boolean) {
        button.background = cardBackground(
            fillColor = if (selected) COLOR_ACCENT_DARK else COLOR_BUTTON_BG,
            strokeColor = if (selected) COLOR_ACCENT else COLOR_BORDER,
        )
        button.setTextColor(if (selected) COLOR_TEXT_PRIMARY else COLOR_TEXT_SECONDARY)
    }

    private fun createCard(title: String, vararg children: View): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground(COLOR_CARD_BG, COLOR_BORDER)
            val p = dp(12)
            setPadding(p, p, p, p)
            layoutParams = verticalMarginParams(bottomDp = 10)
            addView(
                TextView(this@WidiTestActivity).apply {
                    text = title
                    setTextColor(COLOR_ACCENT)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setTypeface(Typeface.DEFAULT_BOLD)
                    setPadding(0, 0, 0, dp(6))
                },
            )
            for (child in children) {
                addView(child, verticalMarginParams(bottomDp = 4))
            }
        }
    }

    private fun buttonRow(vararg buttons: Button): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            buttons.forEachIndexed { index, button ->
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (index > 0) {
                        leftMargin = dp(8)
                    }
                }
                addView(button, lp)
            }
        }
    }

    private fun actionButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            minHeight = dp(44)
            val p = dp(8)
            setPadding(p, p, p, p)
            background = cardBackground(COLOR_BUTTON_BG, COLOR_BORDER)
            setOnClickListener { onClick() }
        }
    }

    private fun monospaceBody(): TextView {
        return TextView(this).apply {
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
    }

    private fun cardBackground(fillColor: Int, strokeColor: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
            cornerRadius = dp(6).toFloat()
        }
    }

    private fun verticalMarginParams(bottomDp: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            bottomMargin = dp(bottomDp)
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics,
        ).toInt()
    }

    private companion object {
        val COLOR_BG = Color.parseColor("#11161C")
        val COLOR_CARD_BG = Color.parseColor("#1A222C")
        val COLOR_PEER_BG = Color.parseColor("#212B38")
        val COLOR_BUTTON_BG = Color.parseColor("#253140")
        val COLOR_BORDER = Color.parseColor("#344457")
        val COLOR_ACCENT = Color.parseColor("#4FC3F7")
        val COLOR_ACCENT_DARK = Color.parseColor("#174B66")
        val COLOR_TEXT_PRIMARY = Color.parseColor("#F1F5F9")
        val COLOR_TEXT_SECONDARY = Color.parseColor("#9FB0C3")
        val COLOR_WARN_BG = Color.parseColor("#362811")
        val COLOR_WARN_BORDER = Color.parseColor("#B47A1E")
        val COLOR_WARN_TEXT = Color.parseColor("#FCD34D")
        val COLOR_ERROR_BG = Color.parseColor("#3B171B")
        val COLOR_ERROR_BORDER = Color.parseColor("#B91C1C")
        val COLOR_ERROR_TEXT = Color.parseColor("#FCA5A5")
    }
}
