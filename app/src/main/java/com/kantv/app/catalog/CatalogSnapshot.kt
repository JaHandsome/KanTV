package com.kantv.app.catalog

import org.json.JSONArray
import org.json.JSONObject

/** Transaction-local view. Only the final surviving rows can reach the encryption boundary. */
internal class CatalogSnapshot(
    entities: List<ChannelEntity>,
    decrypt: (String) -> String,
    private val encrypt: (String) -> String,
) {
    private val stored = entities.associateBy { it.id }
    private val original = stored.mapValues { (_, row) ->
        ChannelVariantInput(
            id = row.id,
            position = row.position,
            name = row.name,
            tvgId = row.tvgId,
            logoUrl = row.logoUrl,
            groupTitle = row.groupTitle,
            sources = CatalogSourceCodec.decode(decrypt(row.encryptedRequest)),
            identityKey = row.identityKey,
        )
    }
    val rows: Collection<ChannelVariantInput> get() = original.values

    /** Keep empty shells until incoming rows have reclaimed their previous positions. */
    fun retained(removeOwners: Set<String> = emptySet()): List<ChannelVariantInput> =
        rows.mapNotNull { row ->
            if (ChannelIdentity.isSuppressed(row.tvgId, row.name, row.identityKey)) return@mapNotNull null
            if (removeOwners.isEmpty()) return@mapNotNull row
            val sources = removeOwners.fold(row.sources) { remaining, owner ->
                CatalogSourceMerge.removeOwner(remaining, owner)
            }
            row.copy(sources = sources)
        }

    fun changes(
        current: Collection<ChannelVariantInput>,
        aliases: ChannelAliasTable?,
        dedupe: Boolean = true,
        hubOrder: Collection<String> = emptyList(),
    ): CatalogChanges {
        // Plan before indexing by primary key. A local known key and the incoming Hub
        // channel_id may hash to the same id while still occupying different cursor buckets.
        val inputs = current.toList()
        val plans = if (dedupe && inputs.size > 1) planVariants(inputs, aliases) else emptyList()
        val final = inputs.associateByTo(linkedMapOf()) { it.id }
        for ((keep, removeIds) in plans) {
            removeIds.forEach(final::remove)
            final[keep.id] = keep
        }
        // Reuse only this subscription's slots after alias merges. Empty rows release
        // their slots to live channels, so repeated outages don't grow the positions.
        if (hubOrder.isNotEmpty()) {
            val channels = hubOrder.mapNotNull(final::get)
            val slots = channels.map { it.position }.sorted()
            var next = 0
            for (channel in channels) {
                if (channel.sources.isEmpty()) continue
                val position = slots[next++]
                if (channel.position != position) final[channel.id] = channel.copy(position = position)
            }
        }
        // Filter after identity resolution so a local source can keep its Hub channel.
        final.values.removeAll { it.sources.isEmpty() }
        if (dedupe) {
            // A previous alias merge may have left just one row under a local id.
            for (row in final.values.toList()) {
                val serverId = HubChannelIdentity.serverChannelId(row.identityKey) ?: continue
                val canonical = HubChannelIdentity.internalId(serverId)
                if (row.id == canonical) continue
                check(canonical !in final) { "Conflicting Hub channel identities" }
                final.remove(row.id)
                final[canonical] = row.copy(id = canonical)
            }
        }
        val changed = mutableListOf<ChannelEntity>()
        val saved = final.mapValues { (id, row) ->
            val previous = original[id]
            if (previous == row) return@mapValues stored.getValue(id)
            val encrypted = if (previous?.sources == row.sources) {
                stored.getValue(id).encryptedRequest
            } else {
                encrypt(CatalogSourceCodec.encode(row.sources))
            }
            ChannelEntity(
                id = id,
                position = row.position,
                tvgId = row.tvgId,
                name = row.name,
                groupTitle = row.groupTitle,
                logoUrl = row.logoUrl,
                encryptedRequest = encrypted,
                identityKey = row.identityKey,
            ).also(changed::add)
        }
        val removedIds = stored.keys.filterNot(final::containsKey)
        val hubReplacements = buildMap {
            for ((keep, removeIds) in plans) {
                if (keep.sources.isEmpty() || !HubChannelIdentity.isAuthoritative(keep.identityKey)) continue
                for (id in removeIds) {
                    if (id in stored && id !in saved) put(id, saved.getValue(keep.id))
                }
            }
            // A Hub refresh may have already replaced the old id in MergeCursor.
            for (id in removedIds) {
                val key = stored.getValue(id).identityKey
                val serverId = HubChannelIdentity.serverChannelId(key) ?: continue
                val replacement = saved[HubChannelIdentity.internalId(serverId)] ?: continue
                if (replacement.identityKey == key) put(id, replacement)
            }
        }
        return CatalogChanges(
            removedIds = removedIds,
            hubReplacements = hubReplacements,
            changed = changed,
            saved = saved,
            sourceCount = final.values.sumOf { it.sources.size },
            mergedVariants = plans.isNotEmpty(),
        )
    }

    private fun planVariants(
        inputs: List<ChannelVariantInput>,
        aliases: ChannelAliasTable?,
    ): List<ChannelVariantMerge> {
        // Only bridge unambiguous known services to an authoritative hub identity.
        val knownHubIdentities = KnownHubIdentityBridge.uniqueMappings(inputs)
        val identitiesById = mutableMapOf<String, String?>()
        // Never overwrite a different service when a canonical id is already occupied.
        fun recordIdentity(id: String, identity: String?) {
            check(id !in identitiesById || identitiesById[id] == identity) { "Conflicting channel identities" }
            identitiesById[id] = identity
        }
        val plans = ChannelVariantMerger.plan(inputs) { input ->
            val identity = input.identityKey?.takeIf(HubChannelIdentity::isAuthoritative)
                ?: (ChannelIdentity.resolveChannelId(input.tvgId, aliases)
                    ?: ChannelIdentity.resolveChannelId(input.name, aliases))
                    ?.let(HubChannelIdentity::identityKey)
                ?: ChannelIdentity.knownKey(input.tvgId, input.name)?.let(knownHubIdentities::get)
                ?: ChannelVariantMerger.defaultIdentity(input)
            recordIdentity(input.id, identity)
            identity
        }
        for ((keep, _) in plans) {
            if (HubChannelIdentity.isAuthoritative(keep.identityKey)) recordIdentity(keep.id, keep.identityKey)
        }
        return plans
    }
}

