package com.kintsugirun

import android.content.ContentResolver
import android.content.Context
import android.content.SharedPreferences
import android.content.UriPermission
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.google.common.truth.Truth.assertThat
import io.mockk.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.AfterClass
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException

class AutoBackupManagerTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var context: Context
    private lateinit var contentResolver: ContentResolver
    private lateinit var sharedPreferences: SharedPreferences
    private lateinit var editor: SharedPreferences.Editor
    private lateinit var manager: AutoBackupManager

    private val prefStorage = mutableMapOf<String, Any>()
    private var fakeNow = 1_700_000_000_000L

    companion object {
        @JvmStatic
        @BeforeClass
        fun setupClass() {
            mockkStatic(Log::class)
            every { Log.d(any<String>(), any<String>()) } returns 0
            every { Log.e(any<String>(), any<String>()) } returns 0
            every { Log.e(any<String>(), any<String>(), any<Throwable>()) } returns 0
            every { Log.w(any<String>(), any<String>()) } returns 0

            mockkStatic(Uri::class)
            every { Uri.parse(any()) } answers {
                val str = firstArg<String>()
                val mockUri = mockk<Uri>()
                every { mockUri.toString() } returns str
                mockUri
            }

            mockkStatic(DocumentFile::class)
        }

        @JvmStatic
        @AfterClass
        fun tearDownClass() {
            unmockkStatic(Log::class)
            unmockkStatic(Uri::class)
            unmockkStatic(DocumentFile::class)
        }
    }

    @Before
    fun setUp() {
        prefStorage.clear()
        fakeNow = 1_700_000_000_000L

        context = mockk(relaxed = true)
        contentResolver = mockk(relaxed = true)
        sharedPreferences = mockk(relaxed = true)
        editor = mockk(relaxed = true)

        every { context.contentResolver } returns contentResolver
        every { context.getSharedPreferences(AutoBackupManager.PREFS_NAME, Context.MODE_PRIVATE) } returns sharedPreferences
        every { contentResolver.persistedUriPermissions } returns emptyList()

        every { sharedPreferences.contains(any()) } answers { prefStorage.containsKey(firstArg()) }
        every { sharedPreferences.getString(any(), any()) } answers {
            prefStorage[firstArg()] as? String ?: secondArg()
        }
        every { sharedPreferences.getLong(any(), any()) } answers {
            prefStorage[firstArg()] as? Long ?: secondArg()
        }
        every { sharedPreferences.getBoolean(any(), any()) } answers {
            prefStorage[firstArg()] as? Boolean ?: secondArg()
        }
        every { sharedPreferences.edit() } returns editor
        every { editor.putString(any(), any()) } answers {
            prefStorage[firstArg()] = secondArg<String>()
            editor
        }
        every { editor.putLong(any(), any()) } answers {
            prefStorage[firstArg()] = secondArg<Long>()
            editor
        }
        every { editor.putBoolean(any(), any()) } answers {
            prefStorage[firstArg()] = secondArg<Boolean>()
            editor
        }
        every { editor.remove(any()) } answers {
            prefStorage.remove(firstArg())
            editor
        }
        every { editor.apply() } returns Unit

        manager = AutoBackupManager(
            context = context,
            ioDispatcher = testDispatcher,
            preferences = sharedPreferences,
            wallClock = { fakeNow }
        )
    }

    private fun stubPersistedPermission(uriString: String, isWrite: Boolean) {
        val permUri = mockk<Uri>()
        every { permUri.toString() } returns uriString
        val permission = mockk<UriPermission>()
        every { permission.uri } returns permUri
        every { permission.isWritePermission } returns isWrite
        every { contentResolver.persistedUriPermissions } returns listOf(permission)
    }

    private fun stubWritableTree(canWrite: Boolean): DocumentFile {
        val mockTreeDoc = mockk<DocumentFile>()
        every { DocumentFile.fromTreeUri(context, any()) } returns mockTreeDoc
        every { mockTreeDoc.canWrite() } returns canWrite
        return mockTreeDoc
    }

    @Test
    fun `isAutoBackupEnabled returns false and status is NOT_CONFIGURED when no URI stored`() {
        assertThat(manager.isAutoBackupEnabled()).isFalse()
        assertThat(manager.backupState.value.status).isEqualTo(AutoBackupStatus.NOT_CONFIGURED)
    }

    @Test
    fun `getAutoBackupUri returns null when no URI stored`() {
        assertThat(manager.getAutoBackupUri()).isNull()
    }

    @Test
    fun `refreshStatus emits ACTIVE when URI has persisted write permission and canWrite is true`() = runTest(testDispatcher) {
        val uri = mockk<Uri>()
        every { uri.toString() } returns "content://tree/folder"
        manager.setAutoBackupUri(uri)
        stubPersistedPermission("content://tree/folder", isWrite = true)
        stubWritableTree(canWrite = true)

        val state = manager.refreshStatus()

        assertThat(state.status).isEqualTo(AutoBackupStatus.ACTIVE)
        assertThat(manager.backupState.value.status).isEqualTo(AutoBackupStatus.ACTIVE)
        assertThat(manager.isAutoBackupEnabled()).isTrue()
    }

    @Test
    fun `refreshStatus emits PERMISSION_LOST when persistedUriPermissions lacks write permission`() = runTest(testDispatcher) {
        val uri = mockk<Uri>()
        every { uri.toString() } returns "content://tree/folder"
        manager.setAutoBackupUri(uri)
        stubPersistedPermission("content://tree/folder", isWrite = false)
        stubWritableTree(canWrite = true)

        val state = manager.refreshStatus()

        assertThat(state.status).isEqualTo(AutoBackupStatus.PERMISSION_LOST)
        assertThat(manager.backupState.value.status).isEqualTo(AutoBackupStatus.PERMISSION_LOST)
        assertThat(manager.isAutoBackupEnabled()).isFalse()
    }

    @Test
    fun `refreshStatus emits PERMISSION_LOST when canWrite returns false`() = runTest(testDispatcher) {
        val uri = mockk<Uri>()
        every { uri.toString() } returns "content://tree/folder"
        manager.setAutoBackupUri(uri)
        stubPersistedPermission("content://tree/folder", isWrite = true)
        stubWritableTree(canWrite = false)

        val state = manager.refreshStatus()

        assertThat(state.status).isEqualTo(AutoBackupStatus.PERMISSION_LOST)
        assertThat(manager.backupState.value.status).isEqualTo(AutoBackupStatus.PERMISSION_LOST)
        assertThat(manager.isAutoBackupEnabled()).isFalse()
    }

    @Test
    fun `refreshStatus emits PERMISSION_LOST and isAutoBackupEnabled returns false when DocumentFile throws SecurityException`() = runTest(testDispatcher) {
        val uri = mockk<Uri>()
        every { uri.toString() } returns "content://tree/folder"
        manager.setAutoBackupUri(uri)
        stubPersistedPermission("content://tree/folder", isWrite = true)
        every { DocumentFile.fromTreeUri(context, any()) } throws SecurityException("Revoked")

        val state = manager.refreshStatus()

        assertThat(state.status).isEqualTo(AutoBackupStatus.PERMISSION_LOST)
        assertThat(manager.isAutoBackupEnabled()).isFalse()
    }

    @Test
    fun `writeBackup returns false when auto backup is disabled`() = runTest(testDispatcher) {
        val result = manager.writeBackup("""{"workouts":[]}""")
        assertThat(result).isFalse()
        assertThat(manager.backupState.value.status).isEqualTo(AutoBackupStatus.NOT_CONFIGURED)
    }

    @Test
    fun `writeBackup failure when canWrite becomes false emits PERMISSION_LOST`() = runTest(testDispatcher) {
        val uri = mockk<Uri>()
        every { uri.toString() } returns "content://tree/folder"
        manager.setAutoBackupUri(uri)
        stubPersistedPermission("content://tree/folder", isWrite = true)
        stubWritableTree(canWrite = false)

        val result = manager.writeBackup("""{"workouts":[]}""")

        assertThat(result).isFalse()
        assertThat(manager.backupState.value.status).isEqualTo(AutoBackupStatus.PERMISSION_LOST)
        assertThat(manager.backupState.value.lastAttemptSucceeded).isFalse()
    }

    @Test
    fun `writeBackup success stores lastSuccessTimestamp, sets lastAttemptSucceeded true, and emits ACTIVE`() = runTest(testDispatcher) {
        val treeUri = mockk<Uri>()
        every { treeUri.toString() } returns "content://tree/folder"
        manager.setAutoBackupUri(treeUri)
        stubPersistedPermission("content://tree/folder", isWrite = true)
        val mockTreeDoc = stubWritableTree(canWrite = true)

        val mockFile = mockk<DocumentFile>()
        val fileUri = mockk<Uri>()
        every { fileUri.toString() } returns "content://tree/folder/kintsugirun_auto_backup.json"
        every { mockFile.uri } returns fileUri
        every { mockTreeDoc.findFile(AutoBackupManager.BACKUP_FILE_NAME) } returns null
        every { mockTreeDoc.createFile("application/json", AutoBackupManager.BACKUP_FILE_NAME) } returns mockFile

        val outputStream = ByteArrayOutputStream()
        every { contentResolver.openOutputStream(fileUri, "wt") } returns outputStream

        val jsonContent = """{"version":1,"workouts":[]}"""
        val result = manager.writeBackup(jsonContent)

        assertThat(result).isTrue()
        assertThat(outputStream.toString(Charsets.UTF_8.name())).isEqualTo(jsonContent)
        assertThat(manager.backupState.value.status).isEqualTo(AutoBackupStatus.ACTIVE)
        assertThat(manager.backupState.value.lastSuccessTimestamp).isEqualTo(fakeNow)
        assertThat(manager.backupState.value.lastAttemptSucceeded).isTrue()
        assertThat(prefStorage[AutoBackupManager.KEY_LAST_AUTO_BACKUP_TIMESTAMP]).isEqualTo(fakeNow)
        assertThat(prefStorage[AutoBackupManager.KEY_LAST_AUTO_BACKUP_SUCCESS]).isEqualTo(true)
    }

    @Test
    fun `writeBackup IO failure preserves previous lastSuccessTimestamp, sets WRITE_FAILED, and keeps isAutoBackupEnabled true`() = runTest(testDispatcher) {
        val treeUri = mockk<Uri>()
        every { treeUri.toString() } returns "content://tree/folder"
        manager.setAutoBackupUri(treeUri)
        stubPersistedPermission("content://tree/folder", isWrite = true)
        val mockTreeDoc = stubWritableTree(canWrite = true)

        val mockFile = mockk<DocumentFile>()
        val fileUri = mockk<Uri>()
        every { mockFile.uri } returns fileUri
        every { mockTreeDoc.findFile(AutoBackupManager.BACKUP_FILE_NAME) } returns mockFile
        every { contentResolver.openOutputStream(fileUri, "wt") } returns ByteArrayOutputStream()

        val initialSuccessTime = fakeNow
        assertThat(manager.writeBackup("""{"workouts":[]}""")).isTrue()

        fakeNow += 60_000L
        every { contentResolver.openOutputStream(fileUri, "wt") } throws IOException("Disk full")

        val result = manager.writeBackup("""{"workouts":[]}""")

        assertThat(result).isFalse()
        assertThat(manager.backupState.value.status).isEqualTo(AutoBackupStatus.WRITE_FAILED)
        assertThat(manager.backupState.value.lastSuccessTimestamp).isEqualTo(initialSuccessTime)
        assertThat(manager.backupState.value.lastAttemptSucceeded).isFalse()
        assertThat(manager.isAutoBackupEnabled()).isTrue()
    }

    @Test
    fun `setAutoBackupUri with new URI clears lastAttemptSucceeded and reminderSnoozedUntil`() = runTest(testDispatcher) {
        prefStorage[AutoBackupManager.KEY_LAST_AUTO_BACKUP_SUCCESS] = false
        prefStorage[AutoBackupManager.KEY_AUTO_BACKUP_REMINDER_SNOOZED_UNTIL] = fakeNow + AutoBackupManager.SEVEN_DAYS_MS
        val newUri = mockk<Uri>()
        every { newUri.toString() } returns "content://tree/new_folder"

        manager.setAutoBackupUri(newUri)

        assertThat(manager.getAutoBackupUri()?.toString()).isEqualTo("content://tree/new_folder")
        assertThat(prefStorage.containsKey(AutoBackupManager.KEY_LAST_AUTO_BACKUP_SUCCESS)).isFalse()
        assertThat(prefStorage.containsKey(AutoBackupManager.KEY_AUTO_BACKUP_REMINDER_SNOOZED_UNTIL)).isFalse()
        assertThat(manager.backupState.value.lastAttemptSucceeded).isNull()
        assertThat(manager.backupState.value.reminderSnoozedUntil).isEqualTo(0L)
    }

    @Test
    fun `setAutoBackupUri with null clears URI and lastAttemptSucceeded, keeps lastSuccessTimestamp, snoozes reminder for 7 days, and emits NOT_CONFIGURED`() {
        val lastSuccess = fakeNow - 10_000L
        prefStorage[AutoBackupManager.KEY_AUTO_BACKUP_URI] = "content://tree/folder"
        prefStorage[AutoBackupManager.KEY_LAST_AUTO_BACKUP_TIMESTAMP] = lastSuccess
        prefStorage[AutoBackupManager.KEY_LAST_AUTO_BACKUP_SUCCESS] = true

        manager.setAutoBackupUri(null)

        assertThat(manager.isAutoBackupEnabled()).isFalse()
        assertThat(manager.getAutoBackupUri()).isNull()
        assertThat(prefStorage.containsKey(AutoBackupManager.KEY_AUTO_BACKUP_URI)).isFalse()
        assertThat(prefStorage.containsKey(AutoBackupManager.KEY_LAST_AUTO_BACKUP_SUCCESS)).isFalse()
        assertThat(prefStorage[AutoBackupManager.KEY_LAST_AUTO_BACKUP_TIMESTAMP]).isEqualTo(lastSuccess)
        val expectedSnooze = fakeNow + AutoBackupManager.SEVEN_DAYS_MS
        assertThat(prefStorage[AutoBackupManager.KEY_AUTO_BACKUP_REMINDER_SNOOZED_UNTIL]).isEqualTo(expectedSnooze)
        assertThat(manager.backupState.value).isEqualTo(
            AutoBackupState(
                status = AutoBackupStatus.NOT_CONFIGURED,
                lastSuccessTimestamp = lastSuccess,
                lastAttemptSucceeded = null,
                reminderSnoozedUntil = expectedSnooze
            )
        )
    }

    @Test
    fun `snoozeBackupReminder persists wallClock plus 7 days and updates backupState`() {
        manager.snoozeBackupReminder()

        val expectedSnooze = fakeNow + AutoBackupManager.SEVEN_DAYS_MS
        assertThat(prefStorage[AutoBackupManager.KEY_AUTO_BACKUP_REMINDER_SNOOZED_UNTIL]).isEqualTo(expectedSnooze)
        assertThat(manager.backupState.value.reminderSnoozedUntil).isEqualTo(expectedSnooze)
    }

    @Test
    fun `writeBackup succeeding after setAutoBackupUri(null) does not overwrite NOT_CONFIGURED or success pref`() = runTest(testDispatcher) {
        val treeUri = mockk<Uri>()
        every { treeUri.toString() } returns "content://tree/folder"
        manager.setAutoBackupUri(treeUri)
        stubPersistedPermission("content://tree/folder", isWrite = true)
        val mockTreeDoc = stubWritableTree(canWrite = true)

        val mockFile = mockk<DocumentFile>()
        val fileUri = mockk<Uri>()
        every { mockFile.uri } returns fileUri
        every { mockTreeDoc.findFile(AutoBackupManager.BACKUP_FILE_NAME) } returns mockFile

        val writeStarted = CompletableDeferred<Unit>()
        val allowWriteFinish = CompletableDeferred<Unit>()
        val outputStream = object : ByteArrayOutputStream() {
            override fun close() {
                super.close()
                // Simulate disable happening before writeBackup commits prefs/state
                manager.setAutoBackupUri(null)
            }
        }
        every { contentResolver.openOutputStream(fileUri, "wt") } answers {
            writeStarted.complete(Unit)
            outputStream
        }

        val writeJob = launch { manager.writeBackup("""{"workouts":[]}""") }
        testScheduler.advanceUntilIdle()
        writeJob.join()

        assertThat(manager.backupState.value.status).isEqualTo(AutoBackupStatus.NOT_CONFIGURED)
        assertThat(prefStorage.containsKey(AutoBackupManager.KEY_AUTO_BACKUP_URI)).isFalse()
        assertThat(prefStorage.containsKey(AutoBackupManager.KEY_LAST_AUTO_BACKUP_SUCCESS)).isFalse()
        assertThat(prefStorage.containsKey(AutoBackupManager.KEY_LAST_AUTO_BACKUP_TIMESTAMP)).isFalse()
        allowWriteFinish.complete(Unit)
    }

    @Test
    fun `writeBackup failing after setAutoBackupUri(newUri) does not mark new folder WRITE_FAILED`() = runTest(testDispatcher) {
        val oldUri = mockk<Uri>()
        every { oldUri.toString() } returns "content://tree/old"
        val newUri = mockk<Uri>()
        every { newUri.toString() } returns "content://tree/new"
        manager.setAutoBackupUri(oldUri)
        stubPersistedPermission("content://tree/old", isWrite = true)
        val mockTreeDoc = stubWritableTree(canWrite = true)

        val mockFile = mockk<DocumentFile>()
        val fileUri = mockk<Uri>()
        every { mockFile.uri } returns fileUri
        every { mockTreeDoc.findFile(AutoBackupManager.BACKUP_FILE_NAME) } returns mockFile
        every { contentResolver.openOutputStream(fileUri, "wt") } answers {
            manager.setAutoBackupUri(newUri)
            stubPersistedPermission("content://tree/new", isWrite = true)
            throw IOException("Old folder failed")
        }

        val result = manager.writeBackup("""{"workouts":[]}""")

        assertThat(result).isFalse()
        assertThat(prefStorage.containsKey(AutoBackupManager.KEY_LAST_AUTO_BACKUP_SUCCESS)).isFalse()
        assertThat(manager.refreshStatus().status).isEqualTo(AutoBackupStatus.ACTIVE)
    }

    @Test
    fun `refreshStatus does not clobber WRITE_FAILED set by a concurrent writeBackup failure`() = runTest(testDispatcher) {
        val treeUri = mockk<Uri>()
        every { treeUri.toString() } returns "content://tree/folder"
        manager.setAutoBackupUri(treeUri)
        stubPersistedPermission("content://tree/folder", isWrite = true)
        val mockTreeDoc = stubWritableTree(canWrite = true)
        val mockFile = mockk<DocumentFile>()
        val fileUri = mockk<Uri>()
        every { mockFile.uri } returns fileUri
        every { mockTreeDoc.findFile(AutoBackupManager.BACKUP_FILE_NAME) } returns mockFile
        every { contentResolver.openOutputStream(fileUri, "wt") } throws IOException("Disk full")

        val refreshJob = launch { manager.refreshStatus() }
        val writeJob = launch { manager.writeBackup("""{"workouts":[]}""") }
        testScheduler.advanceUntilIdle()
        refreshJob.join()
        writeJob.join()

        assertThat(manager.backupState.value.status).isEqualTo(AutoBackupStatus.WRITE_FAILED)
    }

    @Test
    fun `refreshStatus emits PERMISSION_LOST and isAutoBackupEnabled returns false when persistedUriPermissions throws SecurityException`() = runTest(testDispatcher) {
        val uri = mockk<Uri>()
        every { uri.toString() } returns "content://tree/folder"
        manager.setAutoBackupUri(uri)
        every { contentResolver.persistedUriPermissions } throws SecurityException("Revoked")

        val state = manager.refreshStatus()

        assertThat(state.status).isEqualTo(AutoBackupStatus.PERMISSION_LOST)
        assertThat(manager.isAutoBackupEnabled()).isFalse()
    }

    @Test
    fun `selecting new valid URI after WRITE_FAILED transitions to ACTIVE on refreshStatus`() = runTest(testDispatcher) {
        val oldUri = mockk<Uri>()
        every { oldUri.toString() } returns "content://tree/old"
        val newUri = mockk<Uri>()
        every { newUri.toString() } returns "content://tree/new"
        manager.setAutoBackupUri(oldUri)
        stubPersistedPermission("content://tree/old", isWrite = true)
        val mockTreeDoc = stubWritableTree(canWrite = true)
        val mockFile = mockk<DocumentFile>()
        val fileUri = mockk<Uri>()
        every { mockFile.uri } returns fileUri
        every { mockTreeDoc.findFile(AutoBackupManager.BACKUP_FILE_NAME) } returns mockFile
        every { contentResolver.openOutputStream(fileUri, "wt") } throws IOException("Disk full")

        assertThat(manager.writeBackup("""{"workouts":[]}""")).isFalse()
        assertThat(manager.backupState.value.status).isEqualTo(AutoBackupStatus.WRITE_FAILED)

        manager.setAutoBackupUri(newUri)
        stubPersistedPermission("content://tree/new", isWrite = true)
        val refreshed = manager.refreshStatus()

        assertThat(refreshed.status).isEqualTo(AutoBackupStatus.ACTIVE)
        assertThat(refreshed.lastAttemptSucceeded).isNull()
    }
}
