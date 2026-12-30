# Permissions & Auto-Backup Status — Design

Source brief: [03_permissions_and_autobackup_status.md](../../03_permissions_and_autobackup_status.md)

## Intent & Why
KintsugiRun is local-first with no cloud account. Three silent failures currently put runs and user data at risk:
1. `POST_NOTIFICATIONS` is declared in `AndroidManifest.xml` but never requested at runtime, so lock-screen timer controls are silently blocked on Android 13+.
2. `AutoBackupManager.isAutoBackupEnabled()` only checks whether a URI string is non-blank, ignoring revoked persisted permissions, unwritable folders, and write failures. Additionally, `HomeScreen.kt` still calls `enableAutoBackup(uri)` and shows a success snackbar even if `takePersistableUriPermission` throws.
3. `ACCESS_FINE_LOCATION` is only requested when entering `ActiveWorkoutScreen` / pressing *Start*, with no upfront warning in Home (and approximate-only location is silently ignored by `TimerService`).

Goal: surface silent loss of permissions or auto-backup health immediately on Home with 1–2 tap recovery, and gently remind users not to forget to back up once they have workout history worth protecting — without alert fatigue.

## Goals
- Real auto-backup verification (URI present + persisted write permission + `DocumentFile.canWrite()`).
- Record last successful auto-backup timestamp and last attempt outcome in `SharedPreferences`.
- Distinguish three user-facing auto-backup states: **healthy (`ACTIVE`)**, **broken / write failed (`PERMISSION_LOST`, `WRITE_FAILED`)**, and **not configured (`NOT_CONFIGURED`)**.
- Explicit `POST_NOTIFICATIONS` runtime permission flow on Android 13+ (`TIRAMISU`), with fallback to app notification settings when permanently denied (or on API < 33 when notifications are disabled).
- Explicit `ACCESS_FINE_LOCATION` warning and request flow on Home, with fallback to app details settings when permanently denied (including when only `COARSE` location is granted).
- Two-tier Home banner prioritizing real warnings over the optional backup setup reminder, with independent dismissal rules.
- Compact auto-backup status summary and last successful backup timestamp inside the Home `⋮` menu.
- Fix `HomeScreen.kt` so failing to acquire persistable URI permission surfaces an error instead of enabling auto-backup.
- Unit tests covering `AutoBackupManager`, `PermissionStatusHelper`, and `HomeViewModel` (MockK + Turbine + Truth), with `./gradlew testDebugUnitTest` passing.

## Non-Goals
- Full migration to `strings.xml` (tracked separately in `docs/02_localization_strings_xml.md`). New UI text stays hardcoded in Italian to match `HomeScreen.kt`.
- Adding banners to `WorkoutReviewScreen`, `ActiveWorkoutScreen`, or other screens. (`ActiveWorkoutScreen.kt` only gets a tiny callback update to call `PermissionStatusHelper.markLocationRequested(context)` so Home knows location was already prompted.)
- Auto-prompting OS permission dialogs on cold app launch.
- Changing workout backup JSON format (`KintsugiBackup`) or adding cloud sync.
- Changing `WorkoutRepository` database schema or `TimerService` notification/GPS mechanics.

## Anti-Goals
- **Alert fatigue hiding real risks:** dismissing the optional "set up auto-backup" reminder must never suppress warnings for missing notifications, missing precise GPS, or a broken auto-backup.
- **Blocking the main thread:** `DocumentFile.fromTreeUri(...).canWrite()` IPC must run on `ioDispatcher`, never during Compose composition.
- **False "active" states:** never report auto-backup as active if persisted write permission is absent, the folder is not writable, or `takePersistableUriPermission` failed.

## Constraints
- `minSdk = 24`, `targetSdk = 34`, `compileSdk = 34` (Kotlin 2.0, Compose Material 3, Koin).
- No new Gradle dependencies required (`LocalLifecycleOwner` + `DisposableEffect` with `LifecycleEventObserver` for `ON_RESUME` refresh; `NotificationManagerCompat` from `androidx.core:core-ktx`).
- Keep `AutoBackupManager` backward-compatible with `AppModule.kt` and `WorkoutRepositoryTest.kt` (`isAutoBackupEnabled()` remains available).

## Approaches

