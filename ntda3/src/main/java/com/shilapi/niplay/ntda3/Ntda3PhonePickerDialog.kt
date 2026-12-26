package com.shilapi.niplay.ntda3

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

internal data class Ntda3PhoneChoiceOption(
    val address: String,
    val label: String,
)

internal data class Ntda3HeroPhoneSummary(
    val title: String,
    val subtitle: String,
    val badgeTone: Ntda3PhoneBadgeTone,
    val dotColor: Int,
    val connected: Boolean,
)

internal data class Ntda3PhonePickerItem(
    val address: String,
    val title: String,
    val subtitle: String,
    val isAuto: Boolean,
    val isConnected: Boolean,
    val isSelected: Boolean,
    val isUnpairedSaved: Boolean,
)

internal object Ntda3PhoneChoices {
    fun buildOptions(
        autoLabel: String,
        connectedSuffix: String,
        preferredAddress: String,
        snapshot: AnwBluetoothSnapshot?,
    ): List<Ntda3PhoneChoiceOption> {
        val options = mutableListOf(Ntda3PhoneChoiceOption(address = "", label = autoLabel))
        val seen = HashSet<String>()
        val connectedAddr = snapshot?.connectedAddress?.trim()?.takeIf { it.isNotEmpty() }

        fun addDevice(address: String, name: String?) {
            val norm = address.trim().uppercase()
            if (norm.isEmpty() || !seen.add(norm)) return
            val isConnected = connectedAddr != null && connectedAddr.equals(address, ignoreCase = true)
            val baseName = name?.trim()?.takeIf { it.isNotEmpty() } ?: address
            val label = buildString {
                append(baseName)
                if (baseName != address) append(" (").append(address).append(')')
                if (isConnected) append(" · ").append(connectedSuffix)
            }
            options += Ntda3PhoneChoiceOption(address = address.trim(), label = label)
        }

        if (connectedAddr != null &&
            snapshot?.pairedDevices?.none { it.address.equals(connectedAddr, ignoreCase = true) } == true
        ) {
            addDevice(connectedAddr, snapshot.connectedName)
        }
        snapshot?.pairedDevices.orEmpty().forEach { device ->
            addDevice(device.address, device.name)
        }
        val trimmedPreferred = preferredAddress.trim()
        if (trimmedPreferred.isNotEmpty()) {
            addDevice(trimmedPreferred, null)
        }
        return options
    }

    fun formatButtonLabel(
        title: String,
        autoLabel: String,
        connectedSuffix: String,
        preferredAddress: String,
        snapshot: AnwBluetoothSnapshot?,
    ): String {
        val trimmedPreferred = preferredAddress.trim()
        if (trimmedPreferred.isEmpty()) {
            val live = snapshot?.connectedAddress?.takeIf { it.isNotBlank() }
            val liveName = snapshot?.connectedName?.takeIf { it.isNotBlank() } ?: live
            val value = if (liveName != null) "$autoLabel ($liveName)" else autoLabel
            return "$title · $value"
        }
        val matched = snapshot?.pairedDevices?.firstOrNull {
            it.address.equals(trimmedPreferred, ignoreCase = true)
        }
        val base = matched?.name?.takeIf { it.isNotBlank() }
            ?: if (snapshot?.connectedAddress?.equals(trimmedPreferred, ignoreCase = true) == true) {
                snapshot.connectedName?.takeIf { it.isNotBlank() } ?: trimmedPreferred
            } else {
                trimmedPreferred
            }
        val connected = snapshot?.connectedAddress?.equals(trimmedPreferred, ignoreCase = true) == true
        val value = if (connected) "$base · $connectedSuffix" else base
        return "$title · $value"
    }

