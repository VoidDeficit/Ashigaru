package dev.ashigaru

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID

data class Found(val device: BluetoothDevice, val name: String, val rssi: Int)

data class GimbalState(
    val scanning: Boolean = false,
    val found: List<Found> = emptyList(),
    val connecting: String? = null,
    val connected: String? = null,
    val armed: Boolean = false,
    val attitude: Duml.Report.Attitude? = null,
    val asleep: Boolean? = null,
    val params: Map<Duml.Param, Int> = emptyMap(),
    val message: String? = null,
)

/**
 * One gimbal over Bluetooth LE. Movement is only sent while armed, at most every 66 ms, and falls back to
 * neutral when nobody asked for it within 300 ms. Losing the link disarms and reconnects by itself, with a
 * growing pause (0.5 s up to 5 s), until the user presses Trennen.
 */
@SuppressLint("MissingPermission") // asked for in MainActivity before any call
class Gimbal(context: Context) {
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(GimbalState())
    val state: StateFlow<GimbalState> = _state

    private var gatt: BluetoothGatt? = null
    private var write: BluetoothGattCharacteristic? = null
    private val splitter = Duml.Splitter()
    private var seq = 0
    private var loop: Job? = null

    /** The device we want to stay connected to; null after an explicit disconnect or a fresh scan. */
    private var target: Found? = null
    private var retry: Job? = null
    private var attempts = 0

    // Wanted stick and when it was last asked for.
    @Volatile private var wish = floatArrayOf(0f, 0f, 0f)
    @Volatile private var wishedAt = 0L
    private var neutralTail = 0

    companion object {
        const val DJI_COMPANY_ID = 0x08AA
        val NOTIFY: UUID = UUID.fromString("0000fff4-0000-1000-8000-00805f9b34fb")
        val WRITE: UUID = UUID.fromString("0000fff5-0000-1000-8000-00805f9b34fb")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val TICK_MS = 66L
        const val DEADMAN_MS = 300L
        const val NEUTRAL_TAIL = 5
        /** Never two frames closer than this, however often the follower asks. */
        const val MIN_GAP_MS = 30L
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(type: Int, r: ScanResult) {
            val name = r.scanRecord?.deviceName ?: r.device.name ?: return
            val dji = r.scanRecord?.getManufacturerSpecificData(DJI_COMPANY_ID) != null
            if (!Duml.isGimbal(name, dji)) return
            _state.update { s ->
                val rest = s.found.filter { it.device.address != r.device.address }
                s.copy(found = (rest + Found(r.device, name, r.rssi)).sortedByDescending { it.rssi })
            }
        }
    }

