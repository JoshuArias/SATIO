package com.satio.satio.data

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import kotlinx.coroutines.flow.Flow

interface PreferencesDataSource {
    suspend fun getInstallId(): String
    fun historyFlow(): Flow<List<com.satio.satio.data.HistoryEntry>>
    suspend fun appendHistory(title: String, subtitle: String)
    suspend fun edit(action: suspend (MutablePreferences) -> Unit)
}
