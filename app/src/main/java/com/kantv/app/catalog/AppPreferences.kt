package com.kantv.app.catalog

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.ByteArrayInputStream
import java.io.File

private const val LAST_CHANNEL = "last_successful_channel"
private const val LAST_CHANNEL_IDENTITY = "last_successful_channel_identity"
private const val LAST_CHANNEL_KNOWN_KEY = "last_successful_channel_known_key"
private const val RECENT_CHANNELS = "recent_channel_ids"
private const val FAVORITE_CHANNELS = "favorite_channel_ids"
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
            val prefs = migratedPreferences()
            val changed = prefs.getString(LAST_CHANNEL, null) != channelId
            prefs.edit(commit = true) {
                putString(LAST_CHANNEL, channelId)
                if (changed) {
                    remove(LAST_CHANNEL_IDENTITY)
                    remove(LAST_CHANNEL_KNOWN_KEY)
                }
            }
        }
    }

    suspend fun removeChannels(ids: Set<String>) = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) return@withContext
        synchronized(lock) {
            val prefs = migratedPreferences()
            val editor = prefs.edit()
            if (prefs.getString(LAST_CHANNEL, null) in ids) {
                editor.remove(LAST_CHANNEL).remove(LAST_CHANNEL_IDENTITY).remove(LAST_CHANNEL_KNOWN_KEY)
            }
            for (key in listOf(FAVORITE_CHANNELS, RECENT_CHANNELS)) {
                val previous = readIdList(prefs, key)
                val retained = previous.filterNot(ids::contains)
                if (retained.size != previous.size) editor.putString(key, encodeIdList(retained))
            }
            check(editor.commit())
        }
    }

    /** 保存上次观看频道及其规范身份，供频道主键迁移后自动恢复。 */
    suspend fun saveLastChannel(channel: ChannelEntity) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            migratedPreferences().edit(commit = true) { putLastChannel(channel) }
        }
    }

    private fun SharedPreferences.Editor.putLastChannel(channel: ChannelEntity) {
        val identity = effectiveIdentity(channel)
        val knownKey = ChannelIdentity.knownKey(channel.tvgId, channel.name)
        putString(LAST_CHANNEL, channel.id)
        if (identity == null) remove(LAST_CHANNEL_IDENTITY) else putString(LAST_CHANNEL_IDENTITY, identity)
        if (knownKey == null) remove(LAST_CHANNEL_KNOWN_KEY) else putString(LAST_CHANNEL_KNOWN_KEY, knownKey)
    }

    internal suspend fun replaceHubChannelIds(replacements: Map<String, ChannelEntity>) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val prefs = migratedPreferences()
            prefs.edit(commit = true) {
                prefs.getString(LAST_CHANNEL, null)?.let(replacements::get)?.let { putLastChannel(it) }
                for (key in listOf(RECENT_CHANNELS, FAVORITE_CHANNELS)) {
                    val ids = readIdList(prefs, key)
                    if (ids.any(replacements::containsKey)) {
                        putString(key, encodeIdList(ids.map { replacements[it]?.id ?: it }.distinct()))
                    }
                }
            }
        }
    }

    /** 按上次记录恢复频道：先精确匹配 ID，再通过 [ChannelIdentity.shouldMerge] 回退匹配规范身份。 */
    suspend fun resolveLastChannel(channels: List<ChannelEntity>): ChannelEntity? = withContext(Dispatchers.IO) {
        val (lastId, lastIdentity, lastKnownKey) = synchronized(lock) {
            val prefs = migratedPreferences()
            Triple(
                prefs.getString(LAST_CHANNEL, null),
                prefs.getString(LAST_CHANNEL_IDENTITY, null),
                prefs.getString(LAST_CHANNEL_KNOWN_KEY, null),
            )
        }
        resolveChannel(channels, lastId, lastIdentity, lastKnownKey)
    }

    /** 最近观看频道 ID（按最近播放倒序，最多 [MAX_RECENT_CHANNELS] 条）。 */
    suspend fun recentChannelIds(): List<String> = withContext(Dispatchers.IO) {
        synchronized(lock) { readIdList(migratedPreferences(), RECENT_CHANNELS).take(MAX_RECENT_CHANNELS) }
    }

    /** 将 [channelId] 记为最近观看（去重并置顶，LRU 最多保留 [MAX_RECENT_CHANNELS] 条）。 */
    suspend fun recordRecentChannel(channelId: String): List<String> = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val prefs = migratedPreferences()
            val existing = readIdList(prefs, RECENT_CHANNELS)
            if (channelId.isBlank()) return@synchronized existing.take(MAX_RECENT_CHANNELS)
            val updated = buildList(MAX_RECENT_CHANNELS) {
                add(channelId)
                for (id in existing) {
                    if (id != channelId && size < MAX_RECENT_CHANNELS) add(id)
                }
            }
            prefs.edit(commit = true) { putString(RECENT_CHANNELS, encodeIdList(updated)) }
            updated
        }
    }

    suspend fun clearRecentChannels() = withContext(Dispatchers.IO) {
        synchronized(lock) {
            migratedPreferences().edit(commit = true) { remove(RECENT_CHANNELS) }
        }
    }

    /** 收藏频道 ID（保持收藏顺序，无重复）。 */
    suspend fun favoriteChannelIds(): List<String> = withContext(Dispatchers.IO) {
        synchronized(lock) { readIdList(migratedPreferences(), FAVORITE_CHANNELS) }
    }

    suspend fun isFavoriteChannel(channelId: String): Boolean = withContext(Dispatchers.IO) {
        if (channelId.isBlank()) return@withContext false
        synchronized(lock) { channelId in readIdList(migratedPreferences(), FAVORITE_CHANNELS) }
    }

    /** 切换频道收藏状态；返回切换后的状态（true = 已收藏，false = 已取消）。 */
    suspend fun toggleFavoriteChannel(channelId: String): Boolean = withContext(Dispatchers.IO) {
        if (channelId.isBlank()) return@withContext false
        synchronized(lock) {
            val prefs = migratedPreferences()
            val existing = readIdList(prefs, FAVORITE_CHANNELS)
            val nowFavorite: Boolean
            val updated = if (channelId in existing) {
                nowFavorite = false
                existing.filterNot { it == channelId }
            } else {
                nowFavorite = true
                existing + channelId
            }
            prefs.edit(commit = true) { putString(FAVORITE_CHANNELS, encodeIdList(updated)) }
            nowFavorite
        }
    }

    /** 幂等设置频道收藏状态并返回最新有序列表。 */
    suspend fun setFavoriteChannel(channelId: String, favorite: Boolean): List<String> = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val prefs = migratedPreferences()
            val existing = readIdList(prefs, FAVORITE_CHANNELS)
            if (channelId.isBlank()) return@synchronized existing
            val updated = when {
                favorite && channelId in existing -> existing
                favorite -> existing + channelId
                else -> existing.filterNot { it == channelId }
            }
            if (updated != existing) {
                prefs.edit(commit = true) { putString(FAVORITE_CHANNELS, encodeIdList(updated)) }
            }
            updated
        }
    }

    private fun readIdList(prefs: SharedPreferences, key: String): List<String> {
        val raw = prefs.getString(key, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            val seen = linkedSetOf<String>()
            for (index in 0 until array.length()) {
                val value = array.optString(index, "")
                if (value.isNotBlank()) seen += value
            }
            seen.toList()
        }.getOrDefault(emptyList())
    }

    private fun encodeIdList(ids: List<String>): String = JSONArray(ids).toString()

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

    companion object {
        const val MAX_RECENT_CHANNELS = 10

        private val lock = Any()

        internal fun effectiveIdentity(channel: ChannelEntity): String? =
            channel.identityKey ?: ChannelIdentity.knownKey(channel.tvgId, channel.name)

        /** 身份容错频道匹配：优先精确 ID，其次按 [ChannelIdentity.shouldMerge] 匹配规范身份或知名频道键。 */
        fun resolveChannel(
            channels: List<ChannelEntity>,
            targetId: String?,
            targetIdentity: String?,
            targetKnownKey: String? = null,
        ): ChannelEntity? {
            if (channels.isEmpty()) return null
            if (!targetId.isNullOrBlank()) {
                channels.firstOrNull { it.id == targetId }?.let { return it }
            }
            val fallbackId = targetId.orEmpty()
            if (!targetIdentity.isNullOrBlank()) {
                channels.firstOrNull { candidate ->
                    ChannelIdentity.shouldMerge(
                        fallbackId,
                        targetIdentity,
                        candidate.id,
                        effectiveIdentity(candidate),
                    )
                }?.let { return it }
            }
            val bridgeKey = targetKnownKey?.takeIf { it.isNotBlank() }
                ?: targetIdentity?.takeIf { it.isNotBlank() && !HubChannelIdentity.isAuthoritative(it) }
            if (bridgeKey != null) {
                channels.firstOrNull { candidate ->
                    ChannelIdentity.shouldMerge(
                        fallbackId,
                        bridgeKey,
                        candidate.id,
                        ChannelIdentity.knownKey(candidate.tvgId, candidate.name),
                    )
                }?.let { return it }
            }
            return null
        }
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
