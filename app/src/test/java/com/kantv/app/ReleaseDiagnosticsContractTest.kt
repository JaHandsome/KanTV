package com.kantv.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 正式包播放监测边界契约（与 `docs/PLAYBACK_STABILITY.md` 一致）：
 * 1. `release` 构建类型必须显式保持 `KANTV_DIAGNOSTICS=false`，不得带回持续采样或观测开销；
 * 2. `defaultConfig` 保留空串 `DIAGNOSTIC_DEFAULT_ENDPOINT` / `DIAGNOSTIC_DEFAULT_TOKEN` 默认值
 *    （`tools/apk_release/prepare_release.py` 校验该公有默认字段为空）；
 * 3. `release` 块不得再覆盖注入已失效的诊断端点/上传码或输出误导性告警。
 *
 * 测试工作目录是 app/，因此这里的 build.gradle.kts 就是 app/build.gradle.kts。
 */
class ReleaseDiagnosticsContractTest {
    private val gradle: String = File("build.gradle.kts").readText()

    @Test
    fun releaseBuildTypeExplicitlyDisablesDiagnostics() {
        val release = releaseBlock()
        assertTrue(
            "release 必须显式设置 KANTV_DIAGNOSTICS=false",
            release.contains("""buildConfigField("boolean", "KANTV_DIAGNOSTICS", "false")"""),
        )
        assertFalse(
            "release 不得启用 KANTV_DIAGNOSTICS=true",
            release.contains("""buildConfigField("boolean", "KANTV_DIAGNOSTICS", "true")"""),
        )
    }

    @Test
    fun defaultConfigKeepsEmptyDiagnosticDefaultsAndReleaseHasNoDeadDiagnosticOverrides() {
        val defaultConfig = gradle.substringAfter("defaultConfig {").substringBefore("signingConfigs {")
        assertTrue(
            "defaultConfig 必须保留空串 DIAGNOSTIC_DEFAULT_ENDPOINT（prepare_release.py 契约）",
            defaultConfig.contains("""buildConfigField("String", "DIAGNOSTIC_DEFAULT_ENDPOINT", "\"\"")"""),
        )
        assertTrue(
            "defaultConfig 必须保留空串 DIAGNOSTIC_DEFAULT_TOKEN（prepare_release.py 契约）",
            defaultConfig.contains("""buildConfigField("String", "DIAGNOSTIC_DEFAULT_TOKEN", "\"\"")"""),
        )

        val release = releaseBlock()
        assertFalse(
            "release 不得覆盖 DIAGNOSTIC_DEFAULT_ENDPOINT",
            release.contains("DIAGNOSTIC_DEFAULT_ENDPOINT"),
        )
        assertFalse(
            "release 不得覆盖 DIAGNOSTIC_DEFAULT_TOKEN",
            release.contains("DIAGNOSTIC_DEFAULT_TOKEN"),
        )
    }

    private fun releaseBlock(): String {
        val buildTypes = gradle.substringAfter("buildTypes {").substringBefore("compileOptions {")
        assertTrue("buildTypes 缺少 release 块", buildTypes.contains("release {"))
        return buildTypes.substringAfter("release {")
    }
}
