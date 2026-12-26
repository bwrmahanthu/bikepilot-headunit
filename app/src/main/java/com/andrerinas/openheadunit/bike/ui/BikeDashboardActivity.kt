package com.andrerinas.openheadunit.bike.ui

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.app.SurfaceActivity
import com.andrerinas.openheadunit.bike.aa.AaConnectionState
import com.andrerinas.openheadunit.bike.aa.AaHostState
import com.andrerinas.openheadunit.bike.aa.EmbeddedProjectionController
import com.andrerinas.openheadunit.bike.model.BikeCalculations
import com.andrerinas.openheadunit.bike.model.BikeTelemetry
import com.andrerinas.openheadunit.bike.model.DtcCode
import com.andrerinas.openheadunit.bike.model.DtcSeverity
import com.andrerinas.openheadunit.bike.model.FuelUnit
import com.andrerinas.openheadunit.bike.model.ObdConnectionState
import com.andrerinas.openheadunit.bike.model.RawPidEntry
import com.andrerinas.openheadunit.bike.model.SpeedUnit
import com.andrerinas.openheadunit.bike.model.TempUnit
import com.andrerinas.openheadunit.bike.model.VehicleProfile
import com.andrerinas.openheadunit.bike.model.VehicleType
import com.andrerinas.openheadunit.bike.obd.BikeTelemetryRepository
import com.andrerinas.openheadunit.bike.obd.Elm327BluetoothSource
import com.andrerinas.openheadunit.main.SettingsActivity
import com.andrerinas.openheadunit.utils.Settings
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Primary BikePilot Headunit cockpit activity.
 *
 * Extends [SurfaceActivity] (NOT BaseActivity) so night-mode or theme updates never call
 * `recreate()` and tear down the embedded Android Auto video surface mid-ride.
 */
class BikeDashboardActivity : SurfaceActivity() {

    private enum class Tab {
        DASHBOARD,
        CLUSTER,
        NAVIGATION,
        TELEMETRY,
        MEDIA,
        DIAGNOSTICS,
        SETTINGS
    }

    private lateinit var settings: Settings
    private lateinit var telemetryRepo: BikeTelemetryRepository
    private lateinit var projectionController: EmbeddedProjectionController

    private var activeTab: Tab = Tab.DASHBOARD
    private var navigationFitMode: Settings.VideoFitMode = Settings.VideoFitMode.CONTAIN
    private var currentProfile: VehicleProfile = VehicleProfile()
    private var latestTelemetry: BikeTelemetry = BikeTelemetry()
    private var latestAaState: AaHostState = AaHostState()

    // Top bar
    private lateinit var bikeTopBar: View
    private lateinit var bikeTopBarDivider: View
    private lateinit var tvTopClock: TextView
    private lateinit var tvTopVehicle: TextView
    private lateinit var dotObdStatus: View
    private lateinit var tvObdStatusPill: TextView
    private lateinit var dotAaStatus: View
    private lateinit var tvAaStatusPill: TextView
    private lateinit var tvTopBattery: TextView

    // Content & persistent AA host
    private lateinit var bikeContentArea: FrameLayout
    private lateinit var aaHostContainer: FrameLayout
    private lateinit var aaProjectionMount: FrameLayout
    private lateinit var aaIdleOverlay: View
    private lateinit var tvAaIdleTitle: TextView
    private lateinit var tvAaIdleSubtitle: TextView
    private lateinit var aaActionExtraRow: View
    private lateinit var btnAaStop: View
    private lateinit var btnAaOpenWifiSettings: View
    private lateinit var btnAaOpenAppSettings: View
    private lateinit var aaNavChipsRow: View
    private lateinit var chipBackToSplit: View
    private lateinit var chipAaFitMode: TextView
    private lateinit var aaBorderOverlay: View
    private var localAaErrorMessage: String? = null

    // Tab root views
    private lateinit var viewTabDashboard: View
    private lateinit var viewTabCluster: View
    private lateinit var viewTabTelemetry: View
    private lateinit var viewTabMedia: View
    private lateinit var viewTabDiagnostics: View
    private lateinit var viewTabSettings: View

    // Cluster views
    private lateinit var clusterRpmBar: CurvedRpmBarView
    private lateinit var tvClusterSpeed: TextView
    private lateinit var tvClusterSpeedUnit: TextView
    private lateinit var tvClusterOdometer: TextView
    private lateinit var tvClusterTrip1: TextView
    private lateinit var tvClusterTrip2: TextView
    private lateinit var tvClusterBattery: TextView
    private lateinit var tvClusterTemp: TextView
    private lateinit var tvClusterAvgFuel: TextView

    // Bottom nav items
    private data class NavTabViews(
        val tab: Tab,
        val container: FrameLayout,
        val indicator: View,
        val icon: ImageView,
        val label: TextView
    )
    private lateinit var navTabs: List<NavTabViews>

    // Dashboard views
    private lateinit var rpmGaugeView: RpmGaugeView
    private lateinit var tvGearValue: TextView
    private lateinit var gearStripContainer: LinearLayout
    private lateinit var tvSpeedValue: TextView
    private lateinit var tvSpeedUnit: TextView
    private lateinit var tvSpeedSubline: TextView
    private lateinit var tvTempValue: TextView
    private lateinit var barEngineTemp: GradientBarView
    private lateinit var tvFuelValue: TextView
    private lateinit var barAvgFuel: GradientBarView
    private lateinit var tvRangeValue: TextView
    private var lastGearStripSignature: String = ""
    private val gearStripLabels = ArrayList<Pair<String, View>>() // label -> underline view
    private val gearStripTexts = ArrayList<TextView>()

    // Telemetry views
    private lateinit var chartRpm: TelemetrySparklineView
    private lateinit var chartSpeed: TelemetrySparklineView
    private lateinit var chartTemp: TelemetrySparklineView
    private lateinit var chartThrottle: TelemetrySparklineView
    private lateinit var tvStatMaxRpm: TextView
    private lateinit var tvStatMaxSpeed: TextView
    private lateinit var tvStatPeakTemp: TextView
    private lateinit var tvStatTrip: TextView
    private lateinit var tvStatVoltage: TextView
    private lateinit var tvStatLoad: TextView
    private lateinit var tvStatIntake: TextView
    private lateinit var tvStatTime: TextView

    // Media views
    private lateinit var tvMediaState: TextView
    private lateinit var tvMediaTitle: TextView
    private lateinit var tvMediaArtist: TextView
    private lateinit var tvMediaAlbum: TextView
    private lateinit var ivMediaPlayPause: ImageView
    private lateinit var tvVolMediaPct: TextView
    private lateinit var tvVolNavPct: TextView
    private lateinit var tvVolSystemPct: TextView

    // Diagnostics views
    private lateinit var ivDiagMilIcon: ImageView
    private lateinit var tvDiagMilStatus: TextView
    private lateinit var switchDemoFault: SwitchCompat
    private lateinit var dtcListContainer: LinearLayout
    private lateinit var tvDtcEmpty: TextView
    private lateinit var pidListContainer: LinearLayout
    private var lastDtcSignature: String = ""
    private val pidRowViews = LinkedHashMap<String, View>()

    // Settings views
    private lateinit var tvSettingsObdDevice: TextView
    private lateinit var tvSettingsObdStatus: TextView
    private lateinit var switchSettingsDemoMode: SwitchCompat
    private lateinit var switchSettingsAutoConnect: SwitchCompat
    private lateinit var spinnerObdProtocol: Spinner
    private lateinit var etProfileName: EditText
    private lateinit var spinnerVehicleType: Spinner
    private lateinit var etProfileGears: EditText
    private lateinit var switchProfilePrnd: SwitchCompat
    private lateinit var etProfileTopRpm: EditText
    private lateinit var etProfileAmberRpm: EditText
    private lateinit var etProfileRedlineRpm: EditText
    private lateinit var etProfileTankL: EditText
    private lateinit var etProfileBaseFuel: EditText
    private lateinit var etProfileCoolantWarn: EditText
    private lateinit var spinnerSpeedUnit: Spinner
    private lateinit var spinnerTempUnit: Spinner
    private lateinit var spinnerFuelUnit: Spinner

