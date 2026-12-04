package com.example.mobiledigger.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.mobiledigger.file.drives.DriveAuthException
import com.example.mobiledigger.file.drives.DriveScanner
import com.example.mobiledigger.file.drives.DriveType
import com.example.mobiledigger.file.drives.FoundDevice
import com.example.mobiledigger.file.drives.NetworkDrive
import com.example.mobiledigger.viewmodel.MusicViewModel
import kotlinx.coroutines.launch

/** What to connect to: one service of one machine. [drive] holds the address and whatever is already known. */
data class ConnectTarget(
    val deviceName: String,
    val drive: NetworkDrive,
    val needsPassword: Boolean,
    /** Saved drives this could be the new home of (offered as "replace"). */
    val replaceable: List<NetworkDrive> = emptyList(),
    /** Set when the user is fixing exactly this saved drive. */
    val fixing: NetworkDrive? = null
)

private fun hostOf(address: String) =
    address.trim().substringAfter("://").substringBefore('/').substringBefore(':').lowercase()

/**
 * Everything on this Wi-Fi the app can open. With [fixing], only what could be that saved drive
 * at its new address.
 */
@Composable
internal fun FindDrivesPage(
    fixing: NetworkDrive?,
    drives: List<NetworkDrive>,
    onBack: () -> Unit,
    onConnect: (ConnectTarget) -> Unit,
    onManual: () -> Unit,
    /** A drive that is already saved: open it instead of adding it again. */
    onOpenSaved: (NetworkDrive) -> Unit = {}
) {
    val context = LocalContext.current
    val scanner = remember { DriveScanner(context.applicationContext) }
    val st by scanner.state.collectAsState()
    var round by remember { mutableIntStateOf(0) }
    LaunchedEffect(round) { scanner.scan() }

    val devices = st.devices.filter { d ->
        when (fixing?.type) {
            null -> d.useful
            DriveType.MOBILEDIGGER -> d.server != null
            DriveType.WEBDAV -> d.webdav != null
            else -> d.smb
        }
    }

    fun target(d: FoundDevice, type: DriveType, address: String, needsPassword: Boolean): ConnectTarget {
        val replaceable = if (fixing != null) emptyList() else drives.filter { s ->
            // Same kind, and not a machine that was just found alive.
            s.type == type && st.devices.none { hostOf(s.address) in it.addresses } &&
                !st.scanning && hostOf(s.address) !in d.addresses
        }
        // A login saved for any service on this computer is reused, so it doesn't ask again.
        val base = fixing?.copy(address = address) ?: NetworkDrive(name = d.title, type = type, address = address)
        val withLogin = when (type) {
            DriveType.SMB -> if (base.username.isNotBlank()) base else com.example.mobiledigger.file.drives.DriveLogins.smb(drives, d.addresses)
                ?.let { (u, p) -> base.copy(username = u, password = p) } ?: base
            DriveType.MOBILEDIGGER -> if (base.password.isNotBlank()) base else com.example.mobiledigger.file.drives.DriveLogins.server(drives, d.addresses)
                ?.let { base.copy(password = it) } ?: base
            else -> base
        }
        return ConnectTarget(
            deviceName = d.title, drive = withLogin,
            needsPassword = needsPassword, replaceable = replaceable, fixing = fixing
        )
    }

    Column(Modifier.fillMaxWidth()) {
        PageHeader(
            if (fixing == null) "Add a network drive" else "Find ${fixing.name}",
            if (fixing == null) "Drives and computers on this Wi-Fi. Tap one to connect."
            else "Tap where it is now. Its name and folder are kept.",
            onBack, null
        )
        LazyColumn(
            Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(min = 180.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                if (st.scanning) Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Text(
                        if (devices.isEmpty()) "Looking for drives…" else "Found ${devices.size}, still looking…",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { st.progress },
                        modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(50))
                    )
                } else Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        when (devices.size) { 0 -> "Nothing found"; 1 -> "1 found"; else -> "${devices.size} found" },
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = { round++ }) {
                        Icon(Icons.Default.Refresh, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Search again")
                    }
                }
            }
            items(devices, key = { it.host }) { d ->
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp))
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(20.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .padding(vertical = 10.dp)
                ) {
                    Text(d.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 14.dp))
                    val known = drives.filter { it.type.isNetwork && hostOf(it.address) in d.addresses }
                    Text(
                        d.host + if (known.isNotEmpty() && fixing == null) " · saved as ${known.joinToString { it.name }}" else "",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 14.dp)
                    )
                    Spacer(Modifier.height(4.dp))
                    val server = d.server
                    val savedServer = if (fixing == null) known.firstOrNull { it.type == DriveType.MOBILEDIGGER } else null
                    if (server != null && (fixing == null || fixing.type == DriveType.MOBILEDIGGER)) ServiceRow(
                        driveIcon(DriveType.MOBILEDIGGER), "Music library",
                        when {
                            savedServer != null -> "Saved as ${savedServer.name} · tap to open"
                            server.needsPassword && com.example.mobiledigger.file.drives.DriveLogins.server(drives, d.addresses) != null -> "MobileDigger server · password saved"
                            server.needsPassword -> "MobileDigger server · needs its password"
                            else -> "MobileDigger server"
                        }
                    ) {
                        if (savedServer != null) { onOpenSaved(savedServer); return@ServiceRow }
                        onConnect(target(d, DriveType.MOBILEDIGGER,
                            "${d.host}:${server.address.substringAfterLast(':')}", server.needsPassword))
                    }
                    if (d.smb && (fixing == null || fixing.type == DriveType.SMB)) ServiceRow(
                        driveIcon(DriveType.SMB), "Shared folders",
                        if (com.example.mobiledigger.file.drives.DriveLogins.smb(drives, d.addresses) != null) "Login saved · pick a folder" else "Pick from the folders it shares"
                    ) { onConnect(target(d, DriveType.SMB, d.host, false)) }
                    val dav = d.webdav
                    if (dav != null && (fixing == null || fixing.type == DriveType.WEBDAV)) ServiceRow(
                        driveIcon(DriveType.WEBDAV), "WebDAV", dav
                    ) {
                        // Keep the folder part of a saved WebDAV address.
                        val tail = fixing?.address?.substringAfter("://")?.substringAfter('/', "").orEmpty()
                        onConnect(target(d, DriveType.WEBDAV, if (tail.isBlank()) dav else "$dav/$tail", true))
                    }
                }
            }
            if (!st.scanning && devices.isEmpty()) item {
                Text(
                    if (!st.onNetwork) "The phone isn't on Wi-Fi. Connect to the same network as the drive, then search again."
                    else "Check that the computer is on, on this same Wi-Fi (not a guest network), and that file sharing is turned on.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 12.dp)
                )
            }
        }
        OutlinedButton(
            onClick = onManual,
            modifier = Modifier.fillMaxWidth().padding(16.dp).height(50.dp), shape = RoundedCornerShape(16.dp)
        ) { Icon(Icons.Default.Edit, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Type the address instead") }
    }
}

