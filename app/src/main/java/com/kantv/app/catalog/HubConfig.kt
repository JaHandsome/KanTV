package com.kantv.app.catalog

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.kantv.app.BuildConfig
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

enum class HubEndpointError { EMPTY, INVALID_FORMAT, CLEARTEXT_PUBLIC_HOST }

object HubEndpointPolicy {
    const val SUBSCRIPTION_PATH = "/api/hub/v1/subscription"
    const val FEEDBACK_PATH = "/api/hub/v1/feedback"
    const val FEEDBACK_SUMMARY_PATH = "/api/hub/v1/feedback/summary"

    /** 只接受干净的绝对地址：http(s)、有 host、无 userinfo/query/fragment、端口合法。 */
    fun validEndpoint(value: String?): Boolean {
        if (value.isNullOrBlank()) return false
        val uri = runCatching { URI(value) }.getOrNull() ?: return false
        if (uri.scheme?.lowercase(Locale.ROOT) !in setOf("http", "https")) return false
        if (uri.userInfo != null || uri.query != null || uri.fragment != null) return false
        if (uri.host.isNullOrBlank()) return false
        if (uri.port == 0 || uri.port < -1 || uri.port > 65535) return false
        return uri.path.isNullOrEmpty() || uri.path == "/"
    }

    private val pastedPaths = setOf("/live.m3u", "/live.media3.json", "/healthz", "/status", SUBSCRIPTION_PATH)
    private val localDomains = listOf(".local", ".lan", ".home.arpa", ".ts.net")

    private fun runtimeCandidate(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        val candidate = if ("://" in trimmed) trimmed else "http://$trimmed"
        val path = runCatching { URI(candidate).rawPath }.getOrNull()
        return if (path != null && path in pastedPaths) candidate.removeSuffix(path) else candidate
    }

    fun normalizeRuntimeEndpoint(raw: String): String? = runtimeCandidate(raw).takeIf(::validRuntimeEndpoint)

    fun runtimeEndpointError(raw: String): HubEndpointError? =
        if (raw.isBlank()) HubEndpointError.EMPTY else endpointError(runtimeCandidate(raw))

    fun validRuntimeEndpoint(value: String?): Boolean = endpointError(value) == null

    private fun endpointError(value: String?): HubEndpointError? {
        if (value.isNullOrBlank()) return HubEndpointError.EMPTY
        if (!validEndpoint(value)) return HubEndpointError.INVALID_FORMAT
        val uri = URI(value)
        if (uri.rawAuthority.endsWith(':')) return HubEndpointError.INVALID_FORMAT
        if (uri.scheme.equals("https", ignoreCase = true)) return null
        val host = uri.host.lowercase(Locale.ROOT).removeSurrounding("[", "]")
        return if (isLocalHost(host)) null else HubEndpointError.CLEARTEXT_PUBLIC_HOST
    }

    // URI 已校验语法。只按字面值判断，绝不通过 DNS 推断主机是否内网。
    private fun isLocalHost(host: String): Boolean {
        if (':' in host) {
            val address = host.substringBefore('%')
            val prefix = address.substringBefore(':').toIntOrNull(16) ?: 0
            if (prefix in 0xfc00..0xfdff || prefix in 0xfe80..0xfebf) return true
            return address.substringAfterLast(':').toIntOrNull(16) == 1 &&
                address.substringBeforeLast(':').all { it == ':' || it == '0' }
        }
        if (host.all { it in '0'..'9' || it == '.' }) {
            val fields = host.split('.')
            // 拒绝缩写、整数和可能被按八进制解释的地址。
            if (fields.size != 4 || fields.any { it.length > 1 && it.startsWith('0') }) return false
            val octets = fields.map { it.toIntOrNull()?.takeIf { n -> n in 0..255 } ?: return false }
            return isPrivateIpv4(octets[0], octets[1])
        }
        if ('.' !in host) return !host.matches(Regex("0x[0-9a-f]+"))
        return localDomains.any(host::endsWith)
    }

    internal fun isPrivateIpv4(first: Int, second: Int): Boolean =
        first == 127 || first == 10 || first == 172 && second in 16..31 ||
            first == 192 && second == 168 || first == 100 && second in 64..127 ||
            first == 169 && second == 254

    /** 契约 §4.2：32–128 字符。 */
    fun validToken(value: String?): Boolean = value?.matches(Regex("[A-Za-z0-9_-]{32,128}")) == true

