package com.andrerinas.openheadunit.bike.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.TextView
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.bike.obd.Elm327BluetoothSource

/**
 * Obsidian-themed dialog listing paired Bluetooth Classic devices (ELM327 OBD-II adapters).
 * Delegates runtime permission checks to the caller when Android 12+ BLUETOOTH_CONNECT is missing.
 */
object BtDevicePickerDialog {

    fun show(
        context: Context,
        onDeviceSelected: (name: String, address: String) -> Unit
    ) {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = LayoutInflater.from(context).inflate(R.layout.dialog_bike_bt_picker, null)
        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                (context.resources.displayMetrics.widthPixels * 0.62f).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val closeBtn = root.findViewById<TextView>(R.id.btn_bt_dialog_close)
        val emptyView = root.findViewById<TextView>(R.id.tv_bt_dialog_empty)
        val listContainer = root.findViewById<LinearLayout>(R.id.bt_device_list_container)

        closeBtn.setOnClickListener { dialog.dismiss() }

        val hasPermission = Elm327BluetoothSource.hasBluetoothConnectPermission(context)
        val devices = if (hasPermission) {
            Elm327BluetoothSource.getPairedDevices(context)
        } else {
            emptyList()
        }

        if (!hasPermission) {
            emptyView.setText(R.string.bike_bt_permission_denied)
            emptyView.visibility = View.VISIBLE
        } else if (devices.isEmpty()) {
            emptyView.setText(R.string.bike_bt_dialog_empty)
            emptyView.visibility = View.VISIBLE
        } else {
            emptyView.visibility = View.GONE
            val inflater = LayoutInflater.from(context)
            for ((name, address) in devices) {
                val item = inflater.inflate(R.layout.item_bike_bt_device, listContainer, false)
                item.findViewById<TextView>(R.id.tv_bt_device_name).text = name
                item.findViewById<TextView>(R.id.tv_bt_device_mac).text = address
                item.setOnClickListener {
                    dialog.dismiss()
                    onDeviceSelected(name, address)
                }
                listContainer.addView(item)
            }
        }

        dialog.show()
    }
}
