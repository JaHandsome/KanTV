package com.kantv.app.catalog

import com.kantv.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

sealed interface HubPairingResult {
    data class InvalidEndpoint(val reason: HubEndpointError) : HubPairingResult
    data object InvalidToken : HubPairingResult
    data object Timeout : HubPairingResult
    data object Unreachable : HubPairingResult
    data object NotHub : HubPairingResult
    data class SchemaUnsupported(val serverSchema: Int) : HubPairingResult
    data object Superseded : HubPairingResult
    data class Connected(
        val endpointChanged: Boolean,
        val hasStoredToken: Boolean,
        val removedIds: Set<String> = emptySet(),
    ) : HubPairingResult
}

/** 首次验证不带旧 ETag、密钥或其他 Hub 的任何状态。只接受完整的新正文。 */
internal class HubPairingService(
    private val config: HubConfig,
    private val store: HubSubscriptionStore,
    private val registry: HubRouteRegistry,
    private val aliases: ChannelAliasCache,
    private val client: (String) -> HubSubscriptionClient,
    private val sink: HubCatalogSink,
) {
    suspend fun connectAndSync(rawEndpoint: String, tokenUpdate: HubTokenUpdate): HubPairingResult =
        withContext(Dispatchers.IO) {
            val endpoint = HubEndpointPolicy.normalizeRuntimeEndpoint(rawEndpoint)
                ?: return@withContext HubPairingResult.InvalidEndpoint(
                    HubEndpointPolicy.runtimeEndpointError(rawEndpoint) ?: HubEndpointError.INVALID_FORMAT,
                )
            if (tokenUpdate is HubTokenUpdate.Set && !HubEndpointPolicy.validToken(tokenUpdate.token)) {
                return@withContext HubPairingResult.InvalidToken
            }
            val generation = store.generation
            val fetched = when (val response = client(endpoint).fetch()) {
                is HubFetchOutcome.Fetched -> response
                HubFetchOutcome.NotModified -> return@withContext HubPairingResult.NotHub
                is HubFetchOutcome.Failed -> return@withContext when (response.status) {
                    HubSubscriptionStatus.NETWORK_TIMEOUT -> HubPairingResult.Timeout
                    HubSubscriptionStatus.NETWORK_UNAVAILABLE, HubSubscriptionStatus.NETWORK_IO,
                    HubSubscriptionStatus.NETWORK_BLOCKED, "HTTP_503", "HTTP_429" -> HubPairingResult.Unreachable
                    else -> HubPairingResult.NotHub
                }
            }
            val subscription = fetched.subscription
            if (subscription.hubSchema > BuildConfig.HUB_SCHEMA) {
                return@withContext HubPairingResult.SchemaUnsupported(subscription.hubSchema)
            }
            currentCoroutineContext().ensureActive()
            store.mutate {
                if (generation != store.generation) return@mutate HubPairingResult.Superseded
                // 与 Worker 的落库共用同一把锁。验证结束前不动旧配置，落库途中不因页面销毁而中断。
                withContext(NonCancellable) {
                    val changed = config.read().endpoint.trimEnd('/') != endpoint
                    config.saveUserConfiguration(endpoint, tokenUpdate) {
                        if (changed) resetSubscription()
                    }
                    val now = System.currentTimeMillis()
                    val imported = sink.applyHubSubscription(subscription, now)
                    aliases.replace(subscription.aliasTable())
                    store.recordAttempt(now)
                    store.recordSuccess(
                        fetched.payload, fetched.etag, subscription.seq, now, applied = true,
                        signedParamsFingerprint = subscription.signedParams?.fingerprint,
                    )
                    val removed = if (changed && imported is CatalogImportResult.Imported) imported.removedIds else emptySet()
                    HubPairingResult.Connected(changed, config.read().hasStoredToken, removed)
                }
            }
        }

    suspend fun disconnect(
        removeSources: suspend () -> Set<String>,
        removeChannels: suspend (Set<String>) -> Unit,
    ): Set<String> = withContext(Dispatchers.IO) {
        store.mutate {
            withContext(NonCancellable) {
                config.disconnect()
                resetSubscription()
                val removed = removeSources()
                removeChannels(removed)
                removed
            }
        }
    }

    private fun resetSubscription() {
        store.clear()
        registry.reset()
        aliases.replace(ChannelAliasTable.EMPTY)
    }
}
