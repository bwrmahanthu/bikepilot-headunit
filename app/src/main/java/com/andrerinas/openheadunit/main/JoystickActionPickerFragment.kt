package com.andrerinas.openheadunit.main

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.os.bundleOf
import androidx.fragment.app.Fragment
import androidx.fragment.app.setFragmentResult
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.bike.input.BikeJoystickAction
import com.andrerinas.openheadunit.bike.input.BikeJoystickActionCodec
import com.andrerinas.openheadunit.main.settings.SettingItem
import com.andrerinas.openheadunit.main.settings.SettingsAdapter
import com.google.android.material.appbar.MaterialToolbar

/** Picks the short/long press action for one joystick button. */
class JoystickActionPickerFragment : Fragment() {

    companion object {
        private const val ARG_REQUEST_KEY = "request_key"
        private const val ARG_TAG = "tag"
        private const val ARG_TITLE = "title"
        private const val ARG_CURRENT = "current"

        const val RESULT_ACTION = "action"
        const val RESULT_TAG = "tag"

        private const val APP_PICK_KEY = "joystick_action_picker_app"

        fun args(
            requestKey: String,
            tag: String,
            title: String,
            current: BikeJoystickAction,
        ) = bundleOf(
            ARG_REQUEST_KEY to requestKey,
            ARG_TAG to tag,
            ARG_TITLE to title,
            ARG_CURRENT to BikeJoystickActionCodec.encode(current),
        )
    }

    private lateinit var adapter: SettingsAdapter
    private var pendingClose = false

    private val current: BikeJoystickAction
        get() = BikeJoystickActionCodec.decode(requireArguments().getString(ARG_CURRENT))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        parentFragmentManager.setFragmentResultListener(APP_PICK_KEY, this) { _, result ->
            val target = AppDrawerFragment.pickedTarget(result) ?: return@setFragmentResultListener
            deliver(BikeJoystickAction.LaunchApp(target), closeNow = false)
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_action_picker, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.findViewById<MaterialToolbar>(R.id.toolbar).apply {
            title = requireArguments().getString(ARG_TITLE) ?: getString(R.string.joystick_buttons_title)
            subtitle = getString(R.string.action_picker_title)
            setNavigationOnClickListener { findNavController().popBackStack() }
        }
        adapter = SettingsAdapter()
        view.findViewById<RecyclerView>(R.id.recycler_view).apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = this@JoystickActionPickerFragment.adapter
        }
        adapter.submitList(buildItems())
    }

    override fun onResume() {
        super.onResume()
        if (pendingClose) {
            pendingClose = false
            view?.post { if (isAdded) findNavController().popBackStack() }
        }
    }

    private fun buildItems(): List<SettingItem> {
        val selected = current
        val items = mutableListOf<SettingItem>()

        items += SettingItem.CategoryHeader("basic", R.string.joystick_action_section_basic)
        items += row(getString(R.string.joystick_action_default), BikeJoystickAction.Default, selected)
        items += row(getString(R.string.key_do_nothing), BikeJoystickAction.DoNothing, selected)
        items += row(getString(R.string.joystick_action_toggle_mode), BikeJoystickAction.ToggleMode, selected)
        items += row(getString(R.string.joystick_action_next_tab), BikeJoystickAction.NextTab, selected)
        items += row(getString(R.string.joystick_action_previous_tab), BikeJoystickAction.PreviousTab, selected)

        items += SettingItem.CategoryHeader("tabs", R.string.joystick_action_section_tabs)
        BikeJoystickActionCatalog.tabActions.forEach { entry ->
            items += row(getString(entry.nameResId), entry.action, selected)
        }

        items += SettingItem.CategoryHeader("aa", R.string.joystick_action_section_aa)
        BikeJoystickActionCatalog.aaActions.forEach { entry ->
            items += row(getString(entry.nameResId), entry.action, selected)
        }
        if (selected is BikeJoystickAction.AaKey &&
            BikeJoystickActionCatalog.aaActions.none { it.action == selected }
        ) {
            items += row(BikeJoystickActionCatalog.label(requireContext(), selected), selected, selected)
        }

        items += SettingItem.CategoryHeader("bike", R.string.joystick_action_section_bike)
        BikeJoystickActionCatalog.bikeActions.forEach { entry ->
            items += row(getString(entry.nameResId), entry.action, selected)
        }

        items += SettingItem.CategoryHeader("apps", R.string.joystick_action_section_apps)
        if (selected is BikeJoystickAction.LaunchApp) {
            items += row(BikeJoystickActionCatalog.label(requireContext(), selected), selected, selected)
        }
        items += SettingItem.SettingEntry(
            stableId = "app_pick",
            nameResId = R.string.joystick_action_launch_app,
            value = "",
            onClick = { openAppDrawer() }
        )
        return items
    }

    private fun row(name: String, action: BikeJoystickAction, selected: BikeJoystickAction): SettingItem.SettingEntry {
        val id = if (action is BikeJoystickAction.AaKey) {
            "aa_${action.keyCode}"
        } else {
            BikeJoystickActionCodec.encode(action)
        }
        return SettingItem.SettingEntry(
            stableId = if (action == selected && action is BikeJoystickAction.LaunchApp) "app_current" else id,
            nameResId = R.string.action_picker_title,
            nameOverride = name,
            value = if (action == selected) getString(R.string.action_selected) else "",
            onClick = { deliver(action, closeNow = true) }
        )
    }

    private fun openAppDrawer() {
        val controller = findNavController()
        if (controller.currentDestination?.id == R.id.joystickActionPickerFragment) {
            controller.navigate(
                R.id.action_joystickActionPickerFragment_to_appDrawerFragment,
                AppDrawerFragment.pickActionArgs(APP_PICK_KEY)
            )
        }
    }

    private fun deliver(action: BikeJoystickAction, closeNow: Boolean) {
        val args = requireArguments()
        setFragmentResult(
            args.getString(ARG_REQUEST_KEY)!!,
            bundleOf(
                RESULT_ACTION to BikeJoystickActionCodec.encode(action),
                RESULT_TAG to args.getString(ARG_TAG)
            )
        )
        if (closeNow) findNavController().popBackStack() else pendingClose = true
    }
}
