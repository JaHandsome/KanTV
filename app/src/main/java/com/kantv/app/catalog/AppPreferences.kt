package com.kantv.app.catalog

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File

private const val LAST_CHANNEL = "last_successful_channel"
private const val MIGRATED = "datastore_migrated"

class AppPreferences internal constructor(
    private val preferences: () -> SharedPreferences,
    private val legacyFile: () -> File,
) {
    constructor(context: Context) : this(
        context.applicationContext.let { app -> { app.getSharedPreferences("viewing_state", Context.MODE_PRIVATE) } },
        context.applicationContext.let { app -> { File(app.filesDir, "datastore/viewing_state.preferences_pb") } },
    )

    suspend fun lastChannelId(): String? = withContext(Dispatchers.IO) {
        synchronized(lock) { migratedPreferences().getString(LAST_CHANNEL, null) }
    }

    suspend fun saveLastChannelId(channelId: String) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            migratedPreferences().edit(commit = true) { putString(LAST_CHANNEL, channelId) }
        }
    }

    private fun migratedPreferences(): SharedPreferences {
        val prefs = preferences()
        if (prefs.getBoolean(MIGRATED, false)) return prefs
        val file = legacyFile()
        val editor = prefs.edit().putBoolean(MIGRATED, true)
        if (!prefs.contains(LAST_CHANNEL) && file.isFile) {
            val bytes = runCatching { file.readBytes() }.getOrElse { return prefs }
            LegacyDataStorePreferencesReader.read(bytes)?.let { editor.putString(LAST_CHANNEL, it) }
        }
        if (editor.commit() && file.isFile) runCatching { file.delete() }
        return prefs
    }

    private companion object {
        // The native and web activities can initialize preferences concurrently.
        val lock = Any()
    }
}

/** Only PreferenceMap.entries[LAST_CHANNEL].value.string is needed for this one-time import. */
internal object LegacyDataStorePreferencesReader {
    fun read(bytes: ByteArray): String? = runCatching {
        var channel: String? = null
        bytes.fields { field, entry ->
            if (field == 1) {
                var key: String? = null
                var value: String? = null
                entry.fields { part, data ->
                    if (part == 1) key = data.decodeToString(throwOnInvalidSequence = true)
                    if (part == 2) data.fields { type, text ->
                        if (type == 5) value = text.decodeToString(throwOnInvalidSequence = true)
                    }
                }
                if (key == LAST_CHANNEL) channel = value
            }
        }
        channel
    }.getOrNull()

    private fun ByteArray.fields(visit: (Int, ByteArray) -> Unit) = with(ByteArrayInputStream(this)) {
        while (available() > 0) {
            val tag = varint().also { require(it in 8..0xffff_ffffL) }.toInt()
            when (tag and 7) {
                0 -> varint()
                1 -> require(skip(8) == 8L)
                2 -> {
                    val length = varint().also { require(it in 0..available().toLong()) }.toInt()
                    visit(tag ushr 3, ByteArray(length).also { if (length > 0) require(read(it) == length) })
                }
                5 -> require(skip(4) == 4L)
                else -> error("Invalid wire type")
            }
        }
    }

    private fun ByteArrayInputStream.varint(): Long {
        var result = 0L
        for (shift in 0..63 step 7) {
            val byte = read()
            require(byte >= 0 && (shift < 63 || byte <= 1))
            result = result or ((byte and 127).toLong() shl shift)
            if (byte < 128) return result
        }
        error("Invalid varint")
    }
}
