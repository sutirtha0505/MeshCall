package com.meshcall.mesh

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import com.meshcall.ble.BleDiscovery
import com.meshcall.core.Identity
import com.meshcall.core.Protocol
import com.meshcall.core.idToInt
import java.util.concurrent.ConcurrentHashMap

/**
 * Bluetooth LE mesh links. Every phone runs a GATT server with one "mesh" characteristic and also
 * connects out to nearby phones, so it can hold several links at once (central and peripheral).
 * For each pair the phone with the lower id connects; the other one takes over if that doesn't
 * happen (e.g. the lower one is at its link limit).
 * Frames go over the air packed into MTU-sized chunks, see [ChunkPacker].
 */
@SuppressLint("MissingPermission") // callers check Permissions.hasRequired() before start()
class BleLinks(
    private val context: Context,
    private val identity: Identity,
    private val discovery: BleDiscovery,
    private val router: MeshRouter,
) {
    private val manager get() = context.getSystemService(BluetoothManager::class.java)
    private val thread = HandlerThread("MeshBle").apply { start() }
    private val handler = Handler(thread.looper)

    private var server: BluetoothGattServer? = null
    private var meshChar: BluetoothGattCharacteristic? = null
    private val notifyLock = Any()

    private val serverLinks = ConcurrentHashMap<String, ServerLink>() // by device address
    private val clientLinks = ConcurrentHashMap<String, ClientLink>() // by peer id (hex)
    private val attempts = ConcurrentHashMap<String, Attempt>()
    @Volatile private var running = false

    private class Attempt(var firstSeen: Long) {
        var failures = 0
        var nextTry = 0L
    }

    fun start() {
        handler.post {
            if (running) return@post
            running = true
            startServer()
            handler.post(maintain)
        }
    }

    fun stop() {
        handler.post {
            running = false
            handler.removeCallbacks(maintain)
            clientLinks.values.toList().forEach { it.close() }
            serverLinks.values.toList().forEach { it.close() }
            runCatching { server?.close() }
            server = null
            meshChar = null
            attempts.clear()
        }
    }

    // ================================================================== link framing (both roles)

    abstract inner class BleLink : MeshLink(LinkKind.BLE) {
        private val packer = ChunkPacker(MAX_QUEUE)
        private val reassembler = ChunkReassembler(MAX_FRAME)
        private var inFlightSince = 0L
        @Volatile var capacity = 20 // ATT payload; grows after the MTU exchange
        @Volatile var traffic = 0 // chunks in + out, read and reset by the priority logic

        protected abstract fun canTransmit(): Boolean
        protected abstract fun transmit(chunk: ByteArray): Boolean

        override fun send(frame: ByteArray, droppable: Boolean) {
            synchronized(this) {
                if (closed || !packer.enqueue(frame, droppable)) return
            }
            pump()
        }

        fun pump() {
            val chunk = synchronized(this) {
                val now = SystemClock.elapsedRealtime()
                if (inFlightSince != 0L && now - inFlightSince < STALL_MS) return // wait for the stack's callback
                if (closed || !canTransmit()) return
                val c = packer.next(capacity) ?: return
                inFlightSince = now
                c
            }
            traffic++
            if (!transmit(chunk)) {
                // Stack busy (e.g. a PHY/priority request in progress). Send the same chunk again shortly.
                synchronized(this) {
                    inFlightSince = 0L
                    packer.pushBack(chunk)
                }
                handler.postDelayed({ pump() }, RETRY_MS)
            }
        }

        /** The stack accepted the last chunk: send the next one. */
        fun onTransmitted() {
            synchronized(this) { inFlightSince = 0L }
            pump()
        }

        /** One chunk from the other side. Called on a binder thread, in order. */
        fun onChunk(data: ByteArray) {
            traffic++
            synchronized(reassembler) {
                reassembler.onChunk(data) { buf, off, len -> router.receive(this, buf, off, len) }
            }
        }
    }

    // ================================================================== peripheral role (they connected to us)

    inner class ServerLink(val device: BluetoothDevice) : BleLink() {
        @Volatile var subscribed = false
        @Volatile var announced = false

        override fun canTransmit() = subscribed && server != null

        override fun transmit(chunk: ByteArray): Boolean {
            val s = server ?: return false
            val ch = meshChar ?: return false
            return runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    s.notifyCharacteristicChanged(device, ch, false, chunk) == BluetoothStatusCodes.SUCCESS
                } else {
                    synchronized(notifyLock) { // the characteristic's value is shared by every link
                        @Suppress("DEPRECATION")
                        ch.value = chunk
                        @Suppress("DEPRECATION")
                        s.notifyCharacteristicChanged(device, ch, false)
                    }
                }
            }.getOrDefault(false)
        }

        override fun close() {
            if (closed) return
            closed = true
            serverLinks.remove(device.address, this)
            runCatching { server?.cancelConnection(device) }
            router.linkDown(this)
        }
    }

    private fun serverLink(device: BluetoothDevice): ServerLink =
        serverLinks.getOrPut(device.address) { ServerLink(device) }

    private fun startServer() {
        if (server != null) return
        val s = runCatching { manager?.openGattServer(context, serverCallback) }.getOrNull()
        if (s == null) {
            Log.e(TAG, "Could not open GATT server")
            return
        }
        val ch = BluetoothGattCharacteristic(
            Protocol.MESH_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE or
                BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        ch.addDescriptor(
            BluetoothGattDescriptor(
                Protocol.CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
            )
        )
        val service = BluetoothGattService(Protocol.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(ch)
        s.addService(service)
        server = s
        meshChar = ch
    }

    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                serverLinks.remove(device.address)?.let { link ->
                    link.closed = true
                    router.linkDown(link)
                }
            } else if (newState == BluetoothProfile.STATE_CONNECTED) {
                // Some stacks stop advertising once a central connects. Keep being discoverable.
                handler.postDelayed({ discovery.restartAdvertising() }, 1_000)
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            serverLink(device).capacity = (mtu - 3).coerceIn(20, 512)
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) {
            if (descriptor.uuid == Protocol.CCCD_UUID) {
                val link = serverLink(device)
                link.subscribed = value != null && value.isNotEmpty() && (value[0].toInt() and 0x01) != 0
                if (responseNeeded) respond(device, requestId, BluetoothGatt.GATT_SUCCESS, null)
                if (link.subscribed && !link.announced) {
                    link.announced = true
                    router.linkUp(link)
                }
                link.pump()
            } else if (responseNeeded) {
                respond(device, requestId, BluetoothGatt.GATT_WRITE_NOT_PERMITTED, null)
            }
        }

        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor) {
            val on = serverLinks[device.address]?.subscribed == true
            respond(device, requestId, BluetoothGatt.GATT_SUCCESS, if (on) byteArrayOf(1, 0) else byteArrayOf(0, 0))
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) {
            if (characteristic.uuid != Protocol.MESH_CHAR_UUID) {
                if (responseNeeded) respond(device, requestId, BluetoothGatt.GATT_WRITE_NOT_PERMITTED, null)
                return
            }
            if (responseNeeded) respond(device, requestId, BluetoothGatt.GATT_SUCCESS, null)
            if (value != null && !preparedWrite) serverLink(device).onChunk(value)
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            serverLinks[device.address]?.onTransmitted()
        }
    }

    private fun respond(device: BluetoothDevice, requestId: Int, status: Int, value: ByteArray?) {
        runCatching { server?.sendResponse(device, requestId, status, 0, value) }
    }

    // ================================================================== central role (we connect to them)

    inner class ClientLink(val peerHex: String, device: BluetoothDevice) : BleLink() {
        private var gatt: BluetoothGatt? = null
        private var ch: BluetoothGattCharacteristic? = null
        @Volatile var ready = false
        val startedAt = SystemClock.elapsedRealtime()
        @Volatile private var highPriority = false

        private val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                when {
                    newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS ->
                        if (!g.requestMtu(Protocol.BLE_MTU)) g.discoverServices()
                    newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS -> fail("state $newState / status $status")
                }
            }

            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS) capacity = (mtu - 3).coerceIn(20, 512)
                if (!g.discoverServices()) fail("service discovery refused")
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                val c = g.getService(Protocol.SERVICE_UUID)?.getCharacteristic(Protocol.MESH_CHAR_UUID)
                val cccd = c?.getDescriptor(Protocol.CCCD_UUID)
                if (status != BluetoothGatt.GATT_SUCCESS || c == null || cccd == null) return fail("no mesh service")
                ch = c
                g.setCharacteristicNotification(c, true)
                val enable = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeDescriptor(cccd, enable) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    run {
                        cccd.value = enable
                        g.writeDescriptor(cccd)
                    }
                }
                if (!ok) fail("subscribe refused")
            }

            override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) return fail("subscribe failed ($status)")
                runCatching {
                    g.setPreferredPhy(BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED)
                }
                ready = true
                attempts[peerHex]?.let { it.failures = 0 }
                router.linkUp(this@ClientLink)
                pump()
            }

            override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                onTransmitted()
            }

            override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
                onChunk(value)
            }

            @Deprecated("Deprecated in Java")
            override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                // Android 13+ calls the overload above instead.
                @Suppress("DEPRECATION")
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) characteristic.value?.let { onChunk(it) }
            }
        }

        init {
            gatt = runCatching { device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE) }.getOrNull()
            if (gatt == null) handler.post { fail("connectGatt returned null") }
        }

        override fun canTransmit() = ready

        override fun transmit(chunk: ByteArray): Boolean {
            val g = gatt ?: return false
            val c = ch ?: return false
            return runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeCharacteristic(c, chunk, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    run {
                        c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                        c.value = chunk
                        g.writeCharacteristic(c)
                    }
                }
            }.getOrDefault(false)
        }

        /** Short connection interval while a call's audio flows through this link, relaxed when idle. */
        fun requestPriority(on: Boolean) {
            if (on == highPriority || !ready) return
            highPriority = on
            runCatching {
                gatt?.requestConnectionPriority(
                    if (on) BluetoothGatt.CONNECTION_PRIORITY_HIGH else BluetoothGatt.CONNECTION_PRIORITY_BALANCED
                )
            }
        }

        fun fail(why: String) {
            if (closed) return
            Log.i(TAG, "BLE link to $peerHex: $why")
            attempts[peerHex]?.let {
                it.failures++
                it.nextTry = SystemClock.elapsedRealtime() + minOf(30_000L, 2_000L shl minOf(it.failures, 4))
                it.firstSeen = SystemClock.elapsedRealtime()
            }
            close()
        }

        override fun close() {
            if (closed) return
            closed = true
            ready = false
            clientLinks.remove(peerHex, this)
            runCatching { gatt?.disconnect() }
            runCatching { gatt?.close() }
            gatt = null
            router.linkDown(this)
        }
    }

    // ================================================================== keeping links up

    private val maintain = object : Runnable {
        override fun run() {
            if (!running) return
            try {
                connectToPeers()
                adjustPriorities()
            } catch (t: Throwable) {
                Log.e(TAG, "maintain failed", t)
            }
            handler.postDelayed(this, MAINTAIN_MS)
        }
    }

    private fun connectToPeers() {
        val now = SystemClock.elapsedRealtime()
        clientLinks.values.removeIf { it.closed } // failed before it was even registered
        // Give up on connections that never finished.
        clientLinks.values.filter { !it.ready && now - it.startedAt > CONNECT_TIMEOUT_MS }.forEach { it.fail("connect timed out") }
        if (server == null) startServer()

        // Peers that connected to us. (A Wi-Fi link doesn't count: BLE is the fallback when Wi-Fi drops.)
        val neighbours = serverLinks.values.filter { it.subscribed && it.peerId != 0 }.map { it.peerId }.toSet()
        val linkCount = clientLinks.size + serverLinks.values.count { it.subscribed }
        if (linkCount >= Protocol.MAX_BLE_LINKS) return
        if (clientLinks.values.any { !it.ready }) return // one connection attempt at a time

        for (peer in discovery.peers.value) {
            if (clientLinks.containsKey(peer.id)) continue
            val a = attempts.getOrPut(peer.id) { Attempt(now) }
            if (runCatching { peer.id.idToInt() }.getOrNull() in neighbours) {
                a.firstSeen = now // already linked (they connected to us); restart the takeover clock
                continue
            }
            if (now < a.nextTry) continue
            val myTurn = identity.id < peer.id || now - a.firstSeen > TAKEOVER_MS
            if (!myTurn) continue
            Log.i(TAG, "Connecting to ${peer.name} (${peer.id})")
            clientLinks[peer.id] = ClientLink(peer.id, peer.device)
            return
        }
    }

    private fun adjustPriorities() {
        for (link in clientLinks.values) {
            val busy = link.traffic > BUSY_CHUNKS_PER_TICK
            link.traffic = 0
            link.requestPriority(busy)
        }
        serverLinks.values.forEach { it.traffic = 0 }
    }

    private companion object {
        const val TAG = "BleLinks"
        const val MAX_QUEUE = 64 // ~1.3 s of one 40 ms audio stream
        const val MAX_FRAME = 4096
        const val STALL_MS = 1_500L
        const val RETRY_MS = 15L
        const val MAINTAIN_MS = 2_000L
        const val CONNECT_TIMEOUT_MS = 12_000L
        const val TAKEOVER_MS = 15_000L
        /** More than this per [MAINTAIN_MS] means audio is flowing: ask for a short connection interval. */
        const val BUSY_CHUNKS_PER_TICK = 20
    }
}
