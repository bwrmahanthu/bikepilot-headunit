package com.andrerinas.openheadunit.main

import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.bike.input.BikeJoystickAction
import com.andrerinas.openheadunit.bike.input.BikeJoystickActionCodec
import com.andrerinas.openheadunit.bike.input.BikeJoystickBinding
import com.andrerinas.openheadunit.bike.input.BikeJoystickDevicePolicy
import com.andrerinas.openheadunit.bike.input.BikeJoystickKeyLabel
import com.andrerinas.openheadunit.input.KeyLearnPolicy
import com.andrerinas.openheadunit.main.settings.SettingHelpDialog
import com.andrerinas.openheadunit.main.settings.SettingItem
import com.andrerinas.openheadunit.main.settings.SettingsAdapter
import com.andrerinas.openheadunit.utils.Settings
import com.andrerinas.openheadunit.utils.ToastUtils
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Settings → Input → Joystick Buttons: per-button short/long press mapping for the external
 * joystick. The bindings live in [Settings.bikeJoystickBindings], separate from the global keymap.
 */
class JoystickButtonsFragment : Fragment(), SettingsActivity.KeyListener {

    private lateinit var settings: Settings
    private lateinit var toolbar: MaterialToolbar
    private lateinit var adapter: SettingsAdapter

    private var learning = false
    private var learnDialog: androidx.appcompat.app.AlertDialog? = null
    private var capturedKeyCode: Int? = null
    private var swallowUpCode: Int? = null
    private var swallowUpUntil: Long = 0L
    private val seenKeys = HashMap<Pair<Int, Int>, Long>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        parentFragmentManager.setFragmentResultListener(REQUEST_KEY, this) { _, result ->
            val tag = result.getString(JoystickActionPickerFragment.RESULT_TAG) ?: return@setFragmentResultListener
            val keyCode = tag.substringBefore(':').toIntOrNull() ?: return@setFragmentResultListener
            val field = tag.substringAfter(':', "")
            val action = BikeJoystickActionCodec.decode(result.getString(JoystickActionPickerFragment.RESULT_ACTION))
            val current = Settings(requireContext()).bikeJoystickBindings[keyCode] ?: BikeJoystickBinding()
            val updated = if (field == "long") current.copy(long = action) else current.copy(short = action)
            val bindings = Settings(requireContext()).bikeJoystickBindings.toMutableMap()
            if (updated.isDefault) bindings.remove(keyCode) else bindings[keyCode] = updated
            Settings(requireContext()).bikeJoystickBindings = bindings
            if (::adapter.isInitialized) render()
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_joystick_buttons, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        settings = Settings(requireContext())
        toolbar = view.findViewById(R.id.toolbar)
        adapter = SettingsAdapter()
        view.findViewById<RecyclerView>(R.id.recycler_view).apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = this@JoystickButtonsFragment.adapter
        }
        setupToolbar()
        render()
    }

    override fun onStart() {
        super.onStart()
        (activity as? SettingsActivity)?.keyListener = this
    }

    override fun onStop() {
        super.onStop()
        (activity as? SettingsActivity)?.let { if (it.keyListener === this) it.keyListener = null }
    }

    override fun onDestroyView() {
        learnDialog?.dismiss()
        learnDialog = null
        learning = false
        super.onDestroyView()
    }

    private fun setupToolbar() {
        toolbar.setNavigationOnClickListener { findNavController().popBackStack() }
        SettingHelpDialog.addToolbarHelp(
            toolbar, toolbar.title, R.string.joystick_buttons_help, "joystick_buttons"
        )

        val resetItem = toolbar.menu.add(0, RESET_ITEM_ID, 1, getString(R.string.reset))
        resetItem.setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
        resetItem.setActionView(R.layout.layout_reset_button)
        resetItem.actionView?.findViewById<MaterialButton>(R.id.reset_button_widget)?.setOnClickListener {
            settings.bikeJoystickBindings = emptyMap()
            render()
            ToastUtils.showToast(
                requireContext(), getString(R.string.joystick_buttons_reset), Toast.LENGTH_SHORT, force = true
            )
        }
    }

    private fun buttonName(keyCode: Int): String {
        val label = BikeJoystickKeyLabel.label(keyCode)
        return if (label.isBlank()) getString(R.string.joystick_buttons_button_name, keyCode.toString()) else label
    }

    private fun actionLabel(action: BikeJoystickAction): String =
        BikeJoystickActionCatalog.label(requireContext(), action)

    private fun render() {
        val bindings = settings.bikeJoystickBindings
        val items = mutableListOf<SettingItem>()
        if (!settings.bikeJoystickEnabled) {
            items += SettingItem.InfoBanner("routing_off", R.string.joystick_buttons_routing_off)
        }
        items += SettingItem.CategoryHeader("buttons", R.string.joystick_buttons_header)
        if (bindings.isEmpty()) {
            items += SettingItem.InfoBanner("empty", R.string.joystick_buttons_empty)
        } else {
            bindings.keys.sorted().forEach { keyCode ->
                val binding = bindings.getValue(keyCode)
                items += SettingItem.SettingEntry(
                    stableId = "joy_$keyCode",
                    nameResId = R.string.joystick_buttons_title,
                    nameOverride = buttonName(keyCode),
                    value = getString(
                        R.string.joystick_buttons_value,
                        actionLabel(binding.short),
                        actionLabel(binding.long)
                    ),
                    onClick = { openEditorDialog(keyCode) }
                )
            }
        }
        items += SettingItem.ActionButton("add", R.string.joystick_buttons_add) { showLearnDialog() }
        adapter.submitList(items)
    }

    private fun showLearnDialog() {
        learning = true
        capturedKeyCode = null
        swallowUpCode = null
        swallowUpUntil = 0L
        seenKeys.clear()
        val dialog = MaterialAlertDialogBuilder(requireContext(), R.style.DarkAlertDialog)
            .setTitle(R.string.joystick_buttons_learn_title)
            .setMessage(R.string.joystick_buttons_learn_message)
            .setNegativeButton(R.string.cancel) { d, _ -> d.dismiss() }
            .setOnDismissListener {
                learning = false
                learnDialog = null
            }
            .create()
        dialog.setOnKeyListener { _, _, event -> onKeyEvent(event) }
        learnDialog = dialog
        dialog.show()
    }

    private fun openEditorDialog(keyCode: Int) {
        val binding = settings.bikeJoystickBindings[keyCode] ?: BikeJoystickBinding()
        val rows = arrayOf(
            getString(R.string.joystick_buttons_short_row, actionLabel(binding.short)),
            getString(R.string.joystick_buttons_long_row, actionLabel(binding.long)),
            getString(R.string.joystick_buttons_remove)
        )
        MaterialAlertDialogBuilder(requireContext(), R.style.DarkAlertDialog)
            .setTitle(buttonName(keyCode))
            .setItems(rows) { _, which ->
                when (which) {
                    0 -> openActionPicker(keyCode, "short", binding.short)
                    1 -> openActionPicker(keyCode, "long", binding.long)
                    2 -> removeBinding(keyCode)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun removeBinding(keyCode: Int) {
        val bindings = settings.bikeJoystickBindings.toMutableMap()
        bindings.remove(keyCode)
        settings.bikeJoystickBindings = bindings
        render()
    }

    private fun openActionPicker(keyCode: Int, field: String, current: BikeJoystickAction) {
        val controller = findNavController()
        if (controller.currentDestination?.id != R.id.joystickButtonsFragment) return
        val title = getString(
            R.string.joystick_buttons_picker_title,
            buttonName(keyCode),
            getString(
                if (field == "long") R.string.joystick_buttons_section_long
                else R.string.joystick_buttons_section_short
            )
        )
        controller.navigate(
            R.id.action_joystickButtonsFragment_to_joystickActionPickerFragment,
            JoystickActionPickerFragment.args(
                requestKey = REQUEST_KEY,
                tag = "$keyCode:$field",
                title = title,
                current = current
            )
        )
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event == null) return false

        val pendingSwallow = swallowUpCode
        if (pendingSwallow != null) {
            val now = SystemClock.elapsedRealtime()
            if (event.keyCode == pendingSwallow &&
                event.action == KeyEvent.ACTION_UP &&
                now <= swallowUpUntil
            ) {
                swallowUpCode = null
                return true
            }
            if (event.action == KeyEvent.ACTION_DOWN || now > swallowUpUntil) {
                swallowUpCode = null
            }
        }

        if (!learning) return false

        val dev = event.device ?: return false
        if (!BikeJoystickDevicePolicy.isJoystickDevice(dev, settings)) return false

        if (!KeyLearnPolicy.feedsLearnScreen(event.action, event.repeatCount)) return true

        val now = SystemClock.elapsedRealtime()
        if (KeyLearnPolicy.isCopy(seenKeys, event.keyCode, event.action, now)) return true
        seenKeys[event.keyCode to event.action] = now

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) capturedKeyCode = event.keyCode
            }
            KeyEvent.ACTION_UP -> {
                val keyCode = capturedKeyCode ?: event.keyCode
                capturedKeyCode = null
                swallowUpCode = keyCode
                swallowUpUntil = SystemClock.elapsedRealtime() + KeyLearnPolicy.COPY_WINDOW_MS
                finishLearning(keyCode, dev)
            }
        }
        return true
    }

    private fun finishLearning(keyCode: Int, dev: android.view.InputDevice) {
        // Bind the device the first time so recognition is stable even if auto-detect changes.
        if (settings.bikeJoystickDeviceKey.isBlank()) {
            settings.bikeJoystickDeviceKey = BikeJoystickDevicePolicy.deviceKey(dev)
            settings.bikeJoystickDeviceName = dev.name ?: "HID Joystick"
        }
        learning = false
        learnDialog?.setOnKeyListener(null)
        learnDialog?.dismiss()
        learnDialog = null
        // Finish on UP so the release never reaches the editor dialog or the next screen.
        view?.post { if (isAdded) openEditorDialog(keyCode) }
    }

    companion object {
        private const val REQUEST_KEY = "joystick_button_action"
        private const val RESET_ITEM_ID = 1005
    }
}
