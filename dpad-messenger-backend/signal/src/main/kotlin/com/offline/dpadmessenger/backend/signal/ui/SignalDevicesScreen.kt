package com.offline.dpadmessenger.backend.signal.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.offline.dpadmessenger.backend.signal.LinkOutcome
import com.offline.dpadmessenger.backend.signal.NamedDevice
import com.offline.dpadmessenger.backend.signal.SignalAccountStore
import com.offline.dpadmessenger.backend.signal.SignalDeviceLinker
import com.offline.dpadmessenger.backend.signal.SignalRegistrationApi
import com.offline.dpadmessenger.backend.signal.SignalTrust
import com.offline.dpadmessenger.ui.navbar.SoftKey
import com.offline.dpadmessenger.ui.navbar.SoftKeys
import kotlinx.coroutines.launch

/**
 * "linked devices" for a phone that is its account's PRIMARY: the computers
 * and tablets using this Signal account, with a way to add one and to remove
 * one. On an ordinary Signal install this lives in the smartphone app; a
 * Dumbest-plan user has no smartphone, so without this screen they could never
 * use Signal Desktop, and could never cut off a lost laptop.
 *
 * Scanning the other device's QR needs a camera, which this module does not
 * own. The host does the scan and passes the text in:
 * [onScan] asks for one, [scannedQr] is the answer, [onQrConsumed] clears it.
 *
 * A phone that is merely linked (or not set up at all) gets a sentence saying
 * so instead of a list — Signal would refuse every call this screen makes.
 */
@Composable
fun SignalDevicesScreen(
    scannedQr: String?,
    onQrConsumed: () -> Unit,
    onScan: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val account = remember { SignalAccountStore(context.applicationContext).load() }
    if (account == null || !account.isPrimary) {
        Column(modifier.fillMaxSize().padding(16.dp)) {
            Text("linked devices", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))
            Text(
                if (account == null) "set up signal first." else "signal here is linked to ur smartphone. manage devices in signal on that phone.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.weight(1f))
            SoftKeys(right = SoftKey("back") { onBack() })
        }
        return
    }

    val scope = rememberCoroutineScope()
    val linker = remember { SignalDeviceLinker(SignalRegistrationApi(SignalTrust.buildOkHttp(context.applicationContext)), account) }
    var devices by remember { mutableStateOf<List<NamedDevice>?>(null) }
    var loadFailed by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<NamedDevice?>(null) }
    var confirmUnlink by remember { mutableStateOf<NamedDevice?>(null) }
    var reload by remember { mutableStateOf(0) }

    LaunchedEffect(reload) {
        val list = linker.list()
        loadFailed = list == null
        if (list != null) devices = list
    }

    // A QR came back from the host's scanner.
    LaunchedEffect(scannedQr) {
        val qr = scannedQr ?: return@LaunchedEffect
        note = "linking…"
        // Clear the QR only AFTER link() returns: it is this effect's key, and
        // clearing it first cancels the effect — and the link — mid-request.
        val outcome = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { linker.link(qr) }
        note = when (outcome) {
            // "Sent" is all we know: the other device still has to register
            // itself with what it was given. Say what to look at, not "linked".
            LinkOutcome.SENT -> "sent. the other screen should finish in a few seconds."
            LinkOutcome.NOT_A_LINK_CODE -> "that wasn't a signal link code."
            LinkOutcome.CODE_EXPIRED -> "that code is old. scan the new one on the other screen."
            LinkOutcome.TOO_MANY_DEVICES -> "too many devices. unlink one first."
            LinkOutcome.FAILED -> "couldn't link. check ur connection and try again."
        }
        reload++
        onQrConsumed()
    }

    val pending = confirmUnlink
    Column(modifier.fillMaxSize()) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(12.dp)) {
            Text("linked devices", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))
            when {
                pending != null -> Text(
                    "unlink ${pending.name}? signal stops working there right away.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                devices == null && loadFailed -> Text("couldn't load. check ur connection.", style = MaterialTheme.typography.bodyMedium)
                devices == null -> Text("loading…", style = MaterialTheme.typography.bodyMedium)
                devices!!.isEmpty() -> Text(
                    "none yet. open signal on a computer, then press link and point the camera at its code.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                else -> {
                    val first = remember { FocusRequester() }
                    LaunchedEffect(devices) { runCatching { first.requestFocus() } }
                    devices!!.forEachIndexed { index, device ->
                        val isSelected = selected?.id == device.id
                        Text(
                            text = device.name,
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(if (index == 0) Modifier.focusRequester(first) else Modifier)
                                .onFocusChanged { if (it.isFocused) selected = device }
                                .background(if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface)
                                .focusable()
                                .padding(vertical = 8.dp, horizontal = 4.dp),
                        )
                    }
                }
            }
            note?.let {
                Spacer(Modifier.height(12.dp))
                Text(it, style = MaterialTheme.typography.bodySmall)
            }
        }
        if (pending != null) {
            SoftKeys(
                left = SoftKey("unlink") {
                    confirmUnlink = null
                    scope.launch {
                        note = if (linker.unlink(pending.id)) "unlinked ${pending.name}." else "couldn't unlink. try again."
                        selected = null
                        reload++
                    }
                },
                right = SoftKey("keep") { confirmUnlink = null },
            )
        } else {
            SoftKeys(
                left = SoftKey("link") { note = null; onScan() },
                center = selected?.let { device -> SoftKey("unlink") { confirmUnlink = device } },
                right = SoftKey("back") { onBack() },
            )
        }
    }
}
