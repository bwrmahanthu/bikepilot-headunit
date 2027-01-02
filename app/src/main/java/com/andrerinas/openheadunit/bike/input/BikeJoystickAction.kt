package com.andrerinas.openheadunit.bike.input

import android.view.KeyEvent
import com.andrerinas.openheadunit.main.FavoriteAppsPolicy
import com.andrerinas.openheadunit.main.FavoriteTarget
import org.json.JSONArray
import org.json.JSONObject

/** The dashboard tabs a custom joystick button can open. */
enum class BikeJoystickTab(val id: String) {
    DASHBOARD("dashboard"),
    CLUSTER("cluster"),
    NAVIGATION("navigation"),
    ADVANCED_CLUSTER("adv_cluster"),
    TELEMETRY("telemetry"),
    MEDIA("media"),
    DIAGNOSTICS("diagnostics"),
    SETTINGS("settings");

    companion object {
        fun fromId(id: String): BikeJoystickTab? = values().firstOrNull { it.id == id }
    }
}

/** What a custom joystick button does. [Default] falls back to the built-in joystick behaviour. */
sealed class BikeJoystickAction {
    object Default : BikeJoystickAction()
    object DoNothing : BikeJoystickAction()
    object ToggleMode : BikeJoystickAction()
    object NextTab : BikeJoystickAction()
    object PreviousTab : BikeJoystickAction()
    data class OpenTab(val tab: BikeJoystickTab) : BikeJoystickAction()
    data class AaKey(val keyCode: Int) : BikeJoystickAction()
    data class LaunchApp(val target: FavoriteTarget) : BikeJoystickAction()
    object ToggleNavigationFit : BikeJoystickAction()
    object ReconnectObd : BikeJoystickAction()
    object ToggleTheme : BikeJoystickAction()
}

/** One custom button: the short press (tap) and the 2-second long press. */
data class BikeJoystickBinding(
    val short: BikeJoystickAction = BikeJoystickAction.Default,
    val long: BikeJoystickAction = BikeJoystickAction.Default,
) {
    val isDefault: Boolean
        get() = short == BikeJoystickAction.Default && long == BikeJoystickAction.Default
}

/**
 * Stores a [BikeJoystickAction] as one string. Unreadable values decode to [BikeJoystickAction.Default]
 * so a corrupt preference never triggers something unexpected.
 */
object BikeJoystickActionCodec {
    private const val DEFAULT = "default"
    private const val NONE = "none"
    private const val TOGGLE_MODE = "mode"
    private const val NEXT_TAB = "next_tab"
    private const val PREVIOUS_TAB = "previous_tab"
    private const val TAB = "tab:"
    private const val AA = "aa:"
    private const val APP = "app:"
    private const val FIT = "fit"
    private const val OBD = "obd"
    private const val THEME = "theme"

    fun encode(action: BikeJoystickAction): String = when (action) {
        BikeJoystickAction.Default -> DEFAULT
        BikeJoystickAction.DoNothing -> NONE
        BikeJoystickAction.ToggleMode -> TOGGLE_MODE
        BikeJoystickAction.NextTab -> NEXT_TAB
        BikeJoystickAction.PreviousTab -> PREVIOUS_TAB
        is BikeJoystickAction.OpenTab -> TAB + action.tab.id
        is BikeJoystickAction.AaKey -> AA + action.keyCode
        is BikeJoystickAction.LaunchApp ->
            if (action.target == FavoriteTarget.Empty) DEFAULT
            else APP + FavoriteAppsPolicy.encode(listOf(action.target))
        BikeJoystickAction.ToggleNavigationFit -> FIT
        BikeJoystickAction.ReconnectObd -> OBD
        BikeJoystickAction.ToggleTheme -> THEME
    }

    fun decode(stored: String?): BikeJoystickAction {
        if (stored == null) return BikeJoystickAction.Default
        return when {
            stored == DEFAULT -> BikeJoystickAction.Default
            stored == NONE -> BikeJoystickAction.DoNothing
            stored == TOGGLE_MODE -> BikeJoystickAction.ToggleMode
            stored == NEXT_TAB -> BikeJoystickAction.NextTab
            stored == PREVIOUS_TAB -> BikeJoystickAction.PreviousTab
            stored.startsWith(TAB) ->
                BikeJoystickTab.fromId(stored.removePrefix(TAB))
                    ?.let { BikeJoystickAction.OpenTab(it) } ?: BikeJoystickAction.Default
            stored.startsWith(AA) ->
                stored.removePrefix(AA).toIntOrNull()
                    ?.let { BikeJoystickAction.AaKey(it) } ?: BikeJoystickAction.Default
            stored.startsWith(APP) -> {
                val target = FavoriteAppsPolicy.decode(stored.removePrefix(APP)).first()
                if (target == FavoriteTarget.Empty) BikeJoystickAction.Default
                else BikeJoystickAction.LaunchApp(target)
            }
            stored == FIT -> BikeJoystickAction.ToggleNavigationFit
            stored == OBD -> BikeJoystickAction.ReconnectObd
            stored == THEME -> BikeJoystickAction.ToggleTheme
            else -> BikeJoystickAction.Default
        }
    }
}

/** Stores the whole button map as a JSON array, sorted by key code for stable backups. */
object BikeJoystickBindingsCodec {
    private const val KEY = "key"
    private const val SHORT = "short"
    private const val LONG = "long"

    fun encode(bindings: Map<Int, BikeJoystickBinding>): String {
        val array = JSONArray()
        bindings.keys.sorted().forEach { key ->
            val binding = bindings.getValue(key)
            if (binding.isDefault) return@forEach
            array.put(
                JSONObject()
                    .put(KEY, key)
                    .put(SHORT, BikeJoystickActionCodec.encode(binding.short))
                    .put(LONG, BikeJoystickActionCodec.encode(binding.long))
            )
        }
        return array.toString()
    }

    fun decode(stored: String?): Map<Int, BikeJoystickBinding> {
        if (stored.isNullOrBlank()) return emptyMap()
        return try {
            val array = JSONArray(stored)
            val bindings = linkedMapOf<Int, BikeJoystickBinding>()
            for (index in 0 until array.length()) {
                val entry = array.optJSONObject(index) ?: continue
                if (!entry.has(KEY)) continue
                val key = entry.optInt(KEY, Int.MIN_VALUE)
                if (key == Int.MIN_VALUE) continue
                val binding = BikeJoystickBinding(
                    short = BikeJoystickActionCodec.decode(entry.optString(SHORT, "default")),
                    long = BikeJoystickActionCodec.decode(entry.optString(LONG, "default")),
                )
                if (!binding.isDefault) bindings[key] = binding
            }
            bindings
        } catch (_: Exception) {
            emptyMap()
        }
    }
}

/** A readable name for a learned button key code. */
object BikeJoystickKeyLabel {
    fun label(keyCode: Int): String = try {
        KeyEvent.keyCodeToString(keyCode).removePrefix("KEYCODE_").replace('_', ' ')
    } catch (_: Exception) {
        "KEY $keyCode"
    }
}
