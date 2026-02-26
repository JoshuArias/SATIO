package com.satio.satio.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

private val Context.dataStore by preferencesDataStore(name = "satio_store_v1")

class PreferencesDataSourceImpl(private val context: Context) : PreferencesDataSource {

    override suspend fun getInstallId(): String {
        val p = context.dataStore.data.first()
        val current = p[PrefsKeys.K_DEVICE_INSTALL_ID]
        if (!current.isNullOrBlank()) return current
        val newId = UUID.randomUUID().toString()
        context.dataStore.edit { prefs -> prefs[PrefsKeys.K_DEVICE_INSTALL_ID] = newId }
        return newId
    }

    override fun historyFlow(): Flow<List<HistoryEntry>> = context.dataStore.data.map { p ->
        parseHistory(p[PrefsKeys.K_HISTORY_JSON])
    }

    override suspend fun appendHistory(title: String, subtitle: String) {
        context.dataStore.edit { prefs ->
            val currentJson = prefs[PrefsKeys.K_HISTORY_JSON]
            val list = parseHistory(currentJson).toMutableList()
            list.add(0, HistoryEntry(System.currentTimeMillis(), title, subtitle))
            if (list.size > PrefsKeys.HISTORY_MAX_ITEMS) list.subList(PrefsKeys.HISTORY_MAX_ITEMS, list.size).clear()

            val arr = JSONArray()
            for (e in list) {
                val obj = JSONObject()
                obj.put("ts", e.timestampMs)
                obj.put("title", e.title)
                obj.put("subtitle", e.subtitle)
                arr.put(obj)
            }
            prefs[PrefsKeys.K_HISTORY_JSON] = arr.toString()
        }
    }

    override suspend fun edit(action: suspend (MutablePreferences) -> Unit) {
        context.dataStore.edit { prefs -> action(prefs) }
    }

    private fun parseHistory(json: String?): List<HistoryEntry> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(json)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                HistoryEntry(o.optLong("ts", 0L), o.optString("title"), o.optString("subtitle"))
            }
        } catch (_: Exception) { emptyList() }
    }
}
