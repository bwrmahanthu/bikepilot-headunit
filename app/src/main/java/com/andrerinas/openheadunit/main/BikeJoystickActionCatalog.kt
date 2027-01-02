package com.andrerinas.openheadunit.main

import android.content.Context
import android.view.KeyEvent
import androidx.annotation.StringRes
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.bike.input.BikeJoystickAction
import com.andrerinas.openheadunit.bike.input.BikeJoystickTab

/** Labels and picker entries for the joystick button actions. */
object BikeJoystickActionCatalog {
    data class Entry(@StringRes val nameResId: Int, val action: BikeJoystickAction)

    fun tabLabelRes(tab: BikeJoystickTab): Int = when (tab) {
        BikeJoystickTab.DASHBOARD -> R.string.joystick_tab_dashboard
        BikeJoystickTab.CLUSTER -> R.string.joystick_tab_cluster
        BikeJoystickTab.NAVIGATION -> R.string.joystick_tab_navigation
        BikeJoystickTab.ADVANCED_CLUSTER -> R.string.joystick_tab_advanced_cluster
        BikeJoystickTab.TELEMETRY -> R.string.joystick_tab_telemetry
        BikeJoystickTab.MEDIA -> R.string.joystick_tab_media
        BikeJoystickTab.DIAGNOSTICS -> R.string.joystick_tab_diagnostics
        BikeJoystickTab.SETTINGS -> R.string.joystick_tab_settings
    }

    val tabActions: List<Entry> = BikeJoystickTab.values().map { tab ->
        Entry(tabLabelRes(tab), BikeJoystickAction.OpenTab(tab))
    }

    val aaActions = listOf(
        Entry(R.string.joystick_action_play_pause, BikeJoystickAction.AaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)),
        Entry(R.string.joystick_action_next_track, BikeJoystickAction.AaKey(KeyEvent.KEYCODE_MEDIA_NEXT)),
        Entry(R.string.joystick_action_previous_track, BikeJoystickAction.AaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)),
        Entry(R.string.joystick_action_volume_up, BikeJoystickAction.AaKey(KeyEvent.KEYCODE_VOLUME_UP)),
        Entry(R.string.joystick_action_volume_down, BikeJoystickAction.AaKey(KeyEvent.KEYCODE_VOLUME_DOWN)),
    )

    val bikeActions = listOf(
        Entry(R.string.joystick_action_toggle_fit, BikeJoystickAction.ToggleNavigationFit),
        Entry(R.string.joystick_action_reconnect_obd, BikeJoystickAction.ReconnectObd),
        Entry(R.string.joystick_action_toggle_theme, BikeJoystickAction.ToggleTheme),
    )

    fun label(context: Context, action: BikeJoystickAction): String = when (action) {
        BikeJoystickAction.Default -> context.getString(R.string.joystick_action_default)
        BikeJoystickAction.DoNothing -> context.getString(R.string.key_do_nothing)
        BikeJoystickAction.ToggleMode -> context.getString(R.string.joystick_action_toggle_mode)
        BikeJoystickAction.NextTab -> context.getString(R.string.joystick_action_next_tab)
        BikeJoystickAction.PreviousTab -> context.getString(R.string.joystick_action_previous_tab)
        is BikeJoystickAction.OpenTab -> context.getString(
            R.string.joystick_action_open_tab,
            context.getString(tabLabelRes(action.tab))
        )
        is BikeJoystickAction.AaKey -> aaActions.firstOrNull { it.action == action }
            ?.let { context.getString(it.nameResId) }
            ?: context.getString(R.string.action_aa_key_code, action.keyCode)
        is BikeJoystickAction.LaunchApp ->
            context.getString(R.string.action_launch_named_app, AppLauncher.label(context, action.target))
        BikeJoystickAction.ToggleNavigationFit -> context.getString(R.string.joystick_action_toggle_fit)
        BikeJoystickAction.ReconnectObd -> context.getString(R.string.joystick_action_reconnect_obd)
        BikeJoystickAction.ToggleTheme -> context.getString(R.string.joystick_action_toggle_theme)
    }
}