    fun summarizeForHero(
        autoTitle: String,
        btConnectedPinnedSubtitle: String,
        btConnectedAutoSubtitle: String,
        pinnedWaitingSubtitle: String,
        pairedSwitchSubtitleFormat: String,
        emptyReadySubtitle: String,
        btOffSubtitle: String,
        loadingSubtitle: String,
        preferredAddress: String,
        snapshot: AnwBluetoothSnapshot?,
        loading: Boolean = false,
    ): Ntda3HeroPhoneSummary {
        val trimmedPreferred = preferredAddress.trim()
        val connectedAddr = snapshot?.connectedAddress?.trim()?.takeIf { it.isNotEmpty() }
        if (trimmedPreferred.isNotEmpty()) {
            val matchedName = snapshot?.pairedDevices?.firstOrNull {
                it.address.equals(trimmedPreferred, ignoreCase = true)
            }?.name?.trim()?.takeIf { it.isNotEmpty() }
            val connectedMatches = connectedAddr != null && connectedAddr.equals(trimmedPreferred, ignoreCase = true)
            val resolvedName = (if (connectedMatches) snapshot?.connectedName else null)
                ?.trim()?.takeIf { it.isNotEmpty() }
                ?: matchedName
                ?: trimmedPreferred
            if (connectedMatches) {
                return Ntda3HeroPhoneSummary(
                    title = resolvedName,
                    subtitle = btConnectedPinnedSubtitle,
                    badgeTone = Ntda3PhoneBadgeTone.CONNECTED,
                    dotColor = Ntda3UiTokens.STATUS_ACTIVE,
                    connected = true,
                )
            }
            return when {
                loading -> Ntda3HeroPhoneSummary(
                    title = resolvedName,
                    subtitle = loadingSubtitle,
                    badgeTone = Ntda3PhoneBadgeTone.READY,
                    dotColor = Ntda3UiTokens.STATUS_CONNECTING,
                    connected = false,
                )
                snapshot?.powered == false -> Ntda3HeroPhoneSummary(
                    title = resolvedName,
                    subtitle = btOffSubtitle,
                    badgeTone = Ntda3PhoneBadgeTone.WARN,
                    dotColor = Ntda3UiTokens.WARN,
                    connected = false,
                )
                else -> Ntda3HeroPhoneSummary(
                    title = resolvedName,
                    subtitle = pinnedWaitingSubtitle,
                    badgeTone = Ntda3PhoneBadgeTone.READY,
                    dotColor = Ntda3UiTokens.STATUS_CONNECTING,
                    connected = false,
                )
            }
        }

        if (connectedAddr != null) {
            val liveName = snapshot?.connectedName?.trim()?.takeIf { it.isNotEmpty() }
                ?: snapshot?.pairedDevices?.firstOrNull {
                    it.address.equals(connectedAddr, ignoreCase = true)
                }?.name?.trim()?.takeIf { it.isNotEmpty() }
                ?: connectedAddr
            return Ntda3HeroPhoneSummary(
                title = liveName,
                subtitle = btConnectedAutoSubtitle,
                badgeTone = Ntda3PhoneBadgeTone.CONNECTED,
                dotColor = Ntda3UiTokens.STATUS_ACTIVE,
                connected = true,
            )
        }

        val pairedCount = snapshot?.pairedDevices?.size ?: 0
        return when {
            loading && snapshot == null -> Ntda3HeroPhoneSummary(
                title = autoTitle,
                subtitle = loadingSubtitle,
                badgeTone = Ntda3PhoneBadgeTone.AUTO,
                dotColor = Ntda3UiTokens.STATUS_CONNECTING,
                connected = false,
            )
            snapshot?.powered == false -> Ntda3HeroPhoneSummary(
                title = autoTitle,
                subtitle = btOffSubtitle,
                badgeTone = Ntda3PhoneBadgeTone.WARN,
                dotColor = Ntda3UiTokens.WARN,
                connected = false,
            )
            pairedCount > 0 -> Ntda3HeroPhoneSummary(
                title = autoTitle,
                subtitle = String.format(pairedSwitchSubtitleFormat, pairedCount),
                badgeTone = Ntda3PhoneBadgeTone.AUTO,
                dotColor = Ntda3UiTokens.ACCENT_LIGHT,
                connected = false,
            )
            else -> Ntda3HeroPhoneSummary(
                title = autoTitle,
                subtitle = emptyReadySubtitle,
                badgeTone = Ntda3PhoneBadgeTone.AUTO,
                dotColor = Ntda3UiTokens.STATUS_IDLE,
                connected = false,
            )
        }
    }

