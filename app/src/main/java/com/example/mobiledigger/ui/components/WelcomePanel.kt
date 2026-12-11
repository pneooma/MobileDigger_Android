package com.example.mobiledigger.ui.components

import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll

import androidx.compose.foundation.rememberScrollState

import androidx.compose.animation.core.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.mobiledigger.R

// Follows the selected theme (was a fixed green on near-black)
private val Accent: Color @Composable get() = MaterialTheme.colorScheme.primary

/** Readable tail of a SAF tree URI: "primary:Music/To triage" → "Music/To triage". */
fun folderLabel(uriString: String?): String? {
    if (uriString.isNullOrBlank()) return null
    val path = runCatching { android.net.Uri.parse(uriString).path }.getOrNull() ?: uriString
    if (path.trimEnd('/').let { it.endsWith("/emulated/0/Download") || it.endsWith("primary:Download") }) return "Downloads"
    val afterColon = path.substringAfterLast(':', path)
    return afterColon.trim('/').split('/').takeLast(2).joinToString("/").ifBlank { "Phone storage" }
}

@Composable
fun WelcomePanel(
    lastSource: String?,
    destinationName: String?,
    activeDriveName: String?,
    savedDriveCount: Int,
    recentSources: List<String>,
    recentDestinations: List<String>,
    onPickSource: () -> Unit,
    /** Loads the phone's Downloads folder (the system folder picker won't offer it). */
    onPickDownloads: (() -> Unit)? = null,
    onPickDestination: () -> Unit,
    onResume: () -> Unit,
    onOpenDrives: () -> Unit,
    onOpenIpod: () -> Unit = {},
    onLoadRecent: (String) -> Unit,
    onRemoveRecent: (String) -> Unit,
    onSetDestination: (String) -> Unit,
    onRemoveDestination: (String) -> Unit,
    sourceMode: String = "BOTH",
    onSourceMode: (String) -> Unit = {},
    /** Opens the results folder in the phone's file manager. */
    onOpenSorted: (() -> Unit)? = null,
    /** "Send Liked": the phone's Liked folder to a computer / drive over Wi-Fi. */
    onSendLiked: (() -> Unit)? = null,
    sendLikedBusy: Boolean = false
) {
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 4.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Hero()
        StorageStrip(onOpenDrives)

        // Quick resume
        val lastLabel = folderLabel(lastSource)
        if (lastLabel != null || activeDriveName != null) {
            // Gently alive so first-time users see this is the button to press:
            // breathes, a shine sweeps across, and a ring ripples out of the play icon.
            val pulse = rememberInfiniteTransition(label = "resume")
            val breathe by pulse.animateFloat(1f, 1.025f, infiniteRepeatable(tween(1400, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "breathe")
            val shine by pulse.animateFloat(-0.4f, 1.4f, infiniteRepeatable(tween(2600, delayMillis = 900, easing = LinearEasing)), label = "shine")
            val ring by pulse.animateFloat(0f, 1f, infiniteRepeatable(tween(1600, easing = LinearOutSlowInEasing)), label = "ring")
            val onP = MaterialTheme.colorScheme.onPrimary
            var w by remember { mutableFloatStateOf(1f) }
            Row(
                Modifier.fillMaxWidth().scale(breathe).clip(RoundedCornerShape(16.dp))
                    .background(Brush.horizontalGradient(listOf(MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.tertiary)))
                    .onSizeChanged { w = it.width.toFloat().coerceAtLeast(1f) }
                    .background(Brush.linearGradient(
                        listOf(Color.Transparent, Color.White.copy(alpha = 0.28f), Color.Transparent),
                        start = androidx.compose.ui.geometry.Offset(w * shine - w * 0.25f, 0f),
                        end = androidx.compose.ui.geometry.Offset(w * shine + w * 0.05f, 200f)
                    ))
                    .clickable(onClick = onResume)
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.matchParentSize().scale(1f + ring * 0.7f).clip(CircleShape).background(onP.copy(alpha = 0.35f * (1f - ring))))
                    Box(Modifier.matchParentSize().clip(CircleShape).background(onP.copy(alpha = 0.22f)), contentAlignment = Alignment.Center) {
                        Icon(Icons.Default.PlayArrow, null, tint = onP, modifier = Modifier.size(20.dp))
                    }
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text("Pick up where you left off", color = MaterialTheme.colorScheme.onPrimary, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text(
                        listOfNotNull(
                            lastLabel?.takeIf { sourceMode != "NETWORK" || activeDriveName == null },
                            activeDriveName?.let { "$it (network)" }?.takeIf { sourceMode != "PHONE" || lastLabel == null }
                        ).joinToString(" + "),
                        color = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.9f), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onPrimary)
            }
        }

        // 1 · Where the music is
        StepLabel(1, "Music from")
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SourceTile(Icons.Default.Folder, "Folder", "On this phone", false, Modifier.weight(1f).fillMaxHeight(), onPickSource)
            if (onPickDownloads != null)
                SourceTile(Icons.Default.Download, "Downloads", "Phone", lastLabel == "Downloads" && sourceMode != "NETWORK",
                    Modifier.weight(1f).fillMaxHeight(), onPickDownloads)
            SourceTile(
                Icons.Default.Router, "Drives",
                when {
                    activeDriveName != null -> activeDriveName
                    savedDriveCount > 0 -> "$savedDriveCount saved"
                    else -> "USB, PC, NAS"
                },
                activeDriveName != null, Modifier.weight(1f).fillMaxHeight(), onOpenDrives
            )
        }
        // Both a phone folder and a network drive are set up: let the user pick what to load
        if (lastLabel != null && activeDriveName != null) {
            LoadFromChooser(sourceMode, onSourceMode)
        }

        // 2 · Where sorted tracks go
        StepLabel(2, "Sorted tracks go to")
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                .border(1.dp, if (destinationName != null) Accent.copy(alpha = 0.7f) else MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .clickable(onClick = onPickDestination)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconBubble(if (destinationName != null) Icons.Default.Inventory2 else Icons.Default.CreateNewFolder, destinationName != null, 36)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(destinationName ?: "Choose a folder", fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    if (destinationName != null) "Liked and Rejected live here" else "Liked and Rejected folders go inside it",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1
                )
            }
            // "Open" = show the results folder (Liked / Rejected files) in the phone's file manager
            if (destinationName != null && onOpenSorted != null) {
                FilledTonalButton(
                    onClick = onOpenSorted,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                    modifier = Modifier.height(30.dp)
                ) { Text("Open", fontWeight = FontWeight.SemiBold, fontSize = 12.sp) }
                Spacer(Modifier.width(8.dp))
            }
            Text(if (destinationName != null) "Change" else "Pick", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
        }
        // Other results folders used before: one tap switches to it
        val otherDest = recentDestinations.filter { folderLabel(it) != destinationName }.take(6)
        if (otherDest.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                otherDest.forEach { uri ->
                    InputChip(
                        selected = false,
                        onClick = { onSetDestination(uri) },
                        label = { Text(folderParts(uri).first, maxLines = 1, fontSize = 12.sp) },
                        leadingIcon = { Icon(Icons.Default.Inventory2, null, Modifier.size(16.dp)) },
                        trailingIcon = {
                            Icon(Icons.Default.Close, "Forget", Modifier.size(16.dp).clip(CircleShape).clickable { onRemoveDestination(uri) })
                        },
                        modifier = Modifier.height(30.dp)
                    )
                }
            }
        }

        // Send Liked to a computer or drive (Wi-Fi / USB); progress shows in the banner on top
        if (onSendLiked != null && destinationName != null) {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .clickable(enabled = !sendLikedBusy, onClick = onSendLiked).padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Default.DriveFileMove, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text("Send Liked", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Spacer(Modifier.width(8.dp))
                Text(
                    if (sendLikedBusy) "Sending… see progress above" else "To your computer or a drive, over Wi-Fi",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
                )
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        // Recent music folders: a grid of shortcuts, one tap loads the folder
        if (recentSources.isNotEmpty()) {
            var showAll by remember { mutableStateOf(false) }
            val all = recentSources.take(20)
            val shown = if (showAll) all else all.take(6)
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.History, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(8.dp))
                Text("Recent music folders", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f))
                if (all.size > 6) TextButton(onClick = { showAll = !showAll }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                    Text(if (showAll) "Show less" else "Show all ${all.size}", fontSize = 12.sp)
                }
            }
            shown.chunked(2).forEach { pair ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    pair.forEach { uri ->
                        RecentTile(uri, current = uri == lastSource, modifier = Modifier.weight(1f),
                            onLoad = { onLoadRecent(uri) }, onRemove = { onRemoveRecent(uri) })
                    }
                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }

        // iPod touch: send music (converted in the background) and manage its playlists
        val ipod by com.example.mobiledigger.ipod.IpodManager.ui.collectAsState()
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainerLow)
                .clickable(onClick = onOpenIpod).padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Default.PhoneIphone, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Text("iPod", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Spacer(Modifier.width(8.dp))
            Text(
                when {
                    ipod.pending > 0 -> "${ipod.pending} songs on their way"
                    ipod.library != null -> "${ipod.deviceName ?: "iPod"} · ${ipod.library!!.tracks.size} songs"
                    else -> "Send music, manage playlists"
                },
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
            )
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        Spacer(Modifier.height(8.dp))
    }
}

