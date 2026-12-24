package com.blamechris.bedjetlocal.data

import android.bluetooth.BluetoothAdapter
import android.content.Context
import com.blamechris.bedjetlocal.control.AttendedStore
import com.blamechris.bedjetlocal.control.OwnershipStore

private const val FILE = "bedjet_local"

/**
 * The one registered unit, in app-private storage. The manifest excludes all app data from
 * backup and device transfer, so the address never leaves this phone: an address recorded by
 * a deliberate physical test on one phone is not evidence on another.
 */
class PrefsOwnershipStore(context: Context) : OwnershipStore {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    override fun registeredAddress(): String? =
        prefs.getString(KEY_ADDRESS, null)?.takeIf { BluetoothAdapter.checkBluetoothAddress(it) }

    override fun register(address: String) {
        val normalised = address.uppercase()
        require(BluetoothAdapter.checkBluetoothAddress(normalised)) { "not a Bluetooth address" }
        prefs.edit().putString(KEY_ADDRESS, normalised).apply()
    }

    override fun forget() {
        // Attended confirmations describe a particular unit, so they go with it.
        prefs.edit().remove(KEY_ADDRESS).remove(KEY_ATTENDED).apply()
    }

    internal companion object {
        const val KEY_ADDRESS = "owned_address"
        const val KEY_ATTENDED = "attended_confirmed"
    }
}

/** Which upstream-only commands the registered unit has been seen to obey. */
class PrefsAttendedStore(context: Context) : AttendedStore {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    override fun isConfirmed(key: String): Boolean =
        prefs.getStringSet(PrefsOwnershipStore.KEY_ATTENDED, emptySet())?.contains(key) == true

    override fun markConfirmed(key: String) {
        val current = prefs.getStringSet(PrefsOwnershipStore.KEY_ATTENDED, emptySet()).orEmpty()
        prefs.edit().putStringSet(PrefsOwnershipStore.KEY_ATTENDED, current + key).apply()
    }
}
