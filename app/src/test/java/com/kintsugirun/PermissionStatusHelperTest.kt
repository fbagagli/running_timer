package com.kintsugirun

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import org.junit.Before
import org.junit.Test

class PermissionStatusHelperTest {

    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var editor: SharedPreferences.Editor
    private val storage = mutableMapOf<String, Boolean>()

    @Before
    fun setUp() {
        storage.clear()
        context = mockk(relaxed = true)
        prefs = mockk(relaxed = true)
        editor = mockk(relaxed = true)

        every { context.getSharedPreferences(PermissionStatusHelper.PREFS_NAME, Context.MODE_PRIVATE) } returns prefs
        every { prefs.getBoolean(any(), any()) } answers {
            storage[firstArg()] ?: secondArg()
        }
        every { prefs.edit() } returns editor
        every { editor.putBoolean(any(), any()) } answers {
            storage[firstArg()] = secondArg()
            editor
        }
        every { editor.apply() } returns Unit
    }

    @Test
    fun `decideNotificationAction returns OPEN_SETTINGS below API 33 regardless of flags`() {
        assertThat(
            PermissionStatusHelper.decideNotificationAction(
                sdkInt = Build.VERSION_CODES.S_V2,
                hasRequestedBefore = false,
                shouldShowRationale = false
            )
        ).isEqualTo(PermissionAction.OPEN_SETTINGS)

        assertThat(
            PermissionStatusHelper.decideNotificationAction(
                sdkInt = Build.VERSION_CODES.S_V2,
                hasRequestedBefore = true,
                shouldShowRationale = true
            )
        ).isEqualTo(PermissionAction.OPEN_SETTINGS)
    }

    @Test
    fun `decideNotificationAction on API 33 handles first request, rationale, and permanently denied`() {
        assertThat(
            PermissionStatusHelper.decideNotificationAction(
                sdkInt = Build.VERSION_CODES.TIRAMISU,
                hasRequestedBefore = false,
                shouldShowRationale = false
            )
        ).isEqualTo(PermissionAction.REQUEST_RUNTIME)

        assertThat(
            PermissionStatusHelper.decideNotificationAction(
                sdkInt = Build.VERSION_CODES.TIRAMISU,
                hasRequestedBefore = true,
                shouldShowRationale = true
            )
        ).isEqualTo(PermissionAction.REQUEST_RUNTIME)

        assertThat(
            PermissionStatusHelper.decideNotificationAction(
                sdkInt = Build.VERSION_CODES.TIRAMISU,
                hasRequestedBefore = true,
                shouldShowRationale = false
            )
        ).isEqualTo(PermissionAction.OPEN_SETTINGS)
    }

    @Test
    fun `decideLocationAction handles first request, rationale, and permanently denied`() {
        assertThat(
            PermissionStatusHelper.decideLocationAction(
                hasRequestedBefore = false,
                shouldShowRationale = false
            )
        ).isEqualTo(PermissionAction.REQUEST_RUNTIME)

        assertThat(
            PermissionStatusHelper.decideLocationAction(
                hasRequestedBefore = true,
                shouldShowRationale = true
            )
        ).isEqualTo(PermissionAction.REQUEST_RUNTIME)

        assertThat(
            PermissionStatusHelper.decideLocationAction(
                hasRequestedBefore = true,
                shouldShowRationale = false
            )
        ).isEqualTo(PermissionAction.OPEN_SETTINGS)
    }

    @Test
    fun `notification requested flag reads and writes expected prefs key`() {
        assertThat(PermissionStatusHelper.hasRequestedNotifications(context, prefs)).isFalse()

        PermissionStatusHelper.markNotificationsRequested(context, prefs)

        assertThat(storage[PermissionStatusHelper.KEY_REQUESTED_NOTIFICATIONS]).isTrue()
        assertThat(PermissionStatusHelper.hasRequestedNotifications(context, prefs)).isTrue()
    }

    @Test
    fun `location requested flag reads and writes expected prefs key`() {
        assertThat(PermissionStatusHelper.hasRequestedLocation(context, prefs)).isFalse()

        PermissionStatusHelper.markLocationRequested(context, prefs)

        assertThat(storage[PermissionStatusHelper.KEY_REQUESTED_LOCATION]).isTrue()
        assertThat(PermissionStatusHelper.hasRequestedLocation(context, prefs)).isTrue()
    }
}
