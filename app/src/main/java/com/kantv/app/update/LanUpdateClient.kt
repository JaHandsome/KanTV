package com.kantv.app.update

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.edit
import com.kantv.app.BuildConfig
import com.kantv.app.playback.PlaybackActivityFlag
import com.kantv.app.util.Hashing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.Executors

data class LanUpdateConfiguration(val latestEndpoint: String, val token: String)

object LanUpdateConfig {
    private const val PREFS = "lan_update"
    private const val DEFAULTS_APPLIED = "defaults_applied"
    private const val DEFAULTS_VERSION_CODE = "defaults_version_code"

    fun preferences(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    internal fun bundledDefaults(
        endpoint: String = BuildConfig.UPDATE_DEFAULT_ENDPOINT,
        token: String = BuildConfig.UPDATE_DEFAULT_TOKEN,
    ): LanUpdateConfiguration? =
        if (LanUpdateEndpointPolicy.validLatestEndpoint(endpoint) && LanUpdateEndpointPolicy.validToken(token)) {
            LanUpdateConfiguration(endpoint, token)
        } else null

    internal fun shouldReapplyBundledDefaults(
        defaultsApplied: Boolean,
        appliedVersionCode: Int,
        currentVersionCode: Int,
        currentEndpoint: String?,
        currentToken: String?,
        defaultEndpoint: String,
        defaultToken: String,
    ): Boolean {
        if (bundledDefaults(defaultEndpoint, defaultToken) == null) return false
        return !defaultsApplied || appliedVersionCode != currentVersionCode ||
            currentEndpoint != defaultEndpoint || currentToken != defaultToken
    }

    fun initializeBundledDefaults(context: Context) {
        read(context)
    }

    fun read(context: Context): LanUpdateConfiguration? =
        read(bundledDefaults(), BuildConfig.VERSION_CODE) { preferences(context) }

    internal fun read(
        defaults: LanUpdateConfiguration?,
        versionCode: Int,
        preferences: () -> SharedPreferences,
    ): LanUpdateConfiguration? {
        // A public build must neither consult nor erase a previous paired build's preferences.
        if (defaults == null) return null
        val prefs = preferences()
        if (shouldReapplyBundledDefaults(
                defaultsApplied = prefs.getBoolean(DEFAULTS_APPLIED, false),
                appliedVersionCode = prefs.getInt(DEFAULTS_VERSION_CODE, 0),
                currentVersionCode = versionCode,
                currentEndpoint = prefs.getString("endpoint", null),
                currentToken = prefs.getString("token", null),
                defaultEndpoint = defaults.latestEndpoint,
                defaultToken = defaults.token,
            )
        ) {
            prefs.edit {
                putString("endpoint", defaults.latestEndpoint)
                putString("token", defaults.token)
                putString("status", "自动更新已就绪，尚未检查")
                remove("available_version_name")
                remove("available_version_code")
                putBoolean(DEFAULTS_APPLIED, true)
                putInt(DEFAULTS_VERSION_CODE, versionCode)
            }
        }
        return defaults
    }
}

object LanUpdateStatusStore {
    private const val UNCONFIGURED = "当前版本未开启自动更新"
    private const val KEY_AVAILABLE_VERSION_NAME = "available_version_name"
    private const val KEY_AVAILABLE_VERSION_CODE = "available_version_code"
    private const val KEY_LAST_CHECK_AT_MS = "last_check_at_ms"

    fun text(context: Context): String = text(LanUpdateConfig.bundledDefaults()) {
        LanUpdateConfig.preferences(context).getString("status", null)
    }

    internal fun text(defaults: LanUpdateConfiguration?, stored: () -> String?): String =
        if (defaults == null) UNCONFIGURED else stored() ?: UNCONFIGURED

    fun availableVersionName(context: Context): String? = availableVersionName(
        defaults = LanUpdateConfig.bundledDefaults(),
        currentVersionCode = BuildConfig.VERSION_CODE.toLong(),
        preferences = { LanUpdateConfig.preferences(context) },
    )

    internal fun availableVersionName(
        defaults: LanUpdateConfiguration?,
        currentVersionCode: Long,
        preferences: () -> SharedPreferences,
    ): String? {
        if (defaults == null) return null
        val prefs = preferences()
        val versionCode = prefs.getLong(KEY_AVAILABLE_VERSION_CODE, 0L)
        if (versionCode <= currentVersionCode) return null
        return prefs.getString(KEY_AVAILABLE_VERSION_NAME, null)?.takeIf { it.isNotBlank() }
    }