    fun subscriptionUri(endpoint: String, identity: HubClientIdentity, caps: List<String> = HubCaps.declared): String =
        base(endpoint) + SUBSCRIPTION_PATH + "?" + listOf(
            "client" to identity.client,
            "schema" to BuildConfig.HUB_SCHEMA.toString(),
            "caps" to HubCaps.sanitize(caps).joinToString(","),
            "app" to identity.app,
            "device" to identity.device,
        ).joinToString("&") { (key, value) -> "$key=${encode(value)}" }

    fun feedbackUri(endpoint: String): String = base(endpoint) + FEEDBACK_PATH

    private fun base(endpoint: String): String = endpoint.trimEnd('/')

    /** 查询参数只允许契约定义的字符集，统一做一次安全编码。 */
    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    /**
     * 设备标识：小写、非字母数字折叠为 '-'，与契约示例 `tcl-q10m-pro` 形状一致。
     * 只使用机型这类非敏感信息，不包含序列号、账号或网络地址。
     */
    fun deviceToken(model: String?): String {
        val normalised = model.orEmpty().lowercase(Locale.ROOT)
            .map { if (it.isLetterOrDigit()) it else '-' }
            .joinToString("")
            .replace(Regex("-{2,}"), "-")
            .trim('-')
        return normalised.ifEmpty { "unknown-device" }
    }
}

enum class HubConfigSource { USER, BUNDLED, NONE }

sealed interface HubTokenUpdate {
    data object KeepExisting : HubTokenUpdate
    class Set(val token: String) : HubTokenUpdate
    data object Clear : HubTokenUpdate
}

// 敏感字段不参与自动生成的 toString，也不交给设置页。
class HubConfiguration(
    val endpoint: String,
    val source: HubConfigSource,
    readToken: () -> String,
) {
    // 频道切换、调度与订阅请求只需端点，避免为这些操作解密反馈密钥。
    internal val feedbackToken: String by lazy(readToken)
    val hasStoredToken: Boolean get() = feedbackToken.isNotEmpty()
}