internal class CatalogChanges(
    val removedIds: List<String>,
    val hubReplacements: Map<String, ChannelEntity>,
    val changed: List<ChannelEntity>,
    val saved: Map<String, ChannelEntity>,
    val sourceCount: Int,
    val mergedVariants: Boolean,
)

/** Linked buckets preserve the source order of duplicates and avoid a full scan per import. */
internal class MergeCursor(current: List<ChannelVariantInput>) {
    private val buckets = current.groupByTo(linkedMapOf(), ::keyOf)
    var nextPosition = (current.maxOfOrNull { it.position } ?: -1) + 1
        private set

    private fun keyOf(row: ChannelVariantInput) = ChannelIdentity.mergeKeyOf(
        row.id,
        row.identityKey ?: ChannelIdentity.knownKey(row.tvgId, row.name),
    )

    fun merge(incoming: ChannelVariantInput, fromHub: Boolean = false): String {
        val key = keyOf(incoming)
        val matches = buckets.remove(key).orEmpty()
        val primary = matches.minByOrNull { it.position }
        if (primary == null) nextPosition++
        val sources = CatalogSourceMerge.merge(matches.flatMap { it.sources }, incoming.sources)
        val merged = if (fromHub) {
            // Keep the server's display and use local metadata only for missing fields.
            incoming.copy(
                position = primary?.position ?: incoming.position,
                groupTitle = incoming.groupTitle ?: primary?.groupTitle,
                logoUrl = incoming.logoUrl ?: primary?.logoUrl,
                sources = sources,
            )
        } else {
            val tvgId = primary?.tvgId ?: incoming.tvgId
            incoming.copy(
                id = primary?.id ?: incoming.id,
                position = primary?.position ?: incoming.position,
                tvgId = tvgId,
                name = ChannelIdentity.displayName(tvgId, primary?.name ?: incoming.name),
                groupTitle = primary?.groupTitle ?: incoming.groupTitle,
                logoUrl = primary?.logoUrl ?: incoming.logoUrl,
                identityKey = primary?.identityKey ?: incoming.identityKey,
                sources = sources,
            )
        }
        buckets.getOrPut(keyOf(merged)) { mutableListOf() }.add(merged)
        return merged.id
    }

    fun rows(): List<ChannelVariantInput> = buckets.values.flatten()

    fun populated(): List<ChannelVariantInput> = rows().filter { it.sources.isNotEmpty() }
}

internal object CatalogSourceCodec {
    fun decode(decrypted: String): List<CatalogSource> {
        val objects = if (decrypted.trimStart().startsWith("[")) {
            val array = JSONArray(decrypted)
            List(array.length()) { array.getJSONObject(it) }
        } else listOf(JSONObject(decrypted)) // v0.1 compatibility
        return objects.map { json ->
            val headersObject = json.optJSONObject("headers") ?: JSONObject()
            val headers = headersObject.keys().asSequence().associateWith { headersObject.optString(it) }
            val url = json.getString("url")
            val owners = json.optJSONArray("owners")?.let { array ->
                buildSet { for (index in 0 until array.length()) add(array.optString(index)) }
            } ?: emptySet()
            CatalogSource(
                url,
                headers,
                json.optBoolean("official", false),
                owners,
                legacyUnowned = json.optBoolean("legacyUnowned", !json.has("owners")),
            )
        }.let { CatalogSourceMerge.merge(emptyList(), it) }
    }

    fun encode(sources: List<CatalogSource>): String {
        val requests = JSONArray()
        sources.forEach { source ->
            requests.put(
                JSONObject().put("url", source.url).put("headers", JSONObject(source.headers)).put("official", source.official)
                    .also { json ->
                        if (source.owners.isNotEmpty()) json.put("owners", JSONArray(source.owners.sorted()))
                        if (source.legacyUnowned) json.put("legacyUnowned", true)
                    },
            )
        }
        return requests.toString()
    }
}
