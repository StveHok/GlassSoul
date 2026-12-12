package wtf.mahdi.glassesconnect.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Classic Bluetooth RFCOMM link to the glasses.
 * APK: com.xiaomi.wearable.spp.SystemClient uses createRfcommSocketToServiceRecord(SPP UUID) after createBond().
 */
@SuppressLint("MissingPermission")
class SppLink(
    private val device: BluetoothDevice,
    private val onBytes: (ByteArray) -> Unit,
    private val onClosed: (Throwable?) -> Unit,
) {
    @Volatile private var socket: BluetoothSocket? = null
    private val closed = AtomicBoolean()

    /** Blocking. Call from a background thread. */
    fun open() {
        BluetoothAdapter.getDefaultAdapter()?.cancelDiscovery()
        val s = device.createRfcommSocketToServiceRecord(SPP_UUID)
        socket = s
        s.connect()
    }

    /** Install the session before delivering any bytes or disconnect callbacks. */
    fun startReading() {
        val s = socket ?: throw IOException("Socket closed")
        Thread({ readLoop(s) }, "spp-read").start()
    }

    private fun readLoop(s: BluetoothSocket) {
        val buffer = ByteArray(16394)
        var error: Throwable? = null
        try {
            val input = s.inputStream
            while (!closed.get()) {
                val n = input.read(buffer)
                if (n < 0) break
                if (n > 0) onBytes(buffer.copyOf(n))
            }
        } catch (e: Exception) {
            error = e
        } finally {
            finish(error, notify = true)
        }
    }

    @Synchronized
    fun write(bytes: ByteArray) {
        if (closed.get()) throw IOException("Socket closed")
        try {
            val out = socket?.outputStream ?: throw IOException("Socket closed")
            out.write(bytes)
            out.flush()
        } catch (e: IOException) {
            finish(e, notify = true)
            throw e
        }
    }

    fun close() = finish(null, notify = false)

    private fun finish(error: Throwable?, notify: Boolean) {
        if (!closed.compareAndSet(false, true)) return
        runCatching { socket?.close() }
        socket = null
        if (notify) onClosed(error)
    }

    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}
