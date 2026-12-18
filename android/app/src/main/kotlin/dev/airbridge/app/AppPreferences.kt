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

    private val _autoAcceptTrustedFiles =
        MutableStateFlow(prefs.getBoolean(KEY_AUTO_ACCEPT_FILES, false))
    val autoAcceptTrustedFiles: StateFlow<Boolean> = _autoAcceptTrustedFiles.asStateFlow()

    fun setAutoCopyOtp(value: Boolean) {
        _autoCopyOtp.value = value
        prefs.edit().putBoolean(KEY_AUTO_COPY_OTP, value).apply()
    }

    fun setClipboardSync(value: Boolean) {
        _clipboardSync.value = value
        prefs.edit().putBoolean(KEY_CLIPBOARD_SYNC, value).apply()
    }

    fun setAutoAcceptTrustedFiles(value: Boolean) {
        _autoAcceptTrustedFiles.value = value
        prefs.edit().putBoolean(KEY_AUTO_ACCEPT_FILES, value).apply()
    }

    private companion object {
        const val FILE_NAME = "airbridge_preferences"
        const val KEY_AUTO_COPY_OTP = "autoCopyOtp"
        const val KEY_CLIPBOARD_SYNC = "clipboardSync"
        const val KEY_AUTO_ACCEPT_FILES = "autoAcceptTrustedFiles"
    }
}