    fun buildPickerItems(
        autoTitle: String,
        autoSubtitle: String,
        unpairedSubtitle: String,
        preferredAddress: String,
        snapshot: AnwBluetoothSnapshot?,
    ): List<Ntda3PhonePickerItem> {
        val items = mutableListOf<Ntda3PhonePickerItem>()
        val seen = HashSet<String>()
        val trimmedPreferred = preferredAddress.trim()
        val connectedAddr = snapshot?.connectedAddress?.trim()?.takeIf { it.isNotEmpty() }

        if (connectedAddr != null) {
            val norm = connectedAddr.uppercase()
            if (seen.add(norm)) {
                val pairedMatch = snapshot?.pairedDevices?.firstOrNull {
                    it.address.equals(connectedAddr, ignoreCase = true)
                }
                val title = snapshot?.connectedName?.trim()?.takeIf { it.isNotEmpty() }
                    ?: pairedMatch?.name?.trim()?.takeIf { it.isNotEmpty() }
                    ?: connectedAddr
                items += Ntda3PhonePickerItem(
                    address = connectedAddr,
                    title = title,
                    subtitle = connectedAddr,
                    isAuto = false,
                    isConnected = true,
                    isSelected = trimmedPreferred.equals(connectedAddr, ignoreCase = true),
                    isUnpairedSaved = false,
                )
            }
        }

        snapshot?.pairedDevices.orEmpty().forEach { device ->
            val addr = device.address.trim()
            val norm = addr.uppercase()
            if (norm.isNotEmpty() && seen.add(norm)) {
                val title = device.name?.trim()?.takeIf { it.isNotEmpty() } ?: addr
                items += Ntda3PhonePickerItem(
                    address = addr,
                    title = title,
                    subtitle = addr,
                    isAuto = false,
                    isConnected = false,
                    isSelected = trimmedPreferred.equals(addr, ignoreCase = true),
                    isUnpairedSaved = false,
                )
            }
        }

        if (trimmedPreferred.isNotEmpty()) {
            val norm = trimmedPreferred.uppercase()
            if (seen.add(norm)) {
                items += Ntda3PhonePickerItem(
                    address = trimmedPreferred,
                    title = trimmedPreferred,
                    subtitle = unpairedSubtitle,
                    isAuto = false,
                    isConnected = false,
                    isSelected = true,
                    isUnpairedSaved = true,
                )
            }
        }

        items += Ntda3PhonePickerItem(
            address = "",
            title = autoTitle,
            subtitle = autoSubtitle,
            isAuto = true,
            isConnected = false,
            isSelected = trimmedPreferred.isEmpty(),
            isUnpairedSaved = false,
        )
        return items
    }
}

