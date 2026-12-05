package com.example.speakerremote

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.map

private val Context.store by preferencesDataStore("speaker_settings")
private val IP = stringPreferencesKey("ip")
private val PIN = stringPreferencesKey("pin")

class Prefs(private val ctx: Context) {
    val settings = ctx.store.data.map { (it[IP] ?: "192.168.5.231") to (it[PIN] ?: "1234") }
    suspend fun save(ip: String, pin: String) {
        ctx.store.edit { it[IP] = ip.trim(); it[PIN] = pin.trim() }
    }
}
