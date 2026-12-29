package com.tiger.usbmanager.ui

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.os.Bundle
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.switchmaterial.SwitchMaterial
import com.tiger.usbmanager.ModuleConstants
import com.tiger.usbmanager.ModuleSettings
import com.tiger.usbmanager.R
import com.tiger.usbmanager.withDisplayLanguage
import com.tiger.usbmanager.auth.RecognitionSettings
import com.tiger.usbmanager.bridge.UsbConfigSender
import com.tiger.usbmanager.bridge.HostProviderClient
import com.tiger.usbmanager.bridge.UsbBridgeContract
import com.tiger.usbmanager.policy.UsbMode
import com.tiger.usbmanager.policy.UsbPromptMode
import com.tiger.usbmanager.notification.UsbPromptNotification

/** One-time chooser shown when the phone is connected to a USB host. */
open class UsbChooserActivity : ComponentActivity() {
    protected open val editsDefaultConfiguration: Boolean = false
    private val optionViews = linkedMapOf<UsbMode, ModeViews>()
    private val optionColorAnimations = mutableMapOf<UsbMode, ValueAnimator>()
    private var selectedMode = UsbMode.MTP
    private var token = 0
    private var outcomeReported = false
    private var receiverRegistered = false
    private var closing = false
    private var applying = false
    private var cancelApply: (() -> Unit)? = null
    private var publishedChoice: Bundle? = null
    private lateinit var chooserCard: MaterialCardView
    private lateinit var adbSwitch: SwitchMaterial

