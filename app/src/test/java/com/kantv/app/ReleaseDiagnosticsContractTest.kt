package com.kantv.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Test

class ReleaseDiagnosticsContractTest {
    @Test
    fun diagnosticsFieldsAreAbsentFromEveryBuildType() {
        val gradle = File("build.gradle.kts").readText()
        val fields = BuildConfig::class.java.declaredFields.map { it.name }
        for (name in listOf("KANTV_DIAGNOSTICS", "DIAGNOSTIC_DEFAULT_")) {
            assertFalse("Forbidden Gradle field: $name", gradle.contains(name))
            assertFalse("Forbidden BuildConfig field: $name", fields.any { it.startsWith(name) })
        }
    }
}
