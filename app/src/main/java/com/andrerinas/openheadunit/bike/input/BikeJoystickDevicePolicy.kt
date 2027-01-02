package com.andrerinas.openheadunit.bike.input

import android.os.Build
import android.view.InputDevice
import com.andrerinas.openheadunit.utils.Settings
import java.util.Locale

/** One definition of which input device counts as the bike joystick, shared by dashboard and Settings. */
object BikeJoystickDevicePolicy {
    fun isExternalInputDevice(dev: InputDevice): Boolean {
        if (dev.isVirtual) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            dev.isExternal
        } else {
            dev.id > 0
        }
    }

    fun deviceKey(dev: InputDevice): String {
        val desc = dev.descriptor
        return if (!desc.isNullOrBlank()) desc else "${dev.vendorId}:${dev.productId}:${dev.name ?: ""}"
    }

    /** Auto-detect an ESP32/HID joystick while excluding keyboards, audio gear, and mice. */
    fun isAutoDetectedJoystick(dev: InputDevice): Boolean {
        if (!isExternalInputDevice(dev)) return false
        val name = dev.name?.lowercase(Locale.US) ?: ""
        val excluded = arrayOf(
            "keyboard", "headset", "headphone", "earbud", "buds", "airpod",
            "speaker", "audio", "mouse", "trackpad", "remote"
        )
        if (excluded.any { name.contains(it) }) return false
        if ((dev.vendorId and 0xFFFF) == 0x303A) return true // Espressif
        val allowed = arrayOf("esp32", "joystick", "bikepilot", "bike pilot", "hid controller")
        if (allowed.any { name.contains(it) }) return true
        val src = dev.sources
        val isGamepad = (src and InputDevice.SOURCE_JOYSTICK) != 0 ||
            (src and InputDevice.SOURCE_GAMEPAD) != 0
        return isGamepad && (src and InputDevice.SOURCE_KEYBOARD) == 0
    }

    fun isJoystickDevice(dev: InputDevice, settings: Settings): Boolean {
        if (!isExternalInputDevice(dev)) return false
        val learnedKey = settings.bikeJoystickDeviceKey
        if (learnedKey.isNotBlank()) {
            if (deviceKey(dev) == learnedKey) return true
            val learnedName = settings.bikeJoystickDeviceName
            return learnedName.isNotBlank() && dev.name == learnedName
        }
        return isAutoDetectedJoystick(dev)
    }

    fun isConnected(settings: Settings): Boolean {
        for (id in InputDevice.getDeviceIds()) {
            val dev = InputDevice.getDevice(id) ?: continue
            if (isJoystickDevice(dev, settings)) return true
        }
        return false
    }
}