    private val dismissReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getIntExtra(ModuleConstants.EXTRA_TOKEN, 0) == token) closeAnimated("dismissed")
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(DisplaySettings.wrapContext(newBase.withDisplayLanguage()))
        applyOverrideConfiguration(DisplaySettings.nightConfiguration())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        DisplaySettings.apply(this, android.content.pm.ActivityInfo.SCREEN_ORIENTATION_BEHIND)
        super.onCreate(savedInstanceState)
        if (editsDefaultConfiguration) ModuleSettings.init(this)
        token = intent?.getIntExtra(ModuleConstants.EXTRA_TOKEN, 0) ?: 0
        if (!editsDefaultConfiguration) {
            if (UsbPromptNotification.isConfirming(token)) { finish(); return }
            val choice = runCatching { HostProviderClient(this).chooser(token) }.getOrNull()
            if (choice == null || !acceptChoice(choice, token)) { finish(); return }
            publishedChoice = choice
        }
        setContentView(chooserLayout())
        configureWindow()
        bindViews()
        applyIntentSelection()
        onBackPressedDispatcher.addCallback(this) { if (!applying) closeAnimated("dismissed") }
        playEntranceAnimation()
    }

    private fun isNotification(choice: Bundle?) =
        UsbPromptMode.fromWire(choice?.getString(UsbBridgeContract.KEY_USB_PROMPT_MODE)) != UsbPromptMode.DIALOG

    private fun locked() = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false

    // Only the original dialog can be configured to appear above the lock screen.
    private fun acceptChoice(choice: Bundle, newToken: Int): Boolean {
        val fromNotification = isNotification(choice)
        if (fromNotification && locked()) return false
        if (android.os.Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(!fromNotification)
            setTurnScreenOn(!fromNotification)
        }
        UsbPromptNotification.endEditing(token)
        if (fromNotification) UsbPromptNotification.startEditing(this, newToken)
        return true
    }

    override fun onStart() {
        super.onStart()
        if (editsDefaultConfiguration) return
        runCatching {
            val filter = IntentFilter(ModuleConstants.ACTION_DISMISS_CHOOSER)
            ContextCompat.registerReceiver(this, dismissReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
        }
    }

    override fun onStop() {
        if (receiverRegistered) {
            runCatching { unregisterReceiver(dismissReceiver) }
            receiverRegistered = false
        }
        super.onStop()
    }

    override fun onDestroy() {
        optionColorAnimations.values.forEach { it.cancel() }
        cancelApply?.invoke()
        if (::chooserCard.isInitialized) chooserCard.animate().cancel()
        if (!editsDefaultConfiguration && publishedChoice != null) {
            UsbPromptNotification.endEditing(token)
            reportOutcome("dismissed")
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        if (UsbPromptNotification.isConfirming(intent.getIntExtra(ModuleConstants.EXTRA_TOKEN, 0))) return
        val choice = if (editsDefaultConfiguration) null else runCatching {
            HostProviderClient(this).chooser(intent.getIntExtra(ModuleConstants.EXTRA_TOKEN, 0))
        }.getOrNull() ?: return
        if (choice != null && !acceptChoice(choice, intent.getIntExtra(ModuleConstants.EXTRA_TOKEN, 0))) return
        super.onNewIntent(intent)
        cancelApply?.invoke()
        applying = false
        publishedChoice = choice
        setIntent(intent)
        token = intent.getIntExtra(ModuleConstants.EXTRA_TOKEN, 0)
        outcomeReported = false
        closing = false
        applyIntentSelection()
        setApplying(false)
        playEntranceAnimation()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (closing || !::chooserCard.isInitialized) return
        val mode = selectedMode
        val adbEnabled = adbSwitch.isChecked
        chooserCard.animate().cancel()
        // Use the same aspect-ratio policy as programmatic pages. Rebind without
        // closing the USB session or resetting the user's unconfirmed selection.
        setContentView(chooserLayout())
        bindViews()
        adbSwitch.isChecked = adbEnabled
        selectMode(mode, animate = false)
        configureWindow()
        setApplying(applying)
    }

    private fun chooserLayout() = if (landscape()) R.layout.activity_usb_chooser_wide else R.layout.activity_usb_chooser

    private fun configureWindow() {
        window.setBackgroundDrawableResource(android.R.color.transparent)
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.attributes = window.attributes.apply { dimAmount = 0.55f }
        window.setGravity(Gravity.CENTER)
        // Configure after setContentView, which resets the floating-window width.
        // Cap wide dialogs while leaving the system's safe window frame in control.
        val width = dp(minOf(if (landscape()) 840 else 480,
            (resources.configuration.screenWidthDp - 12).coerceAtLeast(1)))
        window.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun bindViews() {
        optionColorAnimations.values.forEach { it.cancel() }
        optionColorAnimations.clear()
        optionViews.clear()
        chooserCard = findViewById(R.id.chooser_card)
        applyXmlPalette(chooserCard)
        adbSwitch = findViewById(R.id.adb_switch)
        adbSwitch.useUsbManagerColors()
        chooserCard.setCardBackgroundColor(uiColor(R.color.usb_surface))
        findViewById<TextView>(R.id.chooser_heading).setTextColor(uiColor(R.color.usb_text_primary))
        findViewById<TextView>(R.id.chooser_subtitle).setTextColor(uiColor(R.color.usb_text_secondary))
        findViewById<TextView>(R.id.chooser_footer_hint).setTextColor(uiColor(R.color.usb_text_tertiary))
        findViewById<MaterialCardView>(R.id.adb_option).setCardBackgroundColor(uiColor(R.color.usb_adb_background))
        val definitions = listOf(
            ModeDefinition(UsbMode.CHARGING, R.id.option_charging, R.drawable.ic_battery_charging, R.string.chooser_mode_charging_description),
            ModeDefinition(UsbMode.MTP, R.id.option_mtp, R.drawable.ic_folder_transfer, R.string.chooser_mode_mtp_description),
            ModeDefinition(UsbMode.PTP, R.id.option_ptp, R.drawable.ic_photo_transfer, R.string.chooser_mode_ptp_description),
            ModeDefinition(UsbMode.RNDIS, R.id.option_rndis, R.drawable.ic_network_share, R.string.chooser_mode_rndis_description),
            ModeDefinition(UsbMode.MIDI, R.id.option_midi, R.drawable.ic_midi, R.string.chooser_mode_midi_description),
        )
        definitions.forEach { definition ->
            val card = findViewById<MaterialCardView>(definition.viewId)
            card.clickFeedback(if (landscape()) 16 else 18)
            val icon = card.findViewById<ImageView>(R.id.mode_icon)
            val indicator = card.findViewById<View>(R.id.mode_indicator)
            icon.setImageResource(definition.iconRes)
            card.findViewById<TextView>(R.id.mode_title).apply {
                setText(definition.mode.displayRes); setTextColor(uiColor(R.color.usb_text_primary))
            }
            card.findViewById<TextView>(R.id.mode_subtitle).setTextColor(uiColor(R.color.usb_text_secondary))
            card.findViewById<TextView>(R.id.mode_subtitle).setText(definition.descriptionRes)
            optionViews[definition.mode] = ModeViews(card, icon, indicator)
            card.setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                selectMode(definition.mode, animate = true)
            }
        }

        if (editsDefaultConfiguration) {
            findViewById<TextView>(R.id.chooser_heading).setText(R.string.settings_default_usb_config)
            findViewById<TextView>(R.id.chooser_subtitle).setText(R.string.settings_default_usb_subtitle)
            findViewById<TextView>(R.id.chooser_footer_hint).setText(R.string.settings_default_usb_hint)
        }

        findViewById<View>(R.id.adb_option).apply {
            clickFeedback(15)
            setOnClickListener {
                adbSwitch.isChecked = !adbSwitch.isChecked
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
        }
        findViewById<MaterialButton>(R.id.cancel_button).apply {
            useUsbManagerTextColors()
            setOnClickListener { closeAnimated("cancelled") }
        }
        findViewById<MaterialButton>(R.id.confirm_button).apply {
            useUsbManagerPrimaryColors()
            setOnClickListener {
                if (editsDefaultConfiguration) {
                    ModuleSettings.prefs().edit()
                        .putString(ModuleSettings.KEY_DEFAULT_MODE, selectedMode.wireValue)
                        .putBoolean(ModuleSettings.KEY_DEFAULT_ADB, adbSwitch.isChecked)
                        .apply()
                    setResult(RESULT_OK)
                } else {
                    if (applying || (isNotification(publishedChoice) && locked())) return@setOnClickListener
                    val mode = selectedMode
                    val adb = adbSwitch.isChecked
                    setApplying(true)
                    cancelApply = UsbConfigSender.apply(this@UsbChooserActivity, token, mode, adb) { success ->
                        if (isDestroyed || isFinishing || closing) return@apply
                        setApplying(false)
                        if (success) {
                            RecognitionSettings.recordChooserSelection(this@UsbChooserActivity, mode, adb)
                            reportOutcome("confirmed")
                            closeAnimated(null)
                        } else Toast.makeText(this@UsbChooserActivity, R.string.chooser_apply_failed, Toast.LENGTH_LONG).show()
                    }
                    return@setOnClickListener
                }
                closeAnimated(null)
            }
        }
    }

    private fun applyIntentSelection() {
        val mode = if (editsDefaultConfiguration) UsbMode.fromWire(ModuleSettings.defaultMode())
            else UsbMode.fromWire(publishedChoice?.getString(UsbBridgeContract.KEY_MODE))
        val rawAdb = if (editsDefaultConfiguration) ModuleSettings.defaultAdb()
            else publishedChoice?.getBoolean(UsbBridgeContract.KEY_ADB, false) ?: false
        adbSwitch.isChecked = rawAdb
        selectMode(mode, animate = false)
    }

    private fun setApplying(value: Boolean) {
        applying = value
        optionViews.values.forEach { it.card.isEnabled = !value }
        adbSwitch.isEnabled = !value
        findViewById<View>(R.id.adb_option).isEnabled = !value
        findViewById<View>(R.id.cancel_button).isEnabled = !value
        findViewById<MaterialButton>(R.id.confirm_button).apply {
            isEnabled = !value
            setText(if (value) R.string.chooser_applying else R.string.chooser_confirm)
        }
        setFinishOnTouchOutside(!value)
    }

    private fun applyXmlPalette(view: View) {
        // Also covers API 26–29, where Android does not support ResourcesLoader.
        if (view is ImageView) {
            view.imageTintList = android.content.res.ColorStateList.valueOf(uiColor(R.color.usb_accent))
            if (view.background != null) view.background = roundedBackground(R.color.accent_soft, 16)
        }
        if (view is TextView && view !is MaterialButton) {
            listOf(R.color.usb_text_primary, R.color.usb_text_secondary, R.color.usb_text_tertiary).firstOrNull {
                view.currentTextColor == getColor(it)
            }?.let { view.setTextColor(uiColor(it)) }
        }
        if (view is ViewGroup) for (i in 0 until view.childCount) applyXmlPalette(view.getChildAt(i))
    }

    private fun selectMode(mode: UsbMode, animate: Boolean) {
        selectedMode = mode
        optionViews.forEach { (itemMode, views) ->
            optionColorAnimations.remove(itemMode)?.cancel()
            val selected = itemMode == mode
            val target = uiColor(if (selected) R.color.usb_option_selected else R.color.usb_option_normal)
            val current = views.card.cardBackgroundColor.defaultColor
            if (animate && UiMotion.enabled() && current != target) {
                optionColorAnimations[itemMode] = ValueAnimator.ofObject(ArgbEvaluator(), current, target).apply {
                    duration = 180
                    addUpdateListener { views.card.setCardBackgroundColor(it.animatedValue as Int) }
                    start()
                }
            } else views.card.setCardBackgroundColor(target)
            views.card.strokeWidth = dp(if (selected) 2 else 1)
            views.card.strokeColor = uiColor(if (selected) R.color.usb_accent else R.color.usb_option_border)
            views.icon.setColorFilter(uiColor(if (selected) R.color.usb_accent else R.color.usb_icon_inactive))
            views.indicator.isSelected = selected
            views.indicator.background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(if (selected) uiColor(R.color.usb_accent) else android.graphics.Color.TRANSPARENT)
                if (!selected) setStroke(dp(2), uiColor(R.color.usb_indicator_inactive))
            }
            views.indicator.animate()
                .scaleX(if (selected) 1f else 0.72f)
                .scaleY(if (selected) 1f else 0.72f)
                .alpha(if (selected) 1f else 0.55f)
                .setDuration(if (animate && UiMotion.enabled()) 180 else 0)
                .start()
        }
    }

    private fun playEntranceAnimation() {
        chooserCard.animate().cancel()
        if (!UiMotion.enabled()) {
            chooserCard.alpha = 1f; chooserCard.scaleX = 1f; chooserCard.scaleY = 1f; chooserCard.translationY = 0f
            return
        }
        chooserCard.alpha = 0f
        chooserCard.scaleX = 0.94f
        chooserCard.scaleY = 0.94f
        chooserCard.translationY = dp(24).toFloat()
        chooserCard.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
            .setDuration(360).setInterpolator(OvershootInterpolator(0.78f)).start()
    }

    private fun closeAnimated(outcome: String?) {
        if (closing) return
        closing = true
        if (outcome != null && !editsDefaultConfiguration) reportOutcome(outcome)
        chooserCard.animate().cancel()
        if (!UiMotion.enabled()) { finish(); return }
        chooserCard.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f).translationY(dp(14).toFloat())
            .setDuration(170).setInterpolator(DecelerateInterpolator())
            .withEndAction { finish() }.start()
    }

    private fun reportOutcome(outcome: String) {
        if (outcomeReported) return
        outcomeReported = true
        UsbConfigSender.sendChooserClosed(this, token, outcome)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private data class ModeDefinition(val mode: UsbMode, val viewId: Int, val iconRes: Int, val descriptionRes: Int)
    private data class ModeViews(val card: MaterialCardView, val icon: ImageView, val indicator: View)
}
