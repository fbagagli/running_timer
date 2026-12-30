package com.kintsugirun

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DirectionsRun
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    viewModel: HomeViewModel,
    onNavigateToWorkout: (Long) -> Unit,
    onCreateWorkout: () -> Unit,
    onNavigateToSession: (Long) -> Unit = {},
    audioPreferences: AudioPreferences? = null
) {
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    val workouts by viewModel.workouts.collectAsState()
    val sessions by viewModel.sessions.collectAsState()
    val autoBackupState by viewModel.autoBackupState.collectAsState()
    val alertsState by viewModel.alertsState.collectAsState()
    var workoutToDelete by remember { mutableStateOf<Workout?>(null) }
    var menuExpanded by remember { mutableStateOf(false) }
    var showAudioSettingsDialog by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val effectiveAudioPreferences = audioPreferences ?: viewModel.audioPreferences ?: remember(context) { AudioPreferences(context) }

    val refreshPermissions = {
        viewModel.updatePermissionStatus(
            notificationsEnabled = PermissionStatusHelper.areNotificationsEnabled(context),
            fineLocationGranted = PermissionStatusHelper.hasFineLocationPermission(context)
        )
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshPermissions()
                viewModel.refreshAutoBackupStatus()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        PermissionStatusHelper.markNotificationsRequested(context)
        refreshPermissions()
    }

    val locationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.isNotEmpty()) {
            PermissionStatusHelper.markLocationRequested(context)
        }
        refreshPermissions()
    }

    val onRequestNotifications = {
        val activity = context as? Activity
        val shouldShowRationale = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && activity != null) {
            ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.POST_NOTIFICATIONS)
        } else {
            false
        }
        val action = PermissionStatusHelper.decideNotificationAction(
            sdkInt = Build.VERSION.SDK_INT,
            hasRequestedBefore = PermissionStatusHelper.hasRequestedNotifications(context),
            shouldShowRationale = shouldShowRationale
        )
        if (action == PermissionAction.REQUEST_RUNTIME && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            PermissionStatusHelper.openSettingsSafely(
                context,
                PermissionStatusHelper.buildNotificationSettingsIntent(context)
            )
        }
    }

    val onRequestFineLocation = {
        val activity = context as? Activity
        val shouldShowRationale = activity != null && ActivityCompat.shouldShowRequestPermissionRationale(
            activity,
            Manifest.permission.ACCESS_FINE_LOCATION
        )
        val action = PermissionStatusHelper.decideLocationAction(
            hasRequestedBefore = PermissionStatusHelper.hasRequestedLocation(context),
            shouldShowRationale = shouldShowRationale
        )
        if (action == PermissionAction.REQUEST_RUNTIME) {
            locationPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
        } else {
            PermissionStatusHelper.openSettingsSafely(
                context,
                PermissionStatusHelper.buildAppDetailsSettingsIntent(context)
            )
        }
    }

    val autoBackupFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            try {
                val takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                context.contentResolver.takePersistableUriPermission(uri, takeFlags)
                viewModel.enableAutoBackup(uri) { status ->
                    val message = when (status) {
                        AutoBackupStatus.ACTIVE -> "Auto-backup attivato"
                        AutoBackupStatus.PERMISSION_LOST -> "Cartella non scrivibile: scegli un'altra cartella"
                        AutoBackupStatus.WRITE_FAILED -> "Auto-backup configurato, ma il primo salvataggio è fallito"
                        AutoBackupStatus.NOT_CONFIGURED -> "Impossibile attivare l'auto-backup"
                    }
                    coroutineScope.launch {
                        snackbarHostState.showSnackbar(message)
                    }
                }
            } catch (_: Exception) {
                coroutineScope.launch {
                    snackbarHostState.showSnackbar("Impossibile ottenere il permesso permanente per la cartella selezionata")
                }
            }
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            coroutineScope.launch {
                try {
                    val json = viewModel.exportBackupJson()
                    context.contentResolver.openOutputStream(uri)?.use { outputStream ->
                        outputStream.bufferedWriter().use { it.write(json) }
                    }
                    snackbarHostState.showSnackbar("Backup salvato con successo")
                } catch (_: Exception) {
                    snackbarHostState.showSnackbar("Errore durante il salvataggio del backup")
                }
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            coroutineScope.launch {
                try {
                    val jsonString = context.contentResolver.openInputStream(uri)?.use { inputStream ->
                        inputStream.bufferedReader().use { it.readText() }
                    } ?: ""
                    val result = viewModel.importBackupJson(jsonString)
                    if (result.isSuccess) {
                        val importData = result.getOrThrow()
                        snackbarHostState.showSnackbar("Ripristinati ${importData.workoutsCount} allenamenti e ${importData.sessionsCount} sessioni")
                    } else {
                        snackbarHostState.showSnackbar("Errore durante l'importazione del backup")
                    }
                } catch (_: Exception) {
                    snackbarHostState.showSnackbar("Errore durante l'importazione del backup")
                }
            }
        }
    }

    val scanner = remember(context) {
        val options = GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .enableAutoZoom()
            .build()
        GmsBarcodeScanning.getClient(context, options)
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(if (selectedTab == 0) "Allenamenti" else "Cronologia")
                },
                actions = {
                    if (selectedTab == 0) {
                        IconButton(onClick = {
                            scanner.startScan()
                                .addOnSuccessListener { barcode ->
                                    val rawValue = barcode.rawValue
                                    if (rawValue != null) {
                                        val parsedWorkout = WorkoutQrHelper.parseWorkoutFromUri(rawValue)
                                        if (parsedWorkout != null) {
                                            viewModel.saveWorkout(parsedWorkout)
                                            coroutineScope.launch {
                                                snackbarHostState.showSnackbar("Importato: ${parsedWorkout.workoutName}")
                                            }
                                        } else {
                                            coroutineScope.launch {
                                                snackbarHostState.showSnackbar("Codice QR non valido per KintsugiRun")
                                            }
                                        }
                                    }
                                }
                                .addOnFailureListener {
                                    coroutineScope.launch {
                                        snackbarHostState.showSnackbar("Scansione annullata o non riuscita")
                                    }
                                }
                        }) {
                            Icon(Icons.Filled.QrCodeScanner, contentDescription = "Scansiona QR Code")
                        }
                    }

                    Box {
                        IconButton(onClick = { menuExpanded = true }) {
                            Icon(Icons.Filled.MoreVert, contentDescription = "Altre opzioni")
                        }
                        DropdownMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("Esporta backup (JSON)") },
                                onClick = {
                                    menuExpanded = false
                                    val fileName = "kintsugirun_backup_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())}.json"
                                    exportLauncher.launch(fileName)
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Importa backup (JSON)") },
                                onClick = {
                                    menuExpanded = false
                                    importLauncher.launch(arrayOf("application/json", "*/*"))
                                }
                            )
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text("Impostazioni audio...") },
                                onClick = {
                                    menuExpanded = false
                                    showAudioSettingsDialog = true
                                }
                            )
                            HorizontalDivider()
                            val statusLabel = when (autoBackupState.status) {
                                AutoBackupStatus.ACTIVE -> "Auto-backup: attivo"
                                AutoBackupStatus.PERMISSION_LOST -> "Auto-backup: permesso mancante"
                                AutoBackupStatus.WRITE_FAILED -> "Auto-backup: ultimo tentativo fallito"
                                AutoBackupStatus.NOT_CONFIGURED -> "Auto-backup: non configurato"
                            }
                            DropdownMenuItem(
                                enabled = false,
                                text = {
                                    Column {
                                        Text(
                                            text = statusLabel,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Text(
                                            text = formatBackupTimestamp(autoBackupState.lastSuccessTimestamp, "mai"),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                },
                                onClick = {}
                            )
                            when (autoBackupState.status) {
                                AutoBackupStatus.NOT_CONFIGURED -> {
                                    DropdownMenuItem(
                                        text = { Text("Attiva auto-backup continuo...") },
                                        onClick = {
                                            menuExpanded = false
                                            autoBackupFolderLauncher.launch(null)
                                        }
                                    )
                                }
                                AutoBackupStatus.ACTIVE -> {
                                    DropdownMenuItem(
                                        text = { Text("Cambia cartella auto-backup...") },
                                        onClick = {
                                            menuExpanded = false
                                            autoBackupFolderLauncher.launch(null)
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Disattiva auto-backup") },
                                        onClick = {
                                            menuExpanded = false
                                            viewModel.disableAutoBackup()
                                            coroutineScope.launch {
                                                snackbarHostState.showSnackbar("Auto-backup disattivato")
                                            }
                                        }
                                    )
                                }
                                AutoBackupStatus.PERMISSION_LOST -> {
                                    DropdownMenuItem(
                                        text = { Text("Ripristina cartella auto-backup...") },
                                        onClick = {
                                            menuExpanded = false
                                            autoBackupFolderLauncher.launch(null)
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Disattiva auto-backup") },
                                        onClick = {
                                            menuExpanded = false
                                            viewModel.disableAutoBackup()
                                            coroutineScope.launch {
                                                snackbarHostState.showSnackbar("Auto-backup disattivato")
                                            }
                                        }
                                    )
                                }
                                AutoBackupStatus.WRITE_FAILED -> {
                                    DropdownMenuItem(
                                        text = { Text("Riprova auto-backup") },
                                        onClick = {
                                            menuExpanded = false
                                            viewModel.retryAutoBackup()
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Cambia cartella auto-backup...") },
                                        onClick = {
                                            menuExpanded = false
                                            autoBackupFolderLauncher.launch(null)
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Disattiva auto-backup") },
                                        onClick = {
                                            menuExpanded = false
                                            viewModel.disableAutoBackup()
                                            coroutineScope.launch {
                                                snackbarHostState.showSnackbar("Auto-backup disattivato")
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.AutoMirrored.Filled.DirectionsRun, contentDescription = "Allenamenti") },
                    label = { Text("Allenamenti") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Filled.History, contentDescription = "Cronologia") },
                    label = { Text("Cronologia") }
                )
            }
        },
        floatingActionButton = {
            if (selectedTab == 0) {
                ExtendedFloatingActionButton(
                    onClick = onCreateWorkout,
                    icon = { Icon(Icons.Filled.Add, contentDescription = "Crea Allenamento") },
                    text = { Text("Crea Allenamento") }
                )
            }
        }
    ) { paddingValues ->
        if (selectedTab == 0) {
            val hasBanner = alertsState.showWarningsBanner || alertsState.showBackupReminder
            if (workouts.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(paddingValues)
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (hasBanner) {
                        HomeAlertsBanner(
                            alertsState = alertsState,
                            onActivateNotifications = onRequestNotifications,
                            onGrantLocation = onRequestFineLocation,
                            onRestoreBackupFolder = { autoBackupFolderLauncher.launch(null) },
                            onRetryBackup = { viewModel.retryAutoBackup() },
                            onDismissWarnings = { viewModel.dismissWarningsForSession() },
                            onConfigureBackup = { autoBackupFolderLauncher.launch(null) },
                            onSnoozeBackupReminder = { viewModel.snoozeBackupReminder() }
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 48.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Nessun allenamento trovato. Tocca 'Crea Allenamento' o scansiona un codice QR.",
                            style = MaterialTheme.typography.bodyLarge
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(paddingValues),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (hasBanner) {
                        item(key = "alerts_banner") {
                            HomeAlertsBanner(
                                alertsState = alertsState,
                                onActivateNotifications = onRequestNotifications,
                                onGrantLocation = onRequestFineLocation,
                                onRestoreBackupFolder = { autoBackupFolderLauncher.launch(null) },
                                onRetryBackup = { viewModel.retryAutoBackup() },
                                onDismissWarnings = { viewModel.dismissWarningsForSession() },
                                onConfigureBackup = { autoBackupFolderLauncher.launch(null) },
                                onSnoozeBackupReminder = { viewModel.snoozeBackupReminder() },
                                modifier = Modifier.padding(bottom = 4.dp)
                            )
                        }
                    }
                    items(workouts, key = { it.id }) { workout ->
                        WorkoutRow(
                            workout = workout,
                            onClick = { onNavigateToWorkout(workout.id) },
                            onDelete = { workoutToDelete = workout }
                        )
                    }
                }
            }
        } else {
            HistoryScreen(
                sessions = sessions,
                onNavigateToSession = onNavigateToSession,
                modifier = Modifier.padding(paddingValues)
            )
        }

        workoutToDelete?.let { workout ->
            AlertDialog(
                onDismissRequest = { workoutToDelete = null },
                title = { Text("Elimina Allenamento") },
                text = { Text("Sei sicuro di voler eliminare \"${workout.workoutName}\"?") },
                confirmButton = {
                    TextButton(
                        onClick = {
                            viewModel.deleteWorkout(workout.id)
                            workoutToDelete = null
                        }
                    ) {
                        Text("Elimina", color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { workoutToDelete = null }) {
                        Text("Annulla")
                    }
                }
            )
        }

        if (showAudioSettingsDialog) {
            AudioSettingsDialog(
                audioPreferences = effectiveAudioPreferences,
                onDismissRequest = { showAudioSettingsDialog = false }
            )
        }
    }
}

@Composable
private fun HomeAlertsBanner(
    alertsState: HomeAlertsState,
    onActivateNotifications: () -> Unit,
    onGrantLocation: () -> Unit,
    onRestoreBackupFolder: () -> Unit,
    onRetryBackup: () -> Unit,
    onDismissWarnings: () -> Unit,
    onConfigureBackup: () -> Unit,
    onSnoozeBackupReminder: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (alertsState.showWarningsBanner) {
        Card(
            modifier = modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer
            )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Azioni richieste",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    IconButton(onClick = onDismissWarnings) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "Chiudi avviso"
                        )
                    }
                }

                if (alertsState.missingNotifications) {
                    AlertActionRow(
                        label = "Notifiche disattivate",
                        actionText = "Attiva",
                        onAction = onActivateNotifications
                    )
                }

                if (alertsState.missingFineLocation) {
                    AlertActionRow(
                        label = "GPS preciso non attivo",
                        actionText = "Consenti",
                        onAction = onGrantLocation
                    )
                }

                when (alertsState.autoBackupProblem) {
                    AutoBackupStatus.PERMISSION_LOST -> {
                        AlertActionRow(
                            label = "Auto-backup interrotto",
                            subtitle = formatBackupTimestamp(alertsState.lastSuccessfulBackupTimestamp, "nessuno"),
                            actionText = "Ripristina",
                            onAction = onRestoreBackupFolder
                        )
                    }
                    AutoBackupStatus.WRITE_FAILED -> {
                        AlertActionRow(
                            label = "Ultimo auto-backup fallito",
                            subtitle = formatBackupTimestamp(alertsState.lastSuccessfulBackupTimestamp, "nessuno"),
                            actionText = "Riprova",
                            onAction = onRetryBackup
                        )
                    }
                    else -> Unit
                }
            }
        }
    } else if (alertsState.showBackupReminder) {
        Card(
            modifier = modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
            )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Proteggi i tuoi dati",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    IconButton(onClick = onSnoozeBackupReminder) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "Ricorda più tardi"
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Nessun auto-backup attivo.",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onConfigureBackup) {
                        Text("Configura")
                    }
                }
            }
        }
    }
}

