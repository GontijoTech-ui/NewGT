package com.gtstore

import android.content.Context

/** Preferências persistentes do agente GTSTORE. */
object AgentPreferences {
    private const val PREFS = "GTSTORE_AI_AGENT"
    private const val KEY_ENABLED = "agent_enabled"
    private const val KEY_SOURCE_URL = "source_url"
    private const val KEY_LAST_RUN = "last_run_at"
    private const val KEY_LAST_SUMMARY = "last_run_summary"
    private const val KEY_USE_LOCAL_AI = "use_local_ai"

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)
    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun sourceUrl(context: Context): String = prefs(context).getString(KEY_SOURCE_URL, "") ?: ""
    fun setSourceUrl(context: Context, url: String) {
        prefs(context).edit().putString(KEY_SOURCE_URL, url).apply()
    }

    fun isLocalAiEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_USE_LOCAL_AI, true)
    fun setLocalAiEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_USE_LOCAL_AI, enabled).apply()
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
