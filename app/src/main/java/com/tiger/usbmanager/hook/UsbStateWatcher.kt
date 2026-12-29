package com.tiger.usbmanager.hook

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.LocaleManager
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.KeyguardManager
import android.app.ActivityManager
import android.os.PowerManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.tiger.usbmanager.ModuleConstants
import com.tiger.usbmanager.R
import com.tiger.usbmanager.withDisplayLanguage
import com.tiger.usbmanager.bridge.HostProviderClient
import com.tiger.usbmanager.bridge.ModuleSettingsSnapshot
import com.tiger.usbmanager.bridge.PendingApplyPayload
import com.tiger.usbmanager.policy.UsbMode
import com.tiger.usbmanager.policy.UsbPromptMode
import com.tiger.usbmanager.policy.UsbPromptPolicy
import com.tiger.usbmanager.policy.UsbStatusMode
import com.tiger.usbmanager.policy.GameDndPolicy

/**
 * Higher-level USB event handler. Consumes connect/disconnect events from
 * [UsbDeviceManagerHook] and runs the policy:
 *
 *  - CONNECT: consult recognition and game settings first, then request a decision
 *    with the selected prompt. Only the legacy dialog may bring an activity forward.
 *  - DISCONNECT: close the active session and honor the user's ADB-off preference.
 *
 * OTG (the phone acting as USB **host**) never reaches this code path: it is handled
 * by UsbHostManager, not UsbDeviceManager, and never produces a gadget CONNECTED
 * state. So no chooser is shown for OTG peripherals, which the system already
 * recognizes natively and needs no ADB.
 *
 * Events are debounced on a main-thread handler so rapid state machine churn
 * (CONNECTED → CONFIGURED → …) doesn't fire the flow twice.
 *
 * ### Starting the chooser activity in dialog mode only
 *
 * Modern Android has very strict "starting activities from the background" rules
 * (Android 10 Q+ → "activity starts" restricted; Android 14+ → even stricter).
 * system_server is an "exempt" process for many APIs, but the package manager
 * still enforces rule #2 ("apps running in a visible foreground window"). We use:
 *
 *   1. `context.startActivity` — works if the user is currently unlocked and on
 *      a system-owned window. Best-effort first.
 *   2. A **head-up Notification** with `fullScreenIntent` — Android will show a
 *      full-screen intent instead of a notification whenever the screen is on
 *      (and the notification itself when it's off). This works on Android 11+,
 *      is officially supported, and never requires `SYSTEM_ALERT_WINDOW`.
 *
 * Both launch paths use the same provider-owned request and result mailbox.
 * A content observer and a signature-protected broadcast wake the runtime.
 */
