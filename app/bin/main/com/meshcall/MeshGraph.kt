package com.meshcall

import android.content.Context
import com.meshcall.audio.AudioRouter
import com.meshcall.ble.BleDiscovery
import com.meshcall.call.CallManager
import com.meshcall.call.CallState
import com.meshcall.call.Participant
import com.meshcall.core.DeviceHistory
import com.meshcall.core.Identity
import com.meshcall.core.RadioMonitor
import com.meshcall.mesh.BleLinks
import com.meshcall.mesh.MeshRouter
import com.meshcall.mesh.WifiLinks
import com.meshcall.music.Music
import com.meshcall.telecom.TelecomBridge
import com.meshcall.wifi.WifiDirectLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Tiny manual dependency graph. One instance per process, created in [MeshCallApp]. */
class MeshGraph(context: Context) {
    private val app = context.applicationContext

    val identity = Identity(app)
    val radios = RadioMonitor(app)
    val discovery = BleDiscovery(app, identity)
    val router = MeshRouter(identity.idInt, { identity.name.value })
    val bleLinks = BleLinks(app, identity, discovery, router)
    val wifi = WifiDirectLink(app)
    val wifiLinks = WifiLinks(router, wifi)
    val audio = AudioRouter(app)
    val telecom = TelecomBridge(app, audio)
    val calls = CallManager(app, identity, router, wifi, radios, audio, telecom)
    val music = Music(app, identity.idInt, { identity.name.value }, router, wifi, wifiLinks, radios) {
        calls.state.value.let { it !is CallState.Idle && it !is CallState.Ended }
    }
    val history = DeviceHistory(app)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        // Everyone reachable through the mesh counts as connected. When someone drops out, stamp the exact time.
        scope.launch {
            var present = emptyMap<String, String>()
            router.nodes.collect { nodes ->
                val now = nodes.associate { it.idHex to it.name }
                now.forEach { (id, name) -> history.seen(id, name) }
                (present - now.keys).forEach { (id, name) -> history.seen(id, name, force = true) }
                present = now
            }
        }
        // One call counted per person per call, once they actually connected.
        scope.launch {
            var callKey = -1L
            val counted = HashSet<String>()
            calls.state.collect { st ->
                if (st !is CallState.Active) return@collect
                if (st.startedAtElapsed != callKey) {
                    callKey = st.startedAtElapsed
                    counted.clear()
                }
                st.participants.filter { it.status == Participant.Status.CONNECTED && counted.add(it.id) }
                    .forEach { history.calledWith(it.id, it.name) }
            }
        }
    }
}
