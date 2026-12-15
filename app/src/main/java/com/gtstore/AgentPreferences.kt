package com.gtstore

import android.content.Context

/** Preferências persistentes do agente Formiguinha (ciclo de atualização de 10h). */
object AgentPreferences {
    private const val PREFS = "GTSTORE_AI_AGENT"
    private const val KEY_ENABLED = "agent_enabled"
    private const val KEY_FORCE_UPDATE_ALL = "force_update_all"
    private const val KEY_CAPTURE_ALL_REGIONS = "capture_all_regions"
    private const val KEY_LAST_RUN = "last_run_at"
    private const val KEY_LAST_SUMMARY = "last_run_summary"

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)
    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun isForceUpdateAll(context: Context): Boolean = prefs(context).getBoolean(KEY_FORCE_UPDATE_ALL, false)
    fun setForceUpdateAll(context: Context, forceAll: Boolean) {
        prefs(context).edit().putBoolean(KEY_FORCE_UPDATE_ALL, forceAll).apply()
    }

    fun isCaptureAllRegions(context: Context): Boolean = prefs(context).getBoolean(KEY_CAPTURE_ALL_REGIONS, true)
    fun setCaptureAllRegions(context: Context, captureAll: Boolean) {
        prefs(context).edit().putBoolean(KEY_CAPTURE_ALL_REGIONS, captureAll).apply()
    }

    fun saveRun(context: Context, summary: String) {
        prefs(context).edit()
            .putLong(KEY_LAST_RUN, System.currentTimeMillis())
            .putString(KEY_LAST_SUMMARY, summary)
            .apply()
    }

    fun lastRunAt(context: Context): Long = prefs(context).getLong(KEY_LAST_RUN, 0L)

    fun lastSummary(context: Context): String =
        prefs(context).getString(KEY_LAST_SUMMARY, "Ainda não executado") ?: "Ainda não executado"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