internal class UsbStateWatcher(
    private val env: HookEnv,
    private val controller: UsbController,
    private val hostClient: HostProviderClient,
) : UsbDeviceManagerHook.StateListener {

    private val handler = Handler(Looper.getMainLooper())
    private val settingsRetry = UsbSettingsRetry(
        schedule = { task, delay -> handler.postDelayed(task, delay) },
        remove = { handler.removeCallbacks(it) },
    )
    private var authGeneration = 0
    @Volatile private var currentAuthSession = 0L
    private var needsPostTransitionDecision = false
    private var transitionRetryRunnable: Runnable? = null
    @Volatile private var lastConnected: Boolean = false
    @Volatile private var pendingChooserToken: Int = 0
    /** Token of the last chooser notification posted via FullScreenIntent, so we can
     *  cancel it (and its lingering full-screen intent) when the cable is unplugged. */
    @Volatile private var lastChooserNotificationToken: Int = 0
    /** Token of the currently-pending debounced handleConnect runnable, used to
     *  cancel it when a DISCONNECT event arrives before the debounce window
     *  elapses — this is the root cause of "sometimes unplugging a cable still
     *  shows the chooser": OEMs frequently emit a transient CONNECTED=true
     *  right before DISCONNECTED during USB teardown. */
    @Volatile private var pendingConnectRunnable: Runnable? = null
    /** Token of the currently-pending debounced handleDisconnect runnable. Used to
     *  cancel the DISCONNECT action when a CONNECTED rising edge arrives right after
     *  (USB re-enumeration from a mode / ADB change). Without this, the transient
     *  DISCONNECTED fired during re-enumeration runs handleDisconnect → turns ADB
     *  OFF, then the subsequent CONNECTED turns it back ON — the "ADB flickers ~3x
     *  before settling" bug. */
    @Volatile private var pendingDisconnectRunnable: Runnable? = null

    // The provider atomically claims each request ID once.
    private var activeChoice: PendingApplyPayload? = null
    private var choicesObserver: android.database.ContentObserver? = null
    // Until when a CONNECTED edge is treated as a re-enumeration caused by a config
    // change (mode/ADB toggle) rather than a fresh plug. See REENUM_SUPPRESS_MS.
    @Volatile private var suppressConnectUntilMs: Long = 0L
    @Volatile private var authTransitionUntilMs: Long = 0L
    /** Status-page changes are already a user decision; their bus reset must not start another chooser. */
    private var liveTransitionUntilElapsedMs = 0L

    // ---- Lock-deferral of the chooser (setting chooserWhileLocked=false) ----
    // When the USB mode chooser can't be shown while locked, we remember the pending
    // request and re-launch it once the user unlocks. A single pending slot is enough:
    // at most one request can be dialogged at a time, and it's cleared on disconnect
    // / cancel / new connect.
    //
    // We deliberately DO NOT hook ACTION_USER_PRESENT: on modern Android that protected
    // broadcast is frequently not delivered to dynamically-registered system_server
    // receivers (observed on NothingOS / Android 16), so unlock would never fire. Instead
    // we poll the keyguard state on the main handler (~500 ms) until unlocked, then launch.
    @Volatile private var deferredRequest: ChooserRequest? = null
    @Volatile private var deferredPollGeneration: Int = 0
    private var deferredPollRunnable: Runnable? = null

    /** A pending chooser launch: the preselected mode + ADB state to seed into the UI. */
    private data class ChooserRequest(val mode: UsbMode, val adb: Boolean)

    private companion object {
        /**
         * Debounce window (ms) for handleConnect. An onUsbState(true) has to
         *  "survive" this long before we actually launch the chooser. If a
         *  DISCONNECT event arrives in the meantime, the pending runnable is
         *  torn down and nothing fires. 300 ms is well below user-perceptible
         *  latency but long enough to absorb the USB teardown fake-positive. */
        private const val CONNECT_DEBOUNCE_MS = 300L

        /** Debounce window (ms) for handleDisconnect. A DISCONNECTED edge must
         *  "survive" this long before we turn ADB off. This is the symmetric
         *  guard to [CONNECT_DEBOUNCE_MS]: applying the chosen mode/ADB
         *  re-enumerates the USB gadget, which the kernel reports as a brief
         *  DISCONNECTED → CONNECTED pair. Without the debounce, the transient
         *  DISCONNECTED runs handleDisconnect and kills ADB, then CONNECTED
         *  re-enables it — the reported "ADB blinks ~3x before staying on".
         *  A genuine unplug never re-connects, so it still turns ADB off (just
         *  imperceptibly later). */
        private const val DISCONNECT_DEBOUNCE_MS = 800L

        private const val CHANNEL_ID = "usb_chooser"
        private const val NOTIF_TAG = "com.tiger.usbmanager.chooser"


        /** Window (ms) after applying a config (or turning ADB off) during which a
         *  CONNECTED event is treated as a gadget re-enumeration rather than a new
         *  plug, so the chooser is NOT re-shown. Changing USB mode / ADB forces a bus
         *  reset that the kernel reports as DISCONNECTED → CONNECTED; without this the
         *  user sees the chooser flash again right after confirming. */
        private const val REENUM_SUPPRESS_MS = 3_000L
        private const val LIVE_REENUM_SUPPRESS_MS = 12_000L
        private const val AUTH_REENUM_SUPPRESS_MS = 30_000L
        private const val AUTH_SESSION_TIMEOUT_MS = 85_000L

        /** Interval (ms) at which we re-check whether the keyguard is unlocked while a
         *  chooser is deferred. Must be short enough to feel instant after unlocking. */
        private const val LOCK_UNLOCK_POLL_MS = 500L
        /** Guard so the poll never runs forever if the user never unlocks (~60 s). */
        private const val LOCK_UNLOCK_MAX_ATTEMPTS = 120
    }

    /**
     * Called by SystemServerReceiver whenever an ACTION_CHOOSER_CLOSED broadcast
     * arrives (i.e. the chooser activity is closed via any path). [outcome] is
     * one of "confirmed" | "cancelled" | "dismissed".
     */
    fun onChooserClosed(token: Int, outcome: String) {
        env.info("[WATCHER] onChooserClosed token=$token outcome=$outcome")
        handler.post {
            if (token != pendingChooserToken) return@post
            if (outcome != "confirmed") {
                invalidatePendingChoice()
                env.info("[WATCHER] chooser $outcome; request invalidated")
            }
            cancelChooserNotification()
            pendingChooserToken = 0
        }
    }

    /** Called after a configuration is accepted; the chooser also verifies actual state first. */
    fun onChooserApplied(mode: UsbMode, adb: Boolean) {
        env.info("[WATCHER] onChooserApplied mode=$mode adb=$adb")
        handler.post {
            val now = System.currentTimeMillis()

            val settings = runCatching { hostClient.settings() }
                .onFailure { env.warn("[AUTH] settings lookup after chooser failed", it) }
                .getOrNull()
            suppressConnectUntilMs =
                now + if (settings?.authEnabled == true) AUTH_REENUM_SUPPRESS_MS else REENUM_SUPPRESS_MS
        }
    }

    override fun onUsbState(connected: Boolean) {
        handler.post { processUsbState(connected) }
    }

    /** Must run on the same main handler BEFORE calling a USB/ADB setter, including partially failed setters. */
    @androidx.annotation.MainThread
    fun onLiveConfigApplying() {
        if (!lastConnected && controller.physicalUsbConnected() != true) return
        settingsRetry.cancel()
        liveTransitionUntilElapsedMs = android.os.SystemClock.elapsedRealtime() + LIVE_REENUM_SUPPRESS_MS
        pendingConnectRunnable?.let(handler::removeCallbacks)
        pendingConnectRunnable = null
        clearTransitionRetry()
        cancelDeferredChooser()
        invalidatePendingChoice()
        // Discard an older automatic recognition result: the status page has superseded its decision.
        authGeneration += 1
        authTransitionUntilMs = 0L
        cancelChooserNotification()
        dismissChooserActivity()
        pendingChooserToken = 0
        env.info("[WATCHER] status-page decision: protecting USB re-enumeration before applying")
    }

    private fun processUsbState(connected: Boolean) {
        env.info("[WATCHER] onUsbState($connected) called; lastConnected=$lastConnected")
        if (connected == lastConnected) {
            env.info("[WATCHER] no state change; debounced connected=$connected")
            return
        }
        settingsRetry.cancel()
        lastConnected = connected
        if (connected) {
            // CONNECTED rising edge — debounce before running policy. This
            // absorbs the well-known OEM fake-positive where CONNECTED=true
            // fires 10 ms before DISCONNECTED during cable-unplug teardown.
            // A rising edge ALSO cancels any pending disconnect debounce: it
            // proves the preceding DISCONNECTED was just re-enumeration, so we
            // must NOT have turned ADB off (that was the flicker root cause).
            val pendingDisc = pendingDisconnectRunnable
            if (pendingDisc != null) {
                handler.removeCallbacks(pendingDisc)
                pendingDisconnectRunnable = null
                env.info("[WATCHER] rising edge cancelled pending disconnect debounce (re-enumeration; ADB left alone)")
            }
            val token = Runnable {
                pendingConnectRunnable = null
                runCatching {
                    env.info("[WATCHER] debounced connected=true survived ${CONNECT_DEBOUNCE_MS}ms; running handleConnect")
                    handleConnect()
                }.onFailure { env.error("[WATCHER] handleConnect FAILED after debounce", it) }
            }
            pendingConnectRunnable = token
            handler.postDelayed(token, CONNECT_DEBOUNCE_MS)
            env.info("[WATCHER] USB rising edge scheduled handleConnect after ${CONNECT_DEBOUNCE_MS}ms debounce")
        } else {
            // FALLING edge: cancel any pending CONNECT runnable first (it was
            // a false positive), then debounce handleDisconnect so a re-enumerating
            // DISCONNECT (immediately followed by CONNECT) doesn't turn ADB off.
            val pending = pendingConnectRunnable
            if (pending != null) {
                handler.removeCallbacks(pending)
                pendingConnectRunnable = null
                env.info("[WATCHER] USB falling edge cancelled pending handleConnect debounce (ghost connect suppressed)")
            }
            val token = Runnable {
                pendingDisconnectRunnable = null
                runCatching { handleDisconnect() }
                    .onFailure { env.error("[WATCHER] handleDisconnect FAILED", it) }
            }
            pendingDisconnectRunnable = token
            handler.postDelayed(token, DISCONNECT_DEBOUNCE_MS)
            env.info("[WATCHER] USB falling edge scheduled handleDisconnect after ${DISCONNECT_DEBOUNCE_MS}ms debounce")
        }
    }

    private fun settingsForEdge(connected: Boolean): ModuleSettingsSnapshot? {
        val snapshot = runCatching { hostClient.settings() }
            .onFailure { env.warn("[WATCHER] settings unavailable, keeping USB and ADB unchanged: ${it.message}") }
            .getOrNull()
        return settingsRetry.resolve(snapshot) {
            if (lastConnected != connected) return@resolve
            runCatching { if (connected) handleConnect() else handleDisconnect() }
                .onFailure { env.error("[WATCHER] USB settings retry failed", it) }
        }
    }

    private fun handleConnect() {
        env.info("[WATCHER] handleConnect ENTER")
        if (android.os.SystemClock.elapsedRealtime() < liveTransitionUntilElapsedMs) {
            env.info("[WATCHER] status-page USB re-enumeration; retaining the user's choice")
            return
        }
        // A CONNECTED edge that arrives right after we applied a config (or turned
        // ADB off) is the gadget re-enumerating, not a fresh cable plug — skip the
        // chooser so the user doesn't see it flash again after confirming.
        val now = System.currentTimeMillis()
        if (now < suppressConnectUntilMs) {
            env.info("[WATCHER] suppressing chooser: re-enumeration window active (${suppressConnectUntilMs - now}ms left)")
            if (needsPostTransitionDecision) retryAfterAppTransition()
            return
        }
        val ctx = env.systemContext ?: run {
            env.warn("[WATCHER] systemContext not ready; skipping connect handling")
            return
        }
        env.info("[WATCHER] systemContext available: uid=${android.os.Process.myUid()}")

        // Use authenticated computer settings when available; otherwise prompt.
        val settings = settingsForEdge(connected = true) ?: return
        if (settings.usbPromptMode == UsbPromptMode.OFF) {
            clearTransitionRetry()
            return
        }
        if (now < settings.authTransitionUntilMs) {
            // App pairing can finish early; read its current deadline on each edge.
            suppressConnectUntilMs = now + CONNECT_DEBOUNCE_MS
            needsPostTransitionDecision = true
            env.info("[AUTH] suppressing chooser during app-requested gadget transition")
            retryAfterAppTransition()
            return
        }
        if (applyGameDnd(ctx, settings)) return
        if (settings.authEnabled) {
            authTransitionUntilMs = now + AUTH_SESSION_TIMEOUT_MS
            suppressConnectUntilMs = authTransitionUntilMs
            env.info("[AUTH] authenticating computer before deciding whether to show chooser")
            val generation = ++authGeneration
            val session = System.nanoTime().takeIf { it != 0L } ?: 1L
            currentAuthSession = session
            UsbAuthRuntime.start(env, hostClient, settings, session) { outcome ->
                handler.post {
                    if (generation != authGeneration) return@post
                    currentAuthSession = 0L
                    if (outcome is UsbAuthRuntime.Outcome.Timeout) UsbAuthRuntime.cancel(env, hostClient, session)
                    val current = runCatching { hostClient.settings() }
                        .onFailure { env.warn("[AUTH] settings lookup after recognition failed; using prior snapshot", it) }
                        .getOrDefault(settings)
                    authTransitionUntilMs = 0L
                    suppressConnectUntilMs = 0L
                    if (!lastConnected) return@post
                    if (current.usbPromptMode == UsbPromptMode.OFF) {
                        clearTransitionRetry()
                        return@post
                    }
                    if (System.currentTimeMillis() < current.authTransitionUntilMs) {
                        env.info("[AUTH] app gadget transition still active; retrying after it completes")
                        needsPostTransitionDecision = true
                        retryAfterAppTransition()
                    } else {
                        if (current.authEnabled) handleAuthenticationResult(ctx, current, outcome)
                        else {
                            clearTransitionRetry()
                            requestChoice(ctx, current)
                        }
                    }
                }
            }
            return
        }
        clearTransitionRetry()
        env.info("[WATCHER] → ASK user preselect=${settings.defaultMode} adb=${settings.defaultAdb}")

        requestChoice(ctx, settings)
    }

    /** A connection skipped during app pairing/restore needs another decision even
     * if the gadget never emits a second CONNECTED edge. Re-read the deadline each
     * second because the app shortens it as soon as pairing finishes. */
    private fun retryAfterAppTransition() {
        transitionRetryRunnable?.let(handler::removeCallbacks)
        val retry = Runnable {
            transitionRetryRunnable = null
            if (needsPostTransitionDecision && lastConnected) handleConnect()
        }
        transitionRetryRunnable = retry
        handler.postDelayed(retry, 1_000L)
    }

    private fun clearTransitionRetry() {
        needsPostTransitionDecision = false
        transitionRetryRunnable?.let(handler::removeCallbacks)
        transitionRetryRunnable = null
    }

    private fun handleAuthenticationResult(
        ctx: Context,
        settings: ModuleSettingsSnapshot,
        outcome: UsbAuthRuntime.Outcome,
    ) {
        if (applyGameDnd(ctx, settings)) return
        clearTransitionRetry()
        val now = System.currentTimeMillis()
        authTransitionUntilMs = now + REENUM_SUPPRESS_MS
        suppressConnectUntilMs = authTransitionUntilMs
        if (outcome is UsbAuthRuntime.Outcome.Known && outcome.mode != null) {
            env.info("[AUTH] applying saved configuration for ${outcome.id.take(12)}: ${outcome.mode} adb=${outcome.adb}")
            if (runCatching { controller.applyConfig(outcome.mode, outcome.adb) }.getOrDefault(false)) {
                onChooserApplied(outcome.mode, outcome.adb)
                return
            }
            env.warn("[AUTH] saved configuration could not be applied; showing chooser")
        }
        requestChoice(ctx, settings)
    }

    @Suppress("DEPRECATION")
    private fun foregroundPackage(ctx: Context): String? = runCatching {
        if (isScreenLocked(ctx)) return@runCatching null
        val power = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (power?.isInteractive != true) return@runCatching null
        // This call runs with system_server's UID, not the module app's task visibility.
        val manager = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        manager.getRunningTasks(1).firstOrNull()?.topActivity?.packageName
    }.onFailure { env.warn("[GAME_DND] foreground lookup failed; keeping normal chooser policy", it) }.getOrNull()

    private fun applyGameDnd(ctx: Context, settings: ModuleSettingsSnapshot): Boolean {
        if (!settings.usbPromptMode.dialogEnabled || !settings.gameDndEnabled || settings.gameDndPackages.isEmpty()) return false
        val foreground = foregroundPackage(ctx)
        val config = GameDndPolicy.configuration(
            settings.gameDndEnabled, settings.gameDndPackages, foreground,
            settings.gameDndUseDefault, settings.defaultMode, settings.defaultAdb,
        ) ?: return false
        clearTransitionRetry()
        cancelDeferredChooser()
        // With both switches on, a game gets a notification instead of an automatic change.
        val notification = settings.usbPromptMode.prompt(inGame = true)
        if (notification != null) {
            launchChooser(ctx, ChooserRequest(settings.defaultMode, settings.defaultAdb),
                settings.copy(usbPromptMode = notification))
            return true
        }
        invalidatePendingChoice()
        cancelChooserNotification()
        dismissChooserActivity()
        val now = System.currentTimeMillis()
        // Set guards before applying: switching USB functions can emit disconnects
        // synchronously, and must not be mistaken for another cable insertion.
        authTransitionUntilMs = now + REENUM_SUPPRESS_MS
        suppressConnectUntilMs = authTransitionUntilMs
        val applied = runCatching { controller.applyConfig(config.mode, config.adb) }
            .onFailure { env.warn("[GAME_DND] USB configuration failed", it) }.getOrDefault(false)
        if (!applied) {
            env.warn("[GAME_DND] configuration failed; falling back to charging with debugging off")
            runCatching { controller.applyConfig(UsbMode.CHARGING, false) }
                .onFailure { env.warn("[GAME_DND] charging fallback failed", it) }
        }
        env.info("[GAME_DND] foreground=$foreground mode=${config.mode} adb=${config.adb} applied=$applied; chooser suppressed")
        return true
    }

    private fun requestChoice(ctx: Context, settings: ModuleSettingsSnapshot) {
        cancelDeferredChooser()
        val request = ChooserRequest(settings.defaultMode, settings.defaultAdb)
        // A secret notification stays in the shade until unlock, even on long locks.
        if (UsbPromptPolicy.deferDialog(settings.usbPromptMode, settings.chooserWhileLocked, isScreenLocked(ctx))) {
            deferChooserUntilUnlock(ctx, request)
        } else {
            launchChooser(ctx, request, settings)
        }
    }

    private fun isScreenLocked(ctx: Context): Boolean {
        return runCatching {
            val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: run {
                env.warn("[WATCHER] KeyguardManager unavailable; assuming unlocked")
                return@runCatching false
            }
            km.isKeyguardLocked
        }.getOrDefault(false)
    }

    /**
     * Defers [request] until the user unlocks, by polling the keyguard state on the
     * main handler. Unlock is detected via [isScreenLocked] flipping to false, then we
     * launch the previously-stored chooser. Any previously deferred request is dropped.
     */
    private fun deferChooserUntilUnlock(ctx: Context, request: ChooserRequest) {
        cancelDeferredChooser()
        deferredRequest = request
        val generation = ++deferredPollGeneration
        env.info("[WATCHER] defer chooser (gen=$generation): polling keyguard every ${LOCK_UNLOCK_POLL_MS}ms up to ${LOCK_UNLOCK_MAX_ATTEMPTS} attempts")
        val runnable = object : Runnable {
            private var attempts = 0
            override fun run() {
                if (generation != deferredPollGeneration) return  // superseded
                attempts++
                if (attempts > LOCK_UNLOCK_MAX_ATTEMPTS) {
                    env.warn("[WATCHER] lock-poll exhausted after $attempts tries; dropping deferred chooser")
                    cancelDeferredChooser()
                    return
                }
                if (!isScreenLocked(ctx)) {
                    val req = deferredRequest
                    cancelDeferredChooser()
                    if (req == null) return
                    env.info("[WATCHER] keyguard unlocked after ${attempts} polls; launching deferred chooser")
                    runCatching { launchChooser(ctx, req) }
                        .onFailure { env.error("[WATCHER] deferred launchChooser threw", it) }
                } else {
                    handler.postDelayed(this, LOCK_UNLOCK_POLL_MS)
                }
            }
        }
        deferredPollRunnable = runnable
        handler.postDelayed(runnable, LOCK_UNLOCK_POLL_MS)
    }

    /** Drops any deferred chooser (disconnect/new connect) and stops the lock poll. */
    private fun cancelDeferredChooser() {
        deferredPollGeneration += 1
        deferredRequest = null
        val runnable = deferredPollRunnable ?: return
        deferredPollRunnable = null
        handler.removeCallbacks(runnable)
    }

    /** Track transition checks like the regular debounce so the next connection cancels them. */
    private fun retryDisconnect(remainingMs: Long) {
        pendingDisconnectRunnable?.let(handler::removeCallbacks)
        val retry = Runnable {
            pendingDisconnectRunnable = null
            if (!lastConnected) runCatching { handleDisconnect() }
                .onFailure { env.error("[WATCHER] disconnect retry failed", it) }
        }
        pendingDisconnectRunnable = retry
        handler.postDelayed(retry, remainingMs.coerceIn(0L, 1_000L) + 50L)
    }

    private fun handleDisconnect() {
        val liveRemaining = liveTransitionUntilElapsedMs - android.os.SystemClock.elapsedRealtime()
        if (liveRemaining > 0L && controller.physicalUsbConnected() != false) {
            // A reset can exceed the ordinary 800 ms disconnect debounce. Keep ADB and the guard intact.
            retryDisconnect(liveRemaining)
            return
        }
        // A reported physical unplug clears the guard immediately; ROMs without port status use the bounded timeout.
        liveTransitionUntilElapsedMs = 0L
        // A request belonging to an unplugged cable must never be applied later.
        invalidatePendingChoice()
        // Dismiss any lingering chooser FullScreenIntent notification so an
        // unhandled chooser doesn't stay on the lock screen / notification shade.
        cancelChooserNotification()
        // And explicitly tell any on-screen chooser activity to finish itself —
        // otherwise the window (launched via startActivity) stays up after unplug.
        dismissChooserActivity()
        pendingChooserToken = 0
        // Drop any lock-deferred chooser: the cable is gone, no point re-launching
        // on a later unlock.
        cancelDeferredChooser()
        env.info("[WATCHER] handleDisconnect: chooser session invalidated")
        // A local transition already requires a retry. Don't also schedule a provider retry.
        val authRemaining = authTransitionUntilMs - System.currentTimeMillis()
        if (authRemaining > 0L) {
            retryDisconnect(authRemaining)
            return
        }
        val settings = settingsForEdge(connected = false)
        val transitionUntil = settings?.authTransitionUntilMs ?: 0L
        if (System.currentTimeMillis() < transitionUntil) {
            // Do not cache the app deadline: pairing shortens it on completion.
            env.info("[AUTH] ignoring disconnect edge during gadget transition")
            retryDisconnect(transitionUntil - System.currentTimeMillis())
            return
        }
        clearTransitionRetry()
        authGeneration += 1
        suppressConnectUntilMs = 0L

        UsbAuthRuntime.cancel(env, hostClient, currentAuthSession)
        currentAuthSession = 0L

        // Always invalidate the disconnected session, even if the provider isn't ready yet.
        if (settings == null) return
        env.info("[WATCHER] settings: defaultMode=${settings.defaultMode} defaultAdb=${settings.defaultAdb} disconnectAutoOffAdb=${settings.disconnectAutoOffAdb}")

        // Honor the "拔线自动关ADB" setting unconditionally on a real cable unplug.
        // There is deliberately NO grace/"ADB just turned on" exemption here: the
        // user has stated via the disconnectAutoOffAdb toggle that ADB must be off
        // once the cable is pulled. Transient re-enumeration during mode/ADB changes
        // is already absorbed by the CONNECT_DEBOUNCE / DISCONNECT_DEBOUNCE / rising-
        // edge-cancel machinery, so an unconditional auto-off never kills ADB that
        // legitimately reconnects within the same plug.
        val turnAdbOff: Boolean = settings.disconnectAutoOffAdb
        env.info("[WATCHER] decision: turnAdbOff=$turnAdbOff")
        if (turnAdbOff) {
            env.info("[WATCHER] → Turning ADB OFF (framework + adbd)")
            val ok = runCatching { controller.setAdbEnabled(false) }
                .onFailure { env.error("[WATCHER] setAdbEnabled(false) FAILED", it) }
                .getOrDefault(false)
            env.info("[WATCHER] setAdbEnabled(false) returned ok=$ok")
            // A completed disconnect ends the connection. A stable rising edge
            // after this is a new cable insertion; the connect debounce filters
            // transient teardown edges without swallowing the next real plug.
        } else {
            env.info("[WATCHER] leaving ADB untouched (拔线自动关ADB is OFF)")
        }
    }

    private fun cancelChooserNotification() {
        val token = lastChooserNotificationToken
        if (token == 0) return
        val ctx = env.systemContext ?: return
        runCatching {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIF_TAG, token)
            lastChooserNotificationToken = 0
            env.info("[WATCHER] cancelled chooser notification token=$token")
        }.onFailure { env.warn("[WATCHER] failed to cancel chooser notification", it) }
    }

    private fun dismissChooserActivity() {
        val token = pendingChooserToken
        if (token == 0) return
        val ctx = env.systemContext ?: return
        runCatching {
            val intent = Intent(ModuleConstants.ACTION_DISMISS_CHOOSER).apply {
                `package` = ModuleConstants.MODULE_PACKAGE
                putExtra(ModuleConstants.EXTRA_TOKEN, token)
                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            }
            ctx.sendBroadcast(intent)
            env.info("[WATCHER] sent DISMISS_CHOOSER token=$token")
        }.onFailure { env.warn("[WATCHER] failed to send DISMISS_CHOOSER", it) }
    }

    @SuppressLint("MissingPermission") // Runs with system_server's UID and notification permissions.
    private fun launchChooser(ctx: Context, request: ChooserRequest, snapshot: ModuleSettingsSnapshot? = null) {
        if (android.os.SystemClock.elapsedRealtime() < liveTransitionUntilElapsedMs) return
        // Recheck after authentication or lock deferral: the foreground app and
        // settings may have changed since the initial cable insertion.
        val settings = snapshot ?: runCatching { hostClient.settings() }.getOrNull() ?: return
        if (snapshot == null && applyGameDnd(ctx, settings)) return
        val style = settings.usbPromptMode.prompt(inGame = false) ?: return
        cancelChooserNotification()
        invalidatePendingChoice()
        pendingChooserToken = java.security.SecureRandom().nextInt(Int.MAX_VALUE - 1) + 1
        val token = pendingChooserToken
        val connectedMode = if (style == UsbPromptMode.DIALOG) null
            else runCatching { UsbStatusMode.fromFunctions(controller.currentFunctions()) }.getOrNull()
        val connectedAdb = if (style == UsbPromptMode.DIALOG) null else runCatching {
            android.provider.Settings.Global.getInt(ctx.contentResolver, android.provider.Settings.Global.ADB_ENABLED) != 0
        }.getOrNull()
        if (!runCatching {
                hostClient.beginChooser(token, request.mode, request.adb, style, connectedMode, connectedAdb)
            }.getOrDefault(false)) {
            pendingChooserToken = 0
            env.warn("Chooser session could not be registered")
            return
        }
        if (style != UsbPromptMode.DIALOG) {
            // The module app owns this notification and its permission. No foreground
            // activity or full-screen fallback, even if notifications were disabled.
            env.info("[WATCHER] notification requested style=$style")
            return
        }
        env.info("[WATCHER] launchChooser token=$token preselect=${request.mode} adb=${request.adb}")

        val intent = Intent().apply {
            component = ComponentName(ModuleConstants.MODULE_PACKAGE, ModuleConstants.CHOOSER_ACTIVITY)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_BROUGHT_TO_FRONT or
                Intent.FLAG_RECEIVER_FOREGROUND
            putExtra(ModuleConstants.EXTRA_TOKEN, token)
            putExtra(ModuleConstants.EXTRA_USB_MODE, request.mode.wireValue)
            putExtra(ModuleConstants.EXTRA_ADB_ENABLED, request.adb)
        }
        env.info("[WATCHER] chooser intent component=${intent.component}")

        // ---- Path 1: direct startActivity (best-effort, works on older Android).
        //   On Android 14+ a startActivity from a system_server context may still be
        //   blocked despite the package-manager exemption; in that case this throws
        //   and we fall through to Path 2 (full-screen notification).
        val directOk = runCatching { ctx.startActivity(intent) }.onSuccess {
            env.info("[WATCHER] Chooser launched (startActivity direct) token=$token")
        }.onFailure {
            env.warn("[WATCHER] startActivity FAILED token=$token msg=${it.message}", it)
        }.isSuccess

        if (!directOk) {
            // ---- Path 2: high-priority Notification + fullScreenIntent.
            env.info("[WATCHER] Falling back to Notification FullScreenIntent token=$token")
            runCatching {
                val strings = moduleNotificationContext(ctx)
                ensureNotificationChannel(ctx, strings)
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val pi = PendingIntent.getActivity(
                    ctx,
                    token,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val title = strings.getString(R.string.chooser_notification_title)
                val text = strings.getString(R.string.chooser_notification_text)
                val notif = Notification.Builder(ctx, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setCategory(Notification.CATEGORY_EVENT)
                    .setVisibility(Notification.VISIBILITY_SECRET)
                    .setOngoing(false)
                    .setAutoCancel(true)
                    .setFullScreenIntent(pi, true)
                    .setContentIntent(pi)
                    .build()
                nm.notify(NOTIF_TAG, token, notif)
                lastChooserNotificationToken = token
                env.info("[WATCHER] FullScreenIntent notification posted token=$token")
            }.onFailure {
                env.error("[WATCHER] Failed to post FullScreenIntent notification token=$token", it)
            }
        }

        // Also consume a request submitted during activity launch.
        applyPendingChoice()
    }

    private fun ensureNotificationChannel(ctx: Context, strings: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val existing = nm.getNotificationChannel(CHANNEL_ID)
            val channel = existing ?: NotificationChannel(
                CHANNEL_ID,
                strings.getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                enableLights(false)
                enableVibration(false)
                setShowBadge(true)
            }
            // Refresh labels after language changes; preserve the user's channel settings.
            channel.name = strings.getString(R.string.notification_channel_name)
            channel.description = strings.getString(R.string.notification_channel_desc)
            nm.createNotificationChannel(channel)
            env.info("[WATCHER] Notification channel $CHANNEL_ID created OK")
        }.onFailure {
            env.warn("[WATCHER] Could not create notification channel", it)
        }
    }

    /**
     * Resolves a module-APK string resource while running inside system_server. The
     * system_server Context's resources map to the framework, not our APK, so we must
     * open a package-scoped Context for the module to read its own strings. Resolve
     * it for each notification so language changes do not leave cached English text.
     */
    @SuppressLint("MissingPermission") // Runs as system_server, which can read app locales.
    private fun moduleNotificationContext(ctx: Context): Context {
        val configuration = Configuration(ctx.resources.configuration)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                ctx.getSystemService(LocaleManager::class.java)
                    .getApplicationLocales(ModuleConstants.MODULE_PACKAGE)
            }.onSuccess { locales ->
                if (!locales.isEmpty) configuration.setLocales(locales)
            }.onFailure { env.warn("[WATCHER] Could not read module language", it) }
        }
        return ctx.createPackageContext(ModuleConstants.MODULE_PACKAGE, 0).withDisplayLanguage(configuration)
    }

    /** Content notifications replace the old polling deadline and time-window deduplication. */
    fun observePendingChoices(context: Context) {
        if (choicesObserver != null) return
        val observer = object : android.database.ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) { applyPendingChoice() }
        }
        runCatching {
            context.contentResolver.registerContentObserver(
                com.tiger.usbmanager.bridge.UsbBridgeContract.PENDING_APPLY_URI, false, observer)
            choicesObserver = observer
            applyPendingChoice()
        }.onFailure { env.warn("USB request observation unavailable", it) }
    }

    fun applyPendingChoice(requestId: String? = null) {
        handler.post {
            if (activeChoice != null) return@post
            val payload = runCatching { hostClient.getAndClearPendingApply(requestId) }.getOrNull() ?: return@post
            val mode = UsbMode.entries.firstOrNull { it.wireValue == payload.modeWire }
            if (mode == null || payload.chooserToken != pendingChooserToken || !lastConnected || controller.physicalUsbConnected() == false) {
                runCatching { hostClient.publishApplyResult(payload.requestId, ModuleConstants.RESULT_LIVE_FAILED) }
                return@post
            }
            activeChoice = payload
            // Protect re-enumeration before the setter, including partial failures.
            liveTransitionUntilElapsedMs = android.os.SystemClock.elapsedRealtime() + LIVE_REENUM_SUPPRESS_MS
            suppressConnectUntilMs = System.currentTimeMillis() + LIVE_REENUM_SUPPRESS_MS
            val applied = runCatching { controller.applyConfig(mode, payload.adb) }
                .onFailure { env.warn("USB choice application failed", it) }.getOrDefault(false)
            if (!applied) finishChoice(payload, mode, false)
            else verifyChoice(payload, mode, android.os.SystemClock.elapsedRealtime() + 10_000L)
        }
    }

    private fun verifyChoice(payload: PendingApplyPayload, mode: UsbMode, deadline: Long) {
        if (activeChoice?.requestId != payload.requestId) return
        if (runCatching { hostClient.applyResult(payload.requestId) }.getOrDefault(ModuleConstants.RESULT_LIVE_FAILED) != 0) {
            activeChoice = null
            applyPendingChoice()
            return
        }
        val unplugged = payload.chooserToken != pendingChooserToken || controller.physicalUsbConnected() == false
        val actualMode = runCatching {
            controller.currentFunctions()?.let(com.tiger.usbmanager.policy.UsbStatusMode::fromFunctions)
        }.getOrNull()
        val actualAdb = runCatching {
            android.provider.Settings.Global.getInt(env.requireContext().contentResolver,
                android.provider.Settings.Global.ADB_ENABLED) != 0
        }.getOrNull()
        val success = !unplugged && actualMode == mode && actualAdb == payload.adb
        if (success || unplugged || android.os.SystemClock.elapsedRealtime() >= deadline) {
            finishChoice(payload, mode, success)
        } else handler.postDelayed({ verifyChoice(payload, mode, deadline) }, 200L)
    }

    private fun finishChoice(payload: PendingApplyPayload, mode: UsbMode, success: Boolean) {
        if (activeChoice?.requestId != payload.requestId) return
        activeChoice = null
        if (success) onChooserApplied(mode, payload.adb)
        runCatching { hostClient.publishApplyResult(payload.requestId,
            if (success) ModuleConstants.RESULT_LIVE_APPLIED else ModuleConstants.RESULT_LIVE_FAILED) }
            .onFailure { env.warn("USB result delivery failed", it) }
        applyPendingChoice()
    }

    private fun invalidatePendingChoice() {
        activeChoice?.let { payload ->
            runCatching { hostClient.publishApplyResult(payload.requestId, ModuleConstants.RESULT_LIVE_FAILED) }
        }
        activeChoice = null
        runCatching { hostClient.closeChooser(pendingChooserToken) }
    }
}