/** ("To triage", "Phone › Music") — a recent folder's name and where it lives. */
fun folderParts(uriString: String): Pair<String, String> {
    val uri = runCatching { android.net.Uri.parse(uriString) }.getOrNull()
    if (folderLabel(uriString) == "Downloads") return "Downloads" to "Phone"
    if (uri?.scheme == "file") {
        val segs = (uri.path ?: "").removePrefix("/storage/emulated/0").trim('/').split('/').filter { it.isNotBlank() }
        return (segs.lastOrNull() ?: "Phone storage") to (listOf("Phone") + segs.dropLast(1)).joinToString(" › ")
    }
    val id = runCatching { android.provider.DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
        ?: (uri?.path ?: uriString).substringAfterLast('/')
    val vol = id.substringBefore(':', "primary")
    val segs = id.substringAfter(':', id).trim('/').split('/').filter { it.isNotBlank() }
    val place = when {
        uri?.authority?.contains("google.android.apps.docs") == true -> "Google Drive"
        vol.equals("primary", true) -> "Phone"
        else -> "SD / USB"
    }
    return (segs.lastOrNull() ?: place) to (listOf(place) + segs.dropLast(1)).joinToString(" › ")
}

@Composable
private fun RecentTile(uri: String, current: Boolean, modifier: Modifier, onLoad: () -> Unit, onRemove: () -> Unit) {
    val (name, where) = remember(uri) { folderParts(uri) }
    val icon = when {
        name == "Downloads" -> Icons.Default.Download
        where.startsWith("SD") -> Icons.Default.Usb
        where.startsWith("Google") -> Icons.Default.Cloud
        else -> Icons.Default.LibraryMusic
    }
    Row(
        modifier.height(56.dp).clip(RoundedCornerShape(12.dp))
            .background(if (current) Accent.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surfaceContainerHigh)
            .then(if (current) Modifier.border(1.dp, Accent.copy(alpha = 0.6f), RoundedCornerShape(12.dp)) else Modifier)
            .clickable(onClick = onLoad),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.fillMaxHeight().width(46.dp).background(Accent.copy(alpha = if (current) 0.28f else 0.16f)),
            contentAlignment = Alignment.Center
        ) { Icon(icon, null, tint = Accent, modifier = Modifier.size(22.dp)) }
        Column(Modifier.weight(1f).padding(start = 9.dp)) {
            Text(name, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, lineHeight = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(where, fontSize = 11.sp, lineHeight = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Box(Modifier.size(30.dp).clip(CircleShape).clickable(onClick = onRemove), contentAlignment = Alignment.Center) {
            Icon(Icons.Default.Close, "Remove from recent", Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Free space on the phone and on every USB drive / SD card plugged in right now. */
@Composable
private fun StorageStrip(onOpenDrive: () -> Unit) {
    val vols = com.example.mobiledigger.ui.screens.rememberAttachedVolumes()
    // Re-read each time the home page is shown
    val phone = remember {
        runCatching { android.os.StatFs(android.os.Environment.getExternalStorageDirectory().path) }.getOrNull()
            ?.let { it.availableBytes to it.totalBytes }
    }
    val cards = buildList {
        phone?.let { add(Triple(Icons.Default.PhoneAndroid to "Phone", it.first, it.second) to null) }
        vols.forEach { v -> add(Triple(Icons.Default.Usb to v.label, v.freeBytes, v.totalBytes) to onOpenDrive) }
    }
    if (cards.isEmpty()) return
    if (cards.size == 1) {
        // Only the phone: one slim line
        val (info, _) = cards[0]
        val (_, free, total) = info
        if (free == null || total == null || total <= 0) return
        val low = free < total / 10
        val fmt = { b: Long -> com.example.mobiledigger.file.transfer.TransferManager.fmt(b) }
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerLow)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Default.PhoneAndroid, null, Modifier.size(16.dp), tint = if (low) MaterialTheme.colorScheme.error else Accent)
            Spacer(Modifier.width(8.dp))
            Text("Phone", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(10.dp))
            LinearProgressIndicator(
                progress = { ((total - free).toFloat() / total).coerceIn(0f, 1f) },
                modifier = Modifier.weight(1f).height(4.dp).clip(RoundedCornerShape(50)),
                color = if (low) MaterialTheme.colorScheme.error else Accent, trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
            )
            Spacer(Modifier.width(10.dp))
            Text("${fmt(free)} free of ${fmt(total)}", fontSize = 11.sp,
                color = if (low) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
        return
    }
    val scroll = cards.size > 2
    Row(
        Modifier.fillMaxWidth().then(if (scroll) Modifier.horizontalScroll(rememberScrollState()) else Modifier),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        cards.forEach { (info, onClick) ->
            val (iconName, free, total) = info
            StorageCard(iconName.first, iconName.second, free, total, external = onClick != null,
                modifier = if (scroll) Modifier.width(170.dp) else Modifier.weight(1f), onClick = onClick)
        }
    }
}

@Composable
private fun StorageCard(icon: ImageVector, name: String, free: Long?, total: Long?, external: Boolean, modifier: Modifier, onClick: (() -> Unit)?) {
    val fmt = { b: Long -> com.example.mobiledigger.file.transfer.TransferManager.fmt(b) }
    val low = free != null && total != null && total > 0 && free < total / 10
    val barColor = if (low) MaterialTheme.colorScheme.error else if (external) MaterialTheme.colorScheme.tertiary else Accent
    Column(
        modifier.clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .then(if (external) Modifier.border(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.6f), RoundedCornerShape(14.dp)) else Modifier)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(16.dp), tint = barColor)
            Spacer(Modifier.width(6.dp))
            Text(name, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (external) Text("USB", fontSize = 9.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.tertiary)
        }
        Spacer(Modifier.height(5.dp))
        if (free != null && total != null && total > 0) {
            LinearProgressIndicator(
                progress = { ((total - free).toFloat() / total).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(50)),
                color = barColor, trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
            )
            Spacer(Modifier.height(4.dp))
            Text("${fmt(free)} free of ${fmt(total)}", fontSize = 11.sp, lineHeight = 13.sp,
                color = if (low) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        } else {
            Text("Plugged in · tap to open", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
    }
}

@Composable
private fun Hero() {
    val t = rememberInfiniteTransition(label = "hero")
    val bob by t.animateFloat(0.96f, 1.04f, infiniteRepeatable(tween(2600, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "bob")
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(44.dp).scale(bob).clip(RoundedCornerShape(13.dp))) {
            Image(painterResource(R.drawable.icon_crate_bg), null, Modifier.fillMaxSize().scale(1.35f))
            Image(painterResource(R.drawable.icon_crate_fg), null, Modifier.fillMaxSize().scale(1.35f))
        }
        Spacer(Modifier.width(12.dp))
        Column {
            Text("Let's dig.", color = MaterialTheme.colorScheme.onSurface, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold, lineHeight = 24.sp)
            Text("Listen. Keep the gems. Bin the rest.", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }
    }
}

@Composable
private fun StepLabel(n: Int, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 4.dp, top = 2.dp)) {
        Box(Modifier.size(20.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary), contentAlignment = Alignment.Center) {
            Text("$n", color = MaterialTheme.colorScheme.onPrimary, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun IconBubble(icon: ImageVector, active: Boolean, size: Int = 44) {
    Box(
        Modifier.size(size.dp).clip(RoundedCornerShape((size / 3).dp))
            .background(if (active) Accent.copy(alpha = 0.18f) else MaterialTheme.colorScheme.secondaryContainer),
        contentAlignment = Alignment.Center
    ) { Icon(icon, null, tint = if (active) Accent else MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size((size * 0.55f).dp)) }
}

@Composable
private fun SourceTile(icon: ImageVector, title: String, subtitle: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier.clip(RoundedCornerShape(16.dp))
            .border(if (selected) 1.5.dp else 1.dp, if (selected) Accent else MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBubble(icon, selected, 34)
            Spacer(Modifier.weight(1f))
            if (selected) Icon(Icons.Default.CheckCircle, null, tint = Accent, modifier = Modifier.size(16.dp))
        }
        Spacer(Modifier.height(8.dp))
        Text(title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1)
        Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LoadFromChooser(mode: String, onMode: (String) -> Unit) {
    val options = listOf("PHONE" to "Phone", "NETWORK" to "Network", "BOTH" to "Both")
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("Load", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp, end = 10.dp))
        SingleChoiceSegmentedButtonRow(Modifier.weight(1f).height(36.dp)) {
            options.forEachIndexed { i, (key, label) ->
                SegmentedButton(
                    selected = mode == key,
                    onClick = { onMode(key) },
                    shape = SegmentedButtonDefaults.itemShape(i, options.size),
                    icon = {}
                ) { Text(label, fontSize = 13.sp) }
            }
        }
    }
}


/**
 * Opens [folderUri] (a SAF tree or document URI) in the phone's file manager. Tries the folder view
 * of the Files app first; returns false if nothing on the phone can show a folder.
 */
fun openFolderInFiles(context: android.content.Context, folderUri: android.net.Uri): Boolean {
    val docUri = try {
        if (android.provider.DocumentsContract.isTreeUri(folderUri) && !android.provider.DocumentsContract.isDocumentUri(context, folderUri))
            android.provider.DocumentsContract.buildDocumentUriUsingTree(folderUri, android.provider.DocumentsContract.getTreeDocumentId(folderUri))
        else folderUri
    } catch (_: Exception) { folderUri }
    val attempts = listOf(
        android.content.Intent(android.content.Intent.ACTION_VIEW).setDataAndType(docUri, android.provider.DocumentsContract.Document.MIME_TYPE_DIR),
        android.content.Intent(android.content.Intent.ACTION_VIEW).setDataAndType(docUri, "resource/folder"),
        android.content.Intent(android.content.Intent.ACTION_VIEW, docUri)
    )
    for (i in attempts) {
        i.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        try { context.startActivity(i); return true } catch (_: Exception) { }
    }
    return false
}
