package com.meshcall

import android.app.Application

class MeshCallApp : Application() {
    lateinit var graph: MeshGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = MeshGraph(this)
    }
}

val android.content.Context.meshGraph: MeshGraph
    get() = (applicationContext as MeshCallApp).graph
