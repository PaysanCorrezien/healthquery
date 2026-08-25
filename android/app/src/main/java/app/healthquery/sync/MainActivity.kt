package app.healthquery.sync

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.healthquery.sync.ui.theme.LifeDashboardTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
class MainActivity : ComponentActivity() {
    private lateinit var permissions: ActivityResultLauncher<Set<String>>
    private lateinit var qrScanner: ActivityResultLauncher<com.journeyapps.barcodescanner.ScanOptions>
    private lateinit var cameraPermission: ActivityResultLauncher<String>
    private var pendingQr by mutableStateOf("")
    private var healthPermissionResultVersion by mutableStateOf(0)
    private var healthPermissionResult: Set<String> = emptySet()
    private var healthPermissionRequestInFlight = false
    private var healthPermissionRequestAttempts = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installSplashScreen()
        permissions = registerForActivityResult(PermissionController.createRequestPermissionResultContract()) { granted ->
            healthPermissionRequestInFlight = false
            healthPermissionResult = granted
            healthPermissionResultVersion++
        }
        qrScanner = registerForActivityResult(com.journeyapps.barcodescanner.ScanContract()) { result ->
            result.contents?.let { pendingQr = it }
        }
        cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) launchQrScanner()
        }
        pendingQr = intent?.dataString.orEmpty()
        setContent { LifeDashboardTheme { CompanionScreen() } }
    }

    private fun requestHealthConnectPermissions(requiredPermissions: Set<String>): Boolean {
        if (healthPermissionRequestInFlight || healthPermissionRequestAttempts >= MAX_HEALTH_PERMISSION_REQUEST_ATTEMPTS) {
            return false
        }
        healthPermissionRequestInFlight = true
        healthPermissionRequestAttempts++
        permissions.launch(requiredPermissions)
        return true
    }

    private fun resetHealthPermissionRequestAttempts() {
        healthPermissionRequestAttempts = 0
        healthPermissionResult = emptySet()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        pendingQr = intent.dataString.orEmpty()
    }

    @Composable
    private fun CompanionScreen() {
        val scope = rememberCoroutineScope()
        val engine = remember { LosslessHealthSyncEngine(this) }
        val preferences = remember { PreferencesManager(this) }
        val application = applicationContext as? LifeDashboardApplication
        var connection by remember { mutableStateOf(engine.connected()) }
        var qr by remember { mutableStateOf(pendingQr) }
        var status by remember {
            mutableStateOf(
                when {
                    connection == null -> "Ready"
                    engine.isBootstrapComplete() -> "Up to date"
                    else -> "Needs attention"
                }
            )
        }
        var lastSync by remember { mutableStateOf(engine.lastSuccessfulSyncMillis()) }
        var history by remember { mutableStateOf(engine.syncHistory()) }
        var progress by remember { mutableStateOf<UiSyncProgress?>(null) }
        var settingsOpen by remember { mutableStateOf(false) }
        var reimportConfirmation by remember { mutableStateOf(false) }
        var showPairingLink by remember { mutableStateOf(qr.isNotBlank()) }
        var bootstrapPending by remember { mutableStateOf(connection != null && !engine.isBootstrapComplete()) }
        var healthPermissionsReady by remember { mutableStateOf<Boolean?>(null) }
        var cadenceMinutes by remember { mutableStateOf(preferences.getHealthSyncIntervalMinutes()) }

        suspend fun refreshHealthPermissions(scheduleBootstrap: Boolean): Boolean {
            val hc = HealthConnectManager(this@MainActivity)
            if (!hc.isHealthConnectAvailable()) {
                healthPermissionsReady = false
                if (connection != null) status = "Health Connect unavailable"
                return false
            }
            val granted = runCatching { hc.getGrantedPermissions() }.getOrDefault(emptySet())
            val requiredPermissions = hc.providerSupportedReadPermissions()
            val missing = requiredPermissions - granted
            val ready = missing.isEmpty()
            healthPermissionsReady = ready
            if (!ready) {
                if (connection != null) status = "Health Connect permission needed"
                // A blank result is commonly the return from Health Connect's first-run
                // onboarding. Allow one follow-up request, but do not loop forever after a
                // deliberate denial.
                if (!healthPermissionRequestInFlight &&
                    (healthPermissionResult.isEmpty() || healthPermissionRequestAttempts == 0)
                ) {
                    requestHealthConnectPermissions(requiredPermissions)
                }
                return false
            }
            if (scheduleBootstrap && connection != null && bootstrapPending && !engine.isBootstrapComplete()) {
                application?.scheduleBootstrapSyncWork()
                bootstrapPending = false
                status = "Bootstrap scheduled"
            }
            return true
        }

        DisposableEffect(lifecycle) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    connection = engine.connected()
                    lastSync = engine.lastSuccessfulSyncMillis()
                    history = engine.syncHistory()
                    scope.launch {
                        delay(250)
                        refreshHealthPermissions(scheduleBootstrap = connection != null && bootstrapPending)
                    }
                }
            }
            lifecycle.addObserver(observer)
            onDispose { lifecycle.removeObserver(observer) }
        }

        LaunchedEffect(pendingQr) {
            if (pendingQr.isNotBlank()) {
                qr = pendingQr
                showPairingLink = true
            }
        }
        LaunchedEffect(Unit) {
            refreshHealthPermissions(scheduleBootstrap = connection != null)
        }
        LaunchedEffect(healthPermissionResultVersion) {
            if (healthPermissionResultVersion > 0) {
                // The first return can only mean that Health Connect finished onboarding. Recheck
                // after the provider has committed its state, then request the actual grants.
                delay(250)
                refreshHealthPermissions(scheduleBootstrap = connection != null && bootstrapPending)
            }
        }
        LaunchedEffect(connection) {
            if (connection != null) {
                refreshHealthPermissions(scheduleBootstrap = bootstrapPending)
            }
        }
        LaunchedEffect(connection) {
            if (connection != null) while (isActive) {
                val (oneTimeInfos, periodicInfos) = withContext(Dispatchers.IO) {
                    val manager = WorkManager.getInstance(applicationContext)
                    (manager.getWorkInfosForUniqueWork(BootstrapSyncWorker.WORK_NAME).get() +
                        manager.getWorkInfosForUniqueWork(HealthSyncWorker.ONE_TIME_WORK_NAME).get()) to
                        manager.getWorkInfosForUniqueWork(HealthSyncWorker.WORK_NAME).get()
                }
                val running = oneTimeInfos.firstOrNull { it.state == WorkInfo.State.RUNNING }
                    ?: periodicInfos.firstOrNull { it.state == WorkInfo.State.RUNNING }
                val queued = oneTimeInfos.firstOrNull {
                    it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED
                }
                if (running != null) {
                    status = if (running.tags.any { it.contains("BootstrapSyncWorker") }) {
                        "Importing history"
                    } else {
                        "Syncing"
                    }
                    // WorkManager may report RUNNING before the worker publishes its first
                    // progress snapshot. Keep the running status, but do not fabricate 0/—
                    // values from an empty Data object.
                    progress = progressFrom(running)
                } else if (queued != null) {
                    status = if (queued.tags.any { it.contains("BootstrapSyncWorker") }) {
                        "Import queued"
                    } else {
                        "Sync queued"
                    }
                    progress = null
                } else if (status in setOf(
                    "Importing history", "Syncing", "Sync scheduled", "Bootstrap scheduled",
                    "Sync queued", "Import queued",
                )) {
                    val refreshed = LosslessHealthSyncEngine(this@MainActivity)
                    status = if (refreshed.isBootstrapComplete()) "Up to date" else "Needs attention"
                    lastSync = refreshed.lastSuccessfulSyncMillis()
                    history = refreshed.syncHistory()
                    progress = null
                }
                delay(750)
            }
        }

        val title = if (settingsOpen) "Settings" else "Health sync"
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(title, fontWeight = FontWeight.SemiBold) },
                    navigationIcon = {
                        if (settingsOpen) {
                            IconButton(onClick = { settingsOpen = false }) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                            }
                        }
                    },
                    actions = {
                        if (!settingsOpen && connection != null) {
                            IconButton(
                                onClick = { settingsOpen = true },
                                modifier = Modifier.semantics { contentDescription = "Open settings" }
                            ) { Icon(Icons.Default.Settings, null) }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
                )
            },
            containerColor = MaterialTheme.colorScheme.background
        ) { inset ->
            Box(Modifier.fillMaxSize().padding(inset)) {
                if (settingsOpen && connection != null) {
                    SettingsScreen(
                        connection = connection!!,
                        cadenceMinutes = cadenceMinutes,
                        active = progress != null || status in setOf(
                            "Importing history", "Syncing", "Sync scheduled", "Bootstrap scheduled",
                            "Sync queued", "Import queued",
                        ),
                        onDisconnect = {
                            application?.cancelSyncWork()
                            engine.disconnect()
                            connection = null
                            bootstrapPending = false
                            healthPermissionsReady = null
                            settingsOpen = false
                            status = "Ready"
                        },
                        onReimport = { reimportConfirmation = true },
                        onCadenceChange = { minutes ->
                            application?.updateHealthSyncFrequency(minutes)
                            cadenceMinutes = minutes
                        },
                    )
                } else if (connection == null) {
                    PairingScreen(
                        value = qr,
                        onValueChange = { qr = it },
                        showLink = showPairingLink,
                        onShowLink = { showPairingLink = true },
                        onScan = {
                            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                                launchQrScanner()
                            } else cameraPermission.launch(Manifest.permission.CAMERA)
                        },
                        onConnect = {
                            scope.launch {
                                status = "Connecting"
                                runCatching { engine.pair(qr) }
                                    .onSuccess {
                                        connection = it
                                        bootstrapPending = true
                                        resetHealthPermissionRequestAttempts()
                                        healthPermissionsReady = null
                                        status = "Health Connect permission needed"
                                        refreshHealthPermissions(scheduleBootstrap = true)
                                    }
                                    .onFailure {
                                        status = "Needs attention"
                                    }
                            }
                        },
                        status = status
                    )
                } else {
                    ConnectedScreen(
                        status = status,
                        lastSync = lastSync,
                        history = history,
                        progress = progress,
                        cadenceMinutes = cadenceMinutes,
                        onSync = {
                            progress = null
                            if (engine.isBootstrapComplete()) {
                                status = "Sync scheduled"
                                application?.scheduleIncrementalSyncWork()
                            } else {
                                bootstrapPending = true
                                status = "Health Connect permission needed"
                                scope.launch { refreshHealthPermissions(scheduleBootstrap = true) }
                            }
                        }
                    )
                }
            }
        }

        if (reimportConfirmation) {
            AlertDialog(
                onDismissRequest = { reimportConfirmation = false },
                title = { Text("Re-import all history?") },
                text = {
                    Text("This safely re-reads your Health Connect history and upserts it on your server. Existing data is not deleted. Automatic sync resumes when the import is complete.")
                },
                confirmButton = {
                    TextButton(onClick = {
                        reimportConfirmation = false
                        if (application?.scheduleFullResyncWork() == true) {
                            settingsOpen = false
                            status = "Bootstrap scheduled"
                            progress = null
                        } else {
                            status = "Needs attention"
                        }
                    }) { Text("Continue") }
                },
                dismissButton = { TextButton(onClick = { reimportConfirmation = false }) { Text("Cancel") } }
            )
        }
    }

    @Composable
    private fun PairingScreen(
        value: String,
        onValueChange: (String) -> Unit,
        showLink: Boolean,
        onShowLink: () -> Unit,
        onScan: () -> Unit,
        onConnect: () -> Unit,
        status: String,
    ) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Spacer(Modifier.height(18.dp))
            Text("Keep your health history yours.", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text("Pair this companion with your self-hosted server. Your records stay under your control.", style = MaterialTheme.typography.bodyLarge)
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text("Pair with your server", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Button(onClick = onScan, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                        Icon(Icons.Default.QrCodeScanner, null)
                        Spacer(Modifier.width(10.dp))
                        Text("Scan pairing QR")
                    }
                    TextButton(onClick = onShowLink, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                        Text("Use a pairing link instead")
                    }
                    if (showLink) {
                        OutlinedTextField(
                            value = value,
                            onValueChange = onValueChange,
                            modifier = Modifier.fillMaxWidth().testTag("pairing-link"),
                            label = { Text("Pairing link") },
                            placeholder = { Text("https://server.example/pair/…") },
                            singleLine = true
                        )
                        OutlinedButton(onClick = onConnect, enabled = value.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                            Text("Connect")
                        }
                    }
                }
            }
            if (status != "Ready") {
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (status == "Needs attention") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text("Health Connect permission is requested only for supported record types.", style = MaterialTheme.typography.bodySmall)
        }
    }

    @Composable
    private fun ConnectedScreen(
        status: String,
        lastSync: Long?,
        history: List<SyncHistoryEntry>,
        progress: UiSyncProgress?,
        cadenceMinutes: Int,
        onSync: () -> Unit,
    ) {
        val running = progress != null || status in setOf("Importing history", "Syncing")
        val workPending = running || status in setOf(
            "Sync scheduled", "Bootstrap scheduled", "Sync queued", "Import queued",
        )
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            StatusCard(status, lastSync, running)
            if (running && progress != null) ProgressCard(progress)
            else Button(onClick = onSync, enabled = !workPending, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Text(if (running) "Sync in progress" else if (workPending) "Sync queued" else "Sync new data")
            }
            Text("Automatic sync: ${SyncFrequencies.labelFor(cadenceMinutes).lowercase(Locale.US)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            HistoryCard(history)
        }
    }

    @Composable
    private fun StatusCard(status: String, lastSync: Long?, active: Boolean) {
        val needsAttention = status in setOf(
            "Needs attention",
            "Health Connect permission needed",
            "Health Connect unavailable",
        )
        val accent = if (needsAttention) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            modifier = Modifier.fillMaxWidth().border(1.dp, accent.copy(alpha = .35f), RoundedCornerShape(18.dp))
        ) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(42.dp).clip(RoundedCornerShape(14.dp)).background(accent.copy(alpha = .16f)), contentAlignment = Alignment.Center) {
                        if (active) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = accent)
                        else Icon(if (needsAttention) Icons.Default.ErrorOutline else Icons.Default.CheckCircle, null, tint = accent)
                    }
                    Spacer(Modifier.width(14.dp))
                    Column {
                        Text(status, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        Text(
                            when {
                                active -> "Your records are being transferred securely"
                                lastSync == null -> "Waiting for your first successful sync"
                                else -> "Last successful sync ${relativeTime(lastSync)}"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Row(
                    Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(6.dp)).semantics {
                        contentDescription = "Sync status ribbon"
                    },
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    repeat(3) { segment ->
                        val alpha = when {
                            needsAttention -> if (segment == 0) 1f else .22f
                            active -> if (segment < 2) 1f else .28f
                            else -> if (segment == 2) 1f else .42f
                        }
                        Box(Modifier.weight(1f).fillMaxSize().background(accent.copy(alpha = alpha)))
                    }
                }
            }
        }
    }

    @Composable
    private fun ProgressCard(progress: UiSyncProgress) {
        val phase = progress.phase.lowercase(Locale.US)
        val inventory = phase.contains("inventory") || phase.contains("count")
        val sending = phase.contains("send") || phase.contains("upload")
        val changes = phase.contains("change")
        val total = progress.totalRecords
        val fraction = if (sending) total?.takeIf { it > 0 }?.let {
            (progress.processedRecords.toFloat() / it).coerceIn(0f, 1f)
        } else null
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    when {
                        sending -> "Sending your history"
                        changes -> "Syncing recent changes"
                        inventory -> "Counting your history"
                        else -> "Preparing your health history"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                val progressDescription = fraction?.let { "History transfer ${(it * 100).toInt()} percent complete" }
                    ?: "Discovering health history"
                if (fraction == null) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().testTag("sync-progress").semantics {
                            contentDescription = progressDescription
                        }
                    )
                } else {
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier.fillMaxWidth().testTag("sync-progress").semantics {
                            contentDescription = progressDescription
                        }
                    )
                }
                if (progress.typeCount != null && progress.typeCount > 0) {
                    val visibleTypes = progress.typeCount.coerceAtMost(24)
                    val actualCompletedTypes = (progress.typeIndex ?: 0).coerceIn(0, progress.typeCount)
                    val completedTypes = ((actualCompletedTypes.toFloat() / progress.typeCount) * visibleTypes)
                        .toInt().coerceIn(0, visibleTypes)
                    Row(
                        Modifier.fillMaxWidth().height(4.dp).semantics {
                            contentDescription = "$actualCompletedTypes of ${progress.typeCount} record types completed"
                        },
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        repeat(visibleTypes) { index ->
                            Box(
                                Modifier.weight(1f).fillMaxSize().background(
                                    if (index < completedTypes) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.outlineVariant.copy(alpha = .55f)
                                )
                            )
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        fraction?.let { "${(it * 100).toInt()}%" }
                            ?: if (changes) "Finishing" else "Preparing",
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Text(
                        when {
                            sending && total != null -> "${progress.processedRecords} of $total records"
                            changes -> "${progress.processedRecords} recent changes"
                            else -> "${progress.processedRecords} discovered"
                        },
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
                val categoryTotal = progress.currentTypeTotal
                Text(
                    if (inventory) "${prettyType(progress.recordType)} · ${progress.currentTypeProgress} found"
                    else if (changes) "Checking Health Connect for anything new"
                    else "${prettyType(progress.recordType)} ${progress.currentTypeProgress} / ${categoryTotal ?: "—"}",
                    style = MaterialTheme.typography.bodyMedium
                )
                val typeProgress = if (progress.typeIndex != null && progress.typeCount != null) {
                    "${(progress.typeIndex + 1).coerceAtMost(progress.typeCount)} of ${progress.typeCount} types"
                } else "${progress.completedTypes} types completed"
                Text("$typeProgress · ${formatDuration(progress.elapsedMillis)} elapsed${progress.etaMillis?.let { " · ${formatDuration(it)} left" } ?: ""}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    @Composable
    private fun HistoryCard(history: List<SyncHistoryEntry>) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Text("Sync history", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (history.isEmpty()) {
                Text("Your completed syncs will appear here.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                val latestSuccess = history.firstOrNull { it.success }
                if (latestSuccess != null) {
                    Text("Last successful sync", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    HistoryRow(latestSuccess)
                } else {
                    Text("No successful sync yet", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                val recentAttempts = history.filterNot { it == latestSuccess }.take(4)
                if (recentAttempts.isNotEmpty()) {
                    Text("Recent attempts", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    recentAttempts.forEachIndexed { index, entry ->
                        if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))
                        HistoryRow(entry)
                    }
                }
            }
        }
    }

    @Composable
    private fun HistoryRow(entry: SyncHistoryEntry) {
        Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (entry.success) Icons.Default.CheckCircle else Icons.Default.ErrorOutline,
                null,
                tint = if (entry.success) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(syncModeLabel(entry.runKind, entry.mode), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                Text(
                    "${formatTime(entry.timestampMillis)} · ${entry.records ?: 0} records${entry.durationMillis?.let { " · ${formatDuration(it)}" } ?: ""}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!entry.success) Text("Failed", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
        }
    }

    @Composable
    private fun SettingsScreen(
        connection: ServerConnection,
        cadenceMinutes: Int,
        active: Boolean,
        onDisconnect: () -> Unit,
        onReimport: () -> Unit,
        onCadenceChange: (Int) -> Unit,
    ) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("Background sync", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                "Choose how often this phone checks Health Connect for new data. Sync now remains available at any time.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.selectableGroup()) {
                    SyncFrequencies.options.forEachIndexed { index, frequency ->
                        if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectable(
                                    selected = cadenceMinutes == frequency.minutes,
                                    enabled = !active,
                                    role = Role.RadioButton,
                                    onClick = { onCadenceChange(frequency.minutes) },
                                )
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = cadenceMinutes == frequency.minutes,
                                onClick = null,
                                enabled = !active,
                            )
                            Column(Modifier.weight(1f)) {
                                Text(frequency.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                Text(frequency.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            Text(
                if (active) "Frequency can be changed after the current sync finishes."
                else "Android may defer background work to protect battery. Your choice starts a new schedule from now.",
                style = MaterialTheme.typography.labelSmall,
                color = if (active) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            Text("Connection", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Server endpoint", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(connection.serverUrl, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.semantics { contentDescription = "Server endpoint ${connection.serverUrl}" })
                }
            }
            OutlinedButton(onClick = onDisconnect, modifier = Modifier.fillMaxWidth()) { Text("Disconnect and connect new server") }
            Spacer(Modifier.height(8.dp))
            Text("History", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            OutlinedButton(
                onClick = onReimport,
                enabled = !active,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.fillMaxWidth()
            ) { Text("Re-import all history") }
            Text("Re-import safely re-reads and upserts your history. Automatic sync resumes after it completes.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (active) Text("Unavailable while a sync is active.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
        }
    }

    private fun formatTime(millis: Long): String = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("MMM d, HH:mm"))

    private fun relativeTime(millis: Long, nowMillis: Long = System.currentTimeMillis()): String {
        val seconds = ((nowMillis - millis) / 1000).coerceAtLeast(0)
        return when {
            seconds < 60 -> "just now"
            seconds < 3600 -> "${seconds / 60} min ago"
            seconds < 86400 -> "${seconds / 3600} hr ago"
            seconds < 604800 -> "${seconds / 86400} days ago"
            else -> formatTime(millis)
        }
    }

    private fun syncModeLabel(runKind: String?, mode: String?): String = when ((runKind ?: mode)?.lowercase(Locale.US)) {
        "initial" -> "Initial import"
        "full", "snapshot", "bootstrap" -> "Full import"
        "manual" -> "Manual sync"
        "incremental", "automatic", "changes" -> "Automatic sync"
        else -> "Sync"
    }

    private fun prettyType(type: String?): String = type?.removeSuffix("Record")?.replace(Regex("([a-z])([A-Z])"), "$1 $2") ?: "Health records"
    private fun formatDuration(millis: Long): String = Duration.ofMillis(millis.coerceAtLeast(0)).let { if (it.toMinutes() > 0) "${it.toMinutes()}m ${it.seconds % 60}s" else "${it.seconds}s" }

    private fun progressFrom(info: WorkInfo): UiSyncProgress? {
        if (info.progress.size() == 0) return null
        return UiSyncProgress(
        phase = info.progress.getString("phase") ?: "working",
        recordType = info.progress.getString("record_type"),
        processedRecords = info.progress.getInt("overall_processed_records", info.progress.getInt("processed_records", 0)),
        completedTypes = info.progress.getInt("completed_types", info.progress.getInt("completed_type_count", 0)),
        totalRecords = listOf("overall_total_records", "total_records", "records_total", "overall_total").firstNotNullOfOrNull { key ->
            info.progress.getInt(key, -1).takeIf { it >= 0 }
        },
        currentTypeProgress = info.progress.getInt("current_type_progress", info.progress.getInt("processed_records", 0)),
        currentTypeTotal = info.progress.getInt("current_type_total", -1).takeIf { it >= 0 },
        typeIndex = info.progress.getInt("type_index", -1).takeIf { it >= 0 },
        typeCount = info.progress.getInt("type_count", -1).takeIf { it >= 0 },
        elapsedMillis = info.progress.getLong("elapsed_millis", 0L),
        etaMillis = info.progress.getLong("eta_millis", -1L).takeIf { it >= 0L },
        )
    }

    private fun launchQrScanner() {
        qrScanner.launch(com.journeyapps.barcodescanner.ScanOptions().apply {
            setDesiredBarcodeFormats(com.journeyapps.barcodescanner.ScanOptions.QR_CODE)
            setPrompt("Scan your server pairing QR")
            setBeepEnabled(false)
            setOrientationLocked(false)
        })
    }

    private companion object {
        const val MAX_HEALTH_PERMISSION_REQUEST_ATTEMPTS = 2
    }
}

private data class UiSyncProgress(
    val phase: String,
    val recordType: String?,
    val processedRecords: Int,
    val completedTypes: Int,
    val totalRecords: Int?,
    val currentTypeProgress: Int,
    val currentTypeTotal: Int?,
    val typeIndex: Int?,
    val typeCount: Int?,
    val elapsedMillis: Long,
    val etaMillis: Long?,
)
