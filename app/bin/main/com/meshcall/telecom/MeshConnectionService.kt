package com.meshcall.telecom

import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.PhoneAccountHandle
import com.meshcall.meshGraph

/** Telecom binds this when a MeshCall call starts or rings; [TelecomBridge] does the work. */
class MeshConnectionService : ConnectionService() {

    private val bridge get() = meshGraph.telecom

    override fun onCreateOutgoingConnection(account: PhoneAccountHandle?, request: ConnectionRequest?): Connection =
        bridge.createConnection(request, incoming = false)

    override fun onCreateIncomingConnection(account: PhoneAccountHandle?, request: ConnectionRequest?): Connection =
        bridge.createConnection(request, incoming = true)

    override fun onCreateOutgoingConnectionFailed(account: PhoneAccountHandle?, request: ConnectionRequest?) =
        bridge.creationFailed(request)

    override fun onCreateIncomingConnectionFailed(account: PhoneAccountHandle?, request: ConnectionRequest?) =
        bridge.creationFailed(request)
}
