package com.example.speakerremote

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private val Scheme = darkColorScheme(
    primary = Color(0xFF7FD6C2), onPrimary = Color(0xFF00382E),
    secondaryContainer = Color(0xFF254A43), onSecondaryContainer = Color(0xFFCDEFE6),
    background = Color(0xFF0F1415), surface = Color(0xFF0F1415),
    surfaceVariant = Color(0xFF1B2325), onSurface = Color(0xFFE2E8E6)
)

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme(colorScheme = Scheme) { RemoteScreen(vm) } }
    }
}

private fun prettyEq(s: String) =
    s.removePrefix("EQ_").replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() }

private fun fmt(ms: Long): String {
    val t = ms / 1000
    return "%d:%02d".format(t / 60, t % 60)
}

private fun iconFor(id: String, label: String): ImageVector {
    val t = (id + " " + label).lowercase()
    return when {
        "bluetooth" in t -> Icons.Default.Bluetooth
        "spotify" in t -> Icons.Default.MusicNote
        "radio" in t || "dab" in t || "fm" in t || "internet" in t || id.trim().equals("ir", true) -> Icons.Default.Radio
        "dlna" in t || "music player" in t || "cast" in t || "upnp" in t -> Icons.Default.Cast
        "aux" in t -> Icons.Default.Cable
        else -> Icons.Default.Speaker
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteScreen(vm: MainViewModel) {
    val s by vm.ui.collectAsStateWithLifecycle()
    var showSettings by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(Unit) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) { vm.refresh(); delay(3000) }
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { showSettings = true }) {
                        Box(
                            Modifier.size(10.dp).clip(CircleShape)
                                .background(if (s.connected) Color(0xFF7FD6C2) else Color(0xFFE5776B))
                        )
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(s.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                if (s.connected) (if (s.power) "On" else "Standby") else "Not connected",
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                },
                actions = {
                    IconButton(onClick = vm::togglePower) {
                        Icon(
                            Icons.Default.PowerSettingsNew, "Power",
                            tint = if (s.power) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                        )
                    }
                    IconButton(onClick = { showSettings = true }) { Icon(Icons.Default.Settings, "Settings") }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
            )
        }
    ) { pad ->
        Column(
            Modifier.padding(pad).padding(horizontal = 16.dp).fillMaxSize().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (!s.connected) {
                Text(
                    (s.error ?: "Looking for the speaker") + ". Check the IP and PIN in Settings.",
                    color = Color(0xFFE5776B), style = MaterialTheme.typography.bodyMedium
                )
            }

            Text("Source", style = MaterialTheme.typography.titleSmall)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(s.modes) { m ->
                    FilterChip(
                        selected = m.key == s.mode,
                        onClick = { vm.setMode(m.key) },
                        label = { Text(m.label.ifBlank { m.id }) },
                        leadingIcon = { Icon(iconFor(m.id, m.label), null, Modifier.size(18.dp)) }
                    )
                }
            }
            FilledTonalButton(onClick = vm::openBrowse) {
                Icon(Icons.Default.Folder, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Browse")
            }

            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    s.art?.let { bmp ->
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "Album art",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.size(200.dp).clip(RoundedCornerShape(12.dp))
                        )
                        Spacer(Modifier.height(16.dp))
                    }
                    Text(
                        s.title.ifBlank { "Nothing playing" },
                        style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis
                    )
                    if (s.artist.isNotBlank()) Text(s.artist, style = MaterialTheme.typography.bodyMedium)
                    if (s.album.isNotBlank()) Text(s.album, style = MaterialTheme.typography.bodySmall)
                    if (s.durationMs > 0) {
                        Spacer(Modifier.height(10.dp))
                        LinearProgressIndicator(
                            progress = { (s.positionMs.toFloat() / s.durationMs).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text("${fmt(s.positionMs)} / ${fmt(s.durationMs)}", style = MaterialTheme.typography.labelSmall)
                    }
                    Spacer(Modifier.height(12.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (s.shuffle != null) IconButton(onClick = vm::toggleShuffle) {
                            Icon(Icons.Default.Shuffle, "Shuffle", tint = if (s.shuffle == true) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f))
                        }
                        IconButton(onClick = { vm.control(4) }) { Icon(Icons.Default.SkipPrevious, "Previous", Modifier.size(32.dp)) }
                        FilledIconButton(onClick = { vm.control(if (s.playing) 2 else 1) }, modifier = Modifier.size(64.dp)) {
                            Icon(if (s.playing) Icons.Default.Pause else Icons.Default.PlayArrow, "Play or pause", Modifier.size(36.dp))
                        }
                        IconButton(onClick = { vm.control(3) }) { Icon(Icons.Default.SkipNext, "Next", Modifier.size(32.dp)) }
                        if (s.repeat != null) IconButton(onClick = vm::toggleRepeat) {
                            Icon(Icons.Default.Repeat, "Repeat", tint = if (s.repeat == true) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f))
                        }
                    }
                }
            }

            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = vm::toggleMute) {
                        Icon(if (s.muted) Icons.Default.VolumeOff else Icons.Default.VolumeUp, "Mute")
                    }
                    Slider(
                        value = s.volume.toFloat(),
                        onValueChange = { vm.setVolume(it.toInt()) },
                        valueRange = 0f..s.maxVolume.toFloat().coerceAtLeast(1f),
                        modifier = Modifier.weight(1f)
                    )
                    Text("${s.volume}", Modifier.width(36.dp), style = MaterialTheme.typography.titleMedium)
                }
            }

            s.groupState?.let { gs ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Multiroom", style = MaterialTheme.typography.titleSmall)
                                Text(
                                    when (gs) {
                                        2 -> "Leading group: ${s.groupName}"
                                        1 -> "Playing as part of a group"
                                        else -> "Not grouped"
                                    },
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            FilledTonalButton(onClick = vm::openGroup) { Text("Group") }
                        }
                        val gv = s.groupVolume
                        if (gs == 2 && gv != null) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("All", Modifier.width(36.dp))
                                Slider(
                                    value = gv.toFloat(),
                                    onValueChange = { vm.setGroupVolume(it.roundToInt()) },
                                    valueRange = 0f..s.maxVolume.toFloat().coerceAtLeast(1f),
                                    modifier = Modifier.weight(1f)
                                )
                                Text("$gv", Modifier.width(32.dp))
                            }
                        }
                    }
                }
            }

            if (s.presets.isNotEmpty()) {
                Text("Presets", style = MaterialTheme.typography.titleSmall)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(s.presets) { p ->
                        AssistChip(onClick = { vm.selectPreset(p.key) }, label = { Text(p.label) })
                    }
                }
            }

            if (s.eqs.isNotEmpty()) {
                Text("Equalizer", style = MaterialTheme.typography.titleSmall)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(s.eqs) { e ->
                        FilterChip(selected = e.key == s.eq, onClick = { vm.setEq(e.key) }, label = { Text(prettyEq(e.label.ifBlank { e.id })) })
                    }
                }
            }

            s.loudness?.let { on ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Loudness", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    Switch(checked = on, onCheckedChange = { vm.toggleLoudness() })
                }
            }

            if (s.bands.isNotEmpty()) {
                Text("Custom equalizer", style = MaterialTheme.typography.titleSmall)
                s.bands.forEach { b ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(b.label, Modifier.width(72.dp), style = MaterialTheme.typography.bodyMedium)
                        Slider(
                            value = b.value.toFloat(),
                            onValueChange = { vm.setBand(b.key, it.roundToInt()) },
                            valueRange = b.min.toFloat()..b.max.toFloat(),
                            steps = (b.max - b.min - 1).coerceAtLeast(0),
                            modifier = Modifier.weight(1f)
                        )
                        Text("${b.value}", Modifier.width(32.dp), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }

            s.sleepSecs?.let { left ->
                Text(
                    if (left > 0) "Sleep timer: ${(left + 59) / 60} min left" else "Sleep timer",
                    style = MaterialTheme.typography.titleSmall
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(listOf(0 to "Off", 900 to "15 min", 1800 to "30 min", 3600 to "60 min", 5400 to "90 min")) { (secs, label) ->
                        AssistChip(onClick = { vm.setSleep(secs) }, label = { Text(label) })
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }

    if (showSettings) SettingsDialog(s, vm) { showSettings = false }

    if (s.mrOpen) {
        AlertDialog(
            onDismissRequest = vm::closeGroup,
            title = { Text("Multiroom") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (s.mrBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    s.mrMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    when (s.groupState) {
                        1 -> Text("This speaker is a member of a group. Connect to the speaker that leads the group to change it.")
                        2 -> {
                            Text("This speaker leads the group. Add another speaker, or dissolve the group.")
                            OutlinedButton(onClick = vm::destroyGroup) { Text("Dissolve group") }
                        }
                        else -> Text("Start a source on this speaker first, then tap the speaker that should play along:")
                    }
                    if (s.groupState != 1) {
                        s.mrDevices.forEach { d ->
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                    .clickable { vm.groupWith(d) }.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Default.Speaker, null)
                                Spacer(Modifier.width(12.dp))
                                Column {
                                    Text(d.name)
                                    Text(d.ip, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = vm::closeGroup) { Text("Close") } }
        )
    }

    if (s.browse) {
        AlertDialog(
            onDismissRequest = vm::closeBrowse,
            title = { Text("Browse") },
            text = {
                Column {
                    if (s.navBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    s.navMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    LazyColumn(Modifier.heightIn(max = 420.dp)) {
                        items(s.navItems) { n ->
                            Row(
                                Modifier.fillMaxWidth().clickable { vm.navOpen(n) }.padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(if (n.type == 0) Icons.Default.Folder else Icons.Default.MusicNote, null)
                                Spacer(Modifier.width(12.dp))
                                Text(n.name.ifBlank { "(unnamed)" }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        if (s.navHasMore) item { TextButton(onClick = vm::navMore) { Text("Load more") } }
                    }
                }
            },
            confirmButton = { TextButton(onClick = vm::closeBrowse) { Text("Close") } },
            dismissButton = { TextButton(onClick = vm::navUp) { Text("Up") } }
        )
    }

    s.report?.let { r ->
        AlertDialog(
            onDismissRequest = vm::clearReport,
            title = { Text("Speaker features") },
            text = { Text(r, style = MaterialTheme.typography.bodySmall, modifier = Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = vm::clearReport) { Text("Close") } },
            dismissButton = { TextButton(onClick = { clipboard.setText(AnnotatedString(r)) }) { Text("Copy") } }
        )
    }
}

@Composable
fun SettingsDialog(s: UiState, vm: MainViewModel, onClose: () -> Unit) {
    var ip by remember(s.ip) { mutableStateOf(s.ip) }
    var pin by remember(s.pin) { mutableStateOf(s.pin) }
    var newName by remember(s.name) { mutableStateOf(s.name) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Speakers") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                s.known.forEach { f ->
                    val current = f.ip == s.ip
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (current) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                            .clickable { vm.saveSettings(f.ip, pin); onClose() }
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.Speaker, null)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(f.name)
                            Text(f.ip, style = MaterialTheme.typography.bodySmall)
                        }
                        IconButton(onClick = { vm.removeKnown(f.ip) }) { Icon(Icons.Default.Close, "Remove from list") }
                    }
                }
                OutlinedButton(onClick = { vm.scan(pin) }, enabled = !s.scanning) {
                    Text(if (s.scanning) "Scanning…" else "Scan network")
                }
                if (s.scanning) LinearProgressIndicator(Modifier.fillMaxWidth())
                s.scanMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                OutlinedButton(onClick = { vm.diagnose(); onClose() }) { Text("Check speaker features") }
                OutlinedTextField(newName, { newName = it }, label = { Text("Name of connected speaker") }, singleLine = true)
                OutlinedButton(onClick = { vm.rename(newName); onClose() }) { Text("Rename speaker") }
                HorizontalDivider()
                Text("Enter manually", style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(ip, { ip = it }, label = { Text("IP address") }, singleLine = true)
                OutlinedTextField(pin, { pin = it }, label = { Text("PIN") }, singleLine = true)
                OutlinedButton(onClick = { vm.addSpeaker(ip, pin) }) { Text("Add to list") }
            }
        },
        confirmButton = { TextButton(onClick = { vm.saveSettings(ip, pin); onClose() }) { Text("Connect") } },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } }
    )
}
