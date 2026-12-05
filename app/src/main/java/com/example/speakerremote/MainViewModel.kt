package com.example.speakerremote

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class UiState(
    val ip: String = "", val pin: String = "",
    val connected: Boolean = false, val error: String? = null,
    val name: String = "Speaker", val power: Boolean = false,
    val volume: Int = 0, val maxVolume: Int = 32, val muted: Boolean = false,
    val modes: List<Entry> = emptyList(), val mode: Int = -1,
    val title: String = "", val artist: String = "", val playing: Boolean = false,
    val eqs: List<Entry> = emptyList(), val eq: Int = -1,
    val scanning: Boolean = false, val scanMessage: String? = null,
    val known: List<Found> = emptyList()
)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = Prefs(app)
    private val api = FsApi()
    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui

    private var volumeJob: Job? = null
    private var holdVolumeUntil = 0L
    private var staticLoaded = false

    init {
        viewModelScope.launch {
            val (ip, pin) = prefs.settings.first()
            api.configure(ip, pin)
            val known = prefs.known.first()
            _ui.update { it.copy(ip = ip, pin = pin, known = known) }
            refresh()
        }
    }

    fun saveSettings(ip: String, pin: String) = viewModelScope.launch {
        prefs.save(ip, pin)
        api.configure(ip, pin)
        staticLoaded = false
        _ui.update { it.copy(ip = ip.trim(), pin = pin.trim(), modes = emptyList(), eqs = emptyList()) }
        refresh()
    }

    fun scan(pin: String) = viewModelScope.launch {
        _ui.update { it.copy(scanning = true, scanMessage = null) }
        val list = try { discoverSpeakers(getApplication(), pin.trim()) } catch (e: Exception) { emptyList() }
        val merged = (list + _ui.value.known).distinctBy { it.ip }
        if (list.isNotEmpty()) prefs.saveKnown(merged)
        _ui.update {
            it.copy(
                scanning = false, known = merged,
                scanMessage = if (list.isEmpty()) "No speakers found. Enter the IP manually."
                else "Found ${list.size} speaker(s). Tap one to connect."
            )
        }
    }

    suspend fun refresh() {
        try {
            val power = api.get("netRemote.sys.power")?.toIntOrNull() == 1
            if (!staticLoaded) loadStatic()
            var s = _ui.value.copy(connected = true, error = null, power = power)
            api.get("netRemote.sys.audio.volume")?.toIntOrNull()?.let {
                if (System.currentTimeMillis() > holdVolumeUntil) s = s.copy(volume = it)
            }
            api.get("netRemote.sys.audio.mute")?.let { s = s.copy(muted = it == "1") }
            api.get("netRemote.sys.mode")?.toIntOrNull()?.let { s = s.copy(mode = it) }
            api.get("netRemote.play.info.name")?.let { s = s.copy(title = it) }
            api.get("netRemote.play.info.artist")?.let { s = s.copy(artist = it) }
            api.get("netRemote.play.status")?.toIntOrNull()?.let { s = s.copy(playing = it == 2) }
            api.get("netRemote.sys.audio.eqPreset")?.toIntOrNull()?.let { s = s.copy(eq = it) }
            _ui.value = s
        } catch (e: Exception) {
            _ui.update { it.copy(connected = false, error = e.message ?: "Cannot reach speaker") }
        }
    }

    private suspend fun loadStatic() {
        val name = api.get("netRemote.sys.info.friendlyName")
        val steps = api.get("netRemote.sys.caps.volumeSteps")?.toIntOrNull() ?: 32
        val modes = api.list("netRemote.sys.caps.validModes", 20)
        val eqs = runCatching { api.list("netRemote.sys.caps.eqPresets", 15) }.getOrDefault(emptyList())
        _ui.update { it.copy(name = name ?: it.name, maxVolume = steps, modes = modes, eqs = eqs) }
        staticLoaded = true
    }

    private fun act(block: suspend () -> Unit) = viewModelScope.launch {
        try { block(); refresh() } catch (e: Exception) {
            _ui.update { it.copy(connected = false, error = e.message) }
        }
    }

    fun togglePower() = act { api.set("netRemote.sys.power", if (_ui.value.power) 0 else 1) }
    fun toggleMute() = act { api.set("netRemote.sys.audio.mute", if (_ui.value.muted) 0 else 1) }
    fun setMode(key: Int) = act { api.set("netRemote.sys.mode", key) }
    fun setEq(key: Int) = act { api.set("netRemote.sys.audio.eqPreset", key) }
    fun control(value: Int) = act { api.set("netRemote.play.control", value) }

    /** Updates the UI at once; sends to the speaker only after the slider has been still for 250 ms. */
    fun setVolume(v: Int) {
        holdVolumeUntil = System.currentTimeMillis() + 2500
        _ui.update { it.copy(volume = v) }
        volumeJob?.cancel()
        volumeJob = viewModelScope.launch {
            delay(250)
            try { api.set("netRemote.sys.audio.volume", v) } catch (e: Exception) {
                _ui.update { it.copy(connected = false, error = e.message) }
            }
        }
    }
}