@Composable
private fun ServiceRow(icon: ImageVector, title: String, text: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Last step: ask only for what's missing (a password, or which shared folder), then save and open. */
@Composable
internal fun ConnectDrivePage(
    target: ConnectTarget,
    viewModel: MusicViewModel,
    onBack: () -> Unit,
    onManual: (NetworkDrive) -> Unit,
    onSaved: (NetworkDrive) -> Unit
) {
    val type = target.drive.type
    var user by remember { mutableStateOf(target.drive.username) }
    var pass by remember { mutableStateOf(target.drive.password) }
    var showPass by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var shares by remember { mutableStateOf<List<String>?>(null) }
    // A saved login is tried first; the form only shows if it doesn't work.
    var askLogin by remember { mutableStateOf(type != DriveType.SMB && target.needsPassword && target.drive.password.isEmpty()) }
    var replace by remember { mutableStateOf(target.replaceable.firstOrNull()) }
    /** Server answered but its saved write share didn't. */
    var writeProblem by remember { mutableStateOf<Pair<NetworkDrive, String>?>(null) }
    val scope = rememberCoroutineScope()

    fun result(share: String = target.drive.share): NetworkDrive {
        val u = if (type == DriveType.MOBILEDIGGER) "" else user.trim()
        val old = replace ?: target.fixing
        return (old ?: target.drive).copy(
            address = target.drive.address, share = share, username = u, password = pass,
            name = old?.name ?: if (type == DriveType.SMB) "$share · ${target.deviceName}" else target.deviceName,
            folder = if (type == DriveType.SMB && old != null && old.share != share) "" else old?.folder ?: ""
        )
    }

    fun connect() {
        if (busy) return
        busy = true; error = null; writeProblem = null
        scope.launch {
            if (type == DriveType.SMB) {
                viewModel.listShares(target.drive.address, user, pass, target.drive.domain)
                    .onSuccess { list ->
                        // Some machines let guests in but show them nothing.
                        if (list.isEmpty()) {
                            askLogin = true
                            error = if (user.isBlank()) "Log in to see its shared folders." else "It shares no folders with this user."
                        } else { shares = list; askLogin = false }
                    }
                    .onFailure { e ->
                        val firstGuestTry = user.isBlank() && !askLogin
                        if (e is DriveAuthException) askLogin = true
                        error = if (e is DriveAuthException && firstGuestTry) null else e.message
                    }
            } else {
                try {
                    val (drive, problem) = viewModel.verifyServer(result())
                    if (problem == null) onSaved(drive) else writeProblem = drive to problem
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e is DriveAuthException) askLogin = true
                    error = e.message ?: "Couldn't connect"
                }
            }
            busy = false
        }
    }
    // Nothing to ask? Go straight ahead (guest shares, open servers, saved logins).
    LaunchedEffect(Unit) { if (type == DriveType.SMB || !target.needsPassword || pass.isNotEmpty()) connect() }

    Column(Modifier.fillMaxWidth()) {
        PageHeader(target.fixing?.name ?: target.deviceName, target.drive.address, onBack, null)
        Column(
            Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            target.replaceable.forEach { old ->
                val on = replace?.id == old.id
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(16.dp))
                        .clickable(enabled = !busy) { replace = if (on) null else old; writeProblem = null }.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("This replaces “${old.name}”", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text("${old.displayAddress} isn't answering. Its name and folder are kept.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.width(8.dp))
                    Switch(checked = on, enabled = !busy, onCheckedChange = { replace = if (it) old else null; writeProblem = null })
                }
            }
            val list = shares
            if (list != null) {
                Text("Which shared folder?", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                list.forEach { s ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(16.dp))
                            .clickable { onSaved(result(s)) }.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.FolderShared, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(12.dp))
                        Text(s, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                TextButton(onClick = { shares = null; askLogin = true }) { Text("Log in as someone else") }
            } else if (askLogin) {
                if (type != DriveType.MOBILEDIGGER) OutlinedTextField(
                    value = user, onValueChange = { user = it; error = null },
                    label = { Text("Username") }, leadingIcon = { Icon(Icons.Default.Person, null) },
                    supportingText = { Text("The account on that computer.") },
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
                    singleLine = true, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)
                )
                OutlinedTextField(
                    value = pass, onValueChange = { pass = it; error = null; writeProblem = null },
                    label = { Text("Password") }, leadingIcon = { Icon(Icons.Default.Lock, null) },
                    supportingText = if (type == DriveType.MOBILEDIGGER) ({ Text("The server's dashboard password. No username needed.") }) else null,
                    trailingIcon = {
                        IconButton(onClick = { showPass = !showPass }) {
                            Icon(if (showPass) Icons.Default.VisibilityOff else Icons.Default.Visibility, if (showPass) "Hide password" else "Show password")
                        }
                    },
                    visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { connect() }),
                    singleLine = true, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)
                )
            }
            if (busy) Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(12.dp)); Text("Connecting…", style = MaterialTheme.typography.bodyMedium)
            }
            error?.let { msg ->
                Text(msg, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.errorContainer).padding(12.dp))
            }
            writeProblem?.let { (drive, msg) ->
                Text("$msg\n\nYou can play and copy. Deleting and unpacking need the shared folder; set it up later under Edit.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.errorContainer).padding(12.dp))
                Button(
                    onClick = { onSaved(drive.copy(writeShare = "", writeUser = "", writePassword = "")) },
                    modifier = Modifier.fillMaxWidth().height(50.dp), shape = RoundedCornerShape(16.dp)
                ) { Text("Continue without write access") }
                OutlinedButton(
                    onClick = { onManual(drive) },
                    modifier = Modifier.fillMaxWidth().height(50.dp), shape = RoundedCornerShape(16.dp)
                ) { Text("Fix write access") }
            }
            if (shares == null && writeProblem == null && !busy) {
                Button(
                    onClick = { connect() },
                    enabled = type != DriveType.MOBILEDIGGER || !askLogin || pass.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth().height(50.dp), shape = RoundedCornerShape(16.dp)
                ) { Text(if (askLogin) "Connect" else "Try again") }
                TextButton(onClick = { onManual(result()) }, modifier = Modifier.fillMaxWidth()) { Text("More settings") }
            }
            Text("Passwords are kept only on this phone.", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
