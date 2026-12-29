package com.tiger.usbmanager.bridge

import android.content.Context
import android.os.Bundle
import android.util.Log
import com.tiger.usbmanager.ModuleConstants
import com.tiger.usbmanager.policy.UsbMode
import com.tiger.usbmanager.policy.UsbPromptMode
import org.json.JSONObject

/**
 * system_server-side client for [HostProvider]. Settings, authentication sessions,
 * and the pending-apply mailbox are reached through [ContentResolver.call].
 */
class HostProviderClient(context: Context) {

    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver

    /**
     * Returns the given extras (or a new Bundle) stamped with the shared
     * BRIDGE_TOKEN so the exported provider can authorise mutating calls.
     */
    private fun tokenFor(existing: Bundle?): Bundle = (existing ?: Bundle()).apply {
        putString(UsbBridgeContract.KEY_BRIDGE_TOKEN, ModuleConstants.BRIDGE_TOKEN)
    }

    fun startAuth(id: Long): Boolean {
        val extras = tokenFor(Bundle().apply { putLong(UsbBridgeContract.KEY_AUTH_SESSION, id) })
        return runCatching {
            resolver.call(UsbBridgeContract.HOST_URI, UsbBridgeContract.METHOD_START_AUTH, null, extras)
                ?.getBoolean(UsbBridgeContract.KEY_RESULT, false) == true
        }.onFailure { Log.w(TAG, "[CLIENT] startAuth failed", it) }.getOrDefault(false)
    }

    /** Null means the worker is still authenticating this session. */
    fun authResult(id: Long): ProviderAuthResult? {
        val extras = tokenFor(Bundle().apply { putLong(UsbBridgeContract.KEY_AUTH_SESSION, id) })
        val bundle = resolver.call(UsbBridgeContract.HOST_URI, UsbBridgeContract.METHOD_GET_AUTH_RESULT, null, extras)
            ?: return null
        if (!bundle.getBoolean(UsbBridgeContract.KEY_AUTH_READY, false)) return null
        return ProviderAuthResult(
            bundle.getString(UsbBridgeContract.KEY_AUTH_STATUS).orEmpty(),
            bundle.getString(UsbBridgeContract.KEY_AUTH_ID).orEmpty(),
            bundle.getString(UsbBridgeContract.KEY_AUTH_LABEL).orEmpty(),
            UsbMode.entries.firstOrNull { it.wireValue == bundle.getString(UsbBridgeContract.KEY_AUTH_MODE) },
            bundle.getBoolean(UsbBridgeContract.KEY_AUTH_ADB, false),
            bundle.getString(UsbBridgeContract.KEY_AUTH_DETAIL).orEmpty(),
        )
    }

    fun cancelAuth(id: Long) {
        val extras = tokenFor(Bundle().apply { putLong(UsbBridgeContract.KEY_AUTH_SESSION, id) })
        resolver.call(UsbBridgeContract.HOST_URI, UsbBridgeContract.METHOD_CANCEL_AUTH, null, extras)
    }

    /** Missing preferences are not permission to change USB or stop adbd. */
    private fun Bundle?.requiredFlag(key: String): Boolean {
        check(this != null && containsKey(key)) { "Missing USB setting: $key" }
        return getBoolean(key)
    }

