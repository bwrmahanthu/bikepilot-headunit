package com.andrerinas.openheadunit.bike.input

import android.app.Application
import android.view.KeyEvent
import com.andrerinas.openheadunit.main.FavoriteTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class BikeJoystickActionTest {

    private fun allActions(): List<BikeJoystickAction> {
        val actions = mutableListOf(
            BikeJoystickAction.Default,
            BikeJoystickAction.DoNothing,
            BikeJoystickAction.ToggleMode,
            BikeJoystickAction.NextTab,
            BikeJoystickAction.PreviousTab,
            BikeJoystickAction.AaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE),
            BikeJoystickAction.AaKey(KeyEvent.KEYCODE_VOLUME_UP),
            BikeJoystickAction.AaKey(KeyEvent.KEYCODE_VOLUME_DOWN),
            BikeJoystickAction.LaunchApp(FavoriteTarget.App("com.example.app")),
            BikeJoystickAction.LaunchApp(FavoriteTarget.Shortcut("com.example.app", "shortcut/id")),
            BikeJoystickAction.ToggleNavigationFit,
            BikeJoystickAction.ReconnectObd,
            BikeJoystickAction.ToggleTheme,
        )
        BikeJoystickTab.values().forEach { actions.add(BikeJoystickAction.OpenTab(it)) }
        return actions
    }

    @Test fun `every joystick action survives encode and decode`() {
        for (action in allActions()) {
            assertEquals(action, BikeJoystickActionCodec.decode(BikeJoystickActionCodec.encode(action)))
        }
    }

    @Test fun `unreadable action falls back to default`() {
        assertEquals(BikeJoystickAction.Default, BikeJoystickActionCodec.decode(null))
        assertEquals(BikeJoystickAction.Default, BikeJoystickActionCodec.decode("garbage"))
        assertEquals(BikeJoystickAction.Default, BikeJoystickActionCodec.decode("tab:missing"))
        assertEquals(BikeJoystickAction.Default, BikeJoystickActionCodec.decode("aa:not-a-number"))
        assertEquals(BikeJoystickAction.Default, BikeJoystickActionCodec.decode("app:"))
    }

    @Test fun `bindings survive JSON encode and decode and skip default-only buttons`() {
        val bindings = sortedMapOf(
            KeyEvent.KEYCODE_MEDIA_NEXT to BikeJoystickBinding(
                short = BikeJoystickAction.OpenTab(BikeJoystickTab.DASHBOARD),
                long = BikeJoystickAction.ToggleTheme,
            ),
            KeyEvent.KEYCODE_VOLUME_UP to BikeJoystickBinding(
                short = BikeJoystickAction.AaKey(KeyEvent.KEYCODE_VOLUME_UP),
                long = BikeJoystickAction.DoNothing,
            ),
            KeyEvent.KEYCODE_BACK to BikeJoystickBinding(),
        )
        val encoded = BikeJoystickBindingsCodec.encode(bindings)
        val decoded = BikeJoystickBindingsCodec.decode(encoded)
        assertEquals(2, decoded.size)
        assertEquals(bindings[KeyEvent.KEYCODE_MEDIA_NEXT], decoded[KeyEvent.KEYCODE_MEDIA_NEXT])
        assertEquals(bindings[KeyEvent.KEYCODE_VOLUME_UP], decoded[KeyEvent.KEYCODE_VOLUME_UP])
        assertTrue(KeyEvent.KEYCODE_BACK !in decoded)
    }

    @Test fun `corrupt bindings JSON decodes to an empty map`() {
        assertTrue(BikeJoystickBindingsCodec.decode(null).isEmpty())
        assertTrue(BikeJoystickBindingsCodec.decode("not json").isEmpty())
        assertTrue(BikeJoystickBindingsCodec.decode("{}").isEmpty())
    }
}