@Composable
private fun AlertActionRow(
    label: String,
    actionText: String,
    onAction: () -> Unit,
    subtitle: String? = null
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        TextButton(onClick = onAction) {
            Text(actionText)
        }
    }
}

private fun formatBackupTimestamp(timestamp: Long?, emptyLabel: String = "mai"): String {
    if (timestamp == null || timestamp <= 0L) {
        return "Ultimo backup: $emptyLabel"
    }
    val formatter = SimpleDateFormat("d MMM, HH:mm", Locale.ITALIAN)
    return "Ultimo backup: ${formatter.format(Date(timestamp))}"
}

@Composable
fun WorkoutRow(
    workout: Workout,
    onClick: () -> Unit,
    onDelete: () -> Unit
) {
    val totalSeconds = workout.warmupSeconds +
            workout.repeats * (workout.runSeconds + workout.walkSeconds) +
            workout.cooldownSeconds

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() },
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = workout.workoutName,
                    style = MaterialTheme.typography.titleMedium
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "${workout.repeats} rip • Corsa ${formatTime(workout.runSeconds)} / Camminata ${formatTime(workout.walkSeconds)} • ${formatTime(totalSeconds)} totale",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(onClick = onDelete) {
                Icon(
                    Icons.Filled.Delete,
                    contentDescription = "Elimina Allenamento",
                    tint = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}
