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
    val known: List<Found> = emptyList(),
    val album: String = "", val durationMs: Long = 0, val positionMs: Long = 0,
    val shuffle: Boolean? = null, val repeat: Boolean? = null, val sleepSecs: Int? = null,
    val presets: List<Entry> = emptyList(), val report: String? = null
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
        _ui.update { it.copy(ip = ip.trim(), pin = pin.trim(), modes = emptyList(), eqs = emptyList(), presets = emptyList()) }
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
            val volume = api.get("netRemote.sys.audio.volume")?.toIntOrNull()
            val muted = api.get("netRemote.sys.audio.mute")
            val mode = api.get("netRemote.sys.mode")?.toIntOrNull()
            val title = api.get("netRemote.play.info.name")
            val artist = api.get("netRemote.play.info.artist")
            val album = api.get("netRemote.play.info.album")
            val status = api.get("netRemote.play.status")?.toIntOrNull()
            val eq = api.get("netRemote.sys.audio.eqPreset")?.toIntOrNull()
            val duration = api.get("netRemote.play.info.duration")?.toLongOrNull()
            val position = api.get("netRemote.play.position")?.toLongOrNull()
            val shuffle = api.get("netRemote.play.shuffle")
            val repeat = api.get("netRemote.play.repeat")
            val sleep = api.get("netRemote.sys.sleep")?.toIntOrNull()
            _ui.update { c ->
                c.copy(
                    connected = true, error = null, power = power,
                    volume = if (volume != null && System.currentTimeMillis() > holdVolumeUntil) volume else c.volume,
                    muted = muted?.let { it == "1" } ?: c.muted,
                    mode = mode ?: c.mode,
                    title = title ?: c.title, artist = artist ?: c.artist, album = album.orEmpty(),
                    playing = status?.let { it == 2 } ?: c.playing,
                    eq = eq ?: c.eq,
                    durationMs = duration ?: 0L, positionMs = position ?: 0L,
                    shuffle = shuffle?.let { it == "1" }, repeat = repeat?.let { it == "1" },
                    sleepSecs = sleep
                )
            }
        } catch (e: Exception) {
            _ui.update { it.copy(connected = false, error = e.message ?: "Cannot reach speaker") }
        }
    }

    private suspend fun loadStatic() {
        val name = api.get("netRemote.sys.info.friendlyName")
        val steps = api.get("netRemote.sys.caps.volumeSteps")?.toIntOrNull() ?: 32
        val modes = api.list("netRemote.sys.caps.validModes", 20)
        val eqs = runCatching { api.list("netRemote.sys.caps.eqPresets", 15) }.getOrDefault(emptyList())
        val presets = runCatching { api.list("netRemote.nav.presets", 20) }
            .getOrDefault(emptyList()).filter { it.label.isNotBlank() }
        _ui.update { it.copy(name = name ?: it.name, maxVolume = steps, modes = modes, eqs = eqs, presets = presets) }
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
    fun toggleShuffle() = act { api.set("netRemote.play.shuffle", if (_ui.value.shuffle == true) 0 else 1) }
    fun toggleRepeat() = act { api.set("netRemote.play.repeat", if (_ui.value.repeat == true) 0 else 1) }
    fun setSleep(secs: Int) = act { api.set("netRemote.sys.sleep", secs) }
    fun selectPreset(key: Int) = act { api.set("netRemote.nav.action.selectPreset", key) }
    fun clearReport() { _ui.update { it.copy(report = null) } }

    /** Asks the speaker about a list of features and shows which ones it answers. */
    fun diagnose() = viewModelScope.launch {
        val nodes = listOf(
            "netRemote.sys.info.version", "netRemote.sys.net.wlan.rssi", "netRemote.sys.power",
            "netRemote.sys.mode", "netRemote.sys.audio.volume", "netRemote.sys.audio.mute",
            "netRemote.sys.audio.eqPreset", "netRemote.sys.audio.eqCustom.param0",
            "netRemote.sys.audio.eqCustom.param1", "netRemote.sys.sleep",
            "netRemote.play.shuffle", "netRemote.play.repeat", "netRemote.play.position",
            "netRemote.play.info.duration", "netRemote.play.info.album", "netRemote.play.info.graphicUri"
        )
        val sb = StringBuilder()
        try {
            for (n in nodes) {
                val v = api.get(n)
                sb.append(if (v != null) "OK   $n = $v\n" else "--   $n (not supported)\n")
            }
        } catch (e: Exception) {
            sb.append("Error: ${e.message}")
        }
        _ui.update { it.copy(report = sb.toString()) }
    }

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
