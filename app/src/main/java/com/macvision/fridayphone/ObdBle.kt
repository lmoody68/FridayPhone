package com.macvision.fridayphone

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Native BLE ELM327 client for the zero-tap "Hey Friday, diagnose my car" flow.
 *
 * Web Bluetooth (the A.C.E. web app) needs a user TAP to pick the dongle, so it can't be hands-free. This
 * is the native Android BLE equivalent: it finds the Veepeak OBDCheck BLE+ (an ELM327 BLE adapter), opens
 * a GATT serial channel, and runs the SAME ELM327 conversation the web app proved on Les's 2017 Audi Q7 —
 * AT init + Mode 01 PIDs + Mode 03 DTCs + Mode 09 VIN. READ-ONLY: it only ever sends query commands.
 *
 * The decode/verdict/report brain lives in [CarDiagnostic]; this class is just the pipe: connect, send a
 * command, return the raw ELM text up to the '>' prompt, disconnect. All GATT calls are async (delivered on
 * a binder thread); [send] blocks the caller's worker thread on a latch the callback releases.
 */
class ObdBle(private val ctx: Context) {

    class ObdException(val code: String, msg: String) : Exception(msg)

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null

    private val readyLatch = CountDownLatch(1)
    @Volatile private var ready = false
    @Volatile private var failCode: String? = null

    // ── response accumulation (ELM replies end with the '>' prompt) ──
    private val rxLock = Object()
    private val rxBuf = StringBuilder()

    private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    // Known ELM327-BLE serial profiles (write UUID, notify UUID), probed in order; else generic discovery.
    private data class Profile(val svc: UUID, val tx: UUID, val rx: UUID)
    private fun u16(x: Int): UUID = UUID.fromString(String.format("0000%04x-0000-1000-8000-00805f9b34fb", x))
    private val profiles by lazy {
        listOf(
            Profile(u16(0xFFF0), u16(0xFFF2), u16(0xFFF1)),   // Veepeak / very common (write FFF2, notify FFF1)
            Profile(u16(0xFFF0), u16(0xFFF1), u16(0xFFF2)),
            Profile(u16(0xFFE0), u16(0xFFE1), u16(0xFFE1)),   // HM-10 style (single char r/w+notify)
            Profile(
                UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e"),
                UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e"),
                UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
            )
        )
    }

    // ── public API ───────────────────────────────────────────────────────────
    /** Find the dongle, connect, discover the serial channel, and run the ELM init. Throws ObdException. */
    @SuppressLint("MissingPermission")
    fun connect(timeoutMs: Long = 20000L) {
        val bm = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            ?: throw ObdException("no-bt", "no Bluetooth service")
        val adapter = bm.adapter ?: throw ObdException("no-bt", "no Bluetooth adapter")
        if (!adapter.isEnabled) throw ObdException("bt-off", "Bluetooth is off")

        val dev = try {
            adapter.bondedDevices?.firstOrNull { nameMatches(it.name) }   // a paired Veepeak connects fastest
        } catch (e: SecurityException) {
            throw ObdException("perm", "Bluetooth permission not granted")
        } ?: scanFor(adapter, timeoutMs)

        Log.i(ListenerService.TAG, "OBD: connecting to ${safeName(dev)} ${dev.address}")
        try {
            gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                dev.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
            else dev.connectGatt(ctx, false, cb)
        } catch (e: SecurityException) {
            throw ObdException("perm", "Bluetooth permission not granted")
        }
        if (!readyLatch.await(timeoutMs, TimeUnit.MILLISECONDS) || !ready) {
            close()
            throw ObdException(failCode ?: "connect", "couldn't open the serial channel")
        }
        // ELM327 init — identical to the web app's proven sequence.
        send("ATZ", 3000); send("ATE0"); send("ATL0"); send("ATS0"); send("ATSP0")
        Log.i(ListenerService.TAG, "OBD: ELM ready")
    }

