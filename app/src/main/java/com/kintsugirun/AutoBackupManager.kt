package com.kintsugirun

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

enum class AutoBackupStatus {
    NOT_CONFIGURED,
    ACTIVE,
    PERMISSION_LOST,
    WRITE_FAILED
}

data class AutoBackupState(
    val status: AutoBackupStatus = AutoBackupStatus.NOT_CONFIGURED,
    val lastSuccessTimestamp: Long? = null,
    val lastAttemptSucceeded: Boolean? = null,
    val reminderSnoozedUntil: Long = 0L
)

class AutoBackupManager(
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    preferences: SharedPreferences? = null,
    private val wallClock: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val PREFS_NAME = "kintsugi_prefs"
        const val KEY_AUTO_BACKUP_URI = "key_auto_backup_uri"
        const val KEY_LAST_AUTO_BACKUP_TIMESTAMP = "key_last_auto_backup_timestamp"
        const val KEY_LAST_AUTO_BACKUP_SUCCESS = "key_last_auto_backup_success"
        const val KEY_AUTO_BACKUP_REMINDER_SNOOZED_UNTIL = "key_auto_backup_reminder_snoozed_until"
        const val BACKUP_FILE_NAME = "kintsugirun_auto_backup.json"
        const val SEVEN_DAYS_MS = 7L * 24 * 60 * 60 * 1000
        private const val TAG = "AutoBackupManager"
    }

    private val prefs: SharedPreferences by lazy {
        preferences ?: context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val stateMutex = Mutex()
    private val configEpoch = AtomicLong(0L)

    private val _backupState = MutableStateFlow(readInitialState())
    val backupState: StateFlow<AutoBackupState> = _backupState.asStateFlow()

    private fun readInitialState(): AutoBackupState {
        val lastSuccess = readLastSuccessTimestamp()
        val lastAttempt = readLastAttemptSucceeded()
        val snoozedUntil = prefs.getLong(KEY_AUTO_BACKUP_REMINDER_SNOOZED_UNTIL, 0L)
        val hasUri = getAutoBackupUri() != null
        val initialStatus = when {
            !hasUri -> AutoBackupStatus.NOT_CONFIGURED
            lastAttempt == false -> AutoBackupStatus.WRITE_FAILED
            else -> AutoBackupStatus.ACTIVE
        }
        return AutoBackupState(
            status = initialStatus,
            lastSuccessTimestamp = lastSuccess,
            lastAttemptSucceeded = lastAttempt,
            reminderSnoozedUntil = snoozedUntil
        )
    }

    private fun readLastSuccessTimestamp(): Long? {
        val value = prefs.getLong(KEY_LAST_AUTO_BACKUP_TIMESTAMP, 0L)
        return if (value > 0L) value else null
    }

    private fun readLastAttemptSucceeded(): Boolean? {
        return if (prefs.contains(KEY_LAST_AUTO_BACKUP_SUCCESS)) {
            prefs.getBoolean(KEY_LAST_AUTO_BACKUP_SUCCESS, false)
        } else {
            null
        }
    }

    private fun isTreeWritable(treeUri: Uri): Boolean {
        return try {
            val hasPersistedWrite = context.contentResolver.persistedUriPermissions.any { permission ->
                permission.uri?.toString() == treeUri.toString() && permission.isWritePermission
            }
            if (!hasPersistedWrite) return false
            val treeDocument = DocumentFile.fromTreeUri(context, treeUri)
            treeDocument != null && treeDocument.canWrite()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to verify auto-backup folder writability: $treeUri", e)
            false
        }
    }

    private fun evaluateStatus(): AutoBackupState {
        val lastSuccess = readLastSuccessTimestamp()
        val lastAttempt = readLastAttemptSucceeded()
        val snoozedUntil = prefs.getLong(KEY_AUTO_BACKUP_REMINDER_SNOOZED_UNTIL, 0L)
        val treeUri = getAutoBackupUri()

        val status = when {
            treeUri == null -> AutoBackupStatus.NOT_CONFIGURED
            !isTreeWritable(treeUri) -> AutoBackupStatus.PERMISSION_LOST
            lastAttempt == false -> AutoBackupStatus.WRITE_FAILED
            else -> AutoBackupStatus.ACTIVE
        }

        return AutoBackupState(
            status = status,
            lastSuccessTimestamp = lastSuccess,
            lastAttemptSucceeded = lastAttempt,
            reminderSnoozedUntil = snoozedUntil
        )
    }

    fun isAutoBackupEnabled(): Boolean {
        val treeUri = getAutoBackupUri() ?: return false
        return isTreeWritable(treeUri)
    }

    suspend fun refreshStatus(): AutoBackupState = withContext(ioDispatcher) {
        stateMutex.withLock {
            val startEpoch = configEpoch.get()
            val evaluated = evaluateStatus()
            if (configEpoch.get() == startEpoch) {
                _backupState.value = evaluated
            }
            _backupState.value
        }
    }

    fun getAutoBackupUri(): Uri? {
        val uriString = prefs.getString(KEY_AUTO_BACKUP_URI, null)
        return if (!uriString.isNullOrBlank()) {
            try {
                Uri.parse(uriString)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to parse stored auto-backup URI: $uriString", e)
                null
            }
        } else {
            null
        }
    }

    fun setAutoBackupUri(uri: Uri?) {
        configEpoch.incrementAndGet()
        val editor = prefs.edit()
        if (uri != null) {
            editor
                .putString(KEY_AUTO_BACKUP_URI, uri.toString())
                .remove(KEY_LAST_AUTO_BACKUP_SUCCESS)
                .remove(KEY_AUTO_BACKUP_REMINDER_SNOOZED_UNTIL)
                .apply()
            _backupState.value = _backupState.value.copy(
                lastAttemptSucceeded = null,
                reminderSnoozedUntil = 0L
            )
        } else {
            val snoozedUntil = wallClock() + SEVEN_DAYS_MS
            editor
                .remove(KEY_AUTO_BACKUP_URI)
                .remove(KEY_LAST_AUTO_BACKUP_SUCCESS)
                .putLong(KEY_AUTO_BACKUP_REMINDER_SNOOZED_UNTIL, snoozedUntil)
                .apply()
            _backupState.value = AutoBackupState(
                status = AutoBackupStatus.NOT_CONFIGURED,
                lastSuccessTimestamp = readLastSuccessTimestamp(),
                lastAttemptSucceeded = null,
                reminderSnoozedUntil = snoozedUntil
            )
        }
    }

    fun snoozeBackupReminder(durationMs: Long = SEVEN_DAYS_MS) {
        val snoozedUntil = wallClock() + durationMs
        prefs.edit()
            .putLong(KEY_AUTO_BACKUP_REMINDER_SNOOZED_UNTIL, snoozedUntil)
            .apply()
        _backupState.value = _backupState.value.copy(reminderSnoozedUntil = snoozedUntil)
    }

    suspend fun writeBackup(jsonContent: String): Boolean = withContext(ioDispatcher) {
        stateMutex.withLock {
            val startEpoch = configEpoch.get()
            val treeUri = getAutoBackupUri()
            if (treeUri == null) {
                if (configEpoch.get() == startEpoch) {
                    _backupState.value = evaluateStatus()
                }
                return@withLock false
            }

            val succeeded = try {
                val treeDocument = DocumentFile.fromTreeUri(context, treeUri)
                if (treeDocument == null || !treeDocument.canWrite()) {
                    Log.w(TAG, "Tree document is null or not writable: $treeUri")
                    false
                } else {
                    val targetFile = treeDocument.findFile(BACKUP_FILE_NAME)
                        ?: treeDocument.createFile("application/json", BACKUP_FILE_NAME)

                    if (targetFile == null) {
                        Log.e(TAG, "Failed to find or create backup file: $BACKUP_FILE_NAME")
                        false
                    } else {
                        context.contentResolver.openOutputStream(targetFile.uri, "wt")?.use { outputStream ->
                            outputStream.bufferedWriter().use { writer ->
                                writer.write(jsonContent)
                            }
                            Log.d(TAG, "Auto-backup successfully written to ${targetFile.uri}")
                            true
                        } ?: run {
                            Log.e(TAG, "Could not open output stream for ${targetFile.uri}")
                            false
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error writing auto-backup to folder: $treeUri", e)
                false
            }

            // Skip committing stale results if the user changed or disabled the folder mid-write.
            if (configEpoch.get() != startEpoch) {
                return@withLock false
            }

            if (succeeded) {
                val now = wallClock()
                prefs.edit()
                    .putLong(KEY_LAST_AUTO_BACKUP_TIMESTAMP, now)
                    .putBoolean(KEY_LAST_AUTO_BACKUP_SUCCESS, true)
                    .apply()
                _backupState.value = AutoBackupState(
                    status = AutoBackupStatus.ACTIVE,
                    lastSuccessTimestamp = now,
                    lastAttemptSucceeded = true,
                    reminderSnoozedUntil = prefs.getLong(KEY_AUTO_BACKUP_REMINDER_SNOOZED_UNTIL, 0L)
                )
            } else {
                prefs.edit()
                    .putBoolean(KEY_LAST_AUTO_BACKUP_SUCCESS, false)
                    .apply()
                _backupState.value = evaluateStatus()
            }

            succeeded
        }
    }
}
