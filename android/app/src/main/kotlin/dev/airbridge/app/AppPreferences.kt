package dev.airbridge.app

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** User-visible switches, persisted in private SharedPreferences. */
class AppPreferences(context: Context) {
    private val prefs = context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    private val _autoCopyOtp = MutableStateFlow(prefs.getBoolean(KEY_AUTO_COPY_OTP, true))
    val autoCopyOtp: StateFlow<Boolean> = _autoCopyOtp.asStateFlow()

    private val _clipboardSync = MutableStateFlow(prefs.getBoolean(KEY_CLIPBOARD_SYNC, true))
    val clipboardSync: StateFlow<Boolean> = _clipboardSync.asStateFlow()

    private val _callsFromMac = MutableStateFlow(prefs.getBoolean(KEY_CALLS_FROM_MAC, false))
    val callsFromMac: StateFlow<Boolean> = _callsFromMac.asStateFlow()

    private val _autoAcceptTrustedFiles =
        MutableStateFlow(prefs.getBoolean(KEY_AUTO_ACCEPT_FILES, true))
    val autoAcceptTrustedFiles: StateFlow<Boolean> = _autoAcceptTrustedFiles.asStateFlow()

    private val _bleFallbackEnabled =
        MutableStateFlow(prefs.getBoolean(KEY_BLE_FALLBACK, true))
    val bleFallbackEnabled: StateFlow<Boolean> = _bleFallbackEnabled.asStateFlow()

    private val _relayEnabled = MutableStateFlow(prefs.getBoolean(KEY_RELAY_ENABLED, false))
    val relayEnabled: StateFlow<Boolean> = _relayEnabled.asStateFlow()

    private val _relayUrl = MutableStateFlow(prefs.getString(KEY_RELAY_URL, "").orEmpty())
    val relayUrl: StateFlow<String> = _relayUrl.asStateFlow()

    private val _transportMode =
        MutableStateFlow(TransportMode.fromWire(prefs.getString(KEY_TRANSPORT_MODE, null)))
    val transportMode: StateFlow<TransportMode> = _transportMode.asStateFlow()

    private val _mutedNotificationPackages = MutableStateFlow(
        prefs.getStringSet(KEY_MUTED_NOTIFICATION_PACKAGES, null)?.toSet() ?: emptySet()
    )
    val mutedNotificationPackages: StateFlow<Set<String>> =
        _mutedNotificationPackages.asStateFlow()

    private val _vivoBackgroundSetupDone =
        MutableStateFlow(prefs.getBoolean(KEY_VIVO_BACKGROUND_SETUP_DONE, false))

    /** The user confirmed vivo Autostart and background power on the Home prompt. */
    val vivoBackgroundSetupDone: StateFlow<Boolean> = _vivoBackgroundSetupDone.asStateFlow()

    fun setVivoBackgroundSetupDone(value: Boolean) {
        _vivoBackgroundSetupDone.value = value
        prefs.edit().putBoolean(KEY_VIVO_BACKGROUND_SETUP_DONE, value).apply()
    }

    fun setAutoCopyOtp(value: Boolean) {
        _autoCopyOtp.value = value
        prefs.edit().putBoolean(KEY_AUTO_COPY_OTP, value).apply()
    }

    fun setClipboardSync(value: Boolean) {
        _clipboardSync.value = value
        prefs.edit().putBoolean(KEY_CLIPBOARD_SYNC, value).apply()
    }

    fun setCallsFromMac(value: Boolean) {
        _callsFromMac.value = value
        prefs.edit().putBoolean(KEY_CALLS_FROM_MAC, value).apply()
    }

    fun setAutoAcceptTrustedFiles(value: Boolean) {
        _autoAcceptTrustedFiles.value = value
        prefs.edit().putBoolean(KEY_AUTO_ACCEPT_FILES, value).apply()
    }

    fun setBleFallbackEnabled(value: Boolean) {
        _bleFallbackEnabled.value = value
        prefs.edit().putBoolean(KEY_BLE_FALLBACK, value).apply()
    }

    fun setRelayEnabled(value: Boolean) {
        _relayEnabled.value = value
        prefs.edit().putBoolean(KEY_RELAY_ENABLED, value).apply()
    }

    fun setRelayUrl(value: String) {
        _relayUrl.value = value
        prefs.edit().putString(KEY_RELAY_URL, value).apply()
    }

    fun setTransportMode(mode: TransportMode) {
        _transportMode.value = mode
        prefs.edit().putString(KEY_TRANSPORT_MODE, mode.wire).apply()
    }

    fun isPackageMuted(packageName: String): Boolean =
        _mutedNotificationPackages.value.contains(packageName)

    fun setPackageMuted(packageName: String, muted: Boolean) {
        val current = _mutedNotificationPackages.value
        val next = if (muted) current + packageName else current - packageName
        setMutedNotificationPackages(next)
    }

    fun setMutedNotificationPackages(packages: Set<String>) {
        val copy = HashSet(packages)
        _mutedNotificationPackages.value = copy.toSet()
        prefs.edit().putStringSet(KEY_MUTED_NOTIFICATION_PACKAGES, copy).apply()
    }

    private companion object {
        const val FILE_NAME = "airbridge_preferences"
        const val KEY_AUTO_COPY_OTP = "autoCopyOtp"
        const val KEY_CLIPBOARD_SYNC = "clipboardSync"
        const val KEY_CALLS_FROM_MAC = "callsFromMac"
        const val KEY_AUTO_ACCEPT_FILES = "autoAcceptTrustedFiles"
        const val KEY_BLE_FALLBACK = "bleFallbackEnabled"
        const val KEY_RELAY_ENABLED = "relayEnabled"
        const val KEY_RELAY_URL = "relayUrl"
        const val KEY_TRANSPORT_MODE = "transportMode"
        const val KEY_MUTED_NOTIFICATION_PACKAGES = "mutedNotificationPackages"
        const val KEY_VIVO_BACKGROUND_SETUP_DONE = "vivoBackgroundSetupDone"
    }
}