    /** Send one ELM command, return the raw reply text up to the '>' prompt (or "TIMEOUT"). */
    @SuppressLint("MissingPermission")
    fun send(cmd: String, timeoutMs: Long = 5000L): String {
        val g = gatt ?: return "NO_GATT"
        val w = writeChar ?: return "NO_CHAN"
        // Prefer write-without-response when the dongle supports it (faster); else write-with-response.
        val noResp = (w.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        val wtype = if (noResp) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        synchronized(rxLock) { rxBuf.setLength(0) }
        val bytes = (cmd + "\r").toByteArray(Charsets.US_ASCII)
        var i = 0
        while (i < bytes.size) {                               // chunk to a BLE-safe 20 bytes
            val chunk = bytes.copyOfRange(i, minOf(i + 20, bytes.size))
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeCharacteristic(w, chunk, wtype)
                } else {
                    @Suppress("DEPRECATION")
                    run {
                        w.writeType = wtype
                        w.value = chunk
                        g.writeCharacteristic(w)
                    }
                }
            } catch (e: SecurityException) {
                return "PERM_ERR"
            }
            i += 20
            if (i < bytes.size) SystemClock.sleep(15)
        }
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        synchronized(rxLock) {
            while (rxBuf.indexOf(">") < 0) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0) break                       // never wait(0) — that blocks forever
                try { rxLock.wait(remaining) } catch (_: InterruptedException) {}
            }
            return if (rxBuf.isNotEmpty()) rxBuf.toString() else "TIMEOUT"
        }
    }

    @SuppressLint("MissingPermission")
    fun close() {
        try { gatt?.disconnect() } catch (_: Exception) {}
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null; writeChar = null; notifyChar = null
    }

    // ── device discovery ───────────────────────────────────────────────────────
    private fun nameMatches(name: String?): Boolean {
        val n = name?.lowercase() ?: return false
        return n.contains("veepeak") || n.contains("obd") || n.contains("vlink") ||
            n.contains("elm") || n.contains("carista") || n.contains("ios-vlink")
    }

    @SuppressLint("MissingPermission")
    private fun safeName(d: BluetoothDevice): String =
        try { d.name ?: "(unnamed)" } catch (_: SecurityException) { "(unnamed)" }

    @SuppressLint("MissingPermission")
    private fun scanFor(adapter: BluetoothAdapter, timeoutMs: Long): BluetoothDevice {
        val scanner = adapter.bluetoothLeScanner ?: throw ObdException("no-scan", "no BLE scanner")
        val latch = CountDownLatch(1)
        val foundRef = java.util.concurrent.atomic.AtomicReference<BluetoothDevice?>(null)
        val serviceHit = setOf(u16(0xFFF0), u16(0xFFE0))
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val d = result.device ?: return
                val byName = nameMatches(try { d.name } catch (_: SecurityException) { null })
                val bySvc = result.scanRecord?.serviceUuids?.any { serviceHit.contains(it.uuid) } == true
                if (byName || bySvc) {
                    foundRef.compareAndSet(null, d)
                    latch.countDown()
                }
            }
            override fun onScanFailed(errorCode: Int) {
                Log.w(ListenerService.TAG, "OBD scan failed $errorCode")
                latch.countDown()
            }
        }
        try {
            scanner.startScan(callback)
        } catch (e: SecurityException) {
            throw ObdException("perm", "Bluetooth scan permission not granted")
        }
        try { latch.await(timeoutMs, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
        try { scanner.stopScan(callback) } catch (_: Exception) {}
        return foundRef.get() ?: throw ObdException("not-found", "no OBD adapter found")
    }

    // ── GATT callback ──────────────────────────────────────────────────────────
    private val cb = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothGatt.STATE_CONNECTED) {
                try { g.requestMtu(185) } catch (_: Exception) {}   // more bytes per notify; discovery follows
                try { g.discoverServices() } catch (e: SecurityException) { fail("perm") }
            } else if (newState == BluetoothGatt.STATE_DISCONNECTED) {
                if (!ready) fail("disconnected")
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) { /* informational */ }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) { fail("services"); return }
            var tx: BluetoothGattCharacteristic? = null
            var rx: BluetoothGattCharacteristic? = null
            // 1) known profiles
            for (p in profiles) {
                val svc = g.getService(p.svc) ?: continue
                val t = svc.getCharacteristic(p.tx); val r = svc.getCharacteristic(p.rx)
                if (t != null && r != null) { tx = t; rx = r; break }
            }
            // 2) generic: any service exposing a writable char + a notifiable char
            if (tx == null || rx == null) {
                for (svc in g.services) {
                    var w: BluetoothGattCharacteristic? = null
                    var n: BluetoothGattCharacteristic? = null
                    for (c in svc.characteristics) {
                        val pr = c.properties
                        if (w == null && (pr and BluetoothGattCharacteristic.PROPERTY_WRITE != 0 ||
                                pr and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0)) w = c
                        if (n == null && (pr and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0 ||
                                pr and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0)) n = c
                    }
                    if (w != null && n != null) { tx = w; rx = n; break }
                }
            }
            if (tx == null || rx == null) { fail("no-serial"); return }
            writeChar = tx; notifyChar = rx
            try {
                g.setCharacteristicNotification(rx, true)
                val cccd = rx.getDescriptor(CCCD)
                if (cccd != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    } else {
                        @Suppress("DEPRECATION")
                        run {
                            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            g.writeDescriptor(cccd)
                        }
                    }
                    // readiness is signalled from onDescriptorWrite; fall through as a backstop below
                } else {
                    markReady()
                }
            } catch (e: SecurityException) { fail("perm") }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid == CCCD) markReady()
        }

        // API < 33
        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            onRx(c.value)
        }

        // API >= 33
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            onRx(value)
        }
    }

    private fun markReady() {
        if (!ready) { ready = true; readyLatch.countDown() }
    }

    private fun fail(code: String) {
        failCode = code
        readyLatch.countDown()
    }

    private fun onRx(value: ByteArray?) {
        if (value == null || value.isEmpty()) return
        val s = String(value, Charsets.US_ASCII)
        synchronized(rxLock) {
            rxBuf.append(s)
            if (rxBuf.indexOf(">") >= 0) rxLock.notifyAll()
        }
    }
}