    fun hasAvailableUpdate(context: Context): Boolean = availableVersionName(context) != null

    fun lastCheckAtMs(context: Context): Long = lastCheckAtMs(LanUpdateConfig.bundledDefaults()) {
        LanUpdateConfig.preferences(context)
    }

    internal fun lastCheckAtMs(
        defaults: LanUpdateConfiguration?,
        preferences: () -> SharedPreferences,
    ): Long = if (defaults == null) 0L else preferences().getLong(KEY_LAST_CHECK_AT_MS, 0L)

    fun record(context: Context, status: String, checkedAtMs: Long = 0L) =
        record(LanUpdateConfig.bundledDefaults(), status, checkedAtMs) { LanUpdateConfig.preferences(context) }

    internal fun record(
        defaults: LanUpdateConfiguration?,
        status: String,
        checkedAtMs: Long = 0L,
        preferences: () -> SharedPreferences,
    ) {
        if (defaults == null) return
        preferences().edit {
            putString("status", status)
            if (checkedAtMs > 0) putLong(KEY_LAST_CHECK_AT_MS, checkedAtMs)
        }
    }

    fun recordAvailableUpdate(context: Context, manifest: LanReleaseManifest?) =
        recordAvailableUpdate(LanUpdateConfig.bundledDefaults(), manifest) { LanUpdateConfig.preferences(context) }

