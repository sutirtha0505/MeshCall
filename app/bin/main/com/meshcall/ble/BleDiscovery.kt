package com.meshcall.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import com.meshcall.core.Identity
import com.meshcall.core.Permissions
import com.meshcall.core.Protocol
import com.meshcall.core.toHex
import com.meshcall.core.utf8Truncate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/** A MeshCall phone seen over BLE. [device] is what we connect to for the GATT invite. */
data class Peer(
    val id: String,
    val name: String,
    val device: BluetoothDevice,
    val rssi: Int,
    val lastSeen: Long,
)

/**
 * Advertises this phone and scans for others.
 *
 * Advertising packet: our 128-bit service UUID (so scanners can filter on it).
 * Scan response:      manufacturer data = [4-byte id][UTF-8 name, <= 20 bytes].
 */
@SuppressLint("MissingPermission") // callers check Permissions.hasRequired() before start()
class BleDiscovery(private val context: Context, private val identity: Identity) {

    private val adapter get() = context.getSystemService(BluetoothManager::class.java)?.adapter
    private val main = Handler(Looper.getMainLooper())
    private val peerMap = ConcurrentHashMap<String, Peer>()

    private val _peers = MutableStateFlow<List<Peer>>(emptyList())
    val peers: StateFlow<List<Peer>> = _peers.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    @Volatile private var advertising = false
    @Volatile private var scanning = false
    private var scanStartedAt = 0L

    fun start() {
        main.post {
            if (!Permissions.hasRequired(context) || adapter?.isEnabled != true) return@post
            if (!advertising) startAdvertising()
            if (!scanning) startScanning()
            _running.value = advertising || scanning
            main.removeCallbacks(prune)
            main.postDelayed(prune, PRUNE_INTERVAL_MS)
            main.removeCallbacks(rescanTick)
            main.postDelayed(rescanTick, SCAN_CYCLE_MS)
        }
    }

    /**
     * Fresh scan now (the "refresh" button). Android allows 5 scan starts per 30 s per app, so this is
     * ignored if the last one was very recent. The periodic cycle stays well under the limit.
     */
    fun rescan() {
        main.post { restartScan() }
    }

    private fun restartScan() {
        if (!scanning || adapter?.isEnabled != true) return
        if (SystemClock.elapsedRealtime() - scanStartedAt < MIN_RESTART_GAP_MS) return
        stopScanning()
        startScanning()
    }

    /** Every [SCAN_CYCLE_MS]: restart the scan. Some phones stop reporting a device they've already seen until the scan restarts. */
    private val rescanTick = object : Runnable {
        override fun run() {
            restartScan()
            main.postDelayed(this, SCAN_CYCLE_MS)
        }
    }

    fun stop() {
        main.post {
            main.removeCallbacks(prune)
            main.removeCallbacks(rescanTick)
            stopAdvertising()
            stopScanning()
            peerMap.clear()
            publish()
            _running.value = false
        }
    }

    /** Call after the display name changes so the new name is broadcast. */
    fun restartAdvertising() {
        main.post {
            if (!advertising) return@post
            stopAdvertising()
            startAdvertising()
        }
    }

    fun peer(id: String): Peer? = peerMap[id]

    // ------------------------------------------------------------------ advertising

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            Log.i(TAG, "Advertising as ${identity.name.value} (${identity.id})")
        }

        override fun onStartFailure(errorCode: Int) {
            Log.e(TAG, "Advertising failed: $errorCode")
            if (errorCode != ADVERTISE_FAILED_ALREADY_STARTED) advertising = false
        }
    }

    private fun startAdvertising() {
        val advertiser = adapter?.bluetoothLeAdvertiser
        if (advertiser == null) {
            Log.e(TAG, "This phone can't advertise over BLE")
            return
        }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true) // the caller connects to our GATT server
            .build()
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(Protocol.SERVICE_UUID))
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .build()
        val payload = identity.idBytes + identity.name.value.utf8Truncate(Protocol.MAX_ADVERTISED_NAME_BYTES)
        val scanResponse = AdvertiseData.Builder()
            .addManufacturerData(Protocol.MANUFACTURER_ID, payload)
            .setIncludeDeviceName(false)
            .build()
        runCatching { advertiser.startAdvertising(settings, data, scanResponse, advertiseCallback) }
            .onSuccess { advertising = true }
            .onFailure { Log.e(TAG, "startAdvertising threw", it) }
    }

    private fun stopAdvertising() {
        if (!advertising) return
        runCatching { adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback) }
        advertising = false
    }

    // ------------------------------------------------------------------ scanning

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = handle(result)
        override fun onBatchScanResults(results: MutableList<ScanResult>) = results.forEach(::handle)
        override fun onScanFailed(errorCode: Int) {
            Log.e(TAG, "Scan failed: $errorCode")
            if (errorCode != SCAN_FAILED_ALREADY_STARTED) scanning = false
        }
    }

    private fun handle(result: ScanResult) {
        val payload = result.scanRecord?.getManufacturerSpecificData(Protocol.MANUFACTURER_ID) ?: return
        if (payload.size < 4) return
        val id = payload.copyOfRange(0, 4).toHex()
        if (id == identity.id) return
        val name = String(payload, 4, payload.size - 4, Charsets.UTF_8).ifBlank { "Phone-${id.take(4).uppercase()}" }
        peerMap[id] = Peer(id, name, result.device, result.rssi, SystemClock.elapsedRealtime())
        publish()
    }

    private fun startScanning() {
        val scanner = adapter?.bluetoothLeScanner ?: return
        val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(Protocol.SERVICE_UUID)).build())
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()
        runCatching { scanner.startScan(filters, settings, scanCallback) }
            .onSuccess {
                scanning = true
                scanStartedAt = SystemClock.elapsedRealtime()
            }
            .onFailure { Log.e(TAG, "startScan threw", it) }
    }

    private fun stopScanning() {
        if (!scanning) return
        runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCallback) }
        scanning = false
    }

    // ------------------------------------------------------------------ peer list

    private val prune = object : Runnable {
        override fun run() {
            val cutoff = SystemClock.elapsedRealtime() - PEER_TTL_MS
            if (peerMap.values.removeIf { it.lastSeen < cutoff }) publish()
            main.postDelayed(this, PRUNE_INTERVAL_MS)
        }
    }

    private fun publish() {
        // Sorted by name (not RSSI) so the list doesn't jump around while you're about to tap it.
        _peers.value = peerMap.values.sortedWith(compareBy<Peer> { it.name.lowercase() }.thenBy { it.id })
    }

    private companion object {
        const val TAG = "BleDiscovery"
        /** Not heard from in this long = gone from the nearby list. */
        const val PEER_TTL_MS = 10_000L
        const val PRUNE_INTERVAL_MS = 2_000L
        const val SCAN_CYCLE_MS = 10_000L
        const val MIN_RESTART_GAP_MS = 6_500L
    }
}