/** Cockpit UI 2.0 modal phone chooser (zero-blocking open + in-place live refresh). */
internal class Ntda3PhonePickerDialog(
    private val context: Context,
    private val titleText: String,
    private val subtitleText: String,
    private val preferredAddress: String,
    private val onSelect: (Ntda3PhonePickerItem) -> Unit,
    private val onRefresh: () -> Unit,
    private val onDismissed: () -> Unit = {},
) {
    private val metrics = context.resources.displayMetrics
    private val narrow = metrics.widthPixels < dp(Ntda3UiTokens.NARROW_MAX_WIDTH)
    private val dialogWidthPx = minOf(
        metrics.widthPixels - dp(Ntda3UiTokens.SCREEN_PADDING_H) * 2,
        dp(Ntda3UiTokens.PHONE_PICKER_MAX_WIDTH),
    ).coerceAtLeast(1)

    val dialog: Dialog = Dialog(context).apply {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setCancelable(true)
        setCanceledOnTouchOutside(true)
    }

    private val statusPill: LinearLayout
    private val statusDot: View
    private val statusPillText: TextView
    private val warnBanner: LinearLayout
    private val warnBannerText: TextView
    private val listContainer: LinearLayout
    private val refreshButton: Button
    private val cancelButton: Button

    val rootView: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        layoutDirection = context.resources.configuration.layoutDirection
        val pad = dp(if (narrow) Ntda3UiTokens.GAP_M else Ntda3UiTokens.PANEL_PADDING)
        setPaddingRelative(pad, pad, pad, pad)
        background = rounded(
            Ntda3UiTokens.PANEL,
            if (narrow) Ntda3UiTokens.PANEL_RADIUS else Ntda3UiTokens.HERO_RADIUS,
            Ntda3UiTokens.TILE_BORDER,
            Ntda3UiTokens.PANEL_STROKE,
        )
    }

    val isShowing: Boolean
        get() = dialog.isShowing

    init {
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleView = TextView(context).apply {
            text = titleText
            textSize = if (narrow) Ntda3UiTokens.TEXT_STATUS else Ntda3UiTokens.TEXT_TITLE
            setTextColor(Ntda3UiTokens.TEXT)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.START
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        header.addView(
            titleView,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(Ntda3UiTokens.GAP_M) },
        )

        statusDot = View(context)
        statusPillText = TextView(context).apply {
            textSize = Ntda3UiTokens.TEXT_LABEL
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 1
        }
        statusPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(
                dp(Ntda3UiTokens.GAP_S),
                dp(Ntda3UiTokens.GAP_XS),
                dp(Ntda3UiTokens.GAP_M),
                dp(Ntda3UiTokens.GAP_XS),
            )
            addView(
                statusDot,
                LinearLayout.LayoutParams(dp(Ntda3UiTokens.PILL_DOT_SIZE), dp(Ntda3UiTokens.PILL_DOT_SIZE))
                    .apply { marginEnd = dp(Ntda3UiTokens.GAP_XS) },
            )
            addView(statusPillText)
        }
        header.addView(
            statusPill,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        rootView.addView(header, matchWidth())
        rootView.addView(
            TextView(context).apply {
                text = subtitleText
                textSize = Ntda3UiTokens.TEXT_HINT
                setTextColor(Ntda3UiTokens.MUTED)
                gravity = Gravity.START
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                setPaddingRelative(0, dp(Ntda3UiTokens.GAP_XS), 0, 0)
            },
            matchWidth(),
        )

        val sectionTopMargin = dp(if (narrow) Ntda3UiTokens.GAP_S else Ntda3UiTokens.GAP_M)

        warnBannerText = TextView(context).apply {
            textSize = Ntda3UiTokens.TEXT_HINT
            setTextColor(Ntda3UiTokens.WARN)
            gravity = Gravity.START
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        }
        warnBanner = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val padH = dp(Ntda3UiTokens.GAP_M)
            val padV = dp(Ntda3UiTokens.GAP_S)
            setPaddingRelative(padH, padV, padH, padV)
            background = rounded(
                Ntda3UiTokens.WARN_BG,
                Ntda3UiTokens.INNER_RADIUS,
                Ntda3UiTokens.WARN_BORDER,
                Ntda3UiTokens.PANEL_STROKE,
            )
            visibility = View.GONE
            addView(
                Ntda3WarningBadgeView(context),
                LinearLayout.LayoutParams(dp(Ntda3UiTokens.WARN_BADGE_SIZE), dp(Ntda3UiTokens.WARN_BADGE_SIZE))
                    .apply { marginEnd = dp(Ntda3UiTokens.GAP_S) },
            )
            addView(
                warnBannerText,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
        }
        rootView.addView(warnBanner, matchWidth().apply { topMargin = sectionTopMargin })

        listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val maxListHeightPx = minOf(
            dp(Ntda3UiTokens.PHONE_PICKER_MAX_LIST_HEIGHT),
            (metrics.heightPixels * 0.56f).toInt(),
        ).coerceAtLeast(dp(Ntda3UiTokens.HERO_PRIMARY_HEIGHT))
        val scroll = BoundedScrollView(context, maxListHeightPx).apply {
            isVerticalScrollBarEnabled = true
            scrollBarStyle = View.SCROLLBARS_OUTSIDE_OVERLAY
            isScrollbarFadingEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(
                listContainer,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        rootView.addView(scroll, matchWidth().apply { topMargin = sectionTopMargin })

        refreshButton = actionButton(context.getString(R.string.settings_phone_picker_refresh)) {
            onRefresh()
        }
        cancelButton = actionButton(context.getString(R.string.settings_phone_picker_cancel)) {
            dismiss()
        }
        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(
                refreshButton,
                LinearLayout.LayoutParams(0, dp(Ntda3UiTokens.CONTROL_HEIGHT), 1f)
                    .apply { marginEnd = dp(Ntda3UiTokens.GAP_XS) },
            )
            addView(
                cancelButton,
                LinearLayout.LayoutParams(0, dp(Ntda3UiTokens.CONTROL_HEIGHT), 1f)
                    .apply { marginStart = dp(Ntda3UiTokens.GAP_XS) },
            )
        }
        rootView.addView(footer, matchWidth().apply { topMargin = sectionTopMargin })

        dialog.setContentView(rootView)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.68f)
            setLayout(dialogWidthPx, WindowManager.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.CENTER)
        }
        dialog.setOnDismissListener { onDismissed() }
    }

    fun show(snapshot: AnwBluetoothSnapshot?, loading: Boolean) {
        update(snapshot, loading)
        if (!dialog.isShowing) {
            dialog.show()
            dialog.window?.setLayout(dialogWidthPx, WindowManager.LayoutParams.WRAP_CONTENT)
        }
    }

    fun update(snapshot: AnwBluetoothSnapshot?, loading: Boolean) {
        renderStatusPill(snapshot, loading)
        renderWarningBanner(snapshot, loading)
        renderItems(snapshot)
        refreshButton.isEnabled = !loading
        refreshButton.text = context.getString(
            if (loading) R.string.settings_phone_picker_status_refreshing
            else R.string.settings_phone_picker_refresh,
        )
        refreshButton.setTextColor(if (loading) Ntda3UiTokens.MUTED else Ntda3UiTokens.TEXT)
    }

    fun dismiss() {
        if (dialog.isShowing) {
            dialog.dismiss()
        }
    }

    private fun renderStatusPill(snapshot: AnwBluetoothSnapshot?, loading: Boolean) {
        val pairedCount = snapshot?.pairedDevices?.size ?: 0
        val hasConnected = !snapshot?.connectedAddress.isNullOrBlank()
        val (dotColor, textColor, bgColor, borderColor, text) = when {
            loading -> StatusPillStyle(
                dotColor = Ntda3UiTokens.STATUS_CONNECTING,
                textColor = Ntda3UiTokens.ACCENT_LIGHT,
                bgColor = Ntda3UiTokens.ACCENT_SOFT,
                borderColor = Ntda3UiTokens.PANEL_BORDER,
                text = context.getString(R.string.settings_phone_picker_status_refreshing),
            )
            snapshot?.powered == false -> StatusPillStyle(
                dotColor = Ntda3UiTokens.WARN,
                textColor = Ntda3UiTokens.WARN,
                bgColor = Ntda3UiTokens.WARN_BG,
                borderColor = Ntda3UiTokens.WARN_BORDER,
                text = context.getString(R.string.settings_conn_target_phone_bt_off),
            )
            hasConnected -> StatusPillStyle(
                dotColor = Ntda3UiTokens.STATUS_ACTIVE,
                textColor = Ntda3UiTokens.STATUS_ACTIVE,
                bgColor = Ntda3UiTokens.ACTIVE_BG,
                borderColor = Ntda3UiTokens.ACTIVE_BORDER,
                text = context.getString(R.string.settings_phone_picker_status_bt_connected),
            )
            pairedCount > 0 -> StatusPillStyle(
                dotColor = Ntda3UiTokens.ACCENT_LIGHT,
                textColor = Ntda3UiTokens.ACCENT_LIGHT,
                bgColor = Ntda3UiTokens.PANEL_ALT,
                borderColor = Ntda3UiTokens.PANEL_BORDER,
                text = context.getString(R.string.settings_phone_picker_status_paired_format, pairedCount),
            )
            else -> StatusPillStyle(
                dotColor = Ntda3UiTokens.STATUS_IDLE,
                textColor = Ntda3UiTokens.MUTED,
                bgColor = Ntda3UiTokens.PANEL_ALT,
                borderColor = Ntda3UiTokens.PANEL_BORDER,
                text = context.getString(R.string.settings_phone_picker_status_empty),
            )
        }
        statusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(dotColor)
        }
        statusPillText.text = text
        statusPillText.setTextColor(textColor)
        statusPill.background = rounded(bgColor, Ntda3UiTokens.INNER_RADIUS, borderColor, Ntda3UiTokens.PANEL_STROKE)
    }

    private fun renderWarningBanner(snapshot: AnwBluetoothSnapshot?, loading: Boolean) {
        val btOff = snapshot?.powered == false
        val emptyDevices = snapshot?.pairedDevices.isNullOrEmpty() && snapshot?.connectedAddress.isNullOrBlank()
        if (!loading && (btOff || emptyDevices)) {
            warnBanner.visibility = View.VISIBLE
            warnBannerText.text = context.getString(
                if (btOff) R.string.settings_phone_picker_banner_bt_off
                else R.string.settings_phone_picker_banner_no_devices,
            )
        } else {
            warnBanner.visibility = View.GONE
        }
    }

    private fun renderItems(snapshot: AnwBluetoothSnapshot?) {
        val items = Ntda3PhoneChoices.buildPickerItems(
            autoTitle = context.getString(R.string.settings_phone_picker_auto_title),
            autoSubtitle = context.getString(R.string.settings_phone_picker_auto_subtitle),
            unpairedSubtitle = context.getString(R.string.settings_phone_picker_unpaired_subtitle),
            preferredAddress = preferredAddress,
            snapshot = snapshot,
        )
        listContainer.removeAllViews()
        items.forEachIndexed { index, item ->
            val card = buildItemCard(item)
            val params = matchWidth().apply {
                if (index > 0) topMargin = dp(Ntda3UiTokens.GAP_S)
            }
            listContainer.addView(card, params)
        }
    }

    private fun buildItemCard(item: Ntda3PhonePickerItem): LinearLayout {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(Ntda3UiTokens.HERO_PRIMARY_HEIGHT)
            val padH = dp(Ntda3UiTokens.GAP_M)
            val padV = dp(Ntda3UiTokens.GAP_S)
            setPaddingRelative(padH, padV, padH, padV)
            background = if (item.isSelected) {
                rounded(
                    Ntda3UiTokens.PANEL_SELECTED,
                    Ntda3UiTokens.INNER_RADIUS,
                    Ntda3UiTokens.BORDER_SELECTED,
                    Ntda3UiTokens.BORDER_SELECTED_STROKE,
                )
            } else {
                rounded(
                    Ntda3UiTokens.PANEL_ALT,
                    Ntda3UiTokens.INNER_RADIUS,
                    Ntda3UiTokens.PANEL_BORDER,
                    Ntda3UiTokens.PANEL_STROKE,
                )
            }
            isClickable = true
            isFocusable = true
            contentDescription = "${item.title}, ${item.subtitle}"
            setOnClickListener {
                dismiss()
                onSelect(item)
            }
        }

        val icon = Ntda3PhoneIconBadge(context).apply {
            tone = when {
                item.isConnected -> Ntda3PhoneBadgeTone.CONNECTED
                item.isUnpairedSaved -> Ntda3PhoneBadgeTone.WARN
                item.isAuto -> Ntda3PhoneBadgeTone.AUTO
                else -> Ntda3PhoneBadgeTone.READY
            }
        }
        val iconSize = dp(Ntda3UiTokens.ICON_BADGE_SIZE)
        card.addView(
            icon,
            LinearLayout.LayoutParams(iconSize, iconSize).apply { marginEnd = dp(Ntda3UiTokens.GAP_M) },
        )

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                TextView(context).apply {
                    text = item.title
                    textSize = Ntda3UiTokens.TEXT_BODY
                    setTextColor(Ntda3UiTokens.TEXT)
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    gravity = Gravity.START
                    textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                matchWidth(),
            )
            addView(
                TextView(context).apply {
                    text = item.subtitle
                    textSize = Ntda3UiTokens.TEXT_HINT
                    setTextColor(Ntda3UiTokens.MUTED)
                    gravity = Gravity.START
                    textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                },
                matchWidth(),
            )
        }
        card.addView(
            textCol,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(Ntda3UiTokens.GAP_S) },
        )

        val trailing = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (item.isConnected) {
            trailing.addView(
                statePill(
                    text = context.getString(R.string.settings_conn_target_phone_connected),
                    textColor = Ntda3UiTokens.STATUS_ACTIVE,
                    bgColor = Ntda3UiTokens.ACTIVE_BG,
                    borderColor = Ntda3UiTokens.ACTIVE_BORDER,
                ),
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { marginEnd = dp(Ntda3UiTokens.GAP_S) },
            )
        } else if (item.isUnpairedSaved) {
            trailing.addView(
                statePill(
                    text = context.getString(R.string.settings_phone_picker_badge_unpaired),
                    textColor = Ntda3UiTokens.WARN,
                    bgColor = Ntda3UiTokens.WARN_BG,
                    borderColor = Ntda3UiTokens.WARN_BORDER,
                ),
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { marginEnd = dp(Ntda3UiTokens.GAP_S) },
            )
        }
        val checkSize = dp(Ntda3UiTokens.CHECK_BADGE_SIZE)
        trailing.addView(
            Ntda3CheckBadgeView(context).apply { checked = item.isSelected },
            LinearLayout.LayoutParams(checkSize, checkSize),
        )
        card.addView(
            trailing,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        return card
    }

    private fun statePill(text: String, textColor: Int, bgColor: Int, borderColor: Int): TextView =
        TextView(context).apply {
            this.text = text
            textSize = Ntda3UiTokens.TEXT_LABEL
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(textColor)
            maxLines = 1
            background = rounded(bgColor, Ntda3UiTokens.INNER_RADIUS, borderColor, Ntda3UiTokens.PANEL_STROKE)
            setPaddingRelative(
                dp(Ntda3UiTokens.GAP_S),
                dp(Ntda3UiTokens.GAP_XS),
                dp(Ntda3UiTokens.GAP_S),
                dp(Ntda3UiTokens.GAP_XS),
            )
        }

    private fun actionButton(label: String, action: () -> Unit): Button = Button(context).apply {
        text = label
        textSize = Ntda3UiTokens.TEXT_BODY
        setTextColor(Ntda3UiTokens.TEXT)
        isAllCaps = false
        gravity = Gravity.CENTER
        minHeight = 0
        minimumHeight = 0
        background = rounded(
            Ntda3UiTokens.PANEL_ALT,
            Ntda3UiTokens.controlRadius(Ntda3UiTokens.CONTROL_HEIGHT),
            Ntda3UiTokens.PANEL_BORDER,
            Ntda3UiTokens.PANEL_STROKE,
        )
        setOnClickListener { action() }
    }

    private fun matchWidth() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
    )

    private fun rounded(color: Int, radiusDp: Int, strokeColor: Int, strokeDp: Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
        setStroke(maxOf(1, dp(strokeDp)), strokeColor)
    }

    private fun dp(value: Int): Int = (value * metrics.density).toInt()

    private data class StatusPillStyle(
        val dotColor: Int,
        val textColor: Int,
        val bgColor: Int,
        val borderColor: Int,
        val text: String,
    )

    private class BoundedScrollView(
        context: Context,
        private val maxHeightPx: Int,
    ) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val cappedSpec = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            val effectiveSpec = when (MeasureSpec.getMode(heightMeasureSpec)) {
                MeasureSpec.UNSPECIFIED -> cappedSpec
                MeasureSpec.AT_MOST, MeasureSpec.EXACTLY ->
                    if (MeasureSpec.getSize(heightMeasureSpec) > maxHeightPx) cappedSpec else heightMeasureSpec
                else -> cappedSpec
            }
            super.onMeasure(widthMeasureSpec, effectiveSpec)
        }
    }
}
