package com.meshcall.core

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** A phone this one has been connected to through the mesh. Times are wall-clock millis. */
data class KnownDevice(val id: String, val name: String, val lastSeen: Long, val calls: Int, val lastCall: Long)

/** Phones we've been in the mesh with, kept across restarts so they can be shown when they're gone. */
class DeviceHistory(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences("device_history", Context.MODE_PRIVATE)
    private val map = LinkedHashMap<String, KnownDevice>()
    private var lastSaved = 0L

    private val _devices = MutableStateFlow<List<KnownDevice>>(emptyList())
    /** Most recently seen first. */
    val devices: StateFlow<List<KnownDevice>> = _devices.asStateFlow()

    init {
        load()
    }

    /**
     * [id] is in the mesh right now. Called often, so the time only moves in [REFRESH_MS] steps unless
     * [force] (the phone just left, so "last seen" should be exact).
     */
    @Synchronized
    fun seen(id: String, name: String, force: Boolean = false) {
        val now = System.currentTimeMillis()
        val old = map[id]
        if (old != null && old.name == name && !force && now - old.lastSeen < REFRESH_MS) return
        map[id] = (old ?: KnownDevice(id, name, now, 0, 0)).copy(name = name, lastSeen = now)
        changed(urgent = old == null || old.name != name || force)
    }

    @Synchronized
    fun calledWith(id: String, name: String) {
        val now = System.currentTimeMillis()
        val old = map[id] ?: KnownDevice(id, name, now, 0, 0)
        map[id] = old.copy(name = name, lastSeen = now, calls = old.calls + 1, lastCall = now)
        changed(urgent = true)
    }

    @Synchronized
    fun forget(id: String) {
        if (map.remove(id) != null) changed(urgent = true)
    }

    @Synchronized
    fun clear() {
        map.clear()
        changed(urgent = true)
    }

    private fun changed(urgent: Boolean) {
        if (map.size > MAX_DEVICES) {
            map.values.sortedBy { it.lastSeen }.take(map.size - MAX_DEVICES).forEach { map.remove(it.id) }
        }
        _devices.value = map.values.sortedByDescending { it.lastSeen }
        val now = System.currentTimeMillis()
        if (urgent || now - lastSaved > SAVE_EVERY_MS) {
            lastSaved = now
            save()
        }
    }

    private fun save() {
        val arr = JSONArray()
        map.values.forEach {
            arr.put(
                JSONObject().put("id", it.id).put("name", it.name).put("seen", it.lastSeen)
                    .put("calls", it.calls).put("lastCall", it.lastCall),
            )
        }
        prefs.edit().putString(KEY, arr.toString()).apply()
    }

    private fun load() {
        val raw = prefs.getString(KEY, null) ?: return
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val d = KnownDevice(o.getString("id"), o.optString("name"), o.optLong("seen"), o.optInt("calls"), o.optLong("lastCall"))
                map[d.id] = d
            }
        }
        _devices.value = map.values.sortedByDescending { it.lastSeen }
    }

    private companion object {
        const val KEY = "devices"
        const val MAX_DEVICES = 100
        const val REFRESH_MS = 30_000L
        const val SAVE_EVERY_MS = 60_000L
    }
}
