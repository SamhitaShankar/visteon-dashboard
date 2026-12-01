package org.maplibre.navigation.android.example.visteon.ble

import android.content.Context
import android.content.SharedPreferences

/**
 * Persists user-authorized BLE peripheral devices by Bluetooth address.
 * Never pre-populates or hardcodes device MAC addresses.
 */
interface AuthorizedDeviceStore {
    fun isAuthorized(address: String?): Boolean
    fun authorizeDevice(address: String, name: String?)
    fun revokeDevice(address: String)
    fun getAuthorizedAddresses(): Set<String>
    fun clearAll()
}

class InMemoryAuthorizedDeviceStore : AuthorizedDeviceStore {
    private val authorized = LinkedHashMap<String, String?>()

    @Synchronized
    override fun isAuthorized(address: String?): Boolean {
        if (address.isNullOrBlank()) return false
        return authorized.containsKey(address.uppercase())
    }

    @Synchronized
    override fun authorizeDevice(address: String, name: String?) {
        if (address.isBlank()) return
        authorized[address.uppercase()] = name
    }

    @Synchronized
    override fun revokeDevice(address: String) {
        authorized.remove(address.uppercase())
    }

    @Synchronized
    override fun getAuthorizedAddresses(): Set<String> = authorized.keys.toSet()

    @Synchronized
    override fun clearAll() {
        authorized.clear()
    }
}

class SharedPreferencesAuthorizedDeviceStore(context: Context) : AuthorizedDeviceStore {
    private val prefs: SharedPreferences = context.applicationContext
        .getSharedPreferences("visteon_ble_authorized_devices", Context.MODE_PRIVATE)

    @Synchronized
    override fun isAuthorized(address: String?): Boolean {
        if (address.isNullOrBlank()) return false
        val set = prefs.getStringSet(KEY_ADDRESSES, emptySet()) ?: emptySet()
        return set.contains(address.uppercase())
    }

    @Synchronized
    override fun authorizeDevice(address: String, name: String?) {
        if (address.isBlank()) return
        val normalized = address.uppercase()
        val updated = (prefs.getStringSet(KEY_ADDRESSES, emptySet()) ?: emptySet()).toMutableSet()
        updated.add(normalized)
        prefs.edit()
            .putStringSet(KEY_ADDRESSES, updated)
            .putString("$KEY_NAME_PREFIX$normalized", name ?: "Unnamed BLE Device")
            .apply()
    }

    @Synchronized
    override fun revokeDevice(address: String) {
        val normalized = address.uppercase()
        val updated = (prefs.getStringSet(KEY_ADDRESSES, emptySet()) ?: emptySet()).toMutableSet()
        updated.remove(normalized)
        prefs.edit()
            .putStringSet(KEY_ADDRESSES, updated)
            .remove("$KEY_NAME_PREFIX$normalized")
            .apply()
    }

    @Synchronized
    override fun getAuthorizedAddresses(): Set<String> {
        return (prefs.getStringSet(KEY_ADDRESSES, emptySet()) ?: emptySet()).toSet()
    }

    @Synchronized
    override fun clearAll() {
        prefs.edit().clear().apply()
    }

    private companion object {
        const val KEY_ADDRESSES = "authorized_addresses"
        const val KEY_NAME_PREFIX = "name_"
    }
}
