package com.kintsugirun

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class HomeAlertsState(
    val showWarningsBanner: Boolean = false,
    val missingNotifications: Boolean = false,
    val missingFineLocation: Boolean = false,
    val autoBackupProblem: AutoBackupStatus? = null,
    val lastSuccessfulBackupTimestamp: Long? = null,
    val showBackupReminder: Boolean = false
)

class HomeViewModel(
    private val repository: WorkoutRepository,
    private val autoBackupManager: AutoBackupManager? = repository.autoBackupManager,
    val audioPreferences: AudioPreferences? = null,
    private val wallClock: () -> Long = { System.currentTimeMillis() }
) : ViewModel() {

    data class ImportResult(val workoutsCount: Int, val sessionsCount: Int)

    val workouts: StateFlow<List<Workout>> = repository.allWorkouts.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    val sessions: StateFlow<List<WorkoutSession>> = repository.getAllSessions().stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = emptyList()
    )

    val autoBackupState: StateFlow<AutoBackupState> =
        autoBackupManager?.backupState ?: MutableStateFlow(AutoBackupState())

    val isAutoBackupEnabled: StateFlow<Boolean> = autoBackupState
        .map { it.status == AutoBackupStatus.ACTIVE || it.status == AutoBackupStatus.WRITE_FAILED }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = autoBackupState.value.status == AutoBackupStatus.ACTIVE ||
                autoBackupState.value.status == AutoBackupStatus.WRITE_FAILED
        )

    private val _notificationsEnabled = MutableStateFlow(true)
    private val _fineLocationGranted = MutableStateFlow(true)
    private val _permissionsChecked = MutableStateFlow(false)
    private val _dismissedWarningKeys = MutableStateFlow<Set<String>?>(null)
    private val _clockTick = MutableStateFlow(wallClock())

    private fun computeWarningKeys(
        notificationsEnabled: Boolean,
        fineLocationGranted: Boolean,
        autoBackupStatus: AutoBackupStatus
    ): Set<String> = buildSet {
        if (!notificationsEnabled) add("notifications")
        if (!fineLocationGranted) add("location")
        if (autoBackupStatus == AutoBackupStatus.PERMISSION_LOST) add("backup_lost")
        if (autoBackupStatus == AutoBackupStatus.WRITE_FAILED) add("backup_write_failed")
    }

    val alertsState: StateFlow<HomeAlertsState> = combine(
        autoBackupState,
        sessions,
        combine(_notificationsEnabled, _fineLocationGranted, _permissionsChecked) { notif, loc, checked ->
            Triple(notif, loc, checked)
        },
        combine(_dismissedWarningKeys, _clockTick) { dismissedKeys, now -> dismissedKeys to now }
    ) { backup, sessionsList, (notificationsEnabled, fineLocationGranted, permissionsChecked), (dismissedKeys, now) ->
        val autoBackupProblem = when (backup.status) {
            AutoBackupStatus.PERMISSION_LOST,
            AutoBackupStatus.WRITE_FAILED -> backup.status
            else -> null
        }

        val currentWarningKeys = computeWarningKeys(notificationsEnabled, fineLocationGranted, backup.status)
        val hasAnyWarning = currentWarningKeys.isNotEmpty()
        val isDismissed = dismissedKeys != null && currentWarningKeys.all { it in dismissedKeys }

        val showBackupReminder = permissionsChecked &&
            !hasAnyWarning &&
            backup.status == AutoBackupStatus.NOT_CONFIGURED &&
            sessionsList.isNotEmpty() &&
            now >= backup.reminderSnoozedUntil

        HomeAlertsState(
            showWarningsBanner = hasAnyWarning && !isDismissed,
            missingNotifications = !notificationsEnabled,
            missingFineLocation = !fineLocationGranted,
            autoBackupProblem = autoBackupProblem,
            lastSuccessfulBackupTimestamp = backup.lastSuccessTimestamp,
            showBackupReminder = showBackupReminder
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = HomeAlertsState()
    )

    init {
        viewModelScope.launch {
            repository.seedDefaultWorkoutsIfEmpty()
        }
        viewModelScope.launch {
            autoBackupManager?.refreshStatus()
        }
    }

    fun updatePermissionStatus(notificationsEnabled: Boolean, fineLocationGranted: Boolean) {
        _notificationsEnabled.value = notificationsEnabled
        _fineLocationGranted.value = fineLocationGranted
        _permissionsChecked.value = true
        _clockTick.value = wallClock()
    }

    fun refreshAutoBackupStatus() {
        _clockTick.value = wallClock()
        viewModelScope.launch {
            autoBackupManager?.refreshStatus()
        }
    }

    fun retryAutoBackup(onComplete: ((AutoBackupStatus) -> Unit)? = null) {
        viewModelScope.launch {
            repository.triggerAutoBackup()
            autoBackupManager?.refreshStatus()
            onComplete?.invoke(autoBackupState.value.status)
        }
    }

    fun dismissWarningsForSession() {
        _dismissedWarningKeys.value = computeWarningKeys(
            notificationsEnabled = _notificationsEnabled.value,
            fineLocationGranted = _fineLocationGranted.value,
            autoBackupStatus = autoBackupState.value.status
        )
    }

    fun snoozeBackupReminder() {
        autoBackupManager?.snoozeBackupReminder()
        _clockTick.value = wallClock()
    }

    fun enableAutoBackup(treeUri: Uri, onComplete: ((AutoBackupStatus) -> Unit)? = null) {
        autoBackupManager?.setAutoBackupUri(treeUri)
        viewModelScope.launch {
            autoBackupManager?.refreshStatus()
            repository.triggerAutoBackup()
            onComplete?.invoke(autoBackupState.value.status)
        }
    }

    fun disableAutoBackup() {
        autoBackupManager?.setAutoBackupUri(null)
    }

    fun deleteWorkout(id: Long) {
        viewModelScope.launch {
            repository.deleteWorkout(id)
        }
    }

    fun saveWorkout(workout: Workout) {
        viewModelScope.launch {
            repository.saveWorkout(workout)
        }
    }

    suspend fun exportBackupJson(): String {
        val workouts = repository.getAllWorkoutsList()
        val sessions = repository.getAllSessionsList()
        return BackupHelper.exportBackup(workouts, sessions)
    }

    suspend fun importBackupJson(jsonString: String): Result<ImportResult> = runCatching {
        val backup = BackupHelper.parseBackup(jsonString)
            ?: throw IllegalArgumentException("Invalid backup JSON")

        val oldToNewIdMap = mutableMapOf<Long, Long>()
        backup.workouts.forEach { w ->
            val newId = repository.saveWorkout(w.copy(id = 0))
            oldToNewIdMap[w.id] = newId
        }
        backup.sessions.forEach { s ->
            val mappedWorkoutId = oldToNewIdMap[s.workoutId] ?: s.workoutId
            repository.saveSession(s.copy(id = 0, workoutId = mappedWorkoutId))
        }
        ImportResult(backup.workouts.size, backup.sessions.size)
    }
}

typealias ImportResult = HomeViewModel.ImportResult