    /** During startup the provider may not yet have access to the user's settings. */
    fun settings(): ModuleSettingsSnapshot {
        Log.v(TAG, "[CLIENT] settings() call")
        val result = resolver.call(UsbBridgeContract.HOST_URI, UsbBridgeContract.METHOD_GET_SETTINGS, null, null)
        val mode = result?.getString(UsbBridgeContract.KEY_MODE).orEmpty()
        check(mode.isNotBlank()) { "USB settings unavailable" }
        val snap = ModuleSettingsSnapshot(
            defaultMode = UsbMode.fromWire(mode),
            defaultAdb = result.requiredFlag(UsbBridgeContract.KEY_ADB),
            disconnectAutoOffAdb = result.requiredFlag(UsbBridgeContract.KEY_DISCONNECT_AUTO_OFF),
            chooserWhileLocked = result?.getBoolean(UsbBridgeContract.KEY_CHOOSER_WHILE_LOCKED, false) ?: false,
            authEnabled = result?.getBoolean(UsbBridgeContract.KEY_AUTH_ENABLED, false) ?: false,
            authBackend = result?.getString(UsbBridgeContract.KEY_AUTH_BACKEND).orEmpty(),
            authTransitionUntilMs = result?.getLong(UsbBridgeContract.KEY_AUTH_TRANSITION_UNTIL, 0L) ?: 0L,
            gameDndEnabled = result?.getBoolean(UsbBridgeContract.KEY_GAME_DND_ENABLED, false) ?: false,
            gameDndPackages = result?.getStringArrayList(UsbBridgeContract.KEY_GAME_DND_PACKAGES)?.toSet().orEmpty(),
            gameDndUseDefault = result?.getBoolean(UsbBridgeContract.KEY_GAME_DND_USE_DEFAULT, false) ?: false,
            usbPromptMode = UsbPromptMode.fromWire(result?.getString(UsbBridgeContract.KEY_USB_PROMPT_MODE)),
        )
        Log.i(TAG, "[CLIENT] settings → $snap")
        return snap
    }

    // ---- Pending-apply fallback channel ----

    /**
     * Written by the chooser activity (UsbConfigSender) so system_server can
     * retrieve it even if ACTION_APPLY_USB_CONFIG broadcast was dropped.
     * Returns true if the provider acknowledged the write.
     */
    fun putPendingApply(payload: PendingApplyPayload): Boolean {
        val json = runCatching { payload.toJson() }.getOrNull() ?: return false
        val extras = tokenFor(Bundle().apply { putString(UsbBridgeContract.KEY_PENDING_JSON, json) })
        val result = runCatching {
            resolver.call(UsbBridgeContract.HOST_URI, UsbBridgeContract.METHOD_PUT_PENDING_APPLY, null, extras)
        }.onFailure { Log.e(TAG, "[CLIENT] putPendingApply FAILED", it) }.getOrNull()
        val ok = result?.getBoolean(UsbBridgeContract.KEY_RESULT, false) == true
        Log.i(TAG, "[CLIENT] putPendingApply ok=$ok len=${json.length}")
        return ok
    }

    /**
     * Polled by UsbStateWatcher after launching the chooser. Returns the payload
     * left by the chooser UI and clears it atomically, or null if nothing pending.
     */
    fun getAndClearPendingApply(requestId: String? = null): PendingApplyPayload? {
        val result = runCatching {
            resolver.call(UsbBridgeContract.HOST_URI, UsbBridgeContract.METHOD_GET_AND_CLEAR_PENDING_APPLY, requestId, tokenFor(null))
        }.onFailure { Log.e(TAG, "[CLIENT] getAndClearPendingApply FAILED", it) }.getOrNull()
        val json = result?.getString(UsbBridgeContract.KEY_RESULT) ?: return null
        val payload = runCatching { PendingApplyPayload.fromJson(json) }
            .onFailure { Log.w(TAG, "[CLIENT] getAndClearPendingApply parse FAILED", it) }
            .getOrNull()
        Log.i(TAG, "[CLIENT] getAndClearPendingApply → ${payload != null}")
        return payload
    }