    private var suppressSwitchCallbacks: Boolean = false
    private var protocolSpinnerInitialized: Boolean = false
    private var pendingBtPickerAction: (() -> Unit)? = null

    private val clockHandler = Handler(Looper.getMainLooper())
    private val clockFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val clockRunnable = object : Runnable {
        override fun run() {
            updateClockText()
            clockHandler.postDelayed(this, 15_000L)
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            if (level >= 0) {
                val pct = (level * 100) / scale
                tvTopBattery.text = "$pct%"
            }
        }
    }

    private val btPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val pending = pendingBtPickerAction
        pendingBtPickerAction = null
        val granted = results.values.all { it }
        if (granted) {
            pending?.invoke()
        } else {
            Toast.makeText(this, R.string.bike_bt_permission_denied, Toast.LENGTH_SHORT).show()
        }
    }

    private val wirelessPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        val locationGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        if (locationGranted && hasAllPermissions(requiredWirelessPermissions())) {
            localAaErrorMessage = null
            projectionController.startWireless()
        } else {
            localAaErrorMessage = getString(R.string.bike_aa_location_permission_denied)
            renderAaState(latestAaState)
            Toast.makeText(this, R.string.bike_aa_location_permission_denied, Toast.LENGTH_LONG).show()
        }
    }

    private val obdProtocolOptions = listOf(
        "0" to "Auto Detect",
        "1" to "SAE J1850 PWM",
        "2" to "SAE J1850 VPW",
        "3" to "ISO 9141-2",
        "4" to "ISO 14230-4 (5 baud)",
        "5" to "ISO 14230-4 (Fast)",
        "6" to "ISO 15765-4 CAN 11/500",
        "7" to "ISO 15765-4 CAN 29/500",
        "8" to "ISO 15765-4 CAN 11/250",
        "9" to "ISO 15765-4 CAN 29/250"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_bike_dashboard)
        applyImmersiveFullscreen()

        val component = App.provide(this)
        settings = component.settings
        telemetryRepo = component.bikeTelemetryRepository
        currentProfile = telemetryRepo.profile.value

        bindViews()
        setupBottomNav()
        setupAaController()
        setupDashboardViews()
        setupClusterViews()
        setupTelemetryViews()
        setupMediaViews()
        setupDiagnosticsViews()
        setupSettingsViews()

        populateProfileEditor(currentProfile)
        refreshObdDeviceSummary()
        applyTab(Tab.DASHBOARD)

        // Update AA container slot geometry once the content area has its real measured size
        bikeContentArea.addOnLayoutChangeListener { _, left, top, right, bottom, oldL, oldT, oldR, oldB ->
            val w = right - left
            val h = bottom - top
            if (w != oldR - oldL || h != oldB - oldT) {
                if (activeTab == Tab.DASHBOARD || activeTab == Tab.NAVIGATION) {
                    updateAaContainerLayout(activeTab)
                }
            }
        }

        registerBatteryReceiver()
        observeStateFlows()

        telemetryRepo.start()
        AapService.embeddedProjectionHostActive = true
    }

    override fun onStart() {
        super.onStart()
        AapService.embeddedProjectionHostActive = true
        projectionController.onStart()
        clockHandler.removeCallbacks(clockRunnable)
        clockHandler.post(clockRunnable)
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveFullscreen()
        AapService.embeddedProjectionHostActive = true
        projectionController.onResume()
        refreshObdDeviceSummary()
    }

    override fun onStop() {
        clockHandler.removeCallbacks(clockRunnable)
        projectionController.onStop()
        super.onStop()
    }

    override fun onDestroy() {
        clockHandler.removeCallbacks(clockRunnable)
        try {
            unregisterReceiver(batteryReceiver)
        } catch (_: Throwable) {
        }
        projectionController.onDestroy()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveFullscreen()
        }
    }

    @Suppress("DEPRECATION")
    private fun applyImmersiveFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            var flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_FULLSCREEN
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.ICE_CREAM_SANDWICH) {
                flags = flags or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                flags = flags or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            }
            window.decorView.systemUiVisibility = flags
        }
    }

    private fun bindViews() {
        bikeTopBar = findViewById(R.id.bike_top_bar)
        bikeTopBarDivider = findViewById(R.id.bike_top_bar_divider)
        tvTopClock = findViewById(R.id.tv_top_clock)
        tvTopVehicle = findViewById(R.id.tv_top_vehicle)
        dotObdStatus = findViewById(R.id.dot_obd_status)
        tvObdStatusPill = findViewById(R.id.tv_obd_status_pill)
        dotAaStatus = findViewById(R.id.dot_aa_status)
        tvAaStatusPill = findViewById(R.id.tv_aa_status_pill)
        tvTopBattery = findViewById(R.id.tv_top_battery)

        bikeContentArea = findViewById(R.id.bike_content_area)
        aaHostContainer = findViewById(R.id.aa_host_container)
        aaProjectionMount = findViewById(R.id.aa_projection_mount)
        aaIdleOverlay = findViewById(R.id.aa_idle_overlay)
        tvAaIdleTitle = findViewById(R.id.tv_aa_idle_title)
        tvAaIdleSubtitle = findViewById(R.id.tv_aa_idle_subtitle)
        aaActionExtraRow = findViewById(R.id.aa_action_extra_row)
        btnAaStop = findViewById(R.id.btn_aa_stop)
        btnAaOpenWifiSettings = findViewById(R.id.btn_aa_open_wifi_settings)
        btnAaOpenAppSettings = findViewById(R.id.btn_aa_open_app_settings)
        aaNavChipsRow = findViewById(R.id.aa_nav_chips_row)
        chipBackToSplit = findViewById(R.id.chip_back_to_split)
        chipAaFitMode = findViewById(R.id.chip_aa_fit_mode)
        aaBorderOverlay = findViewById(R.id.aa_border_overlay)

        viewTabDashboard = findViewById(R.id.view_tab_dashboard)
        viewTabCluster = findViewById(R.id.view_tab_cluster)
        viewTabTelemetry = findViewById(R.id.view_tab_telemetry)
        viewTabMedia = findViewById(R.id.view_tab_media)
        viewTabDiagnostics = findViewById(R.id.view_tab_diagnostics)
        viewTabSettings = findViewById(R.id.view_tab_settings)

        // Cluster
        clusterRpmBar = findViewById(R.id.cluster_rpm_bar)
        tvClusterSpeed = findViewById(R.id.tv_cluster_speed)
        tvClusterSpeedUnit = findViewById(R.id.tv_cluster_speed_unit)
        tvClusterOdometer = findViewById(R.id.tv_cluster_odometer)
        tvClusterTrip1 = findViewById(R.id.tv_cluster_trip1)
        tvClusterTrip2 = findViewById(R.id.tv_cluster_trip2)
        tvClusterBattery = findViewById(R.id.tv_cluster_battery)
        tvClusterTemp = findViewById(R.id.tv_cluster_temp)
        tvClusterAvgFuel = findViewById(R.id.tv_cluster_avg_fuel)

        findViewById<View>(R.id.pill_obd_status).setOnClickListener { applyTab(Tab.DIAGNOSTICS) }
        findViewById<View>(R.id.pill_aa_status).setOnClickListener { applyTab(Tab.NAVIGATION) }
        chipBackToSplit.setOnClickListener { applyTab(Tab.DASHBOARD) }
        chipAaFitMode.setOnClickListener {
            val newMode = projectionController.toggleFitMode()
            navigationFitMode = newMode
            updateFitModeChip(newMode)
        }

        // Dashboard
        rpmGaugeView = findViewById(R.id.rpm_gauge_view)
        tvGearValue = findViewById(R.id.tv_gear_value)
        gearStripContainer = findViewById(R.id.gear_strip_container)
        tvSpeedValue = findViewById(R.id.tv_speed_value)
        tvSpeedUnit = findViewById(R.id.tv_speed_unit)
        tvSpeedSubline = findViewById(R.id.tv_speed_subline)
        tvTempValue = findViewById(R.id.tv_temp_value)
        barEngineTemp = findViewById(R.id.bar_engine_temp)
        tvFuelValue = findViewById(R.id.tv_fuel_value)
        barAvgFuel = findViewById(R.id.bar_avg_fuel)
        tvRangeValue = findViewById(R.id.tv_range_value)

        // Telemetry
        chartRpm = findViewById(R.id.chart_rpm)
        chartSpeed = findViewById(R.id.chart_speed)
        chartTemp = findViewById(R.id.chart_temp)
        chartThrottle = findViewById(R.id.chart_throttle)
        tvStatMaxRpm = findViewById(R.id.tv_stat_max_rpm)
        tvStatMaxSpeed = findViewById(R.id.tv_stat_max_speed)
        tvStatPeakTemp = findViewById(R.id.tv_stat_peak_temp)
        tvStatTrip = findViewById(R.id.tv_stat_trip)
        tvStatVoltage = findViewById(R.id.tv_stat_voltage)
        tvStatLoad = findViewById(R.id.tv_stat_load)
        tvStatIntake = findViewById(R.id.tv_stat_intake)
        tvStatTime = findViewById(R.id.tv_stat_time)

        // Media
        tvMediaState = findViewById(R.id.tv_media_state)
        tvMediaTitle = findViewById(R.id.tv_media_title)
        tvMediaArtist = findViewById(R.id.tv_media_artist)
        tvMediaAlbum = findViewById(R.id.tv_media_album)
        ivMediaPlayPause = findViewById(R.id.iv_media_play_pause)
        tvVolMediaPct = findViewById(R.id.tv_vol_media_pct)
        tvVolNavPct = findViewById(R.id.tv_vol_nav_pct)
        tvVolSystemPct = findViewById(R.id.tv_vol_system_pct)

        // Diagnostics
        ivDiagMilIcon = findViewById(R.id.iv_diag_mil_icon)
        tvDiagMilStatus = findViewById(R.id.tv_diag_mil_status)
        switchDemoFault = findViewById(R.id.switch_demo_fault)
        dtcListContainer = findViewById(R.id.dtc_list_container)
        tvDtcEmpty = findViewById(R.id.tv_dtc_empty)
        pidListContainer = findViewById(R.id.pid_list_container)

        // Settings
        tvSettingsObdDevice = findViewById(R.id.tv_settings_obd_device)
        tvSettingsObdStatus = findViewById(R.id.tv_settings_obd_status)
        switchSettingsDemoMode = findViewById(R.id.switch_settings_demo_mode)
        switchSettingsAutoConnect = findViewById(R.id.switch_settings_auto_connect)
        spinnerObdProtocol = findViewById(R.id.spinner_obd_protocol)
        etProfileName = findViewById(R.id.et_profile_name)
        spinnerVehicleType = findViewById(R.id.spinner_vehicle_type)
        etProfileGears = findViewById(R.id.et_profile_gears)
        switchProfilePrnd = findViewById(R.id.switch_profile_prnd)
        etProfileTopRpm = findViewById(R.id.et_profile_top_rpm)
        etProfileAmberRpm = findViewById(R.id.et_profile_amber_rpm)
        etProfileRedlineRpm = findViewById(R.id.et_profile_redline_rpm)
        etProfileTankL = findViewById(R.id.et_profile_tank_l)
        etProfileBaseFuel = findViewById(R.id.et_profile_base_fuel)
        etProfileCoolantWarn = findViewById(R.id.et_profile_coolant_warn)
        spinnerSpeedUnit = findViewById(R.id.spinner_speed_unit)
        spinnerTempUnit = findViewById(R.id.spinner_temp_unit)
        spinnerFuelUnit = findViewById(R.id.spinner_fuel_unit)
    }

    private fun setupBottomNav() {
        navTabs = listOf(
            NavTabViews(
                Tab.DASHBOARD,
                findViewById(R.id.tab_dashboard),
                findViewById(R.id.tab_ind_dashboard),
                findViewById(R.id.tab_icon_dashboard),
                findViewById(R.id.tab_label_dashboard)
            ),
            NavTabViews(
                Tab.CLUSTER,
                findViewById(R.id.tab_cluster),
                findViewById(R.id.tab_ind_cluster),
                findViewById(R.id.tab_icon_cluster),
                findViewById(R.id.tab_label_cluster)
            ),
            NavTabViews(
                Tab.NAVIGATION,
                findViewById(R.id.tab_navigation),
                findViewById(R.id.tab_ind_navigation),
                findViewById(R.id.tab_icon_navigation),
                findViewById(R.id.tab_label_navigation)
            ),
            NavTabViews(
                Tab.TELEMETRY,
                findViewById(R.id.tab_telemetry),
                findViewById(R.id.tab_ind_telemetry),
                findViewById(R.id.tab_icon_telemetry),
                findViewById(R.id.tab_label_telemetry)
            ),
            NavTabViews(
                Tab.MEDIA,
                findViewById(R.id.tab_media),
                findViewById(R.id.tab_ind_media),
                findViewById(R.id.tab_icon_media),
                findViewById(R.id.tab_label_media)
            ),
            NavTabViews(
                Tab.DIAGNOSTICS,
                findViewById(R.id.tab_diagnostics),
                findViewById(R.id.tab_ind_diagnostics),
                findViewById(R.id.tab_icon_diagnostics),
                findViewById(R.id.tab_label_diagnostics)
            ),
            NavTabViews(
                Tab.SETTINGS,
                findViewById(R.id.tab_settings),
                findViewById(R.id.tab_ind_settings),
                findViewById(R.id.tab_icon_settings),
                findViewById(R.id.tab_label_settings)
            )
        )

        for (item in navTabs) {
            item.container.setOnClickListener { applyTab(item.tab) }
        }
    }

    private fun setupAaController() {
        projectionController = EmbeddedProjectionController(this, aaProjectionMount)

        findViewById<View>(R.id.btn_aa_quick_wireless).setOnClickListener {
            startWirelessWithPermissions()
        }
        findViewById<View>(R.id.btn_aa_quick_usb).setOnClickListener {
            localAaErrorMessage = null
            projectionController.startUsb()
        }
        findViewById<View>(R.id.btn_aa_quick_self).setOnClickListener {
            localAaErrorMessage = null
            projectionController.startSelfMode()
        }
        btnAaStop.setOnClickListener {
            localAaErrorMessage = null
            projectionController.disconnect()
        }
        btnAaOpenWifiSettings.setOnClickListener {
            openSystemIntent(android.provider.Settings.ACTION_WIFI_SETTINGS)
        }
        btnAaOpenAppSettings.setOnClickListener {
            openAppPermissionSettings()
        }
    }

    private fun setupDashboardViews() {
        barEngineTemp.setMode(GradientBarView.Mode.GRADIENT_TEMP)
        barAvgFuel.setMode(GradientBarView.Mode.FUEL_PROGRESS)
        applyProfileToDashboard(currentProfile)
    }

    private fun setupClusterViews() {
        clusterRpmBar.setProfile(currentProfile.topRpm, currentProfile.amberRpm, currentProfile.redlineRpm)

        findViewById<View>(R.id.cell_cluster_odometer).setOnClickListener {
            showEditOdometerDialog()
        }
        findViewById<View>(R.id.cell_cluster_trip1).setOnClickListener {
            AlertDialog.Builder(this, R.style.DarkAlertDialog)
                .setTitle(R.string.bike_cluster_reset_trip1_title)
                .setMessage(R.string.bike_cluster_reset_trip_msg)
                .setNegativeButton(R.string.bike_cancel, null)
                .setPositiveButton(R.string.bike_reset) { _, _ ->
                    telemetryRepo.resetTrip1()
                }
                .show()
        }
        findViewById<View>(R.id.cell_cluster_trip2).setOnClickListener {
            AlertDialog.Builder(this, R.style.DarkAlertDialog)
                .setTitle(R.string.bike_cluster_reset_trip2_title)
                .setMessage(R.string.bike_cluster_reset_trip_msg)
                .setNegativeButton(R.string.bike_cancel, null)
                .setPositiveButton(R.string.bike_reset) { _, _ ->
                    telemetryRepo.resetTrip2()
                }
                .show()
        }
    }

    private fun showEditOdometerDialog() {
        val isMph = currentProfile.speedUnit == SpeedUnit.MPH
        val unitLabel = if (isMph) "mi" else "km"
        val currentDisplay = BikeCalculations.convertSpeed(latestTelemetry.odometerKm, currentProfile.speedUnit)
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            hint = "${getString(R.string.bike_cluster_edit_odo_hint)} ($unitLabel)"
            setText(String.format(Locale.US, "%.0f", currentDisplay))
            setSelection(text.length)
            setTextColor(ContextCompat.getColor(context, R.color.bike_text_primary))
            setHintTextColor(ContextCompat.getColor(context, R.color.bike_text_muted))
            setBackgroundResource(R.drawable.bike_input_bg)
            val padH = (12f * resources.displayMetrics.density).toInt()
            val padV = (10f * resources.displayMetrics.density).toInt()
            setPadding(padH, padV, padH, padV)
        }
        val wrapper = FrameLayout(this).apply {
            val pad = (18f * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        AlertDialog.Builder(this, R.style.DarkAlertDialog)
            .setTitle("${getString(R.string.bike_cluster_edit_odo_title)} ($unitLabel)")
            .setView(wrapper)
            .setNegativeButton(R.string.bike_cancel, null)
            .setPositiveButton(R.string.bike_save) { _, _ ->
                val raw = input.text.toString().toFloatOrNull() ?: return@setPositiveButton
                val km = if (isMph) raw / 0.621371f else raw
                telemetryRepo.setOdometerKm(km.coerceAtLeast(0f))
            }
            .show()
    }

    private fun setupTelemetryViews() {
        configureTelemetryCharts(currentProfile)
        findViewById<View>(R.id.btn_reset_trip).setOnClickListener {
            telemetryRepo.resetTrip()
            Toast.makeText(this, "Trip reset", Toast.LENGTH_SHORT).show()
        }
    }

    private fun configureTelemetryCharts(profile: VehicleProfile) {
        val speedMax = if (profile.speedUnit == SpeedUnit.MPH) 140f else 220f
        val tempMin = if (profile.tempUnit == TempUnit.F) 70f else 20f
        val tempMax = if (profile.tempUnit == TempUnit.F) 270f else 130f
        chartRpm.configure(
            getString(R.string.bike_chart_rpm),
            ContextCompat.getColor(this, R.color.bike_accent_cyan),
            0f,
            profile.topRpm.toFloat()
        )
        chartSpeed.configure(
            "${getString(R.string.bike_chart_speed)} (${profile.speedUnit.label})",
            ContextCompat.getColor(this, R.color.bike_accent_blue),
            0f,
            speedMax
        )
        chartTemp.configure(
            "${getString(R.string.bike_chart_temp)} (${profile.tempUnit.label})",
            ContextCompat.getColor(this, R.color.bike_amber),
            tempMin,
            tempMax
        )
        chartThrottle.configure(
            getString(R.string.bike_chart_throttle),
            ContextCompat.getColor(this, R.color.bike_temp_emerald),
            0f,
            100f
        )
    }

    private fun setupMediaViews() {
        findViewById<View>(R.id.btn_media_prev).setOnClickListener {
            AapService.sendMediaKey(this, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        }
        findViewById<View>(R.id.btn_media_play_pause).setOnClickListener {
            AapService.sendMediaKey(this, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        }
        findViewById<View>(R.id.btn_media_next).setOnClickListener {
            AapService.sendMediaKey(this, KeyEvent.KEYCODE_MEDIA_NEXT)
        }

        bindVolumeSlider(R.id.seek_vol_media, tvVolMediaPct, "media")
        bindVolumeSlider(R.id.seek_vol_nav, tvVolNavPct, "navigation")
        bindVolumeSlider(R.id.seek_vol_system, tvVolSystemPct, "system")

        findViewById<View>(R.id.btn_restart_aa_audio).setOnClickListener {
            AapService.restartAudio(this)
            Toast.makeText(this, "Restarting AA audio…", Toast.LENGTH_SHORT).show()
        }
    }

    private fun bindVolumeSlider(seekId: Int, labelView: TextView, channelKey: String) {
        val seek = findViewById<SeekBar>(seekId)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                labelView.text = "$progress%"
                if (fromUser) {
                    AapService.setAudioChannelGain(channelKey, progress / 100f)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
    }

    private fun setupDiagnosticsViews() {
        switchDemoFault.setOnCheckedChangeListener { _, isChecked ->
            if (!suppressSwitchCallbacks) {
                telemetryRepo.toggleDemoFault(isChecked)
            }
        }
        findViewById<View>(R.id.btn_read_dtcs).setOnClickListener {
            telemetryRepo.readDtcs()
            Toast.makeText(this, "Reading DTCs…", Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.btn_clear_dtcs).setOnClickListener {
            AlertDialog.Builder(this, R.style.DarkAlertDialog)
                .setTitle(R.string.bike_diag_clear_confirm_title)
                .setMessage(R.string.bike_diag_clear_confirm_msg)
                .setNegativeButton(R.string.bike_cancel, null)
                .setPositiveButton(R.string.bike_clear) { _, _ ->
                    telemetryRepo.clearDtcs()
                }
                .show()
        }
    }

    private fun setupSettingsViews() {
        // Protocol spinner
        val protoAdapter = ArrayAdapter(
            this,
            R.layout.item_bike_spinner,
            obdProtocolOptions.map { it.second }
        )
        protoAdapter.setDropDownViewResource(R.layout.item_bike_spinner_dropdown)
        spinnerObdProtocol.adapter = protoAdapter
        val savedProtoIndex = obdProtocolOptions.indexOfFirst { it.first == settings.obdProtocol }
            .takeIf { it >= 0 } ?: 0
        spinnerObdProtocol.setSelection(savedProtoIndex)
        protocolSpinnerInitialized = true
        spinnerObdProtocol.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!protocolSpinnerInitialized) return
                val code = obdProtocolOptions.getOrNull(position)?.first ?: "0"
                telemetryRepo.setObdProtocol(code)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        // Profile spinners
        setupSimpleSpinner(spinnerVehicleType, VehicleType.entries.map { it.label })
        setupSimpleSpinner(spinnerSpeedUnit, SpeedUnit.entries.map { it.label })
        setupSimpleSpinner(spinnerTempUnit, TempUnit.entries.map { it.label })
        setupSimpleSpinner(spinnerFuelUnit, FuelUnit.entries.map { it.label })

        // OBD controls
        findViewById<View>(R.id.btn_settings_pick_bt).setOnClickListener {
            openBtDevicePickerWithPermission()
        }
        findViewById<View>(R.id.btn_settings_obd_connect).setOnClickListener {
            val addr = settings.obdDeviceAddress
            val name = settings.obdDeviceName
            if (addr.isBlank()) {
                openBtDevicePickerWithPermission()
            } else {
                ensureBluetoothPermissions {
                    telemetryRepo.connectBluetooth(addr, name)
                }
            }
        }
        findViewById<View>(R.id.btn_settings_obd_disconnect).setOnClickListener {
            telemetryRepo.disconnect()
        }

        suppressSwitchCallbacks = true
        switchSettingsDemoMode.isChecked = settings.obdDemoMode
        switchSettingsAutoConnect.isChecked = settings.obdAutoConnect
        suppressSwitchCallbacks = false

        switchSettingsDemoMode.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchCallbacks) return@setOnCheckedChangeListener
            if (isChecked) {
                telemetryRepo.startDemoMode()
            } else {
                settings.obdDemoMode = false
                telemetryRepo.disconnect()
            }
        }
        switchSettingsAutoConnect.setOnCheckedChangeListener { _, isChecked ->
            if (!suppressSwitchCallbacks) {
                settings.obdAutoConnect = isChecked
            }
        }

        // Android Auto controls
        findViewById<View>(R.id.btn_settings_aa_wireless).setOnClickListener {
            applyTab(Tab.DASHBOARD)
            startWirelessWithPermissions()
        }
        findViewById<View>(R.id.btn_settings_aa_usb).setOnClickListener {
            localAaErrorMessage = null
            projectionController.startUsb()
            applyTab(Tab.DASHBOARD)
        }
        findViewById<View>(R.id.btn_settings_aa_self).setOnClickListener {
            localAaErrorMessage = null
            projectionController.startSelfMode()
            applyTab(Tab.DASHBOARD)
        }
        findViewById<View>(R.id.btn_settings_aa_disconnect).setOnClickListener {
            localAaErrorMessage = null
            projectionController.disconnect()
        }
        findViewById<View>(R.id.btn_settings_full_headunit).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<View>(R.id.btn_settings_legacy_aa).setOnClickListener {
            projectionController.openLegacyProjectionActivity()
        }

        // Profile editor buttons
        findViewById<View>(R.id.btn_profile_save).setOnClickListener {
            saveProfileFromEditor()
        }
        findViewById<View>(R.id.btn_profile_reset).setOnClickListener {
            telemetryRepo.resetProfileDefaults()
            populateProfileEditor(telemetryRepo.profile.value)
            Toast.makeText(this, R.string.bike_settings_reset_done, Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupSimpleSpinner(spinner: Spinner, items: List<String>) {
        val adapter = ArrayAdapter(this, R.layout.item_bike_spinner, items)
        adapter.setDropDownViewResource(R.layout.item_bike_spinner_dropdown)
        spinner.adapter = adapter
    }

    private fun requiredBluetoothPermissions(): Array<String> {
        val list = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            list.add(Manifest.permission.BLUETOOTH_CONNECT)
            list.add(Manifest.permission.BLUETOOTH_SCAN)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            list.add(Manifest.permission.ACCESS_FINE_LOCATION)
            list.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        return list.toTypedArray()
    }

    private fun requiredWirelessPermissions(): Array<String> {
        val list = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            list.add(Manifest.permission.ACCESS_FINE_LOCATION)
            list.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            list.add(Manifest.permission.BLUETOOTH_CONNECT)
            list.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }
        return list.toTypedArray()
    }

    private fun hasAllPermissions(permissions: Array<String>): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return permissions.all { perm ->
            ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun ensureBluetoothPermissions(onGranted: () -> Unit) {
        val required = requiredBluetoothPermissions()
        if (required.isEmpty() || hasAllPermissions(required)) {
            onGranted()
            return
        }
        pendingBtPickerAction = onGranted
        btPermissionLauncher.launch(required)
    }

    private fun openBtDevicePickerWithPermission() {
        ensureBluetoothPermissions { showBtPickerDialog() }
    }

    private fun startWirelessWithPermissions() {
        val required = requiredWirelessPermissions()
        if (required.isEmpty() || hasAllPermissions(required)) {
            localAaErrorMessage = null
            projectionController.startWireless()
            return
        }
        wirelessPermissionLauncher.launch(required)
    }

    private fun openSystemIntent(action: String) {
        try {
            startActivity(Intent(action))
        } catch (_: Throwable) {
            Toast.makeText(this, "Unable to open system settings", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openAppPermissionSettings() {
        try {
            val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
            }
            startActivity(intent)
        } catch (_: Throwable) {
            openSystemIntent(android.provider.Settings.ACTION_SETTINGS)
        }
    }

    private fun showBtPickerDialog() {
        BtDevicePickerDialog.show(this) { name, address ->
            settings.obdDeviceName = name
            settings.obdDeviceAddress = address
            refreshObdDeviceSummary()
            telemetryRepo.connectBluetooth(address, name)
        }
    }

    private fun refreshObdDeviceSummary() {
        val name = settings.obdDeviceName
        val addr = settings.obdDeviceAddress
        tvSettingsObdDevice.text = if (addr.isNotBlank()) {
            val label = if (name.isNotBlank()) name else "ELM327 Adapter"
            "$label ($addr)"
        } else {
            getString(R.string.bike_settings_no_device)
        }
    }

    private fun populateProfileEditor(profile: VehicleProfile) {
        etProfileName.setText(profile.vehicleName)
        spinnerVehicleType.setSelection(VehicleType.entries.indexOf(profile.vehicleType).coerceAtLeast(0))
        etProfileGears.setText(profile.totalGears.toString())
        switchProfilePrnd.isChecked = profile.hasPrnd
        etProfileTopRpm.setText(profile.topRpm.toString())
        etProfileAmberRpm.setText(profile.amberRpm.toString())
        etProfileRedlineRpm.setText(profile.redlineRpm.toString())
        etProfileTankL.setText(String.format(Locale.US, "%.1f", profile.tankCapacityL))
        etProfileBaseFuel.setText(String.format(Locale.US, "%.1f", profile.baselineKmL))
        etProfileCoolantWarn.setText(profile.coolantWarnC.toString())
        spinnerSpeedUnit.setSelection(SpeedUnit.entries.indexOf(profile.speedUnit).coerceAtLeast(0))
        spinnerTempUnit.setSelection(TempUnit.entries.indexOf(profile.tempUnit).coerceAtLeast(0))
        spinnerFuelUnit.setSelection(FuelUnit.entries.indexOf(profile.fuelUnit).coerceAtLeast(0))
    }

    private fun saveProfileFromEditor() {
        val type = VehicleType.entries.getOrElse(spinnerVehicleType.selectedItemPosition) { VehicleType.MOTORCYCLE }
        val speedUnit = SpeedUnit.entries.getOrElse(spinnerSpeedUnit.selectedItemPosition) { SpeedUnit.KMH }
        val tempUnit = TempUnit.entries.getOrElse(spinnerTempUnit.selectedItemPosition) { TempUnit.C }
        val fuelUnit = FuelUnit.entries.getOrElse(spinnerFuelUnit.selectedItemPosition) { FuelUnit.KM_L }

        val updated = VehicleProfile(
            vehicleName = etProfileName.text.toString(),
            vehicleType = type,
            totalGears = etProfileGears.text.toString().toIntOrNull() ?: currentProfile.totalGears,
            hasPrnd = switchProfilePrnd.isChecked,
            topRpm = etProfileTopRpm.text.toString().toIntOrNull() ?: currentProfile.topRpm,
            amberRpm = etProfileAmberRpm.text.toString().toIntOrNull() ?: currentProfile.amberRpm,
            redlineRpm = etProfileRedlineRpm.text.toString().toIntOrNull() ?: currentProfile.redlineRpm,
            tankCapacityL = etProfileTankL.text.toString().toFloatOrNull() ?: currentProfile.tankCapacityL,
            baselineKmL = etProfileBaseFuel.text.toString().toFloatOrNull() ?: currentProfile.baselineKmL,
            coolantWarnC = etProfileCoolantWarn.text.toString().toIntOrNull() ?: currentProfile.coolantWarnC,
            speedUnit = speedUnit,
            fuelUnit = fuelUnit,
            tempUnit = tempUnit,
            gearRatiosCsv = currentProfile.gearRatiosCsv
        )
        telemetryRepo.updateProfile(updated)
        populateProfileEditor(telemetryRepo.profile.value)
        Toast.makeText(this, R.string.bike_settings_saved, Toast.LENGTH_SHORT).show()
    }

    private fun updateFitModeChip(mode: Settings.VideoFitMode) {
        chipAaFitMode.setText(
            if (mode == Settings.VideoFitMode.COVER) R.string.bike_aa_fill else R.string.bike_aa_fit
        )
    }

    private fun applyTab(tab: Tab) {
        activeTab = tab

        val showTopBar = tab != Tab.NAVIGATION && tab != Tab.CLUSTER
        bikeTopBar.visibility = if (showTopBar) View.VISIBLE else View.GONE
        bikeTopBarDivider.visibility = if (showTopBar) View.VISIBLE else View.GONE

        viewTabDashboard.visibility = if (tab == Tab.DASHBOARD) View.VISIBLE else View.GONE
        viewTabCluster.visibility = if (tab == Tab.CLUSTER) View.VISIBLE else View.GONE
        viewTabTelemetry.visibility = if (tab == Tab.TELEMETRY) View.VISIBLE else View.GONE
        viewTabMedia.visibility = if (tab == Tab.MEDIA) View.VISIBLE else View.GONE
        viewTabDiagnostics.visibility = if (tab == Tab.DIAGNOSTICS) View.VISIBLE else View.GONE
        viewTabSettings.visibility = if (tab == Tab.SETTINGS) View.VISIBLE else View.GONE

        // Keep the single persistent AA projection host mounted; NEVER use GONE or removeView.
        if (tab == Tab.NAVIGATION) {
            projectionController.setFitMode(navigationFitMode)
            projectionController.setVideoContentMarginsEnabled(true)
            updateFitModeChip(navigationFitMode)
        } else {
            // DASHBOARD split view (and hidden tabs) always use CONTAIN + zero margins so nothing clips.
            projectionController.setVideoContentMarginsEnabled(false)
            projectionController.setFitMode(Settings.VideoFitMode.CONTAIN)
        }
        if (tab == Tab.DASHBOARD || tab == Tab.NAVIGATION) {
            aaHostContainer.visibility = View.VISIBLE
            projectionController.setProjectionVisible(true)
            updateAaContainerLayout(tab)
            aaHostContainer.bringToFront()
        } else {
            aaHostContainer.visibility = View.INVISIBLE
            projectionController.setProjectionVisible(false)
        }

        val activeText = ContextCompat.getColor(this, R.color.bike_text_primary)
        val inactiveText = ContextCompat.getColor(this, R.color.bike_text_muted)
        val activeIcon = ContextCompat.getColor(this, R.color.bike_accent_cyan)

        for (item in navTabs) {
            val isSelected = item.tab == tab
            item.container.setBackgroundResource(
                if (isSelected) R.drawable.bike_tab_active_bg else R.drawable.bike_tab_inactive_bg
            )
            item.indicator.visibility = if (isSelected) View.VISIBLE else View.INVISIBLE
            item.label.setTextColor(if (isSelected) activeText else inactiveText)
            ImageViewCompat.setImageTintList(
                item.icon,
                ColorStateList.valueOf(if (isSelected) activeIcon else inactiveText)
            )
        }
    }

    private fun updateAaContainerLayout(tab: Tab) {
        val lp = aaHostContainer.layoutParams as? FrameLayout.LayoutParams ?: return
        if (tab == Tab.NAVIGATION) {
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT
            lp.gravity = Gravity.CENTER
            lp.setMargins(0, 0, 0, 0)
            aaBorderOverlay.visibility = View.GONE
            aaNavChipsRow.visibility = View.VISIBLE
            projectionController.setCornerRadiusDp(0f)
        } else {
            val d = resources.displayMetrics.density
            val totalW = bikeContentArea.width
            val padH = (8f * d).toInt()
            val padV = (6f * d).toInt()
            val gap = (6f * d).toInt()
            lp.width = if (totalW > 0) {
                ((totalW - padH * 2 - gap) * 0.54f).toInt()
            } else {
                (405f * d).toInt()
            }
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT
            lp.gravity = Gravity.END or Gravity.CENTER_VERTICAL
            lp.setMargins(0, padV, padH, padV)
            aaBorderOverlay.visibility = View.VISIBLE
            aaNavChipsRow.visibility = View.GONE
            projectionController.setCornerRadiusDp(14f)
        }
        aaHostContainer.layoutParams = lp
    }

    private fun observeStateFlows() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    telemetryRepo.profile.collect { profile ->
                        currentProfile = profile
                        applyProfileToDashboard(profile)
                        configureTelemetryCharts(profile)
                        renderTelemetry(latestTelemetry, profile)
                    }
                }
                launch {
                    telemetryRepo.telemetry.collect { telemetry ->
                        latestTelemetry = telemetry
                        renderTelemetry(telemetry, currentProfile)
                    }
                }
                launch {
                    telemetryRepo.rpmHistory.collect { data ->
                        val cur = latestTelemetry.rpm
                        var minV = data.firstOrNull() ?: 0f
                        var maxV = minV
                        for (v in data) {
                            if (v < minV) minV = v
                            if (v > maxV) maxV = v
                        }
                        chartRpm.setData(data, cur.toString(), "MIN ${minV.toInt()} • MAX ${maxV.toInt()}")
                    }
                }
                launch {
                    telemetryRepo.speedHistory.collect { data ->
                        val unit = currentProfile.speedUnit
                        val converted = if (unit == SpeedUnit.MPH) {
                            FloatArray(data.size) { BikeCalculations.convertSpeed(data[it], unit) }
                        } else data
                        val curLabel = BikeCalculations.formatSpeed(latestTelemetry.speedKmh, unit)
                        val minV = converted.minOrNull()?.toInt() ?: 0
                        val maxV = converted.maxOrNull()?.toInt() ?: 0
                        chartSpeed.setData(converted, "$curLabel ${unit.label}", "MIN $minV • MAX $maxV")
                    }
                }
                launch {
                    telemetryRepo.tempHistory.collect { data ->
                        val unit = currentProfile.tempUnit
                        val converted = if (unit == TempUnit.F) {
                            FloatArray(data.size) { BikeCalculations.convertTemp(data[it].toInt(), unit).toFloat() }
                        } else data
                        val curLabel = BikeCalculations.formatTemp(latestTelemetry.coolantTempC, unit)
                        val minV = converted.minOrNull()?.toInt() ?: 0
                        val maxV = converted.maxOrNull()?.toInt() ?: 0
                        chartTemp.setData(converted, curLabel, "MIN $minV • MAX $maxV")
                    }
                }
                launch {
                    telemetryRepo.throttleHistory.collect { data ->
                        val curPct = latestTelemetry.throttlePct.toInt()
                        val minV = data.minOrNull()?.toInt() ?: 0
                        val maxV = data.maxOrNull()?.toInt() ?: 0
                        chartThrottle.setData(data, "$curPct%", "MIN $minV% • MAX $maxV%")
                    }
                }
                launch {
                    AapService.aaHostStateFlow.collect { aaState ->
                        latestAaState = aaState
                        renderAaState(aaState)
                    }
                }
            }
        }
    }

    private fun applyProfileToDashboard(profile: VehicleProfile) {
        tvTopVehicle.text = profile.vehicleName
        rpmGaugeView.setProfile(profile.topRpm, profile.amberRpm, profile.redlineRpm)
        clusterRpmBar.setProfile(profile.topRpm, profile.amberRpm, profile.redlineRpm)
        val unitLabel = BikeCalculations.speedUnitLabel(profile.speedUnit)
        tvSpeedUnit.text = unitLabel
        tvClusterSpeedUnit.text = unitLabel
        rebuildGearStripIfNeeded(profile)
    }

    private fun rebuildGearStripIfNeeded(profile: VehicleProfile) {
        val signature = if (profile.hasPrnd) "PRND" else "MOTO:${profile.totalGears}"
        if (signature == lastGearStripSignature) return
        lastGearStripSignature = signature

        gearStripContainer.removeAllViews()
        gearStripLabels.clear()
        gearStripTexts.clear()

        val labels = if (profile.hasPrnd) {
            listOf("P", "R", "N", "D")
        } else {
            buildList {
                add("N")
                for (g in 1..profile.totalGears.coerceIn(1, 7)) add(g.toString())
            }
        }

        val d = resources.displayMetrics.density
        for (lbl in labels) {
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                lp.leftMargin = (2.5f * d).toInt()
                lp.rightMargin = (2.5f * d).toInt()
                layoutParams = lp
            }
            val tv = TextView(this).apply {
                text = lbl
                textSize = if (labels.size > 6) 10f else 11f
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                setTextColor(ContextCompat.getColor(context, R.color.bike_text_subtle))
                includeFontPadding = false
            }
            val underline = View(this).apply {
                layoutParams = LinearLayout.LayoutParams((10f * d).toInt(), (2f * d).toInt()).apply {
                    topMargin = (1.5f * d).toInt()
                }
                setBackgroundColor(ContextCompat.getColor(context, R.color.bike_accent_cyan))
                visibility = View.INVISIBLE
            }
            col.addView(tv)
            col.addView(underline)
            gearStripContainer.addView(col)
            gearStripTexts.add(tv)
            gearStripLabels.add(lbl to underline)
        }
    }

    private fun renderTelemetry(t: BikeTelemetry, profile: VehicleProfile) {
        // Top OBD-II status pill
        val (dotRes, labelText) = when (t.connectionState) {
            ObdConnectionState.CONNECTED -> R.drawable.bike_status_dot_green to "OBD-II • ${getString(R.string.bike_status_connected)}"
            ObdConnectionState.DEMO -> R.drawable.bike_status_dot_amber to "OBD-II • ${getString(R.string.bike_status_demo)}"
            ObdConnectionState.CONNECTING -> R.drawable.bike_status_dot_amber to "OBD-II • ${getString(R.string.bike_status_connecting)}"
            ObdConnectionState.ERROR -> R.drawable.bike_status_dot_red to "OBD-II • ${getString(R.string.bike_status_error)}"
            ObdConnectionState.DISCONNECTED -> R.drawable.bike_status_dot_gray to "OBD-II • ${getString(R.string.bike_status_offline)}"
        }
        dotObdStatus.setBackgroundResource(dotRes)
        tvObdStatusPill.text = labelText
        tvSettingsObdStatus.text = t.connectionMessage

        // Sync switches without triggering listeners
        suppressSwitchCallbacks = true
        if (switchDemoFault.isChecked != t.demoFaultActive) {
            switchDemoFault.isChecked = t.demoFaultActive
        }
        val demoActive = t.connectionState == ObdConnectionState.DEMO
        if (switchSettingsDemoMode.isChecked != demoActive && activeTab != Tab.SETTINGS) {
            switchSettingsDemoMode.isChecked = demoActive
        }
        suppressSwitchCallbacks = false

        // Dashboard gauges & cards
        rpmGaugeView.setRpm(t.rpm)
        val gearDisplay = if (profile.hasPrnd && t.gearNumber > 0) {
            t.gearNumber.toString()
        } else {
            t.gearLabel
        }
        tvGearValue.text = gearDisplay
        val activeStripKey = t.gearLabel
        val white = ContextCompat.getColor(this, R.color.bike_text_primary)
        val dim = ContextCompat.getColor(this, R.color.bike_text_subtle)
        for (i in gearStripLabels.indices) {
            val (lbl, underline) = gearStripLabels[i]
            val selected = lbl == activeStripKey
            gearStripTexts[i].setTextColor(if (selected) white else dim)
            underline.visibility = if (selected) View.VISIBLE else View.INVISIBLE
        }

        tvSpeedValue.text = BikeCalculations.formatSpeed(t.speedKmh, profile.speedUnit)
        tvSpeedSubline.text = String.format(
            Locale.US,
            "THR %d%% • %.1fV",
            t.throttlePct.toInt(),
            t.batteryVoltageV
        )

        // Engine Temp card
        val isHot = t.coolantTempC >= profile.coolantWarnC
        tvTempValue.text = BikeCalculations.formatTemp(t.coolantTempC, profile.tempUnit)
        tvTempValue.setTextColor(
            ContextCompat.getColor(this, if (isHot) R.color.bike_redline else R.color.bike_text_primary)
        )
        val tempSpan = (profile.coolantWarnC + 12 - 40).coerceAtLeast(40).toFloat()
        barEngineTemp.setProgress(((t.coolantTempC - 40) / tempSpan).coerceIn(0f, 1f))

        // Avg Fuel / Range card
        val fuelFormatted = BikeCalculations.formatFuel(t.avgFuelKmL, profile.fuelUnit)
        tvFuelValue.text = if (fuelFormatted == "--") "--" else "$fuelFormatted ${profile.fuelUnit.label}"
        val fuelProgress = if (profile.baselineKmL > 0f && t.avgFuelKmL > 0f) {
            (t.avgFuelKmL / (profile.baselineKmL * 1.4f)).coerceIn(0f, 1f)
        } else 0f
        barAvgFuel.setProgress(fuelProgress)
        tvRangeValue.text = BikeCalculations.formatRange(t.estimatedRangeKm, profile.speedUnit)

        // Telemetry stats row
        tvStatMaxRpm.text = t.maxRpm.toString()
        tvStatMaxSpeed.text = "${BikeCalculations.formatSpeed(t.maxSpeedKmh.toFloat(), profile.speedUnit)} ${profile.speedUnit.label}"
        tvStatPeakTemp.text = BikeCalculations.formatTemp(t.peakTempC, profile.tempUnit)
        val distSuffix = if (profile.speedUnit == SpeedUnit.MPH) "mi" else "km"
        tvStatTrip.text = "${BikeCalculations.formatDistance(t.tripDistanceKm, profile.speedUnit)} $distSuffix"
        tvStatVoltage.text = String.format(Locale.US, "%.1f V", t.batteryVoltageV)
        tvStatLoad.text = "${t.engineLoadPct.toInt()}%"
        tvStatIntake.text = BikeCalculations.formatTemp(t.intakeTempC, profile.tempUnit)
        tvStatTime.text = formatDuration(t.sessionElapsedSec)

        // Minimalist Moto Cluster screen
        clusterRpmBar.setRpm(t.rpm)
        tvClusterSpeed.text = BikeCalculations.formatSpeed(t.speedKmh, profile.speedUnit)
        val odoDisplay = BikeCalculations.convertSpeed(t.odometerKm.coerceAtLeast(0f), profile.speedUnit).toInt()
        tvClusterOdometer.text = "$odoDisplay $distSuffix"
        tvClusterTrip1.text = "${BikeCalculations.formatDistance(t.tripDistanceKm, profile.speedUnit)} $distSuffix"
        tvClusterTrip2.text = "${BikeCalculations.formatDistance(t.trip2DistanceKm, profile.speedUnit)} $distSuffix"
        tvClusterBattery.text = String.format(Locale.US, "%.1f V", t.batteryVoltageV)
        val batteryColor = when {
            t.batteryVoltageV <= 0.1f || t.batteryVoltageV <= 11.8f ->
                ContextCompat.getColor(this, R.color.bike_redline)
            t.batteryVoltageV >= 13.0f ->
                ContextCompat.getColor(this, R.color.bike_connected_green)
            else ->
                ContextCompat.getColor(this, R.color.bike_text_secondary)
        }
        tvClusterBattery.setTextColor(batteryColor)
        tvClusterTemp.text = BikeCalculations.formatTemp(t.coolantTempC, profile.tempUnit)
        val clusterTempColor = when {
            t.coolantTempC >= profile.coolantWarnC ->
                ContextCompat.getColor(this, R.color.bike_redline)
            t.coolantTempC >= profile.coolantWarnC - 10 ->
                ContextCompat.getColor(this, R.color.bike_amber)
            else ->
                ContextCompat.getColor(this, R.color.bike_connected_green)
        }
        tvClusterTemp.setTextColor(clusterTempColor)
        tvClusterAvgFuel.text = if (fuelFormatted == "--") "--" else "$fuelFormatted ${profile.fuelUnit.label}"

        // Diagnostics tab updates
        if (activeTab == Tab.DIAGNOSTICS) {
            renderDiagnostics(t)
        }
    }

    private fun renderDiagnostics(t: BikeTelemetry) {
        val faultPresent = t.milOn || t.dtcCodes.isNotEmpty()
        val milColor = ContextCompat.getColor(
            this,
            if (faultPresent) R.color.bike_redline else R.color.bike_connected_green
        )
        tvDiagMilStatus.setText(if (faultPresent) R.string.bike_diag_mil_on else R.string.bike_diag_mil_ok)
        tvDiagMilStatus.setTextColor(milColor)
        ImageViewCompat.setImageTintList(ivDiagMilIcon, ColorStateList.valueOf(milColor))

        // DTC list
        val dtcSig = t.dtcCodes.joinToString("|") { "${it.code}:${it.isPending}" }
        if (dtcSig != lastDtcSignature) {
            lastDtcSignature = dtcSig
            // Remove all dynamic rows except tvDtcEmpty
            for (i in dtcListContainer.childCount - 1 downTo 0) {
                val child = dtcListContainer.getChildAt(i)
                if (child.id != R.id.tv_dtc_empty) {
                    dtcListContainer.removeViewAt(i)
                }
            }
            if (t.dtcCodes.isEmpty()) {
                tvDtcEmpty.visibility = View.VISIBLE
            } else {
                tvDtcEmpty.visibility = View.GONE
                val inflater = LayoutInflater.from(this)
                for (dtc in t.dtcCodes) {
                    addDtcRow(inflater, dtc)
                }
            }
        }

        // Raw PID rows (reused by PID key to avoid inflation churn)
        val inflater = LayoutInflater.from(this)
        for (entry in t.rawPids) {
            val row = pidRowViews[entry.pid] ?: run {
                val created = inflater.inflate(R.layout.item_bike_pid_row, pidListContainer, false)
                pidRowViews[entry.pid] = created
                pidListContainer.addView(created)
                created
            }
            bindPidRow(row, entry)
        }
    }

    private fun addDtcRow(inflater: LayoutInflater, dtc: DtcCode) {
        val row = inflater.inflate(R.layout.item_bike_dtc, dtcListContainer, false)
        val accentRes = when (dtc.severity) {
            DtcSeverity.CRITICAL -> R.color.bike_redline
            DtcSeverity.WARNING -> R.color.bike_amber
            DtcSeverity.INFO -> R.color.bike_accent_blue
        }
        val accent = ContextCompat.getColor(this, accentRes)
        ImageViewCompat.setImageTintList(
            row.findViewById(R.id.iv_dtc_icon),
            ColorStateList.valueOf(accent)
        )
        row.findViewById<TextView>(R.id.tv_dtc_code).text = dtc.code
        row.findViewById<TextView>(R.id.tv_dtc_desc).text = dtc.description
        val badge = row.findViewById<TextView>(R.id.tv_dtc_badge)
        badge.setText(if (dtc.isPending) R.string.bike_pending else R.string.bike_confirmed)
        badge.setTextColor(accent)
        dtcListContainer.addView(row)
    }

    private fun bindPidRow(row: View, entry: RawPidEntry) {
        row.findViewById<TextView>(R.id.tv_pid_code).text = entry.pid
        row.findViewById<TextView>(R.id.tv_pid_name).text = entry.name
        row.findViewById<TextView>(R.id.tv_pid_value).text = entry.valueDisplay
        row.findViewById<TextView>(R.id.tv_pid_hex).text = entry.rawHex
    }

    private fun renderAaState(state: AaHostState) {
        val hasLocalError = state.connectionState == AaConnectionState.DISCONNECTED &&
            !localAaErrorMessage.isNullOrBlank()
        if (state.connectionState != AaConnectionState.DISCONNECTED) {
            localAaErrorMessage = null
        }

        val effectiveState = if (hasLocalError) AaConnectionState.ERROR else state.connectionState
        val (dotRes, label) = when (effectiveState) {
            AaConnectionState.CONNECTED -> R.drawable.bike_status_dot_green to "AA • ${getString(R.string.bike_status_connected)}"
            AaConnectionState.CONNECTING -> R.drawable.bike_status_dot_amber to "AA • ${getString(R.string.bike_status_connecting)}"
            AaConnectionState.SCANNING -> R.drawable.bike_status_dot_amber to "AA • ${getString(R.string.bike_status_scanning)}"
            AaConnectionState.ERROR -> R.drawable.bike_status_dot_red to "AA • ${getString(R.string.bike_status_error)}"
            AaConnectionState.DISCONNECTED -> R.drawable.bike_status_dot_gray to "AA • ${getString(R.string.bike_status_standby)}"
        }
        dotAaStatus.setBackgroundResource(dotRes)
        tvAaStatusPill.text = label

        val connected = state.connectionState == AaConnectionState.CONNECTED
        aaIdleOverlay.visibility = if (connected) View.GONE else View.VISIBLE
        if (!connected) {
            val statusText = when {
                hasLocalError -> localAaErrorMessage!!
                state.statusMessage.isNotBlank() -> state.statusMessage
                else -> getString(R.string.bike_aa_idle_subtitle)
            }
            val lower = statusText.lowercase(Locale.US)
            tvAaIdleSubtitle.text = statusText
            val statusColorRes = when (effectiveState) {
                AaConnectionState.ERROR -> R.color.bike_redline
                AaConnectionState.SCANNING, AaConnectionState.CONNECTING -> R.color.bike_amber
                AaConnectionState.CONNECTED -> R.color.bike_connected_green
                AaConnectionState.DISCONNECTED -> R.color.bike_text_muted
            }
            tvAaIdleSubtitle.setTextColor(ContextCompat.getColor(this, statusColorRes))

            val showStop = effectiveState == AaConnectionState.SCANNING ||
                effectiveState == AaConnectionState.CONNECTING
            val mentionsWifiIssue = lower.contains("wi-fi") ||
                lower.contains("wifi") ||
                lower.contains("conflict") ||
                lower.contains("2.4") ||
                lower.contains("5 ghz") ||
                lower.contains("disconnect") ||
                lower.contains("p2p")
            val mentionsPermission = lower.contains("permission")
            val showWifiSettings = effectiveState == AaConnectionState.ERROR || mentionsWifiIssue
            val showAppSettings = mentionsPermission

            btnAaStop.visibility = if (showStop) View.VISIBLE else View.GONE
            btnAaOpenWifiSettings.visibility = if (showWifiSettings) View.VISIBLE else View.GONE
            btnAaOpenAppSettings.visibility = if (showAppSettings) View.VISIBLE else View.GONE
            aaActionExtraRow.visibility = if (showStop || showWifiSettings || showAppSettings) {
                View.VISIBLE
            } else {
                View.GONE
            }
        }

        if (state.negotiatedWidth > 0 && state.negotiatedHeight > 0) {
            projectionController.setVideoDimensions(state.negotiatedWidth, state.negotiatedHeight)
        }

        // Media tab metadata
        val hasTitle = state.mediaTitle.isNotBlank()
        tvMediaTitle.text = if (hasTitle) state.mediaTitle else getString(R.string.bike_media_no_track)
        tvMediaArtist.text = if (state.mediaArtist.isNotBlank()) {
            state.mediaArtist
        } else {
            getString(R.string.bike_media_waiting)
        }
        tvMediaAlbum.text = state.mediaAlbum
        tvMediaState.setText(if (state.isPlaying) R.string.bike_media_playing else R.string.bike_media_paused)
        ivMediaPlayPause.setImageResource(if (state.isPlaying) R.drawable.bike_ic_pause else R.drawable.bike_ic_play)
    }

    private fun registerBatteryReceiver() {
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val sticky = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(batteryReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(batteryReceiver, filter)
        }
        sticky?.let { batteryReceiver.onReceive(this, it) }
    }

    private fun updateClockText() {
        tvTopClock.text = clockFormat.format(Date())
    }

    private fun formatDuration(totalSec: Long): String {
        val sec = totalSec.coerceAtLeast(0L)
        val h = sec / 3600L
        val m = (sec % 3600L) / 60L
        val s = sec % 60L
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }
}