1. **Reactive `AutoBackupManager` + `PermissionStatusHelper` + `HomeViewModel` combined state** *(Chosen)*
   - `AutoBackupManager` owns backup prefs and exposes `StateFlow<AutoBackupState>`, updating automatically on `setAutoBackupUri()`, `writeBackup()`, and `suspend fun refreshStatus()` (on `ioDispatcher`).
   - A small stateless helper (`PermissionStatusHelper`) handles notification/location checks, "has requested before" flags in `SharedPreferences`, and Settings-intent builders.
   - `HomeViewModel` combines `AutoBackupState`, `sessions.isNotEmpty()`, runtime permission state, and session-only warning dismissal into `HomeAlertsState`.
   - *Why chosen:* cleanly unit-testable with MockK/Turbine, reflects background write failures live while Home is open, avoids blocking UI thread on SAF IPC, and keeps `WorkoutRepository` changes minimal.

2. **On-demand checks inside `HomeScreen` composable**
   - Synchronous health getters on `AutoBackupManager`, state held in `remember`.
   - *Trade-off:* fewer lines in `HomeViewModel`, but background write failures don't update Home live, banner rules aren't covered by JVM tests, and `canWrite()` IPC couples awkwardly to composition.

3. **App-wide `SystemStatusMonitor` singleton**
   - Shared monitor injected across multiple screens and wired into `MainActivity`.
   - *Trade-off:* overbuilt for doc `03`, where only `HomeScreen` and its `⋮` menu display status.

## Decided Design

### 1. `AutoBackupManager` (`app/src/main/java/com/kintsugirun/AutoBackupManager.kt`)
Constructor keeps defaults for DI compatibility:
```kotlin
class AutoBackupManager(
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    preferences: SharedPreferences? = null,
    private val wallClock: () -> Long = { System.currentTimeMillis() }
)
```

New `SharedPreferences` keys (in existing `kintsugi_prefs`):
- `key_auto_backup_uri` (existing)
- `key_last_auto_backup_timestamp` (`Long`, default `0L` = never)
- `key_last_auto_backup_success` (`Boolean`, default `false` — or absent if no attempt yet)
- `key_auto_backup_reminder_snoozed_until` (`Long`, default `0L`)

Data model:
```kotlin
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
```

Behavior:
- **Real health check (`evaluateStatus()` / `suspend fun refreshStatus()`):**
  1. No stored URI (or unparseable) → `NOT_CONFIGURED`.
  2. URI stored, check `context.contentResolver.persistedUriPermissions` for matching `uri == treeUri && it.isWritePermission`, AND check `DocumentFile.fromTreeUri(context, treeUri)?.canWrite() == true` (guarded against `SecurityException`/runtime errors). If either fails → `PERMISSION_LOST`.
  3. URI valid & writable, and `lastAttemptSucceeded == false` → `WRITE_FAILED`.
  4. Otherwise → `ACTIVE`.