    internal fun recordAvailableUpdate(
        defaults: LanUpdateConfiguration?,
        manifest: LanReleaseManifest?,
        preferences: () -> SharedPreferences,
    ) {
        if (defaults == null) return
        preferences().edit {
            if (manifest == null) {
                remove(KEY_AVAILABLE_VERSION_NAME)
                remove(KEY_AVAILABLE_VERSION_CODE)
            } else {
                putString(KEY_AVAILABLE_VERSION_NAME, manifest.versionName)
                putLong(KEY_AVAILABLE_VERSION_CODE, manifest.versionCode)
            }
        }
    }
}

sealed interface LanUpdateCheckResult {
    data class Available(val manifest: LanReleaseManifest, val statusText: String) : LanUpdateCheckResult
    data class UpToDate(val statusText: String) : LanUpdateCheckResult
    data class Unavailable(val statusText: String) : LanUpdateCheckResult
}

class LanUpdateException(val code: String) : IOException(code)

class LanUpdateClient(
    private val configuration: LanUpdateConfiguration,
) {
    fun fetchManifest(abi: String? = null): LanReleaseManifest {
        if (!LanUpdateEndpointPolicy.validLatestEndpoint(configuration.latestEndpoint) ||
            !LanUpdateEndpointPolicy.validToken(configuration.token)
        ) throw LanUpdateException("INVALID_CONFIG")
        val connection = open(URI(configuration.latestEndpoint), abi)
        try {
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw LanUpdateException("MANIFEST_HTTP_$code")
            val contentType = connection.contentType.orEmpty().substringBefore(';').trim().lowercase()
            if (contentType != "application/json") throw LanUpdateException("MANIFEST_CONTENT_TYPE")
            val length = responseContentLength(connection)
            if (length !in 1..MAX_MANIFEST_BYTES.toLong()) throw LanUpdateException("MANIFEST_LENGTH")
            val bytes = connection.inputStream.use { input ->
                val output = ByteArray(length.toInt())
                var offset = 0
                while (offset < output.size) {
                    val count = input.read(output, offset, output.size - offset)
                    if (count < 0) throw LanUpdateException("MANIFEST_INCOMPLETE")
                    offset += count
                }
                if (input.read() != -1) throw LanUpdateException("MANIFEST_LENGTH_MISMATCH")
                output
            }
            return try {
                LanReleaseManifestParser.parse(bytes.toString(Charsets.UTF_8))
            } catch (_: IllegalArgumentException) {
                throw LanUpdateException("MANIFEST_INVALID")
            }
        } finally {
            connection.disconnect()
        }
    }

    fun download(
        context: Context,
        manifest: LanReleaseManifest,
        onProgress: ((Long, Long) -> Unit)? = null,
        abi: String? = null,
    ): File {
        val artifactUri = LanUpdateEndpointPolicy.artifactUri(configuration.latestEndpoint, manifest.apkPath)
            ?: throw LanUpdateException("ARTIFACT_URL_INVALID")
        val directory = File(context.cacheDir, "lan-updates")
        if (!directory.exists() && !directory.mkdirs()) throw LanUpdateException("CACHE_UNAVAILABLE")
        val destination = File(directory, "update-${manifest.versionCode}-${manifest.sha256.take(12)}.apk")
        if (destination.isFile && destination.length() == manifest.size &&
            LanUpdateArtifactPolicy.sha256(destination) == manifest.sha256
        ) return destination
        val temporary = File(directory, destination.name + ".part")
        if (temporary.exists() && !temporary.delete()) throw LanUpdateException("CACHE_UNAVAILABLE")
        val connection = open(artifactUri, abi)
        try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                throw LanUpdateException("APK_HTTP_${connection.responseCode}")
            }
            val length = responseContentLength(connection)
            if (length != manifest.size || length !in 1..MAX_APK_BYTES) throw LanUpdateException("APK_LENGTH")
            val digest = MessageDigest.getInstance("SHA-256")
            var received = 0L
            var lastReportedPercent = -PROGRESS_STEP_PERCENT
            FileOutputStream(temporary).use { output ->
                connection.inputStream.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        received += count
                        if (received > manifest.size || received > MAX_APK_BYTES) throw LanUpdateException("APK_TOO_LARGE")
                        output.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                        if (onProgress != null) {
                            val percent = ((received * 100) / manifest.size).toInt()
                            if (percent - lastReportedPercent >= PROGRESS_STEP_PERCENT) {
                                lastReportedPercent = percent
                                onProgress(received, manifest.size)
                            }
                        }
                    }
                }
                output.fd.sync()
            }
            val actualHash = Hashing.hex(digest.digest())
            if (received != manifest.size) throw LanUpdateException("APK_INCOMPLETE")
            if (actualHash != manifest.sha256) throw LanUpdateException("APK_HASH_MISMATCH")
            if (destination.exists() && !destination.delete()) throw LanUpdateException("CACHE_UNAVAILABLE")
            if (!temporary.renameTo(destination)) throw LanUpdateException("CACHE_FINALIZE_FAILED")
            return destination
        } finally {
            connection.disconnect()
            if (temporary.exists()) temporary.delete()
        }
    }

    private fun open(uri: URI, abi: String? = null): HttpURLConnection = (uri.toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
        requestMethod = "GET"
        instanceFollowRedirects = false
        connectTimeout = CONNECT_TIMEOUT_MS
        readTimeout = READ_TIMEOUT_MS
        setRequestProperty("Authorization", "Bearer ${configuration.token}")
        setRequestProperty("Accept-Encoding", "identity")
        // 只发送受控的 ABI 词汇，绝不把设备原始字符串直接透传给 NAS。
        if (abi != null && LanUpdateAbiPolicy.isPublished(abi)) {
            setRequestProperty(LanUpdateAbiPolicy.ABI_HEADER, abi)
        }
        useCaches = false
    }

    private fun responseContentLength(connection: HttpURLConnection): Long {
        val raw = connection.getHeaderField("Content-Length") ?: return -1
        if (raw.isEmpty() || raw.length > 12 || raw.any { it !in '0'..'9' }) return -1
        return raw.toLongOrNull() ?: -1
    }

    companion object {
        const val MAX_MANIFEST_BYTES = 16 * 1024
        const val MAX_APK_BYTES = 256L * 1024 * 1024
        const val PROGRESS_STEP_PERCENT = 5
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val READ_TIMEOUT_MS = 20_000
    }
}

object InstalledPackageInspector {
    fun currentIdentity(context: Context): ApkIdentity? = packageInfo(context.packageManager, context.packageName)?.toIdentity()

    /**
     * 当前已装 APK 内含的 ABI 集合（单 ABI 包只会有一个）。用于选择更新通道，
     * 保证不会把 32 位包更新成 64 位包（或反之）。读取失败返回空集合。
     */
    fun installedAbis(context: Context): Set<String> = runCatching {
        ApkAbiInspector.containedAbis(File(context.applicationInfo.sourceDir))
    }.getOrDefault(emptySet())

    fun archiveIdentity(context: Context, apk: File): ApkIdentity? {
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        val info = if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageArchiveInfo(apk.absolutePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageArchiveInfo(apk.absolutePath, flags)
        }
        return info?.toIdentity()
    }