class HubConfig internal constructor(
    private val prefs: SharedPreferences,
    private val secretBox: SecretBox,
    private val bundledEndpoint: String = BuildConfig.HUB_DEFAULT_ENDPOINT,
    private val bundledToken: String = BuildConfig.HUB_DEFAULT_TOKEN,
) {
    fun read(): HubConfiguration {
        // 从同一份快照取地址和密文，避免并发换址时配错密钥。
        val values = prefs.all
        val endpoint = values[USER_ENDPOINT] as? String
        if (endpoint != null && HubEndpointPolicy.validRuntimeEndpoint(endpoint)) {
            val encrypted = values[USER_TOKEN] as? String
            return HubConfiguration(endpoint, HubConfigSource.USER) {
                encrypted?.let {
                    runCatching { secretBox.decrypt(it) }.getOrNull()?.takeIf(HubEndpointPolicy::validToken)
                }.orEmpty()
            }
        }
        if (values[DISCONNECTED] == true || !HubEndpointPolicy.validEndpoint(bundledEndpoint)) {
            return HubConfiguration("", HubConfigSource.NONE) { "" }
        }
        return HubConfiguration(bundledEndpoint, HubConfigSource.BUNDLED) {
            if (values[CLEARED_BUNDLED_TOKEN] == true) "" else bundledToken.takeIf(HubEndpointPolicy::validToken).orEmpty()
        }
    }

    fun clearFeedbackToken() {
        val editor = prefs.edit()
        when (read().source) {
            HubConfigSource.USER -> editor.remove(USER_TOKEN)
            HubConfigSource.BUNDLED -> editor.putBoolean(CLEARED_BUNDLED_TOKEN, true)
            HubConfigSource.NONE -> return
        }
        check(editor.commit())
    }

    /** 只保留设置页会修改的键，回滚无需读取明文密钥。 */
    internal fun configurationRollback(): () -> Unit {
        val previous = prefs.all
        return {
            val editor = prefs.edit()
            for (key in listOf(USER_ENDPOINT, USER_TOKEN, DISCONNECTED, CLEARED_BUNDLED_TOKEN)) {
                when (val value = previous[key]) {
                    is String -> editor.putString(key, value)
                    is Boolean -> editor.putBoolean(key, value)
                    else -> editor.remove(key)
                }
            }
            check(editor.commit())
        }
    }

    internal fun saveUserConfiguration(
        endpoint: String,
        tokenUpdate: HubTokenUpdate,
        beforeCommit: () -> Unit = {},
    ) {
        require(HubEndpointPolicy.validRuntimeEndpoint(endpoint))
        val editor = prefs.edit().putString(USER_ENDPOINT, endpoint).putBoolean(DISCONNECTED, false)
            .remove(CLEARED_BUNDLED_TOKEN)
        when (tokenUpdate) {
            HubTokenUpdate.Clear -> editor.remove(USER_TOKEN)
            is HubTokenUpdate.Set -> {
                require(HubEndpointPolicy.validToken(tokenUpdate.token))
                editor.putString(USER_TOKEN, secretBox.encrypt(tokenUpdate.token))
            }
            HubTokenUpdate.KeepExisting -> {
                // 旧密钥只属于原地址。切换主机、端口或协议时均不得沿用。
                val previous = read()
                if (previous.endpoint.trimEnd('/') != endpoint.trimEnd('/')) {
                    editor.remove(USER_TOKEN)
                } else if (previous.source == HubConfigSource.BUNDLED) {
                    if (previous.hasStoredToken) editor.putString(USER_TOKEN, secretBox.encrypt(previous.feedbackToken))
                    else editor.remove(USER_TOKEN)
                }
                // 同一用户端点保持原密文，即使此刻密钥库不可用。
            }
        }
        // 校验、加密全部成功后才允许换址清缓存。
        beforeCommit()
        check(editor.commit())
    }

    fun disconnect() {
        check(prefs.edit().remove(USER_ENDPOINT).remove(USER_TOKEN)
            .remove(CLEARED_BUNDLED_TOKEN).putBoolean(DISCONNECTED, true).commit())
    }

    companion object {
        private const val USER_ENDPOINT = "user_endpoint"
        private const val USER_TOKEN = "user_feedback_token_enc"
        private const val CLEARED_BUNDLED_TOKEN = "user_cleared_bundled_token"
        private const val DISCONNECTED = "user_disconnected_bundled"
        private const val PREFS = "hub_config"
        private const val DEFAULTS_APPLIED = "build_defaults_applied"
        private const val DEFAULTS_VERSION_CODE = "build_defaults_version_code"

        fun preferences(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        // 只维护历史家庭构建的键。运行期从不据此启用 Hub。
        fun initializeBundledDefaults(context: Context) {
            val prefs = preferences(context)
            val default = BuildConfig.HUB_DEFAULT_ENDPOINT
            if (!shouldReapplyBundledDefaults(
                    defaultsApplied = prefs.getBoolean(DEFAULTS_APPLIED, false),
                    appliedVersionCode = prefs.getInt(DEFAULTS_VERSION_CODE, 0),
                    currentVersionCode = BuildConfig.VERSION_CODE,
                    currentEndpoint = prefs.getString("endpoint", null),
                    defaultEndpoint = default,
                )) return
            prefs.edit {
                putString("endpoint", default)
                putBoolean(DEFAULTS_APPLIED, true)
                putInt(DEFAULTS_VERSION_CODE, BuildConfig.VERSION_CODE)
            }
        }

        internal fun shouldReapplyBundledDefaults(
            defaultsApplied: Boolean,
            appliedVersionCode: Int,
            currentVersionCode: Int,
            currentEndpoint: String?,
            defaultEndpoint: String,
        ): Boolean {
            if (!HubEndpointPolicy.validEndpoint(defaultEndpoint)) return false
            if (!HubEndpointPolicy.validEndpoint(currentEndpoint)) return true
            return !defaultsApplied || appliedVersionCode != currentVersionCode || currentEndpoint != defaultEndpoint
        }

        internal fun of(context: Context) = HubConfig(preferences(context), HubWiring.secretBox(context))

        fun read(context: Context): HubConfiguration {
            initializeBundledDefaults(context)
            return of(context).read()
        }

        fun saveUserConfiguration(context: Context, endpoint: String, tokenUpdate: HubTokenUpdate) =
            of(context).saveUserConfiguration(endpoint, tokenUpdate)

        fun disconnect(context: Context) = of(context).disconnect()

        fun hasValidEndpoint(context: Context): Boolean = read(context).source != HubConfigSource.NONE
    }
}
