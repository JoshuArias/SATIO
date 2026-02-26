package com.satio.satio.data

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey

object PrefsKeys {
    val K_DEVICE_INSTALL_ID = stringPreferencesKey("device_install_id")
    val K_HISTORY_JSON = stringPreferencesKey("history_json")

    val K_POINTS = intPreferencesKey("points")
    val K_ADS_TODAY = intPreferencesKey("ads_today")

    val K_LAST_KNOWN_TIME = longPreferencesKey("m_last_known_time")
    val K_TIME_TAMPERED = booleanPreferencesKey("m_time_tampered")

    const val HISTORY_MAX_ITEMS = 200
}
