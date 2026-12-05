package com.example.speakerremote

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.map

private val Context.store by preferencesDataStore("speaker_settings")
private val IP = stringPreferencesKey("ip")
private val PIN = stringPreferencesKey("pin")
private val KNOWN = stringPreferencesKey("known")

class Prefs(private val ctx: Context) {
    val settings = ctx.store.data.map { (it[IP] ?: "192.168.5.231") to (it[PIN] ?: "1234") }

    val known = ctx.store.data.map { p ->
        (p[KNOWN] ?: "").lines().mapNotNull { line ->
            val i = line.indexOf('|')
            if (i > 0) Found(line.substring(0, i), line.substring(i + 1)) else null
        }
    }

    suspend fun save(ip: String, pin: String) {
        ctx.store.edit { it[IP] = ip.trim(); it[PIN] = pin.trim() }
    }

    suspend fun saveKnown(list: List<Found>) {
        ctx.store.edit { prefs ->
            prefs[KNOWN] = list.joinToString("\n") { "${it.ip}|${it.name.replace('\n', ' ')}" }
        }
    }
}
