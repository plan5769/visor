package com.macedonga.visor.connection

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import com.macedonga.visor.core.transport.META_RFCOMM_SERVICE_UUID

/**
 * Resolves a stored glasses Bluetooth address against OS bonded devices.
 * Keeps [preferredAddress] when still bonded; otherwise returns the sole bonded
 * Meta glasses address to self-heal after unpair/re-pair or backup restore.
 */
object BondedAddressResolver {
    private val META_NAME = Regex("""(?i)(ray[- ]?ban|rb\s+meta|oakley\s+(meta|hstn|vanguard)|meta\s+(glasses|ray[- ]?ban|display))""")
    private val BAND_NAME = Regex("""(?i)(neural\s*band|\bband\b)""")

    @SuppressLint("MissingPermission")
    fun resolve(
        context: Context,
        preferredAddress: String?,
        note: (String) -> Unit = {},
    ): String? {
        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            return preferredAddress
        }
        val adapter = runCatching {
            context.getSystemService(BluetoothManager::class.java)?.adapter
        }.getOrNull() ?: return preferredAddress
        if (!adapter.isEnabled) return preferredAddress

        val bonded = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptyList())
        val preferred = preferredAddress?.takeIf { BluetoothAdapter.checkBluetoothAddress(it) }
        if (preferred != null) {
            val exact = bonded.firstOrNull { it.address.equals(preferred, ignoreCase = true) }
            if (exact != null) return exact.address
        }

        val candidates = bonded.filter(::isMetaGlasses)
        return when {
            candidates.size == 1 -> candidates[0].address
            candidates.size > 1 -> {
                note("multiple bonded Meta glasses (${candidates.joinToString { it.address }}); keeping $preferred")
                null
            }
            else -> {
                if (preferred != null) note("address $preferred is not bonded on this phone (no Meta glasses bonded)")
                null
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun isMetaGlasses(device: BluetoothDevice): Boolean {
        val name = runCatching { device.name }.getOrNull().orEmpty()
        if (BAND_NAME.containsMatchIn(name)) return false
        val hasUuid = runCatching {
            device.uuids?.any { it.uuid == META_RFCOMM_SERVICE_UUID } == true
        }.getOrDefault(false)
        if (hasUuid) return true
        return META_NAME.containsMatchIn(name)
    }
}
