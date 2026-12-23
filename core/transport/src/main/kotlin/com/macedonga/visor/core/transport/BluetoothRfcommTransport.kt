package com.macedonga.visor.core.transport

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** The service class UUID the glasses publish in SDP, SDP attribute 0x0001. SDP maps it to RFCOMM channel 7. */
val META_RFCOMM_SERVICE_UUID: UUID = UUID.fromString("8b0d2687-42a4-44cb-9436-fba3b9b96de2")

/** The byte pipe under AirShield, over Bluetooth Classic RFCOMM. */
private const val RFCOMM_OPEN_MS = 10_000L
private const val RFCOMM_INSECURE_MS = 6_000L
private const val RFCOMM_FALLBACK_WINDOW_MS = 4_000L

class BluetoothRfcommTransport(
    private val context: Context,
    private val address: String,
    private val wireLog: WireLog? = null,
) : Transport {

    @Volatile
    private var pendingSocket: BluetoothSocket? = null

    @Volatile
    private var socket: BluetoothSocket? = null

    @Volatile
    private var stream: SduStream? = null

    /** Counts closes, so a connect that was in flight when one happened does not undo it. */
    private val closes = AtomicInteger(0)

    // Every radio call below catches SecurityException.
    @SuppressLint("MissingPermission")
    override suspend fun connect() {
        val before = closes.get()
        withContext(Dispatchers.IO) {
            // Never leave the last socket open.
            shutSocket()
            val device = resolve()
            val startedAt = System.currentTimeMillis()
            val opening = try {
                openWithWatchdog(device, secure = true, before = before, timeoutMs = RFCOMM_OPEN_MS)
            } catch (first: TransportConnectException) {
                val fastFailure = System.currentTimeMillis() - startedAt < RFCOMM_FALLBACK_WINDOW_MS
                if (first.failure == ConnectFailure.NO_ANSWER && fastFailure && closes.get() == before && device.bondState == BluetoothDevice.BOND_BONDED) {
                    openWithWatchdog(device, secure = false, before = before, timeoutMs = RFCOMM_INSECURE_MS)
                } else {
                    throw first
                }
            }
            socket = opening
            stream = SduStream(opening.inputStream, opening.outputStream, wireLog)
        }
    }

    @SuppressLint("MissingPermission")
    private fun openWithWatchdog(
        device: BluetoothDevice,
        secure: Boolean,
        before: Int,
        timeoutMs: Long,
    ): BluetoothSocket {
        val opening = try {
            if (secure) device.createRfcommSocketToServiceRecord(META_RFCOMM_SERVICE_UUID)
            else device.createInsecureRfcommSocketToServiceRecord(META_RFCOMM_SERVICE_UUID)
        } catch (error: SecurityException) {
            throw permissionRefused(error)
        }
        pendingSocket = opening
        // Discovery and a connect attempt compete for the radio, and discovery wins.
        runCatching { adapter().cancelDiscovery() }
        val settled = AtomicBoolean(false)
        val timedOut = AtomicBoolean(false)
        val watchdog = Timer(true).apply {
            schedule(object : TimerTask() {
                override fun run() {
                    if (!settled.compareAndSet(false, true)) return
                    timedOut.set(true)
                    runCatching { opening.close() }
                }
            }, timeoutMs)
        }
        try {
            opening.connect()
            if (!settled.compareAndSet(false, true)) throw IOException("the watchdog closed the socket")
        } catch (error: SecurityException) {
            runCatching { opening.close() }
            if (pendingSocket === opening) pendingSocket = null
            throw permissionRefused(error)
        } catch (error: IOException) {
            runCatching { opening.close() }
            if (pendingSocket === opening) pendingSocket = null
            if (closes.get() != before) {
                throw TransportClosedException("the link was closed while it was opening")
            }
            val kind = if (secure) "RFCOMM" else "insecure RFCOMM"
            val why = if (timedOut.get()) "no answer in ${timeoutMs / 1000} s" else (error.message ?: "the glasses did not answer")
            throw TransportConnectException(
                ConnectFailure.NO_ANSWER,
                "$kind failed: $why",
                error,
            )
        } finally {
            watchdog.cancel()
        }
        if (pendingSocket === opening) pendingSocket = null
        if (closes.get() != before) {
            runCatching { opening.close() }
            throw TransportClosedException("the link was closed while it was opening")
        }
        return opening
    }

    override suspend fun send(frame: ByteArray) {
        withContext(Dispatchers.IO) { open().send(frame) }
    }

    override suspend fun receive(): ByteArray = withContext(Dispatchers.IO) { open().receive() }

    override fun handshakeDone() {
        stream?.encrypted = true
    }

    override fun close() {
        closes.incrementAndGet()
        shutSocket()
    }

    private fun shutSocket() {
        stream = null
        pendingSocket?.let { runCatching { it.close() } }
        pendingSocket = null
        socket?.let { runCatching { it.close() } }
        socket = null
    }

    private fun open(): SduStream = stream ?: throw TransportClosedException("not connected")

    private fun adapter(): BluetoothAdapter =
        context.getSystemService(BluetoothManager::class.java)?.adapter
            ?: throw TransportConnectException(
                ConnectFailure.BLUETOOTH_UNSUPPORTED,
                "this phone has no Bluetooth",
            )

    /** Address, permission, radio and bond, checked before any radio call. */
    @SuppressLint("MissingPermission")
    private fun resolve(): BluetoothDevice {
        if (!BluetoothAdapter.checkBluetoothAddress(address)) {
            throw TransportConnectException(
                ConnectFailure.BAD_ADDRESS,
                "$address is not a Bluetooth address",
            )
        }
        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED
        ) {
            throw permissionRefused(null)
        }
        val adapter = adapter()
        if (!adapter.isEnabled) {
            throw TransportConnectException(ConnectFailure.BLUETOOTH_OFF, "Bluetooth is off")
        }
        val device = try {
            adapter.getRemoteDevice(address)
        } catch (error: IllegalArgumentException) {
            throw TransportConnectException(
                ConnectFailure.BAD_ADDRESS,
                "$address is not a Bluetooth address",
                error,
            )
        }
        val bonded = try {
            device.bondState == BluetoothDevice.BOND_BONDED
        } catch (error: SecurityException) {
            throw permissionRefused(error)
        }
        if (!bonded) {
            throw TransportConnectException(
                ConnectFailure.NOT_PAIRED,
                "these glasses are not paired with this phone yet",
            )
        }
        return device
    }

    private fun permissionRefused(cause: Throwable?) = TransportConnectException(
        ConnectFailure.PERMISSION_REFUSED,
        "Visor is not allowed to use Bluetooth yet",
        cause,
    )
}
