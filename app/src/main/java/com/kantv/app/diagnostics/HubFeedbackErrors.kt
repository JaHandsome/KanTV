package com.kantv.app.diagnostics

import android.content.Context
import java.util.Locale

/** Keep the existing on-device error record for Hub freeze contract responses. */
internal object DiagnosticLedgerHealth {
    fun recordError(context: Context, code: String, atMs: Long = System.currentTimeMillis()) {
        context.getSharedPreferences("diagnostic_upload", Context.MODE_PRIVATE).edit()
            .putLong("ledger_last_error_at_ms", atMs)
            .putString("ledger_last_error_code", safeCode(code))
            .apply()
    }

    private fun safeCode(value: String): String = value.uppercase(Locale.ROOT)
        .filter { it in 'A'..'Z' || it in '0'..'9' || it == '_' }
        .take(48)
        .ifBlank { "UNKNOWN" }
}
