package com.tiger.usbmanager.ui

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import com.tiger.usbmanager.policy.UsbPromptMode
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import androidx.core.view.WindowCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import com.tiger.usbmanager.ModuleSettings
import com.tiger.usbmanager.R

class ConnectionPromptActivity : LocalizedActivity() {
    private lateinit var packagesSummary: TextView
    private val access = UsbPromptAccess(this)
    private lateinit var warning: View
    private lateinit var dialogOptions: View
    private lateinit var gameOptions: View
    private lateinit var behavior: View
    private lateinit var notificationOptions: View
    private lateinit var permissionRow: View
    private lateinit var promotionRow: View
    private lateinit var notificationHint: TextView
    private lateinit var gameHint: TextView
    private lateinit var dialog: SwitchMaterial
    private lateinit var notifications: SwitchMaterial
    private lateinit var capsule: CheckBox
    private lateinit var games: SwitchMaterial
    private lateinit var behaviorGroup: RadioGroup
    private var chargingId = View.NO_ID
    private var defaultId = View.NO_ID
    private var restoringBehavior = false
    private var riskDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ModuleSettings.init(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(uiColor(R.color.bg_page))
            applySystemBarPadding(includeHorizontal = true)
            addView(toolbar(getString(R.string.usb_prompt_title), back = { finish() }).apply {
                applySystemBarPadding(includeTop = true)
            })
        }
        val mode = ModuleSettings.usbPromptMode()
        warning = surfaceCard(16).apply {
            val red = uiColor(R.color.game_dnd_warning)
            strokeColor = red
            setCardBackgroundColor(androidx.core.graphics.ColorUtils.setAlphaComponent(red, 26))
            addView(bodyText(R.string.usb_prompt_warning).apply {
                setTextColor(red)
                textSize = 15f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            })
        }
        dialog = toggle(R.string.usb_prompt_dialog, mode.dialogEnabled) { saveMode() }
        notifications = toggle(R.string.usb_prompt_silent, mode.notificationEnabled) { enabled ->
            saveMode()
            if (enabled && !access.canPost()) access.requestOrOpenSettings()
        }
        capsule = CheckBox(this).apply {
            setText(R.string.usb_prompt_live)
            textSize = 15f
            setTextColor(uiColor(R.color.text_primary))
            buttonTintList = context.controlColors()
            minHeight = dp(48)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { marginStart = dp(12) }
            isChecked = ModuleSettings.prefs().getBoolean(KEY_CAPSULE, mode.capsule)
            setOnCheckedChangeListener { _, checked ->
                ModuleSettings.prefs().edit { putBoolean(KEY_CAPSULE, checked) }
                saveMode()
            }
        }
        games = toggle(R.string.game_dnd_title, ModuleSettings.gameDndEnabled()) { enabled ->
            ModuleSettings.prefs().edit { putBoolean(ModuleSettings.KEY_GAME_DND_ENABLED, enabled) }
            if (!enabled) riskDialog?.cancel()
            refresh()
        }
        gameHint = bodyText(R.string.game_dnd_description)
        behavior = verticalContent(gameLabel(R.string.game_dnd_action_title), behaviorOptions(), divider())
        gameOptions = verticalContent(
            divider(), behavior, gameLabel(R.string.game_dnd_apps_title), applicationOptions(),
        ).apply { setPaddingRelative(dp(16), 0, 0, 0) }
        dialogOptions = verticalContent(
            divider(),
            toggle(R.string.settings_chooser_while_locked, ModuleSettings.chooserWhileLocked()) {
                ModuleSettings.prefs().edit { putBoolean(ModuleSettings.KEY_CHOOSER_WHILE_LOCKED, it) }
            },
            divider(), games, gameHint, gameOptions,
        )
        permissionRow = accessRow(R.string.usb_prompt_notifications_off, R.string.usb_prompt_notifications_help) {
            access.requestOrOpenSettings()
        }
        promotionRow = accessRow(R.string.usb_prompt_promote_title, R.string.usb_prompt_promote_help) {
            access.openPromotionSettings()
        }
        notificationHint = bodyText(R.string.usb_prompt_silent_summary)
        notificationOptions = verticalContent(divider(), capsule, notificationHint, permissionRow, promotionRow)
        val column = verticalContent(
            warning,
            surfaceCard().apply {
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
                addView(verticalContent(dialog, dialogOptions))
            },
            surfaceCard().apply {
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18) }
                addView(verticalContent(notifications, notificationOptions))
            },
        ).apply {
            setPadding(dp(18), dp(8), dp(18), dp(28))
            applySystemBarPadding(includeBottom = true)
        }
        root.addView(ScrollView(this).apply { isFillViewport = true; addView(column) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        refresh()
    }

    private fun toggle(label: Int, initial: Boolean, changed: (Boolean) -> Unit) = SwitchMaterial(this).apply {
        setText(label)
        textSize = 15f
        setTextColor(uiColor(R.color.text_primary))
        setPadding(dp(16), dp(12), dp(12), dp(12))
        minHeight = dp(56)
        useUsbManagerColors()
        isChecked = initial
        setOnCheckedChangeListener { _, enabled -> changed(enabled) }
    }

    private fun accessRow(title: Int, hint: Int, action: () -> Unit) = verticalContent(
        divider(),
        bodyText(title).apply { textSize = 15f; setTextColor(uiColor(R.color.text_primary)) },
        bodyText(hint).apply { setPadding(dp(16), 0, dp(16), dp(14)) },
    ).apply {
        isFocusable = true
        setOnClickListener { action() }
        clickFeedback(0)
    }

    private fun saveMode() {
        ModuleSettings.setUsbPromptMode(UsbPromptMode.fromOptions(dialog.isChecked, notifications.isChecked, capsule.isChecked))
        refresh()
    }

    private fun refresh() {
        val popup = dialog.isChecked
        val notify = notifications.isChecked
        val allowed = notify && access.canPost()
        fun View.showIf(visible: Boolean) { visibility = if (visible) View.VISIBLE else View.GONE }
        warning.showIf(!popup && !notify)
        dialogOptions.showIf(popup)
        gameOptions.showIf(popup && games.isChecked)
        behavior.showIf(!notify)
        gameHint.setText(if (notify) R.string.usb_prompt_games else R.string.game_dnd_description)
        notificationOptions.showIf(notify)
        notificationHint.setText(when {
            popup && !games.isChecked -> R.string.usb_prompt_priority
            else -> R.string.usb_prompt_silent_summary
        })
        permissionRow.showIf(notify && !allowed)
        promotionRow.showIf(allowed && capsule.isChecked && access.needsPromotionAccess())
    }

    private companion object {
        const val KEY_CAPSULE = "usb_prompt_capsule"
    }

    private fun gameLabel(res: Int) = sectionLabel(getString(res)).apply {
        setPaddingRelative(dp(16), dp(12), dp(16), 0)
    }

    private fun behaviorOptions(): RadioGroup {
        chargingId = View.generateViewId()
        defaultId = View.generateViewId()
        behaviorGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            addView(behaviorOption(chargingId, R.string.game_dnd_charging))
            addView(divider())
            addView(behaviorOption(defaultId, R.string.game_dnd_default))
        }
        restoreBehaviorSelection()
        behaviorGroup.setOnCheckedChangeListener { _, id ->
            if (restoringBehavior) return@setOnCheckedChangeListener
            if (id == defaultId) showDefaultRisk()
            else if (id == chargingId) {
                ModuleSettings.prefs().edit { putString(ModuleSettings.KEY_GAME_DND_ACTION, "charging") }
            }
        }
        return behaviorGroup
    }

    private fun behaviorOption(viewId: Int, res: Int) = RadioButton(this).apply {
        id = viewId
        setText(res)
        textSize = 15f
        setTextColor(uiColor(R.color.text_primary))
        buttonTintList = context.controlColors()
        useUsbManagerRipple()
        minHeight = dp(52)
    }

    private fun restoreBehaviorSelection() {
        // RadioGroup.check() can report the old ID while unchecking its button.
        // Ignore all callbacks during restoration, including intermediate IDs.
        restoringBehavior = true
        try { behaviorGroup.check(if (ModuleSettings.gameDndUsesDefault()) defaultId else chargingId) }
        finally { restoringBehavior = false }
    }

    private fun showDefaultRisk() {
        if (riskDialog != null || ModuleSettings.gameDndUsesDefault()) return
        var confirmed = false
        riskDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.game_dnd_risk_title)
            .setMessage(R.string.game_dnd_default_risk)
            .setPositiveButton(R.string.chooser_confirm) { _, _ ->
                confirmed = true
                ModuleSettings.prefs().edit { putString(ModuleSettings.KEY_GAME_DND_ACTION, "default") }
            }
            .setNegativeButton(R.string.chooser_cancel, null)
            .create().apply {
                // Cancel, Back and outside taps all use this single rollback path.
                setOnDismissListener {
                    riskDialog = null
                    if (!confirmed) restoreBehaviorSelection()
                }
            }
        riskDialog?.apply {
            show()
            applyUsbDialogColors()
            findViewById<TextView>(android.R.id.message)?.setTextColor(uiColor(R.color.game_dnd_warning))
        }
    }

    private fun applicationOptions() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            isClickable = true
            isFocusable = true
            clickFeedback(0)
            setOnClickListener { startActivity(Intent(this@ConnectionPromptActivity, GameDndAppPickerActivity::class.java)) }
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(context).apply {
                    setText(R.string.game_dnd_picker_title)
                    textSize = 15f
                    setTextColor(uiColor(R.color.text_primary))
                })
                packagesSummary = TextView(context).apply {
                    textSize = 12f
                    setTextColor(uiColor(R.color.usb_text_secondary))
                    setPadding(0, dp(3), 0, 0)
                }
                addView(packagesSummary)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_arrow_forward)
                imageTintList = android.content.res.ColorStateList.valueOf(uiColor(R.color.usb_accent))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginStart = dp(12) })
        })
    }

    private fun bodyText(res: Int) = TextView(this).apply {
        setText(res)
        textSize = 12f
        setTextColor(uiColor(R.color.text_secondary))
        setLineSpacing(0f, 1.18f)
        setPadding(dp(16), dp(10), dp(16), dp(14))
    }

    override fun onResume() {
        super.onResume()
        refresh()
        packagesSummary.text = getString(R.string.game_dnd_apps_count, ModuleSettings.gameDndPackages().size)
    }

    override fun onDestroy() {
        riskDialog?.dismiss()
        super.onDestroy()
    }
}
