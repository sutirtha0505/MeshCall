package com.meshcall.core

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The mesh runs on Bluetooth; Wi-Fi Direct is an optional fast lane on top.
 * Location: Android 10-11 can't BLE-scan with the Location switch off, and Android 10-12 refuse
 * every Wi-Fi Direct call (error 0) with it off, even with the permission granted.
 */
data class Radios(val bluetoothOn: Boolean, val wifiOn: Boolean, val locationOn: Boolean, val sdk: Int) {
    val bleNeedsLocation get() = sdk < Build.VERSION_CODES.S
    val wifiNeedsLocation get() = sdk < Build.VERSION_CODES.TIRAMISU

    /** Can join the mesh and call at all. */
    val ready get() = bluetoothOn && (locationOn || !bleNeedsLocation)

    /** Can use the Wi-Fi Direct fast lane. */
    val wifiBoost get() = wifiOn && (locationOn || !wifiNeedsLocation)

    /** Location is off where it matters for something. */
    val locationMissing get() = !locationOn && (bleNeedsLocation || (wifiOn && wifiNeedsLocation))
}

/** Tracks whether Bluetooth, Wi-Fi and Location are on. Wi-Fi Direct needs Wi-Fi ON, not connected. */
class RadioMonitor(private val context: Context) {
    private val bt = context.getSystemService(BluetoothManager::class.java)?.adapter
    private val wifi = context.getSystemService(WifiManager::class.java)
    private val location = context.getSystemService(LocationManager::class.java)

    private val _state = MutableStateFlow(read())
    val state: StateFlow<Radios> = _state.asStateFlow()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            _state.value = read()
        }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(LocationManager.MODE_CHANGED_ACTION)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun refresh() {
        _state.value = read()
    }

    private fun read() = Radios(
        bluetoothOn = bt?.isEnabled == true,
        wifiOn = wifi?.isWifiEnabled == true,
        locationOn = location?.isLocationEnabled == true,
        sdk = Build.VERSION.SDK_INT,
    )
}
