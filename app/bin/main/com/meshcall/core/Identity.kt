package com.meshcall.core

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.SecureRandom

/** This phone's identity on the mesh: a random 32-bit id plus a user-chosen display name. */
class Identity(context: Context) {
    private val prefs = context.getSharedPreferences("meshcall", Context.MODE_PRIVATE)

    val idBytes: ByteArray
    val id: String
    /** Same id as a number; goes in every packet header as the sender. */
    val idInt: Int

    private val _name: MutableStateFlow<String>
    val name: StateFlow<String> get() = _name.asStateFlow()

    init {
        var raw = prefs.getInt(KEY_ID, 0)
        if (raw == 0) {
            raw = SecureRandom().nextInt().let { if (it == 0) 1 else it }
            prefs.edit().putInt(KEY_ID, raw).apply()
        }
        idInt = raw
        idBytes = byteArrayOf((raw ushr 24).toByte(), (raw ushr 16).toByte(), (raw ushr 8).toByte(), raw.toByte())
        id = idBytes.toHex()
        _name = MutableStateFlow(prefs.getString(KEY_NAME, null) ?: "Phone-${id.take(4).uppercase()}")
    }

    fun setName(newName: String) {
        val clean = newName.trim().take(24)
        if (clean.isEmpty() || clean == _name.value) return
        prefs.edit().putString(KEY_NAME, clean).apply()
        _name.value = clean
    }

    private companion object {
        const val KEY_ID = "id"
        const val KEY_NAME = "name"
    }
}

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

/** Mesh node id -> the hex id BLE discovery, the UI and [Identity.id] use. */
fun Int.toIdHex(): String = "%08x".format(this)

fun String.idToInt(): Int = java.lang.Long.parseLong(this, 16).toInt()

/** Cuts a UTF-8 string to at most [maxBytes] bytes without splitting a character. */
fun String.utf8Truncate(maxBytes: Int): ByteArray {
    val full = toByteArray(Charsets.UTF_8)
    if (full.size <= maxBytes) return full
    var end = maxBytes
    while (end > 0 && (full[end].toInt() and 0xC0) == 0x80) end-- // don't cut inside a multi-byte char
    return full.copyOf(end)
}
