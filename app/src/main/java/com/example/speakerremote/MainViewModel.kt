package com.example.speakerremote

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class Band(val key: Int, val label: String, val min: Int, val max: Int, val value: Int)

data class NavItem(val key: Int, val name: String, val type: Int)

data class MrDevice(val udn: String, val name: String, val ip: String, val role: Int)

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
    val presets: List<Entry> = emptyList(), val report: String? = null,
    val bands: List<Band> = emptyList(),
    val art: Bitmap? = null,
    val browse: Boolean = false, val navItems: List<NavItem> = emptyList(),
    val navBusy: Boolean = false, val navMessage: String? = null, val navHasMore: Boolean = false,
    val loudness: Boolean? = null,
    val groupState: Int? = null, val groupName: String = "", val groupVolume: Int? = null,
    val mrOpen: Boolean = false, val mrBusy: Boolean = false, val mrMessage: String? = null,
    val mrDevices: List<MrDevice> = emptyList()
)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = Prefs(app)
    private val api = FsApi()
    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui

    private var volumeJob: Job? = null
    private var holdVolumeUntil = 0L
    private var holdBandUntil = 0L
    private var holdGroupUntil = 0L
    private var groupVolumeJob: Job? = null
    private var shownArtUri = ""
    private val bandJobs = mutableMapOf<Int, Job>()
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
        _ui.update { it.copy(ip = ip.trim(), pin = pin.trim(), modes = emptyList(), eqs = emptyList(), presets = emptyList(), bands = emptyList()) }
        refresh()
    }

    private fun mergeKnown(old: List<Found>, new: List<Found>): List<Found> {
        val byIp = new.associateBy { it.ip }
        return old.map { byIp[it.ip] ?: it } + new.filter { n -> old.none { it.ip == n.ip } }
    }

    fun scan(pin: String) = viewModelScope.launch {
        _ui.update { it.copy(scanning = true, scanMessage = null) }
        val saved = _ui.value.known.map { it.ip } + _ui.value.ip
        val res = try {
            discoverSpeakers(getApplication(), pin.trim(), saved)
        } catch (e: Exception) {
            ScanResult(emptyList(), "Scan failed: ${e.message}")
        }
        val merged = mergeKnown(_ui.value.known, res.found)
        if (res.found.isNotEmpty()) prefs.saveKnown(merged)
        _ui.update {
            it.copy(
                scanning = false, known = merged,
                scanMessage = if (res.found.isEmpty()) "No speakers found. ${res.summary} You can add a speaker by IP below."
                else "Found ${res.found.size} speaker(s). ${res.summary} Tap one to connect."
            )
        }
    }

    fun addSpeaker(ip: String, pin: String) = viewModelScope.launch {
        val clean = ip.trim()
        if (clean.isEmpty()) return@launch
        val probed = probeSpeaker(clean, pin.trim())
        val merged = mergeKnown(_ui.value.known, listOf(probed ?: Found(clean, "Speaker $clean")))
        prefs.saveKnown(merged)
        _ui.update {
            it.copy(
                known = merged,
                scanMessage = if (probed != null) "Added ${probed.name}."
                else "Added $clean, but it did not answer. Check the IP and PIN."
            )
        }
    }

    fun removeKnown(ip: String) = viewModelScope.launch {
        val k = _ui.value.known.filter { it.ip != ip }
        prefs.saveKnown(k)
        _ui.update { it.copy(known = k) }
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
            val loud = api.get("netRemote.sys.audio.eqLoudness")
            val gState = api.get("netRemote.multiroom.group.state")?.toIntOrNull()
            val gName = api.get("netRemote.multiroom.group.name")
            val gVol = api.get("netRemote.multiroom.group.masterVolume")?.toIntOrNull()
            val artUri = api.get("netRemote.play.info.graphicUri").orEmpty()
            val bandVals = _ui.value.bands.map { api.get("netRemote.sys.audio.eqCustom.param${it.key}")?.toIntOrNull() }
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
                    durationMs = (duration ?: 0L).takeIf { it < 4_000_000_000L } ?: 0L,
                    positionMs = (position ?: 0L).takeIf { it < 4_000_000_000L } ?: 0L,
                    shuffle = shuffle?.let { it == "1" }, repeat = repeat?.let { it == "1" },
                    sleepSecs = sleep,
                    loudness = loud?.let { it == "1" },
                    groupState = gState, groupName = gName.orEmpty(),
                    groupVolume = if (gVol != null && System.currentTimeMillis() > holdGroupUntil) gVol else c.groupVolume,
                    bands = c.bands.mapIndexed { i, b ->
                        val bv = bandVals.getOrNull(i)
                        if (bv != null && System.currentTimeMillis() > holdBandUntil) b.copy(value = bv) else b
                    }
                )
            }
            updateArt(artUri)
        } catch (e: Exception) {
            _ui.update { it.copy(connected = false, error = e.message ?: "Cannot reach speaker") }
        }
    }

    // ---- Browse (internet radio, media server, ...) ----

    private suspend fun waitNavReady() {
        repeat(12) {
            val st = api.get("netRemote.nav.status")
            if (st == null) { delay(300); return }
            if (st == "1") return
            delay(250)
        }
    }

    private suspend fun loadNav(from: Int = -1, append: Boolean = false) {
        waitNavReady()
        val items = api.listFields("netRemote.nav.list", 40, from).map { (key, f) ->
            NavItem(key, f["name"].orEmpty(), f["type"]?.toIntOrNull() ?: 0)
        }
        _ui.update {
            it.copy(
                navItems = if (append) it.navItems + items else items,
                navBusy = false, navHasMore = items.size >= 40,
                navMessage = if (items.isEmpty() && !append) "Nothing to browse in this source." else null
            )
        }
    }

    private fun navFail(e: Exception) {
        _ui.update { it.copy(navBusy = false, navMessage = "Browsing failed: ${e.message}") }
    }

    fun openBrowse() = viewModelScope.launch {
        _ui.update { it.copy(browse = true, navBusy = true, navItems = emptyList(), navMessage = null, navHasMore = false) }
        try { api.set("netRemote.nav.state", 1); delay(150); loadNav() } catch (e: Exception) { navFail(e) }
    }

    fun closeBrowse() { _ui.update { it.copy(browse = false) } }

    fun navOpen(item: NavItem) = viewModelScope.launch {
        _ui.update { it.copy(navBusy = true) }
        try {
            if (item.type == 0) {
                api.set("netRemote.nav.action.navigate", item.key)
                loadNav()
            } else {
                api.set("netRemote.nav.action.selectItem", item.key)
                _ui.update { it.copy(browse = false, navBusy = false) }
                delay(500)
                refresh()
            }
        } catch (e: Exception) { navFail(e) }
    }

    fun navUp() = viewModelScope.launch {
        _ui.update { it.copy(navBusy = true) }
        try { api.set("netRemote.nav.action.navigate", 4294967295L); loadNav() } catch (e: Exception) { navFail(e) }
    }

    fun navMore() = viewModelScope.launch {
        val last = _ui.value.navItems.lastOrNull() ?: return@launch
        _ui.update { it.copy(navBusy = true) }
        try { loadNav(last.key, append = true) } catch (e: Exception) { navFail(e) }
    }

    // ---- Multiroom (play the same source on several speakers) ----

    private suspend fun loadDevices() {
        try {
            val list = api.listFields("netRemote.multiroom.device.listAll", 10).map { (_, f) ->
                MrDevice(
                    f["udn"].orEmpty(), f["friendlyname"].orEmpty().ifBlank { "Speaker" },
                    f["ipaddress"].orEmpty(), f["grouprole"]?.toIntOrNull() ?: 0
                )
            }.filter { it.udn.isNotBlank() }
            _ui.update {
                it.copy(
                    mrDevices = list, mrBusy = false,
                    mrMessage = if (list.isEmpty()) "No other multiroom speakers found. They must be on the same network and support multiroom." else null
                )
            }
        } catch (e: Exception) {
            _ui.update { it.copy(mrBusy = false, mrMessage = "Multiroom is not available: ${e.message}") }
        }
    }

    fun openGroup() = viewModelScope.launch {
        _ui.update { it.copy(mrOpen = true, mrBusy = true, mrMessage = null, mrDevices = emptyList()) }
        loadDevices()
    }

    fun closeGroup() { _ui.update { it.copy(mrOpen = false) } }

    /** Makes this speaker the group leader (if it is not already) and adds [d] to the group. */
    fun groupWith(d: MrDevice) = viewModelScope.launch {
        _ui.update { it.copy(mrBusy = true, mrMessage = null) }
        try {
            var created: String? = null
            if (_ui.value.groupState != 2) {
                created = api.set("netRemote.multiroom.group.create", "Group")
                delay(800)
            }
            val added = api.set("netRemote.multiroom.group.addClient", d.udn)
            delay(1000)
            refresh()
            _ui.update { it.copy(mrBusy = false, mrMessage = "create=${created ?: "-"}, addClient=$added, group state=${it.groupState}") }
        } catch (e: Exception) {
            _ui.update { it.copy(mrBusy = false, mrMessage = "Failed: ${e.message}") }
        }
    }

    fun destroyGroup() = viewModelScope.launch {
        _ui.update { it.copy(mrBusy = true, mrMessage = null) }
        try {
            val st = api.set("netRemote.multiroom.group.destroy", 1)
            delay(1000)
            refresh()
            _ui.update { it.copy(mrBusy = false, mrMessage = "destroy=$st, group state=${it.groupState}") }
        } catch (e: Exception) {
            _ui.update { it.copy(mrBusy = false, mrMessage = "Failed: ${e.message}") }
        }
    }

    fun setGroupVolume(v: Int) {
        holdGroupUntil = System.currentTimeMillis() + 2500
        _ui.update { it.copy(groupVolume = v) }
        groupVolumeJob?.cancel()
        groupVolumeJob = viewModelScope.launch {
            delay(250)
            try { api.set("netRemote.multiroom.group.masterVolume", v) } catch (e: Exception) {
                _ui.update { it.copy(connected = false, error = e.message) }
            }
        }
    }

    private fun updateArt(uri: String) {
        if (uri == shownArtUri) return
        shownArtUri = uri
        if (uri.isBlank()) { _ui.update { it.copy(art = null) }; return }
        viewModelScope.launch {
            val bmp = api.fetchImage(uri)?.let { decodeArt(it) }
            if (uri == shownArtUri) _ui.update { it.copy(art = bmp) }
        }
    }

    private fun decodeArt(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / sample > 1000) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private suspend fun loadStatic() {
        val name = api.get("netRemote.sys.info.friendlyName")
        if (!name.isNullOrBlank() && _ui.value.ip.isNotBlank()) {
            val merged = mergeKnown(_ui.value.known, listOf(Found(_ui.value.ip, name)))
            if (merged != _ui.value.known) { prefs.saveKnown(merged); _ui.update { it.copy(known = merged) } }
        }
        val steps = api.get("netRemote.sys.caps.volumeSteps")?.toIntOrNull() ?: 32
        val modes = api.listFields("netRemote.sys.caps.validModes", 20)
            .filter { (_, f) -> f["selectable"] != "0" }
            .map { (key, f) -> Entry(key, f["id"].orEmpty(), f["label"].orEmpty()) }
        val eqs = runCatching { api.list("netRemote.sys.caps.eqPresets", 15) }.getOrDefault(emptyList())
        val presets = runCatching { api.list("netRemote.nav.presets", 20) }
            .getOrDefault(emptyList()).filter { it.label.isNotBlank() }
        val bands = runCatching { api.listFields("netRemote.sys.caps.eqBands", 10) }.getOrDefault(emptyList())
            .mapNotNull { (key, f) ->
                val min = f["min"]?.toIntOrNull()
                val max = f["max"]?.toIntOrNull()
                if (min == null || max == null || max <= min) null
                else Band(key, f["label"].orEmpty().ifBlank { "Band $key" }, min, max, 0)
            }
        _ui.update { it.copy(name = name ?: it.name, maxVolume = steps, modes = modes, eqs = eqs, presets = presets, bands = bands) }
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
    fun toggleLoudness() = act { api.set("netRemote.sys.audio.eqLoudness", if (_ui.value.loudness == true) 0 else 1) }
    fun rename(newName: String) = act {
        val n = newName.trim()
        if (n.isNotEmpty()) { api.set("netRemote.sys.info.friendlyName", n); staticLoaded = false }
    }
    fun selectPreset(key: Int) = act {
        api.set("netRemote.nav.state", 1)
        delay(150)
        api.set("netRemote.nav.action.selectPreset", key)
    }

    private fun customEqKey() = _ui.value.eqs.firstOrNull {
        it.label.contains("my eq", ignoreCase = true) || it.label.contains("custom", ignoreCase = true)
    }?.key

    /** Moves a custom equalizer band; switches to the custom preset first and waits until the slider is still. */
    fun setBand(key: Int, value: Int) {
        holdBandUntil = System.currentTimeMillis() + 2500
        _ui.update { s -> s.copy(bands = s.bands.map { if (it.key == key) it.copy(value = value) else it }) }
        bandJobs[key]?.cancel()
        bandJobs[key] = viewModelScope.launch {
            delay(250)
            try {
                customEqKey()?.let { k ->
                    if (_ui.value.eq != k) { api.set("netRemote.sys.audio.eqPreset", k); _ui.update { it.copy(eq = k) } }
                }
                api.set("netRemote.sys.audio.eqCustom.param$key", value)
            } catch (e: Exception) {
                _ui.update { it.copy(connected = false, error = e.message) }
            }
        }
    }
    fun clearReport() { _ui.update { it.copy(report = null) } }

    /** Asks the speaker about many common features and lists which ones it supports (copyable from the dialog). */
    fun diagnose() = viewModelScope.launch {
        val groups = linkedMapOf(
            "Info" to listOf(
                "netRemote.sys.info.version", "netRemote.sys.info.friendlyName", "netRemote.sys.info.radioId",
                "netRemote.sys.net.wlan.rssi", "netRemote.sys.net.wlan.connectedSSID",
                "netRemote.sys.net.ipConfig.address", "netRemote.sys.clock.localTime", "netRemote.sys.clock.mode"
            ),
            "Audio" to listOf(
                "netRemote.sys.audio.volume", "netRemote.sys.audio.mute", "netRemote.sys.caps.volumeSteps",
                "netRemote.sys.audio.eqPreset", "netRemote.sys.audio.eqLoudness",
                "netRemote.sys.audio.eqCustom.param0", "netRemote.sys.audio.eqCustom.param1",
                "netRemote.sys.audio.eqCustom.param2"
            ),
            "Playback" to listOf(
                "netRemote.sys.power", "netRemote.sys.mode", "netRemote.play.status", "netRemote.play.caps",
                "netRemote.play.shuffle", "netRemote.play.repeat", "netRemote.play.position",
                "netRemote.play.info.duration", "netRemote.play.info.name", "netRemote.play.info.artist",
                "netRemote.play.info.album", "netRemote.play.info.text", "netRemote.play.info.graphicUri"
            ),
            "Navigation" to listOf(
                "netRemote.nav.state", "netRemote.nav.status", "netRemote.nav.numItems", "netRemote.nav.caps"
            ),
            "Timers" to listOf(
                "netRemote.sys.sleep", "netRemote.sys.alarm.status", "netRemote.sys.alarm.duration",
                "netRemote.sys.alarm.snooze"
            ),
            "Multiroom" to listOf(
                "netRemote.multiroom.caps.maxClients", "netRemote.multiroom.group.state",
                "netRemote.multiroom.group.name", "netRemote.multiroom.group.id",
                "netRemote.multiroom.group.masterVolume", "netRemote.multiroom.group.streamable",
                "netRemote.multiroom.device.serverStatus"
            )
        )
        val lists = listOf(
            "Source modes" to "netRemote.sys.caps.validModes", "Equalizer presets" to "netRemote.sys.caps.eqPresets",
            "Equalizer bands" to "netRemote.sys.caps.eqBands", "Presets" to "netRemote.nav.presets",
            "Alarms" to "netRemote.sys.alarm.config", "Multiroom devices" to "netRemote.multiroom.device.listAll"
        )
        val sb = StringBuilder()
        try {
            for ((title, nodes) in groups) {
                sb.append("== $title ==\n")
                for (n in nodes) {
                    val short = n.removePrefix("netRemote.")
                    val v = api.get(n)
                    sb.append(if (v != null) "OK  $short = $v\n" else "--  $short\n")
                }
                sb.append("\n")
            }
            for ((title, node) in lists) {
                sb.append("== $title ==\n")
                val items = runCatching { api.listFields(node, 20) }.getOrNull()
                when {
                    items == null -> sb.append("not supported\n")
                    items.isEmpty() -> sb.append("none\n")
                    else -> items.forEach { (k, f) -> sb.append("$k: $f\n") }
                }
                sb.append("\n")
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
