package com.macedonga.visor.core.transport

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.bluetooth.BluetoothAdapter
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Holds a Bluetooth LE connection to the glasses, as the Meta app does. Pairing bonds them over both radios, so
 * the bonded device is reached over LE by its classic address with no scan (they do not advertise openly once
 * bonded); GATT auto-connect keeps the link up, and back up, whenever they are in reach. Asleep they drop RFCOMM
 * but keep LE, and the session opens its L2CAP channel on it.
 */
private const val LE_INITIAL_RETRY_MS = 2_000L
private const val LE_MAX_RETRY_MS = 15_000L

class LeKeeper(private val context: Context) {
    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _notes = MutableSharedFlow<String>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val notes: SharedFlow<String> = _notes.asSharedFlow()

    @Volatile private var device: BluetoothDevice? = null

    @Volatile var psm: Int? = null
        private set

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var epoch = 0
    private var backoffMs = LE_INITIAL_RETRY_MS
    private var retryTask: Runnable? = null

    @Volatile private var heldAddress: String? = null
    @Volatile private var released = true
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var highPriority = false

    fun note(text: String) {
        _notes.tryEmit("LE: $text")
    }

    /** Hold the bonded glasses at [address]; does nothing while they are already held. */
    @SuppressLint("MissingPermission")
    fun hold(address: String) {
        synchronized(lock) {
            if (!released && gatt != null && heldAddress?.equals(address, ignoreCase = true) == true) return
            released = false
            heldAddress = address
            backoffMs = LE_INITIAL_RETRY_MS
        }
        openGatt(address)
    }

    /** Force a fresh GATT handle for the currently held address. */
    fun reconnect() {
        val address = synchronized(lock) {
            if (released) return
            backoffMs = LE_INITIAL_RETRY_MS
            heldAddress
        } ?: return
        openGatt(address)
    }

    @SuppressLint("MissingPermission")
    private fun openGatt(address: String) {
        val old: BluetoothGatt?
        val myEpoch: Int
        synchronized(lock) {
            if (released || heldAddress?.equals(address, ignoreCase = true) != true) return
            myEpoch = ++epoch
            retryTask?.let(mainHandler::removeCallbacks)
            retryTask = null
            old = gatt
            gatt = null
            device = null
            psm = null
            _connected.value = false
        }
        old?.let {
            runCatching { it.disconnect() }
            runCatching { it.close() }
        }
        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            return note("no Bluetooth permission")
        }
        if (!BluetoothAdapter.checkBluetoothAddress(address)) {
            return note("invalid Bluetooth address: $address")
        }
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?: return note("no Bluetooth")
        if (!adapter.isEnabled) {
            return note("Bluetooth is off")
        }
        val found = runCatching { adapter.getRemoteDevice(address) }.getOrNull()
            ?: return note("cannot resolve $address")
        synchronized(lock) {
            if (released || epoch != myEpoch) return
            device = found
        }
        note("holding $address (bond ${found.bondState}, type ${found.type})")
        val created = runCatching {
            found.connectGatt(context, true, callback, BluetoothDevice.TRANSPORT_LE)
        }.getOrNull()
        if (created == null) {
            scheduleRetry("connectGatt returned null")
            return
        }
        val dropLate = synchronized(lock) {
            if (released || epoch != myEpoch) {
                true
            } else {
                gatt = created
                false
            }
        }
        if (dropLate) {
            runCatching { created.disconnect() }
            runCatching { created.close() }
        }
    }

    private fun scheduleRetry(reason: String) {
        val delayMs: Long
        val addr: String
        val myEpoch: Int
        synchronized(lock) {
            if (released) return
            addr = heldAddress ?: return
            myEpoch = epoch
            retryTask?.let(mainHandler::removeCallbacks)
            delayMs = backoffMs
            backoffMs = (backoffMs * 2L).coerceAtMost(LE_MAX_RETRY_MS)
            val task = Runnable {
                val shouldRun = synchronized(lock) {
                    !released && epoch == myEpoch && gatt == null && heldAddress?.equals(addr, ignoreCase = true) == true
                }
                if (shouldRun) openGatt(addr)
            }
            retryTask = task
            mainHandler.postDelayed(task, delayMs)
        }
        note("retrying $addr in ${delayMs / 1000.0}s ($reason)")
    }

    /**
     * A short connection interval while the glasses are awake, so previews and transfers move quickly over LE; a
     * relaxed one while they sleep, to spare both batteries.
     */
    fun fast(on: Boolean) {
        highPriority = on
        if (_connected.value) gatt?.let { prioritise(it) }
    }

    @SuppressLint("MissingPermission")
    private fun prioritise(g: BluetoothGatt) {
        val asked = g.requestConnectionPriority(if (highPriority) BluetoothGatt.CONNECTION_PRIORITY_HIGH else BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
        note("connection priority ${if (highPriority) "high" else "balanced"}${if (asked) "" else " refused"}")
    }

    @SuppressLint("MissingPermission")
    fun release() {
        val old: BluetoothGatt?
        synchronized(lock) {
            released = true
            epoch++
            heldAddress = null
            backoffMs = LE_INITIAL_RETRY_MS
            retryTask?.let(mainHandler::removeCallbacks)
            retryTask = null
            old = gatt
            gatt = null
            device = null
            psm = null
            _connected.value = false
        }
        old?.let {
            runCatching { it.disconnect() }
            runCatching { it.close() }
        }
    }

    private val callback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (synchronized(lock) { gatt !== g }) return
            val up = newState == BluetoothProfile.STATE_CONNECTED
            _connected.value = up
            note("connection ${if (up) "up" else "down"} (status $status)")
            if (!up) {
                psm = null
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    val shouldClose = synchronized(lock) {
                        if (gatt === g) {
                            gatt = null
                            true
                        } else {
                            false
                        }
                    }
                    if (shouldClose) {
                        runCatching { g.close() }
                        scheduleRetry("status $status")
                    }
                }
                return
            }
            synchronized(lock) {
                backoffMs = LE_INITIAL_RETRY_MS
                retryTask?.let(mainHandler::removeCallbacks)
                retryTask = null
            }
            // The faster radio: twice the throughput of 1M where both ends have it.
            runCatching {
                g.setPreferredPhy(BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED)
            }
            prioritise(g)
            if (psm == null) runCatching { g.discoverServices() }
        }

        override fun onPhyUpdate(g: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            if (synchronized(lock) { gatt !== g }) return
            note("phy tx $txPhy rx $rxPhy (status $status)")
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (synchronized(lock) { gatt !== g }) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                note("service discovery failed (status $status)")
                return
            }
            val characteristic = g.getService(META_LE_SERVICE)?.getCharacteristic(META_PSM_CHARACTERISTIC)
            if (characteristic == null) note("no PSM characteristic (status $status)") else runCatching { g.readCharacteristic(characteristic) }
        }

        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            if (synchronized(lock) { gatt !== g }) return
            if (status == BluetoothGatt.GATT_SUCCESS) psm = parsePsm(value)
            note("psm $psm (status $status)")
        }

        @Deprecated("Before Android 13 the value comes on the characteristic.")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            psm = characteristic.value?.let(::parsePsm)
            note("psm $psm (status $status)")
        }
    }
}