    fun scan() {
        val scanner = manager.adapter?.bluetoothLeScanner ?: return say("Bluetooth ist aus")
        retry?.cancel()
        retry = null
        target = null
        closeGatt()
        _state.update { GimbalState(scanning = true) }
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCallback)
        scope.launch {
            delay(6000)
            try {
                scanner.stopScan(scanCallback)
            } catch (_: Exception) {
            }
            _state.update { it.copy(scanning = false) }
        }
    }

    fun connect(f: Found) {
        manager.adapter?.bluetoothLeScanner?.let {
            try {
                it.stopScan(scanCallback)
            } catch (_: Exception) {
            }
        }
        retry?.cancel()
        retry = null
        target = f
        attempts = 0
        closeGatt()
        dial(f)
    }

    /** User disconnect: stops any reconnect attempts. */
    fun disconnect() {
        retry?.cancel()
        retry = null
        target = null
        closeGatt()
        _state.update { GimbalState(found = it.found) }
    }

    /** Sends the neutral frames and drops the current GATT link without touching [target]. */
    private fun closeGatt(neutral: Boolean = true) {
        loop?.cancel()
        loop = null
        val g = gatt
        if (g != null && write != null && neutral) {
            repeat(3) { send(Duml.Command.Stick(0f, 0f, 0f)) }
        }
        gatt = null
        write = null
        if (g != null) {
            try {
                g.disconnect()
            } catch (_: Exception) {
            }
            try {
                g.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun dial(f: Found) {
        closeGatt(neutral = false)
        _state.update { GimbalState(found = it.found, connecting = f.name) }
        val g = try {
            f.device.connectGatt(app, false, callback, BluetoothDevice.TRANSPORT_LE)
        } catch (_: Exception) {
            null
        }
        if (g == null) scheduleRetry(f) else gatt = g
    }

    /** Wait a little (0.5 s, 1 s, 2 s, 4 s, then 5 s) and try the same device again. */
    private fun scheduleRetry(f: Found) {
        if (target !== f) return
        retry?.cancel()
        val wait = (500L shl attempts.coerceAtMost(4)).coerceAtMost(5000L)
        attempts++
        retry = scope.launch {
            delay(wait)
            if (target === f && gatt == null) dial(f)
        }
    }

    fun arm(on: Boolean) {
        if (on && _state.value.connected == null) return
        stop()
        _state.update { it.copy(armed = on) }
    }

    /** Ask for this stick now; call again within 300 ms to keep it. */
    fun stick(pan: Float, tilt: Float) {
        if (!_state.value.armed) return
        wish = floatArrayOf(pan.coerceIn(-1f, 1f), tilt.coerceIn(-1f, 1f), 0f)
        wishedAt = System.currentTimeMillis()
        kick.trySend(Unit)
    }

    fun stop() {
        wish = floatArrayOf(0f, 0f, 0f)
        wishedAt = 0
        kick.trySend(Unit)
    }

    /** Wakes the send loop, so a new wish goes out now instead of at the next tick. */
    private val kick = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)

    fun center() {
        if (_state.value.armed) send(Duml.Command.Center)
    }

    fun sleep(on: Boolean) = send(Duml.Command.Sleep(on))

    fun set(param: Duml.Param, value: Int) = send(Duml.Command.SetParam(param, value))

    private fun say(text: String) = _state.update { it.copy(message = text) }

    @Synchronized
    private fun send(cmd: Duml.Command): Boolean {
        val g = gatt ?: return false
        val c = write ?: return false
        seq = (seq + 1) and 0xFFFF
        return try {
            g.writeCharacteristic(c, cmd.encode(seq), BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) == BluetoothStatusCodes.SUCCESS
        } catch (_: Exception) {
            false
        }
    }

    private fun startLoop() {
        loop?.cancel()
        loop = scope.launch {
            while (isActive) {
                val fresh = System.currentTimeMillis() - wishedAt <= DEADMAN_MS
                val v = if (_state.value.armed && fresh) wish else floatArrayOf(0f, 0f, 0f)
                val moving = v.any { it != 0f }
                if (moving) {
                    neutralTail = NEUTRAL_TAIL
                    send(Duml.Command.Stick(v[0], v[1], v[2]))
                } else if (neutralTail > 0) {
                    neutralTail--
                    send(Duml.Command.Stick(0f, 0f, 0f))
                }
                // Wait for the next tick or a new wish, whichever comes first, but never closer than MIN_GAP_MS.
                val sent = System.currentTimeMillis()
                kotlinx.coroutines.withTimeoutOrNull(TICK_MS) { kick.receive() }
                val gap = System.currentTimeMillis() - sent
                if (gap < MIN_GAP_MS) delay(MIN_GAP_MS - gap)
            }
        }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                // Stick frames need 22 bytes, the default MTU only carries 20.
                try {
                    g.requestMtu(247)
                } catch (_: Exception) {
                    g.disconnect()
                }
                return
            }
            if (newState != BluetoothProfile.STATE_DISCONNECTED) return
            loop?.cancel()
            loop = null
            if (gatt !== g) {
                try {
                    g.close()
                } catch (_: Exception) {
                }
                return
            }
            gatt = null
            write = null
            try {
                g.close()
            } catch (_: Exception) {
            }
            val t = target
            if (t != null) {
                val wasConnected = _state.value.connected != null
                _state.update {
                    GimbalState(
                        found = it.found, connecting = t.name,
                        message = if (wasConnected) "Verbindung zu ${t.name} verloren – verbinde neu …" else it.message,
                    )
                }
                scheduleRetry(t)
            } else {
                val was = _state.value.connected ?: _state.value.connecting
                _state.update {
                    GimbalState(found = it.found, message = if (was != null) "Verbindung zu $was verloren" else null)
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (gatt !== g) return
            if (mtu < 32) {
                say("Gimbal erlaubt nur $mtu Byte pro Paket")
                g.disconnect()
                return
            }
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (gatt !== g) return
            val chars = g.services.flatMap { it.characteristics }
            val n = chars.firstOrNull { it.uuid == NOTIFY }
            val w = chars.firstOrNull { it.uuid == WRITE }
            if (n == null || w == null) {
                say("Gimbal hat die erwarteten Kanäle nicht")
                g.disconnect()
                return
            }
            g.setCharacteristicNotification(n, true)
            n.getDescriptor(CCCD)?.let { g.writeDescriptor(it, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) }
            write = w
            val name = _state.value.connecting ?: target?.name ?: "Gimbal"
            attempts = 0
            retry?.cancel()
            retry = null
            _state.update {
                GimbalState(found = it.found, connected = name)
            }
            startLoop()
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            if (c.uuid != NOTIFY) return
            for (f in splitter.feed(value)) {
                when (val r = Duml.report(f)) {
                    is Duml.Report.Attitude -> _state.update { it.copy(attitude = r) }
                    is Duml.Report.Asleep -> _state.update { it.copy(asleep = r.on) }
                    is Duml.Report.Setting -> _state.update { it.copy(params = it.params + (r.param to r.value)) }
                    null -> {}
                }
            }
        }
    }
}