    private fun packageInfo(packageManager: PackageManager, packageName: String): PackageInfo? = try {
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        if (Build.VERSION.SDK_INT >= 33) {
            packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, flags)
        }
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    private fun PackageInfo.toIdentity(): ApkIdentity? {
        val signatures = if (Build.VERSION.SDK_INT >= 28) {
            signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            this.signatures
        } ?: return null
        if (signatures.isEmpty()) return null
        val digests = signatures.map { signature ->
            Hashing.sha256Hex(signature.toByteArray())
        }.toSet()
        return ApkIdentity(packageName, if (Build.VERSION.SDK_INT >= 28) longVersionCode else {
            @Suppress("DEPRECATION")
            versionCode.toLong()
        }, digests)
    }
}

object LanUpdateManager {
    private const val AUTOMATIC_INITIAL_DELAY_MS = 20_000L
    private const val PERMISSION_RETURN_DELAY_MS = 1_500L
    private const val AUTO_PERMISSION_PENDING = "auto_permission_pending"
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "kantv-lan-update").apply { isDaemon = true }
    }
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val mainScope by lazy { CoroutineScope(SupervisorJob() + mainHandler.asCoroutineDispatcher().immediate) }
    private val worker = executor.asCoroutineDispatcher()
    private val automaticAttempt = AutomaticUpdateAttempt()
    private var automaticForegroundActivity = WeakReference<Activity>(null)

    /**
     * 轻量检查更新清单（仅 ~1 KB JSON）：播放中也可安全调用，绝不下载安装包或弹窗打断观看。
     * 检查结果会同步写入 [LanUpdateStatusStore]，供菜单/设置页展示“有新版本”。
     */
    fun checkForUpdate(context: Context, callback: (LanUpdateCheckResult) -> Unit = {}) {
        val app = context.applicationContext
        executor.execute {
            val result = checkManifestBlocking(app)
            mainHandler.post { callback(result) }
        }
    }

    /**
     * Runs once per foreground app process (and re-checks every 6h while long-lived).
     * Lightweight manifest checks run even during playback so Settings/Menu reflect new releases;
     * APK download and installation remain strictly deferred while playback is active.
     */
    fun scheduleForegroundAutoUpdate(activity: Activity) {
        val app = activity.applicationContext
        if (LanUpdateConfig.read(app) == null) return
        automaticForegroundActivity = WeakReference(activity)
        val returningFromPermission = LanUpdateConfig.preferences(app)
            .getBoolean(AUTO_PERMISSION_PENDING, false)
        val lastCheckAt = LanUpdateStatusStore.lastCheckAtMs(app)
        if (!automaticAttempt.reserveIfDue(returningFromPermission, System.currentTimeMillis(), lastCheckAt)) return
        mainHandler.postDelayed({
            val foreground = automaticForegroundActivity.get()?.takeIf(::isForeground)
            if (foreground == null) {
                if (!returningFromPermission) automaticAttempt.retryWhenForeground()
                return@postDelayed
            }
            mainScope.launch {
                automaticAttempt.runIfIdle { runAutomaticUpdate(foreground, returningFromPermission) }
            }
        }, if (returningFromPermission) PERMISSION_RETURN_DELAY_MS else AUTOMATIC_INITIAL_DELAY_MS)
    }

    fun downloadAndInstall(activity: Activity, callback: (String) -> Unit = {}, onProgress: ((String) -> Unit)? = null) {
        val app = activity.applicationContext
        LanUpdateStatusStore.record(app, "正在下载更新…")
        val progressReporter: ((Long, Long) -> Unit)? = if (onProgress == null) null else { received, total ->
            val percent = ((received * 100) / total).toInt()
            val text = "正在下载更新… $percent%（${received / (1024 * 1024)} MB / ${total / (1024 * 1024)} MB）"
            mainHandler.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                LanUpdateStatusStore.record(app, text)
                onProgress.invoke(text)
            }
        }
        mainScope.launch {
            fun isAlive() = !activity.isFinishing && !activity.isDestroyed
            val prepared = withContext(worker) { prepareArtifact(app, progressReporter) }
            val status = when (prepared) {
                is PreparedArtifact.Failure -> prepared.message
                is PreparedArtifact.Ready -> {
                    val result = submitInstall(::isAlive) {
                        LanPackageInstaller.submit(activity, prepared.file, prepared.manifest) {
                            LanUpdateStatusStore.record(app, "安装包已就绪，请在系统提示中确认安装")
                        }
                    } ?: return@launch
                    when (result) {
                        is InstallSubmission.NeedsUnknownSourcesPermission -> {
                            activity.startActivity(result.intent)
                            "请允许“看电视”安装应用，然后返回再次选择安装更新"
                        }
                        InstallSubmission.Submitted -> {
                            if (isAlive()) callback(LanUpdateStatusStore.text(app))
                            return@launch
                        }
                        InstallSubmission.Failed -> "无法启动安装，请稍后重试"
                    }
                }
            }
            if (!isAlive()) return@launch
            LanUpdateStatusStore.record(app, status)
            callback(status)
        }
    }

    /** Called on the main handler. Only the blocking PackageInstaller work leaves it. */
    internal suspend fun submitInstall(
        canSubmit: () -> Boolean,
        submit: () -> InstallSubmission,
    ): InstallSubmission? {
        if (!canSubmit()) return null
        val result = withContext(worker) { submit() }
        // Permission UI may no longer be safe when the package manager returns.
        if (result is InstallSubmission.NeedsUnknownSourcesPermission && !canSubmit()) return null
        return result
    }

    private suspend fun runAutomaticUpdate(activity: Activity, returningFromPermission: Boolean) {
        val app = activity.applicationContext
        if (returningFromPermission && !app.packageManager.canRequestPackageInstalls()) {
            setPermissionPending(app, false)
            LanUpdateStatusStore.record(app, "未获得安装应用权限；可在设置中手动再次安装更新")
            return
        }
        if (returningFromPermission) setPermissionPending(app, false)
        val outcome = withContext(worker) {
            executeAutomaticFlow(
                checkManifest = { checkManifestBlocking(app) },
                isPlaybackActive = PlaybackActivityFlag::isActive,
                downloadAndVerify = { manifest ->
                    downloadAndVerifyManifest(app, manifest) { received, total ->
                        val percent = ((received * 100) / total).toInt()
                        LanUpdateStatusStore.record(
                            app,
                            "正在后台下载更新… $percent%（${received / (1024 * 1024)} MB / ${total / (1024 * 1024)} MB）",
                        )
                    }
                },
            )
        }
        val status = when (outcome) {
            is AutomaticFlowOutcome.UpToDate -> outcome.statusText
            is AutomaticFlowOutcome.Failed -> {
                automaticAttempt.retryWhenForeground()
                outcome.statusText
            }
            is AutomaticFlowOutcome.DeferredForPlayback -> {
                automaticAttempt.retryWhenForeground()
                outcome.statusText
            }
            is AutomaticFlowOutcome.ReadyToInstall -> {
                val result = submitInstall(
                    canSubmit = {
                        val reason = automaticInstallDeferral(
                            outcome.manifest,
                            foreground = isForeground(activity),
                            playbackActive = PlaybackActivityFlag.isActive(),
                        )
                        if (reason != null) {
                            automaticAttempt.retryWhenForeground()
                            LanUpdateStatusStore.record(app, reason, System.currentTimeMillis())
                        }
                        reason == null
                    },
                    submit = {
                        LanPackageInstaller.submit(activity, outcome.file, outcome.manifest) {
                            LanUpdateStatusStore.record(app, "新版本已就绪，请在系统提示中确认安装", System.currentTimeMillis())
                        }
                    },
                ) ?: return
                when (result) {
                    is InstallSubmission.NeedsUnknownSourcesPermission -> automaticPermissionStatus(
                        automaticAttempt,
                        returningFromPermission,
                        setPending = { setPermissionPending(app, it) },
                        launch = { activity.startActivity(result.intent) },
                    )
                    InstallSubmission.Submitted -> {
                        setPermissionPending(app, false)
                        return
                    }
                    InstallSubmission.Failed -> {
                        setPermissionPending(app, false)
                        "无法启动安装，当前版本保持不变"
                    }
                }
            }
        }
        LanUpdateStatusStore.record(app, status, System.currentTimeMillis())
    }

    internal fun automaticPermissionStatus(
        automaticAttempt: AutomaticUpdateAttempt,
        returningFromPermission: Boolean,
        setPending: (Boolean) -> Unit,
        launch: () -> Unit,
    ): String {
        if (!returningFromPermission) {
            setPending(true)
            if (runCatching(launch).isSuccess) return "请允许“看电视”安装应用；返回后将自动继续"
        }
        setPending(false)
        automaticAttempt.retryWhenForeground()
        return if (returningFromPermission) "未获得安装应用权限；将在下次回到前台时自动重试"
        else "无法打开系统安装授权页；将在下次回到前台时自动重试"
    }

    internal fun automaticInstallDeferral(
        manifest: LanReleaseManifest,
        foreground: Boolean,
        playbackActive: Boolean,
    ): String? = when {
        !foreground -> "发现新版本 ${manifest.versionName}；应用回到前台后自动安装"
        playbackActive -> "新版本 ${manifest.versionName} 已下载；停止播放后自动安装"
        else -> null
    }

    internal sealed interface AutomaticFlowOutcome {
        data class UpToDate(val statusText: String) : AutomaticFlowOutcome
        data class Failed(val statusText: String) : AutomaticFlowOutcome
        data class DeferredForPlayback(val manifest: LanReleaseManifest, val statusText: String) : AutomaticFlowOutcome
        data class ReadyToInstall(val manifest: LanReleaseManifest, val file: File) : AutomaticFlowOutcome
    }

    /**
     * Pure automatic update flow: always performs the lightweight manifest check (even during
     * playback), and strictly defers APK download and installation while playback is active.
     */
    internal fun executeAutomaticFlow(
        checkManifest: () -> LanUpdateCheckResult,
        isPlaybackActive: () -> Boolean,
        downloadAndVerify: (LanReleaseManifest) -> PreparedArtifact,
    ): AutomaticFlowOutcome {
        val manifestResult = checkManifest()
        val manifest = when (manifestResult) {
            is LanUpdateCheckResult.UpToDate -> return AutomaticFlowOutcome.UpToDate(manifestResult.statusText)
            is LanUpdateCheckResult.Unavailable -> return AutomaticFlowOutcome.Failed(manifestResult.statusText)
            is LanUpdateCheckResult.Available -> manifestResult.manifest
        }
        // 无感标准：轻量清单检查已完成并写入“有新版本”提示；几十 MB 的 APK 下载严格避让播放中带宽。
        if (isPlaybackActive()) {
            return AutomaticFlowOutcome.DeferredForPlayback(
                manifest = manifest,
                statusText = "发现新版本 ${manifest.versionName}，停止播放后自动更新",
            )
        }
        return when (val prepared = downloadAndVerify(manifest)) {
            is PreparedArtifact.Failure -> AutomaticFlowOutcome.Failed(prepared.message)
            is PreparedArtifact.Ready -> {
                if (isPlaybackActive()) {
                    AutomaticFlowOutcome.DeferredForPlayback(
                        manifest = prepared.manifest,
                        statusText = "新版本 ${prepared.manifest.versionName} 已下载；停止播放后自动安装",
                    )
                } else {
                    AutomaticFlowOutcome.ReadyToInstall(prepared.manifest, prepared.file)
                }
            }
        }
    }

    private fun setPermissionPending(context: Context, pending: Boolean) {
        LanUpdateConfig.preferences(context).edit { putBoolean(AUTO_PERMISSION_PENDING, pending) }
    }

    private fun isForeground(activity: Activity): Boolean =
        !activity.isFinishing &&
            !activity.isDestroyed &&
            activity.window.decorView.hasWindowFocus()

    /** 本次更新应走的 ABI 通道；null 表示退回 legacy 行为（不带 ABI 头、不校验 ABI）。 */
    private fun updateAbi(context: Context): String? =
        LanUpdateAbiPolicy.select(InstalledPackageInspector.installedAbis(context), Build.SUPPORTED_ABIS.toList())

    internal fun checkManifestBlocking(context: Context): LanUpdateCheckResult {
        val configuration = LanUpdateConfig.read(context)
        val nowMs = System.currentTimeMillis()
        if (configuration == null) {
            val message = "当前版本未开启自动更新"
            LanUpdateStatusStore.record(context, message, nowMs)
            return LanUpdateCheckResult.Unavailable(message)
        }
        val result = try {
            val manifest = LanUpdateClient(configuration).fetchManifest(updateAbi(context))
            val installed = InstalledPackageInspector.currentIdentity(context)
            if (installed == null) {
                LanUpdateCheckResult.Unavailable("无法检查当前版本，已停止更新")
            } else {
                when (LanUpdateArtifactPolicy.checkOffer(manifest, context.packageName, installed.versionCode, installed.signerCertSha256)) {
                    ArtifactRejection.NONE -> {
                        LanUpdateStatusStore.recordAvailableUpdate(context, manifest)
                        LanUpdateCheckResult.Available(manifest, "发现新版本 ${manifest.versionName}，按确认安装")
                    }
                    ArtifactRejection.NOT_NEWER -> {
                        LanUpdateStatusStore.recordAvailableUpdate(context, null)
                        LanUpdateCheckResult.UpToDate("已是最新版本 ${BuildConfig.VERSION_NAME}")
                    }
                    else -> {
                        LanUpdateStatusStore.recordAvailableUpdate(context, null)
                        LanUpdateCheckResult.Unavailable("更新包与当前应用不匹配，已取消")
                    }
                }
            }
        } catch (_: IOException) {
            LanUpdateCheckResult.Unavailable("暂时无法连接更新服务，请稍后重试")
        } catch (_: Exception) {
            LanUpdateCheckResult.Unavailable("更新信息异常，已取消")
        }
        val statusText = when (result) {
            is LanUpdateCheckResult.Available -> result.statusText
            is LanUpdateCheckResult.UpToDate -> result.statusText
            is LanUpdateCheckResult.Unavailable -> result.statusText
        }
        LanUpdateStatusStore.record(context, statusText, nowMs)
        return result
    }

    private fun prepareArtifact(context: Context, onProgress: ((Long, Long) -> Unit)? = null): PreparedArtifact {
        return when (val checked = checkManifestBlocking(context)) {
            is LanUpdateCheckResult.UpToDate -> PreparedArtifact.Failure(checked.statusText)
            is LanUpdateCheckResult.Unavailable -> PreparedArtifact.Failure(checked.statusText)
            is LanUpdateCheckResult.Available -> downloadAndVerifyManifest(context, checked.manifest, onProgress)
        }
    }

    private fun downloadAndVerifyManifest(
        context: Context,
        manifest: LanReleaseManifest,
        onProgress: ((Long, Long) -> Unit)? = null,
    ): PreparedArtifact {
        val configuration = LanUpdateConfig.read(context)
            ?: return PreparedArtifact.Failure("当前版本未开启自动更新")
        return try {
            val client = LanUpdateClient(configuration)
            val targetAbi = updateAbi(context)
            val file = client.download(context, manifest, onProgress, targetAbi)
            verifyCachedArtifact(manifest, file, targetAbi) { InstalledPackageInspector.archiveIdentity(context, file) }
        } catch (_: IOException) {
            PreparedArtifact.Failure("更新下载失败，请稍后重试")
        } catch (_: Exception) {
            PreparedArtifact.Failure("更新包无效，已取消安装")
        }
    }

    internal fun verifyCachedArtifact(
        manifest: LanReleaseManifest,
        file: File,
        targetAbi: String?,
        archiveIdentity: () -> ApkIdentity?,
    ): PreparedArtifact {
        var verified = false
        try {
            val archive = archiveIdentity() ?: return PreparedArtifact.Failure("更新包校验失败，已取消安装")
            val rejection = LanUpdateArtifactPolicy.verifyDownloaded(
                manifest, file.length(), LanUpdateArtifactPolicy.sha256(file), archive,
                targetAbi, ApkAbiInspector.containedAbis(file),
            )
            if (rejection != ArtifactRejection.NONE) {
                return PreparedArtifact.Failure(
                    if (rejection == ArtifactRejection.ABI_MISMATCH) "更新包与当前设备不兼容，已取消安装"
                    else "更新包校验失败，已取消安装",
                )
            }
            verified = true
        } finally {
            if (!verified) file.delete()
        }
        file.parentFile?.listFiles()?.forEach { cached ->
            if (cached != file && cached.isFile && cached.name.startsWith("update-") && cached.name.endsWith(".apk")) {
                val version = cached.nameWithoutExtension.removePrefix("update-").substringBefore('-').toLongOrNull()
                if (version != null && version <= manifest.versionCode) cached.delete()
            }
        }
        return PreparedArtifact.Ready(manifest, file)
    }

    internal sealed interface PreparedArtifact {
        data class Ready(val manifest: LanReleaseManifest, val file: File) : PreparedArtifact
        data class Failure(val message: String) : PreparedArtifact
    }
}