- `isAutoBackupEnabled(): Boolean` runs the **live** check (stored URI + persisted write permission + `DocumentFile.canWrite() == true`), matching `ACTIVE` or `WRITE_FAILED` so a writable folder with a transient failure still retries on the next mutation. Callers must invoke it off the main thread; `WorkoutRepository.triggerAutoBackup()` runs it on `ioDispatcher` (`withContext(ioDispatcher)`), ensuring background saves work even on a cold start when `HomeScreen` never ran `refreshStatus()`.
- `setAutoBackupUri(uri: Uri?)` stays synchronous and **only updates `SharedPreferences` + in-memory state without SAF IPC**:
  - When `uri != null`: stores URI, clears `lastAttemptSucceeded` (so a newly picked valid folder isn't stuck in `WRITE_FAILED` from a previous folder), clears `reminderSnoozedUntil`, and lets the caller run `refreshStatus()` / `triggerAutoBackup()` on `ioDispatcher`.
  - When `uri == null`: removes URI and `lastAttemptSucceeded`, sets `reminderSnoozedUntil = wallClock() + SEVEN_DAYS_MS` (auto-snoozing after an explicit disable so the reminder doesn't pop up immediately), keeps `lastSuccessTimestamp` as historical reference in the menu, and synchronously emits `NOT_CONFIGURED`.
- `writeBackup(jsonContent: String): Boolean`:
  - Runs on `ioDispatcher`.
  - On success: writes `lastSuccessTimestamp = wallClock()`, `lastAttemptSucceeded = true`, updates `_state` to `ACTIVE`.
  - On failure: writes `lastAttemptSucceeded = false`, re-evaluates whether the failure was `PERMISSION_LOST` or `WRITE_FAILED`, updates `_state`.
- `snoozeBackupReminder(durationMs: Long = SEVEN_DAYS_MS)`:
  - Stores `reminderSnoozedUntil = wallClock() + durationMs` and updates `_state`.
- `backupState: StateFlow<AutoBackupState>` exposed publicly. Initial value is read safely from preferences **without** `DocumentFile.canWrite()` IPC on the constructor thread (defaulting to `NOT_CONFIGURED` if no URI; `HomeViewModel` triggers `refreshStatus()` on init / `ON_RESUME`).

### 2. `PermissionStatusHelper` (`app/src/main/java/com/kintsugirun/PermissionStatusHelper.kt`)
Stateless helper + tiny prefs wrapper for tracking whether a runtime permission was already requested:
- `areNotificationsEnabled(context: Context): Boolean`:
  - `NotificationManagerCompat.from(context).areNotificationsEnabled()` AND (if `Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU`) `ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED`.
- `hasFineLocationPermission(context: Context): Boolean`:
  - `ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED`.
- `hasRequestedNotifications()` / `markNotificationsRequested()` and `hasRequestedLocation()` / `markLocationRequested()` stored in `kintsugi_prefs`.
- Decision helper (testable pure function):
  ```kotlin
  enum class PermissionAction { REQUEST_RUNTIME, OPEN_SETTINGS }
  ```
  - For notifications: on API < 33 → `OPEN_SETTINGS`. On API 33+: if `hasRequestedBefore && !shouldShowRationale` → `OPEN_SETTINGS`, else `REQUEST_RUNTIME`.
  - For fine location: if `hasRequestedBefore && !shouldShowRationale` → `OPEN_SETTINGS`, else `REQUEST_RUNTIME`.
- Intent builders:
  - Notification settings: `Settings.ACTION_APP_NOTIFICATION_SETTINGS` with `EXTRA_APP_PACKAGE = context.packageName` (API 26+), fallback to `Settings.ACTION_APPLICATION_DETAILS_SETTINGS` with `package:${context.packageName}` if unresolved or API < 26.
  - App details settings (for precise location): `Settings.ACTION_APPLICATION_DETAILS_SETTINGS` with `package:${context.packageName}`.

### 3. `HomeViewModel` (`app/src/main/java/com/kintsugirun/HomeViewModel.kt`)
- Keeps existing `workouts`, `sessions`, and `isAutoBackupEnabled: StateFlow<Boolean>` (derived from `autoBackupState` so existing callers/tests stay coherent).
- Exposes `autoBackupState: StateFlow<AutoBackupState>` (sourced from `autoBackupManager?.backupState`).
- Maintains:
  - `_notificationsEnabled: MutableStateFlow<Boolean>` (default `true` until checked by UI, avoiding flash on unit tests without Android context)
  - `_fineLocationGranted: MutableStateFlow<Boolean>` (default `true` until checked by UI)
  - `_warningsDismissedForSession: MutableStateFlow<Boolean>` (in-memory only; resets on process restart)
- Combines into `alertsState: StateFlow<HomeAlertsState>`:
  ```kotlin
  data class HomeAlertsState(
      val showWarningsBanner: Boolean = false,
      val missingNotifications: Boolean = false,
      val missingFineLocation: Boolean = false,
      val autoBackupProblem: AutoBackupStatus? = null, // PERMISSION_LOST or WRITE_FAILED
      val lastSuccessfulBackupTimestamp: Long? = null,
      val showBackupReminder: Boolean = false
  )
  ```
  Rules:
  - `autoBackupProblem` = `state.status` if it is `PERMISSION_LOST` or `WRITE_FAILED`, else `null`.
  - `hasAnyWarning` = `!notificationsEnabled || !fineLocationGranted || autoBackupProblem != null`.
  - `showWarningsBanner` = `hasAnyWarning && !warningsDismissedForSession`.
  - `showBackupReminder` = `!hasAnyWarning && state.status == NOT_CONFIGURED && sessions.isNotEmpty() && currentTimeMillis() >= state.reminderSnoozedUntil`.
  - If a previously-OK warning flips back to missing during the same session (e.g., user revokes GPS in Settings and returns to Home), clear `warningsDismissedForSession` so the new warning appears immediately.
- **Actions:**
  - `updatePermissionStatus(notificationsEnabled: Boolean, fineLocationGranted: Boolean)`
  - `refreshAutoBackupStatus()` → launches `autoBackupManager?.refreshStatus()` in `viewModelScope`.
  - `retryAutoBackup()` → launches `repository.triggerAutoBackup()` and refreshes status in `viewModelScope`.
  - `dismissWarningsForSession()` → sets `_warningsDismissedForSession.value = true`.
  - `snoozeBackupReminder()` → delegates to `autoBackupManager?.snoozeBackupReminder()`.
  - `enableAutoBackup(treeUri: Uri)` → calls `setAutoBackupUri(treeUri)`, then in `viewModelScope` runs `refreshStatus()` and `repository.triggerAutoBackup()`.
  - `disableAutoBackup()` → calls `setAutoBackupUri(null)`.

### 4. `HomeScreen` (`app/src/main/java/com/kintsugirun/HomeScreen.kt`)
- **Lifecycle refresh:** `DisposableEffect(lifecycleOwner)` observing `Lifecycle.Event.ON_RESUME` calls `viewModel.updatePermissionStatus(...)` and `viewModel.refreshAutoBackupStatus()`.
- **Folder picker fix:** inside `autoBackupFolderLauncher`:
  - Wrap `takePersistableUriPermission(uri, takeFlags)` in `try/catch (e: SecurityException)` (or `Exception`).
  - Only call `viewModel.enableAutoBackup(uri)` and show `"Auto-backup attivato"` on success.
  - On failure, do **not** enable auto-backup and show snackbar `"Impossibile ottenere il permesso permanente per la cartella selezionata"`.
  - Also if `enableAutoBackup` was triggered from a `PERMISSION_LOST` / `WRITE_FAILED` state, `viewModel.enableAutoBackup(uri)` immediately attempts a write and updates the status flow.
- **Launchers:**
  - `notificationPermissionLauncher` (`RequestPermission` for `POST_NOTIFICATIONS` on API 33+). Marks requested in `PermissionStatusHelper`, refreshes permission status in callback.
  - `locationPermissionLauncher` (`RequestMultiplePermissions` for `ACCESS_FINE_LOCATION` and `ACCESS_COARSE_LOCATION`). Marks requested in `PermissionStatusHelper`, refreshes permission status in callback.
- **Banners (shown at top of the `Allenamenti` tab, above the workout list or empty state):**
  - If `alertsState.showWarningsBanner`: compact warning `Card` (`errorContainer` / `onErrorContainer`) with dismiss `×` button and one concise row + action button per active issue:
    - Notifications: *"Notifiche disattivate"* — **Attiva** (requests permission or opens notification settings).
    - Precise GPS: *"GPS preciso non attivo"* — **Consenti** (requests fine+coarse location or opens app details settings).
    - Auto-backup `PERMISSION_LOST`: *"Auto-backup interrotto"* (+ formatted last success date if present, or *"nessun backup riuscito"*) — **Ripristina** (launches `OpenDocumentTree`).
    - Auto-backup `WRITE_FAILED`: *"Ultimo auto-backup fallito"* (+ formatted last success date if present) — **Riprova** (calls `viewModel.retryAutoBackup()`; folder change stays in the `⋮` menu).
  - Else if `alertsState.showBackupReminder`: compact neutral `Card` (`secondaryContainer` / `onSecondaryContainer`) with dismiss `×` button (7-day snooze), text *"Proteggi i tuoi dati — nessun auto-backup attivo."*, and button **Configura** (launches `OpenDocumentTree`).
- **`⋮` Menu summary & actions (driven by `autoBackupState.status`, NOT `isAutoBackupEnabled`):**
  - Above the auto-backup menu actions (after the `HorizontalDivider`), display a non-interactive status row showing:
    - Status label: *"Auto-backup: attivo"*, *"Auto-backup: permesso mancante"*, *"Auto-backup: ultimo tentativo fallito"*, or *"Auto-backup: non configurato"*.
    - Subtitle with formatted last successful backup timestamp (`"Ultimo backup: dd MMM, HH:mm"` in `Locale.ITALIAN`) or `"Ultimo backup: mai"`.
  - Menu actions branch directly on `autoBackupState.status`:
    - `NOT_CONFIGURED`: *"Attiva auto-backup continuo..."*
    - `ACTIVE`: *"Cambia cartella auto-backup..."* + *"Disattiva auto-backup"*
    - `PERMISSION_LOST`: *"Ripristina cartella auto-backup..."* + *"Disattiva auto-backup"* (users must still be able to opt out of a broken backup)
    - `WRITE_FAILED`: *"Riprova auto-backup"* + *"Cambia cartella auto-backup..."* + *"Disattiva auto-backup"*
- **Minimal touch on `ActiveWorkoutScreen.kt`:**
  - Inside the existing location `permissionLauncher` callback, call `PermissionStatusHelper.markLocationRequested(context)` so permanently denied / approximate-only location set during a run is correctly routed to Settings from Home's **Consenti** button.
- **Tab placement:** Banners appear on the `Allenamenti` tab (`selectedTab == 0`), even when `workouts` is empty. They do not crowd `HistoryScreen`.

### 5. Calls Left to Builder
- Exact Material 3 icons, spacing, and typography inside the banner cards (matching existing `WorkoutRow` card style).
- Exact timestamp formatting helper (e.g., `SimpleDateFormat("d MMM, HH:mm", Locale.ITALIAN)` or `DateFormat`).
- Whether `disableAutoBackup()` clears `lastSuccessTimestamp` or keeps it visible as `"Ultimo backup: ..."` in the menu (either is fine; clearing only `lastAttemptSucceeded` is cleanest so the user still knows when their last good file was written).
- Exact `SharedPreferences` implementation details for `PermissionStatusHelper` (injectable or constructed with `Context` / optional `SharedPreferences` for easy JVM testing).
- Updating `WorkoutRepositoryTest.kt` / `AutoBackupManagerTest.kt` mocks for the stricter `isAutoBackupEnabled()` check.

### 6. Testing Plan
- **`AutoBackupManagerTest`**:
  - `NOT_CONFIGURED` when no URI stored.
  - `ACTIVE` when URI stored + persisted write permission + `canWrite() == true`.
  - `PERMISSION_LOST` when URI stored but `persistedUriPermissions` lacks write permission.
  - `PERMISSION_LOST` when persisted permission exists but `DocumentFile.canWrite()` returns `false`.
  - `isAutoBackupEnabled()` returns `false` when permission revoked or unwritable, `true` when valid & writable.
  - `writeBackup()` success records `lastSuccessTimestamp`, sets `lastAttemptSucceeded = true`, emits `ACTIVE`.
  - `writeBackup()` failure sets `lastAttemptSucceeded = false`, emits `WRITE_FAILED` (if still writable) or `PERMISSION_LOST` (if no longer writable).
  - `setAutoBackupUri(null)` clears URI and `lastAttemptSucceeded`, sets `reminderSnoozedUntil = wallClock() + 7 days`, and emits `NOT_CONFIGURED`.
  - `setAutoBackupUri(newUri)` resets `lastAttemptSucceeded` and `reminderSnoozedUntil`.
  - `snoozeBackupReminder()` persists `wallClock() + 7 days`.
- **`PermissionStatusHelperTest`**:
  - Action decision (`REQUEST_RUNTIME` vs `OPEN_SETTINGS`) for API < 33 vs API 33+, never requested vs denied once vs permanently denied.
  - Preference flags (`hasRequested*` / `mark*Requested`).
- **`HomeViewModelTest`**:
  - Combined `alertsState` priority: warning banner suppresses `showBackupReminder`.
  - `showBackupReminder` is `false` when `sessions` is empty, `true` when `sessions.isNotEmpty()` and not snoozed, `false` while snoozed, `true` again after snooze expires.
  - `dismissWarningsForSession()` hides warnings; a newly-broken permission/backup re-opens the warning banner.
  - `autoBackupProblem` surfaces both `PERMISSION_LOST` and `WRITE_FAILED`.
  - `enableAutoBackup` / `disableAutoBackup` / `snoozeBackupReminder` / `refreshAutoBackupStatus` delegate properly.