    fun beginChooser(
        token: Int, mode: UsbMode, adb: Boolean, prompt: UsbPromptMode,
        connectedMode: UsbMode?, connectedAdb: Boolean?,
    ): Boolean =
        resolver.call(UsbBridgeContract.HOST_URI, UsbBridgeContract.METHOD_BEGIN_CHOOSER, null, Bundle().apply {
            putInt(UsbBridgeContract.KEY_CHOOSER_TOKEN, token)
            putString(UsbBridgeContract.KEY_MODE, mode.wireValue)
            putBoolean(UsbBridgeContract.KEY_ADB, adb)
            putString(UsbBridgeContract.KEY_USB_PROMPT_MODE, prompt.wireValue)
            connectedMode?.let { putString(UsbBridgeContract.KEY_CONNECTED_MODE, it.wireValue) }
            connectedAdb?.let { putBoolean(UsbBridgeContract.KEY_CONNECTED_ADB, it) }
        })?.getBoolean(UsbBridgeContract.KEY_RESULT) == true

    fun chooser(token: Int): Bundle? = resolver.call(UsbBridgeContract.HOST_URI,
        UsbBridgeContract.METHOD_GET_CHOOSER, token.toString(), null)

    fun closeChooser(token: Int) {
        resolver.call(UsbBridgeContract.HOST_URI, UsbBridgeContract.METHOD_CLOSE_CHOOSER, token.toString(), null)
    }

    fun publishApplyResult(id: String, result: Int) {
        resolver.call(UsbBridgeContract.HOST_URI, UsbBridgeContract.METHOD_SET_APPLY_RESULT, id,
            Bundle().apply { putInt(UsbBridgeContract.KEY_APPLY_RESULT, result) })
    }

    fun applyResult(id: String): Int = resolver.call(UsbBridgeContract.HOST_URI,
        UsbBridgeContract.METHOD_GET_APPLY_RESULT, id, null)?.getInt(UsbBridgeContract.KEY_APPLY_RESULT, 0) ?: 0

    private companion object {
        const val TAG = "USBManager"
    }
}

data class ProviderAuthResult(val status: String, val id: String, val label: String,
                              val mode: UsbMode?, val adb: Boolean, val detail: String)

/**
 * Full payload of the user's choice in the chooser, transported via the
 * ContentProvider pending-apply mailbox. Mirrors the extras of APPLY_USB_CONFIG
 * broadcast so the watcher can treat both paths identically.
 */
data class PendingApplyPayload(
    val modeWire: String,
    val adb: Boolean,
    /** Used to reset outcome/confirmed timers in UsbStateWatcher. */
    val confirmed: Boolean = true,
    val requestId: String,
    val chooserToken: Int,
) {
    // Explicit wire names preserve compatibility across app/hook versions without
    // field reflection or keeping the model's Kotlin implementation from R8.
    fun toJson(): String = JSONObject()
        .put("modeWire", modeWire)
        .put("adb", adb)
        .put("confirmed", confirmed)
        .put("requestId", requestId)
        .put("chooserToken", chooserToken)
        .toString()

    companion object {
        fun fromJson(json: String): PendingApplyPayload {
            val value = JSONObject(json)
            val mode = value.get("modeWire")
            val adb = value.opt("adb") ?: false
            val confirmed = value.opt("confirmed") ?: false
            require(mode is String && adb is Boolean && confirmed is Boolean)
            require(UsbMode.entries.any { it.wireValue == mode })
            val requestId = value.getString("requestId")
            require(requestId.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")))
            val chooserToken = value.getInt("chooserToken")
            require(chooserToken > 0)
            return PendingApplyPayload(mode, adb, confirmed, requestId, chooserToken)
        }
    }
}

/** Read-only settings snapshot delivered to system_server. */
data class ModuleSettingsSnapshot(
    val defaultMode: UsbMode,
    val defaultAdb: Boolean,
    val disconnectAutoOffAdb: Boolean,
    /** Whether the USB mode chooser may show while the device is locked. */
    val chooserWhileLocked: Boolean = false,
    val authEnabled: Boolean = false,
    val authBackend: String = "",
    val authTransitionUntilMs: Long = 0L,
    val gameDndEnabled: Boolean = false,
    val gameDndPackages: Set<String> = emptySet(),
    val gameDndUseDefault: Boolean = false,
    val usbPromptMode: UsbPromptMode = UsbPromptMode.DIALOG,
)
