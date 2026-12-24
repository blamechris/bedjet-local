package com.blamechris.bedjetlocal.data

import android.content.Context
import com.blamechris.bedjetlocal.ui.SettingsStore

/** Same private preferences file as the ownership record. Nothing here is sent anywhere. */
class PrefsSettings(context: Context) : SettingsStore {
    private val prefs = context.applicationContext.getSharedPreferences("bedjet_local", Context.MODE_PRIVATE)

    override var daemonAddress: String?
        get() = prefs.getString("daemon_address", null)
        set(value) {
            prefs.edit().apply { if (value.isNullOrBlank()) remove("daemon_address") else putString("daemon_address", value) }.apply()
        }

    override var simulator: Boolean
        get() = prefs.getBoolean("simulator", false)
        set(value) {
            prefs.edit().putBoolean("simulator", value).apply()
        }
}
