package com.andrerinas.openheadunit.bike.ui

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.input.InputManager
import android.media.AudioManager
import android.view.InputDevice
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import androidx.core.content.FileProvider
import java.io.File
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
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
import com.andrerinas.openheadunit.bike.model.ActiveTabMode
import com.andrerinas.openheadunit.bike.model.AdvancedPidItem
import com.andrerinas.openheadunit.bike.model.BikeCalculations
import com.andrerinas.openheadunit.bike.model.BikeTelemetry
import com.andrerinas.openheadunit.bike.model.DtcCode
import com.andrerinas.openheadunit.bike.model.DtcSeverity
import com.andrerinas.openheadunit.bike.model.FuelTrimStatus
import com.andrerinas.openheadunit.bike.model.FuelUnit
import com.andrerinas.openheadunit.bike.model.FreezeFrameSnapshot
import com.andrerinas.openheadunit.bike.model.HealthSeverity
import com.andrerinas.openheadunit.bike.model.ObdConnectionState
import com.andrerinas.openheadunit.bike.model.RawPidEntry
import com.andrerinas.openheadunit.bike.model.ShiftAlertLevel
import com.andrerinas.openheadunit.bike.model.SpeedUnit
import com.andrerinas.openheadunit.bike.model.TempUnit
import com.andrerinas.openheadunit.bike.model.WarmUpStage
import com.andrerinas.openheadunit.bike.input.BikeJoystickAction
import com.andrerinas.openheadunit.bike.input.BikeJoystickBinding
import com.andrerinas.openheadunit.bike.input.BikeJoystickDevicePolicy
import com.andrerinas.openheadunit.bike.input.BikeJoystickTab
import com.andrerinas.openheadunit.bike.obd.BikeSensorTracker
import com.andrerinas.openheadunit.bike.model.VehicleProfile
import com.andrerinas.openheadunit.bike.model.VehicleType
import com.andrerinas.openheadunit.bike.obd.BikeTelemetryRepository
import com.andrerinas.openheadunit.bike.obd.Elm327BluetoothSource
import com.andrerinas.openheadunit.main.AppLauncher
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
        ADVANCED_CLUSTER,
        TELEMETRY,
        MEDIA,
        DIAGNOSTICS,
        SETTINGS
    }

    private lateinit var settings: Settings
    private lateinit var telemetryRepo: BikeTelemetryRepository
    private lateinit var projectionController: EmbeddedProjectionController
    private lateinit var themeHelper: BikeThemeHelper
    private var isLightMode: Boolean = false
    private var volDownLongPressFired: Boolean = false
    private val volDownToggleRunnable = Runnable {
        volDownLongPressFired = true
        toggleLightDarkFromJoystick()
    }
    private var volUpLongPressFired: Boolean = false
    private var joystickUiMode: Boolean = false
    private var joyLearnMode: Boolean = false
    private var joyLearnSwallowUp: Boolean = false
    private var joyPrevLongPressFired: Boolean = false
    private val joyCustomLongFired = HashSet<Int>()
    private val joyCustomRunnables = HashMap<Int, Runnable>()
    private val joyCustomLongPressMs = 2_000L
    private val hideJoyPopupRunnable = Runnable {
        if (::joyModePopup.isInitialized) {
            joyModePopup.animate().cancel()
            joyModePopup.animate()
                .alpha(0f)
                .scaleX(0.95f)
                .scaleY(0.95f)
                .setDuration(220L)
                .withEndAction {
                    if (::joyModePopup.isInitialized) {
                        joyModePopup.visibility = View.GONE
                    }
                }
                .start()
        }
    }
    private val joyPrevToggleRunnable = Runnable {
        joyPrevLongPressFired = true
        toggleJoystickMode(haptic = true)
    }
    private val volUpReconnectRunnable = Runnable {
        volUpLongPressFired = true
        bikeRoot.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        reconnectObdFromJoystick()
    }
    private val themeSkipIds = setOf(R.id.aa_projection_mount, R.id.aa_nav_chips_row)

    private var activeTab: Tab = Tab.DASHBOARD
    private var navigationFitMode: Settings.VideoFitMode = Settings.VideoFitMode.CONTAIN
    private var currentProfile: VehicleProfile = VehicleProfile()
    private var latestTelemetry: BikeTelemetry = BikeTelemetry()
    private var latestAaState: AaHostState = AaHostState()

    // Top bar & root
    private lateinit var bikeRoot: View
    private lateinit var bikeTopBar: View
    private lateinit var bikeTopBarDivider: View
    private lateinit var bikeBottomNav: View
    private var cutoutInsetLeftPx: Int = 0
    private var cutoutInsetRightPx: Int = 0
    private lateinit var tvTopClock: TextView
    private lateinit var tvTopVehicle: TextView
    private lateinit var bikeSideStatusRail: View
    private lateinit var ivSideObdStatus: ImageView
    private lateinit var ivSideAaStatus: ImageView
    private lateinit var ivSideJoyStatus: ImageView
    private var inputManager: InputManager? = null
    private var lastJoyIconColor: Int = 0
    private val inputDeviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = updateJoystickStatusIcon()
        override fun onInputDeviceRemoved(deviceId: Int) = updateJoystickStatusIcon()
        override fun onInputDeviceChanged(deviceId: Int) = updateJoystickStatusIcon()
    }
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
    private lateinit var chipAaFitMode: ImageView
    private lateinit var aaBorderOverlay: View
    private lateinit var aaCornerMask: AaCornerMaskView
    private var localAaErrorMessage: String? = null

    // Tab root views
    private lateinit var viewTabDashboard: View
    private lateinit var viewTabCluster: View
    private lateinit var viewTabAdvCluster: View
    private lateinit var viewTabTelemetry: View
    private lateinit var viewTabMedia: View
    private lateinit var viewTabDiagnostics: View
    private lateinit var viewTabSettings: View

    // Advanced Cluster views
    private lateinit var tvAdvSumRpm: TextView
    private lateinit var tvAdvSumSpeed: TextView
    private lateinit var tvAdvSumAvgFuel: TextView
    private lateinit var tvAdvSumInstFuel: TextView
    private lateinit var tvAdvSumFuelUsed: TextView
    private lateinit var tvAdvSumAlt: TextView
    private lateinit var advClusterGridContainer: LinearLayout
    private lateinit var tvAdvClusterEmpty: TextView
    private lateinit var advPidPickerContainer: LinearLayout
    private lateinit var tvAdvPidsCount: TextView
    private var enabledAdvPids: MutableSet<AdvancedPidItem> = LinkedHashSet()
    private val advCardViews = LinkedHashMap<AdvancedPidItem, AdvCardHolder>()
    private val advPickerChips = LinkedHashMap<AdvancedPidItem, TextView>()
    private lateinit var dashSlotBinding: SlotBinding
    private lateinit var clusterGearSlotBinding: SlotBinding
    private lateinit var clusterTile1SlotBinding: SlotBinding
    private lateinit var clusterTile2SlotBinding: SlotBinding

    // Cluster views
    private lateinit var clusterRpmBar: CurvedRpmBarView
    private lateinit var clusterShiftLights: ShiftLightsBarView
    private lateinit var clusterEcoIndicator: EcoIndicatorView
    private lateinit var tvClusterSpeed: TextView
    private lateinit var tvClusterSpeedUnit: TextView
    private lateinit var cellClusterGear: View
    private lateinit var tvClusterGearLabel: TextView
    private lateinit var tvClusterGear: TextView
    private lateinit var tvClusterThrottle: TextView
    private lateinit var tvClusterOdometer: TextView
    private lateinit var tvClusterTrip1: TextView
    private lateinit var tvClusterBattery: TextView
    private lateinit var tvClusterTemp: TextView
    private lateinit var tvClusterAvgFuel: TextView
    private lateinit var tvClusterInstFuel: TextView
    private lateinit var tvClusterTile1Label: TextView
    private lateinit var tvClusterTile1Value: TextView
    private lateinit var tvClusterTile2Label: TextView
    private lateinit var tvClusterTile2Value: TextView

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
    private lateinit var rpmBarDashboard: HorizontalCurvedRpmBarView
    private lateinit var dashEcoIndicator: EcoIndicatorView
    private lateinit var cardDashGear: View
    private lateinit var slotDashGearChip: LinearLayout
    private lateinit var tvGearLabel: TextView
    private lateinit var tvGearValue: TextView
    private lateinit var tvDashScore: TextView
    private lateinit var tvSpeedValue: TextView
    private lateinit var tvSpeedUnit: TextView
    private lateinit var tvSpeedSubline: TextView
    private lateinit var tvDashOdo: TextView
    private lateinit var tvDashTripA: TextView
    private lateinit var tvDashBatt: TextView
    private lateinit var tvDashThr: TextView
    private lateinit var tvTempValue: TextView
    private lateinit var tvFuelValue: TextView
    private lateinit var tvRangeValue: TextView
    private lateinit var viewShiftAlertBar: View
    private lateinit var tvTopWarmupPill: TextView
    private lateinit var sensorTracker: BikeSensorTracker
    private lateinit var tvAdvHealthTitle: TextView
    private lateinit var tvAdvHealthDetail: TextView
    private lateinit var tvAdvElevSlope: TextView
    private lateinit var tvPerf060: TextView
    private lateinit var tvPerf0100: TextView
    private lateinit var tvPerf4080: TextView
    private lateinit var tvPerfElev: TextView
    private lateinit var tvPerfLean: TextView
    private lateinit var tvDiagHealthVerdict: TextView
    private lateinit var tvDiagHealthAlert: TextView
    private lateinit var tvDiagFuelTrimBadge: TextView
    private lateinit var tvDiagFuelTrimSummary: TextView
    private lateinit var tvDiagCrankStatus: TextView
    private lateinit var tvDiagFreezeFrame: TextView
    private lateinit var switchShiftAlert: SwitchCompat
    private lateinit var switchAutoReconnectObd: SwitchCompat
    private lateinit var switchPollEnabledOnly: SwitchCompat
    private lateinit var switchLeanAngleEnabled: SwitchCompat
    private lateinit var switchShiftLights: SwitchCompat
    private lateinit var switchColdRedline: SwitchCompat
    private lateinit var switchDashEcoBar: SwitchCompat
    private lateinit var switchClusterEcoBar: SwitchCompat
    private lateinit var tachStylePreview: HorizontalCurvedRpmBarView
    private lateinit var tvTachStyleDesc: TextView
    private lateinit var btnTachTargetCluster: TextView
    private lateinit var btnTachTargetDashboard: TextView
    private lateinit var btnTachTargetBoth: TextView
    private lateinit var tachStyleButtonsRow1: LinearLayout
    private lateinit var tachStyleButtonsRow2: LinearLayout
    private lateinit var tachAccentRow: LinearLayout
    private val tachStyleButtons = ArrayList<TextView>()
    private val tachAccentButtons = ArrayList<TextView>()
    private enum class TachTarget { CLUSTER, DASHBOARD, BOTH }
    private enum class EditableSlot { DASH_GEAR, CLUSTER_GEAR, CLUSTER_TILE1, CLUSTER_TILE2 }
    private enum class SlotKind { NONE, GEAR, PID }

    private class AdvPidCache {
        var seen: Boolean = false
        var f1: Float = Float.NaN
        var f2: Float = Float.NaN
        var i1: Int = Int.MIN_VALUE
        var i2: Int = Int.MIN_VALUE
        var s1: String? = null
        var unit: Int = 0
        var value: String = "--"
        var sub: String = ""

        fun reset() {
            seen = false
            f1 = Float.NaN
            f2 = Float.NaN
            i1 = Int.MIN_VALUE
            i2 = Int.MIN_VALUE
            s1 = null
            unit = 0
            value = "--"
            sub = ""
        }
    }

    private class AdvCardHolder(
        val item: AdvancedPidItem,
        val valueView: TextView,
        val subView: TextView
    ) {
        val cache = AdvPidCache()
        var appliedValue: String? = null
        var appliedSub: String? = null

        fun reset() {
            cache.reset()
            appliedValue = null
            appliedSub = null
        }
    }

    private class SlotBinding(
        val kind: SlotKind,
        val item: AdvancedPidItem?,
        val label: String
    ) {
        val mode: String = kind.name
        val pidCache = AdvPidCache()
        var gearUseNumber: Boolean? = null
        var gearNumber: Int = Int.MIN_VALUE
        var gearLabel: String? = null
        var gearValue: String = ""

        fun reset() {
            pidCache.reset()
            gearUseNumber = null
            gearNumber = Int.MIN_VALUE
            gearLabel = null
            gearValue = ""
        }
    }

    private class PidRowHolder(
        val code: TextView,
        val name: TextView,
        val value: TextView,
        val hex: TextView
    ) {
        var lastEntry: RawPidEntry? = null
    }

    private var selectedTachTarget: TachTarget = TachTarget.BOTH
    private var lastNegotiatedVideoW: Int = 0
    private var lastNegotiatedVideoH: Int = 0
    private enum class SettingsTab { CONNECT, BIKE, CALIBRATE, DISPLAY, DATA }
    private var activeSettingsTab: SettingsTab = SettingsTab.CONNECT
    private lateinit var settingsScrollRoot: ScrollView
    private lateinit var settingsSaveFooter: View
    private lateinit var btnSettingsTabConnect: TextView
    private lateinit var btnSettingsTabBike: TextView
    private lateinit var btnSettingsTabCalibrate: TextView
    private lateinit var btnSettingsTabDisplay: TextView
    private lateinit var btnSettingsTabData: TextView
    private lateinit var settingsSectionConnect: View
    private lateinit var joyModePopup: View
    private lateinit var ivJoyPopupIcon: ImageView
    private lateinit var tvJoyPopupTitle: TextView
    private lateinit var tvJoyPopupSub: TextView
    private lateinit var switchJoystickEnabled: SwitchCompat
    private lateinit var switchJoystickVolAa: SwitchCompat
    private lateinit var btnJoyDefaultMedia: TextView
    private lateinit var btnJoyDefaultUi: TextView
    private lateinit var tvJoyLastKey: TextView
    private lateinit var settingsSectionBike: View
    private lateinit var settingsSectionCalibrate: View
    private lateinit var settingsSectionDisplay: View
    private lateinit var settingsSectionData: View
    private var clusterTileAddLabel: String = "ADD METRIC"
    private lateinit var tvFuelCalStatus: TextView
    private var lastAlertLevel: ShiftAlertLevel = ShiftAlertLevel.NONE
    private var lastWarmupVis: Int = View.GONE
    private var lastWarmupText: String = ""
    private var lastWarmupColor: Int = 0
    private var lastObdIconColor: Int = 0
    private var lastSettingsObdStatus: String = ""
    private var lastEffectiveTopRpm: Int = 0
    private var lastEffectiveAmberRpm: Int = 0
    private var lastEffectiveRedlineRpm: Int = 0
    private var lastSoftRedlineActive: Boolean = false

    // Cached rendered strings to avoid redundant measure/layout passes at 15 Hz
    private var lastSpeedStr: String = ""
    private var lastGearStr: String = ""
    private var lastScoreStr: String = ""
    private var lastScoreColor: Int = 0
    private var lastThrStr: String = ""
    private var lastOdoStr: String = ""
    private var lastTripAStr: String = ""
    private var lastBattStr: String = ""
    private var lastTempStr: String = ""
    private var lastFuelStr: String = ""
    private var lastRangeStr: String = ""
    private var lastTempColor: Int = 0
    private var lastBattColor: Int = 0
    private var lastDashScoreRaw: Float = Float.NaN
    private var lastDashSpeedRaw: Float = Float.NaN
    private var lastDashSpeedUnit: SpeedUnit? = null
    private var lastDashThrInt: Int = Int.MIN_VALUE
    private var lastDashOdoInt: Int = Int.MIN_VALUE
    private var lastDashTripKm: Float = Float.NaN
    private var lastDashTripUnit: SpeedUnit? = null
    private var lastDashBattVolt: Float = Float.NaN
    private var lastDashTempC: Int = Int.MIN_VALUE
    private var lastDashTempUnit: TempUnit? = null
    private var lastDashTempWarnC: Int = Int.MIN_VALUE
    private var lastDashFuelKmL: Float = Float.NaN
    private var lastDashFuelUnit: FuelUnit? = null
    private var lastDashRangeKm: Int = Int.MIN_VALUE
    private var lastDashRangeUnit: SpeedUnit? = null

    // Cluster diff cache
    private var lastClusterSpeedStr: String = ""
    private var lastClusterGearStr: String = ""
    private var lastClusterGearLabelStr: String = ""
    private var lastClusterSlotMode: String = ""
    private var lastClusterTile1Mode: String = ""
    private var lastClusterTile1LabelStr: String = ""
    private var lastClusterTile1ValueStr: String = ""
    private var lastClusterTile2Mode: String = ""
    private var lastClusterTile2LabelStr: String = ""
    private var lastClusterTile2ValueStr: String = ""
    private var lastClusterThrStr: String = ""
    private var lastDashGearLabelStr: String = ""
    private var lastDashSlotMode: String = ""
    private var lastClusterOdoStr: String = ""
    private var lastClusterTrip1Str: String = ""
    private var lastClusterBattStr: String = ""
    private var lastClusterBattColor: Int = 0
    private var lastClusterTempStr: String = ""
    private var lastClusterTempColor: Int = 0
    private var lastClusterAvgFuelStr: String = ""
    private var lastClusterInstFuelStr: String = ""
    private var lastClusterSpeedRaw: Float = Float.NaN
    private var lastClusterSpeedUnit: SpeedUnit? = null
    private var lastClusterThrInt: Int = Int.MIN_VALUE
    private var lastClusterOdoInt: Int = Int.MIN_VALUE
    private var lastClusterOdoUnit: SpeedUnit? = null
    private var lastClusterTripKm: Float = Float.NaN
    private var lastClusterTripUnit: SpeedUnit? = null
    private var lastClusterBattVolt: Float = Float.NaN
    private var lastClusterTempC: Int = Int.MIN_VALUE
    private var lastClusterTempUnit: TempUnit? = null
    private var lastClusterTempWarnC: Int = Int.MIN_VALUE
    private var lastClusterAvgFuelKmL: Float = Float.NaN
    private var lastClusterAvgFuelUnit: FuelUnit? = null
    private var lastClusterInstFuelKmL: Float = Float.NaN
    private var lastClusterInstFuelUnit: FuelUnit? = null

    // Advanced Cluster summary diff cache
    private var lastAdvSumRpm: Int = Int.MIN_VALUE
    private var lastAdvSumSpeedKmh: Float = Float.NaN
    private var lastAdvSumSpeedUnit: SpeedUnit? = null
    private var lastAdvSumAvgFuelKmL: Float = Float.NaN
    private var lastAdvSumAvgFuelUnit: FuelUnit? = null
    private var lastAdvSumInstFuelKmL: Float = Float.NaN
    private var lastAdvSumInstFuelUnit: FuelUnit? = null
    private var lastAdvSumFuelUsedL: Float = Float.NaN
    private var lastAdvSumAltM: Int? = null
    private var lastAdvHealthSeverity: HealthSeverity? = null
    private var lastAdvHealthTitle: String? = null
    private var lastAdvHealthDetail: String? = null
    private var lastAdvElevGainM: Int = Int.MIN_VALUE
    private var lastAdvSlopePct: Float = Float.NaN

    // Settings diff cache
    private var lastSettingsExportCount: Int = -1
    private var lastTpsPreviewSeen: Boolean = false
    private var lastTpsPreviewMin: Float = Float.NaN
    private var lastTpsPreviewMax: Float = Float.NaN
    private var lastTpsPreviewLive: Float = Float.NaN
    private var lastGearPreviewGears: Int = -1
    private var lastGearPreviewCsv: String? = null
    private var lastGearPreviewLiveActive: Boolean? = null
    private var lastGearPreviewLiveRatio: Float = Float.NaN
    private var gearPreviewBase: String = ""
    private var gearPreviewLiveSuffix: String = ""
    private var lastFuelCalSeen: Boolean = false
    private var lastFuelCalFactor: Float = Float.NaN
    private var lastFuelCalFuel: Float = Float.NaN
    private var lastFuelCalBest: Float = Float.NaN

    // Telemetry tab diff cache
    private var lastTelMaxRpmStr: String = ""
    private var lastTelMaxSpeedStr: String = ""
    private var lastTelPeakTempStr: String = ""
    private var lastTelTripStr: String = ""
    private var lastTelVoltStr: String = ""
    private var lastTelLoadStr: String = ""
    private var lastTelIntakeStr: String = ""
    private var lastTelTimeStr: String = ""
    private var lastPerf060Str: String = ""
    private var lastPerf0100Str: String = ""
    private var lastPerf4080Str: String = ""
    private var lastPerfElevStr: String = ""
    private var lastPerfLeanStr: String = ""

    // Diagnostics diff cache
    private var lastDiagMilFault: Boolean? = null
    private var lastDiagHealthText: String = ""
    private var lastDiagHealthColor: Int = 0
    private var lastDiagAlertVis: Int = -1
    private var lastDiagFuelTrimBadge: String = ""
    private var lastDiagFuelTrimSummary: String = ""
    private var lastDiagFuelTrimColor: Int = 0
    private var lastDiagCrankStr: String = ""
    private var lastDiagCrankColor: Int = 0
    private var lastDiagFreezeStr: String = ""
    private var lastDiagHealthSeverity: HealthSeverity? = null
    private var lastDiagHealthTitle: String? = null
    private var lastDiagHealthDetail: String? = null
    private var lastDiagFuelTrimStatus: FuelTrimStatus? = null
    private var lastDiagFuelTrimSummaryRaw: String? = null
    private var lastDiagCrankWeak: Boolean? = null
    private var lastDiagCrankMinVolt: Float = Float.NaN
    private var lastDiagHealthAlertColor: Int = 0
    private var lastDiagFreezeSeen: Boolean = false
    private var lastDiagFreezeFrame: FreezeFrameSnapshot? = null
    private var lastDiagDtcCodes: List<DtcCode>? = null

    // Telemetry views
    private lateinit var chartRpm: TelemetrySparklineView
    private lateinit var chartSpeed: TelemetrySparklineView
    private lateinit var chartTemp: TelemetrySparklineView
    private lateinit var chartThrottle: TelemetrySparklineView
    private var speedChartBuf: FloatArray = FloatArray(0)
    private var tempChartBuf: FloatArray = FloatArray(0)
    private val chartMinMax: FloatArray = FloatArray(2)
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
    private val pidRowViews = LinkedHashMap<String, PidRowHolder>()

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
    private lateinit var etProfileSpeedScale: EditText
    private lateinit var etProfileSpeedOffset: EditText
    private lateinit var tvSpeedCalPreview: TextView
    private lateinit var etProfileThrMin: EditText
    private lateinit var etProfileThrMax: EditText
    private lateinit var tvTpsCalPreview: TextView
    private lateinit var switchDataLogging: SwitchCompat
    private lateinit var tvExportStatus: TextView
    private lateinit var gearLearnButtonsRow: LinearLayout
    private lateinit var tvGearCalPreview: TextView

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
        themeHelper = BikeThemeHelper(this)
        sensorTracker = BikeSensorTracker(this, settings)

        bindViews()
        clusterTileAddLabel = getString(R.string.bike_cluster_tile_add)
        refreshSlotBindings()
        setupDisplayCutoutInsets()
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
        if (settings.bikeLightMode) {
            applyColorTheme(true)
        }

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
        if (settings.bikeLeanAngleEnabled && activeTab == Tab.TELEMETRY) {
            sensorTracker.start()
        } else {
            sensorTracker.stop()
        }
        clockHandler.removeCallbacks(clockRunnable)
        clockHandler.post(clockRunnable)
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveFullscreen()
        AapService.embeddedProjectionHostActive = true
        projectionController.onResume()
        refreshObdDeviceSummary()
        updateJoystickStatusIcon()
    }

    override fun onStop() {
        clockHandler.removeCallbacks(clockRunnable)
        sensorTracker.stop()
        telemetryRepo.flushPersistentStats()
        projectionController.onStop()
        super.onStop()
    }

    override fun onDestroy() {
        clockHandler.removeCallbacks(clockRunnable)
        clockHandler.removeCallbacks(volDownToggleRunnable)
        clockHandler.removeCallbacks(volUpReconnectRunnable)
        clockHandler.removeCallbacks(joyPrevToggleRunnable)
        cancelCustomJoystickPresses()
        clockHandler.removeCallbacks(hideJoyPopupRunnable)
        try {
            inputManager?.unregisterInputDeviceListener(inputDeviceListener)
        } catch (_: Throwable) {
        }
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

    private fun isExternalInputDevice(dev: InputDevice): Boolean =
        BikeJoystickDevicePolicy.isExternalInputDevice(dev)

    private fun joystickDeviceKey(dev: InputDevice): String =
        BikeJoystickDevicePolicy.deviceKey(dev)

    private fun isJoystickDevice(dev: InputDevice): Boolean =
        BikeJoystickDevicePolicy.isJoystickDevice(dev, settings)

    private fun updateJoystickLearnLabel() {
        if (!::tvJoyLastKey.isInitialized) return
        tvJoyLastKey.text = when {
            joyLearnMode -> "Press a joystick media/vol button..."
            settings.bikeJoystickDeviceKey.isNotBlank() ->
                "Bound: ${settings.bikeJoystickDeviceName.ifBlank { "HID Joystick" }}"
            else -> "Auto-detect (tap to learn joystick)"
        }
    }

    private fun cancelJoystickLearning() {
        if (!joyLearnMode) return
        joyLearnMode = false
        updateJoystickLearnLabel()
    }

    private fun showJoyModePopup(isUiMode: Boolean) {
        if (!::joyModePopup.isInitialized) return
        tvJoyPopupTitle.text = if (isUiMode) "UI MODE" else "MEDIA MODE"
        tvJoyPopupSub.text = if (isUiMode) "Tabs · Scroll · Nav" else "Vol · Tracks · Play"
        val tint = if (isUiMode) themeHelper.amber(isLightMode) else themeHelper.green(isLightMode)
        ImageViewCompat.setImageTintList(ivJoyPopupIcon, ColorStateList.valueOf(tint))
        joyModePopup.animate().cancel()
        joyModePopup.visibility = View.VISIBLE
        joyModePopup.bringToFront()
        joyModePopup.scaleX = 0.94f
        joyModePopup.scaleY = 0.94f
        joyModePopup.alpha = 0f
        joyModePopup.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(140L)
            .start()
        clockHandler.removeCallbacks(hideJoyPopupRunnable)
        clockHandler.postDelayed(hideJoyPopupRunnable, 1_600L)
    }

    private fun handleJoystickContextAction() {
        when (activeTab) {
            Tab.DASHBOARD -> applyTab(Tab.NAVIGATION)
            Tab.NAVIGATION -> applyTab(Tab.DASHBOARD)
            Tab.SETTINGS -> {
                val tabs = SettingsTab.entries
                val idx = tabs.indexOf(activeSettingsTab).coerceAtLeast(0)
                selectSettingsTab(tabs[(idx + 1) % tabs.size])
            }
            Tab.MEDIA -> AapService.sendMediaKey(this, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            else -> applyTab(Tab.DASHBOARD)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val isJoyKey = code == KeyEvent.KEYCODE_VOLUME_UP ||
            code == KeyEvent.KEYCODE_VOLUME_DOWN ||
            code == KeyEvent.KEYCODE_MEDIA_NEXT ||
            code == KeyEvent.KEYCODE_MEDIA_PREVIOUS ||
            code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
            code == KeyEvent.KEYCODE_HEADSETHOOK ||
            code == KeyEvent.KEYCODE_CALL ||
            code == KeyEvent.KEYCODE_ENDCALL

        val dev = event.device
        if (settings.bikeJoystickEnabled && dev != null && isExternalInputDevice(dev)) {
            if (isJoyKey && joyLearnSwallowUp) {
                if (event.action == KeyEvent.ACTION_UP) joyLearnSwallowUp = false
                return true
            }
            if (isJoyKey && joyLearnMode) {
                if (activeTab == Tab.SETTINGS && activeSettingsTab == SettingsTab.CONNECT) {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                        settings.bikeJoystickDeviceKey = joystickDeviceKey(dev)
                        settings.bikeJoystickDeviceName = dev.name ?: "HID Joystick"
                        joyLearnMode = false
                        joyLearnSwallowUp = true
                        updateJoystickLearnLabel()
                        updateJoystickStatusIcon()
                        bikeRoot.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                    }
                    return true
                }
                cancelJoystickLearning()
            }
            if (!isJoystickDevice(dev)) {
                // Preserve the old fall-through for non-joystick devices on shared keys.
                if (isJoyKey) return super.dispatchKeyEvent(event)
            } else {
                if (code == KeyEvent.KEYCODE_MEDIA_PREVIOUS) {
                    com.andrerinas.openheadunit.utils.AppLog.i(
                        "BikeJoy: PREV action=${event.action} repeat=${event.repeatCount} " +
                            "dur=${event.eventTime - event.downTime}ms dev=${event.device?.name}"
                    )
                }
                val customBinding = settings.bikeJoystickBindings[code]
                if (customBinding != null) {
                    handleCustomJoystickKey(event, customBinding)
                    return true
                }
                if (isJoyKey) {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
                        activeTab == Tab.SETTINGS && activeSettingsTab == SettingsTab.CONNECT &&
                        ::tvJoyLastKey.isInitialized
                    ) {
                        val devName = dev.name ?: "External"
                        tvJoyLastKey.text = "Last: ${KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_")} • $devName"
                    }

                    // Always forward call/headset keys straight to Android Auto.
                    if (code == KeyEvent.KEYCODE_CALL ||
                        code == KeyEvent.KEYCODE_ENDCALL ||
                        code == KeyEvent.KEYCODE_HEADSETHOOK
                    ) {
                        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                            AapService.sendMediaKey(this, code)
                        }
                        return true
                    }

                    if (code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
                        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                            if (joystickUiMode) {
                                handleJoystickContextAction()
                            } else {
                                AapService.sendMediaKey(this, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                            }
                        }
                        return true
                    }

                    if (code == KeyEvent.KEYCODE_MEDIA_PREVIOUS) {
                        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                            joyPrevLongPressFired = false
                            clockHandler.removeCallbacks(joyPrevToggleRunnable)
                            clockHandler.postDelayed(joyPrevToggleRunnable, 2_000L)
                        } else if (event.action == KeyEvent.ACTION_UP) {
                            clockHandler.removeCallbacks(joyPrevToggleRunnable)
                            if (!joyPrevLongPressFired) {
                                if (joystickUiMode) {
                                    stepTab(-1)
                                } else {
                                    AapService.sendMediaKey(this, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                                }
                            }
                        }
                        return true
                    }

                    if (code == KeyEvent.KEYCODE_MEDIA_NEXT) {
                        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                            if (joystickUiMode) {
                                stepTab(+1)
                            } else {
                                AapService.sendMediaKey(this, KeyEvent.KEYCODE_MEDIA_NEXT)
                            }
                        }
                        return true
                    }

                    if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
                        if (!joystickUiMode && !settings.bikeJoystickVolumeToAa) {
                            return super.dispatchKeyEvent(event)
                        }
                        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                            if (joystickUiMode) {
                                if (code == KeyEvent.KEYCODE_VOLUME_UP) {
                                    when (activeTab) {
                                        Tab.NAVIGATION -> {
                                            val newMode = projectionController.toggleFitMode()
                                            navigationFitMode = newMode
                                            updateFitModeChip(newMode)
                                        }
                                        Tab.SETTINGS -> settingsScrollRoot.smoothScrollBy(0, -240)
                                        else -> stepTab(+1)
                                    }
                                } else {
                                    when (activeTab) {
                                        Tab.SETTINGS -> settingsScrollRoot.smoothScrollBy(0, 240)
                                        else -> stepTab(-1)
                                    }
                                }
                            } else {
                                AapService.sendMediaKey(this, code, forceToAa = true)
                            }
                        }
                        return true
                    }
                }
            }
        }

        if (code == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                volUpLongPressFired = false
                clockHandler.removeCallbacks(volUpReconnectRunnable)
                clockHandler.postDelayed(volUpReconnectRunnable, 3_000L)
            } else if (event.action == KeyEvent.ACTION_UP) {
                clockHandler.removeCallbacks(volUpReconnectRunnable)
                if (!volUpLongPressFired) {
                    val tabs = Tab.entries
                    val currentIdx = tabs.indexOf(activeTab).coerceAtLeast(0)
                    applyTab(tabs[(currentIdx + 1) % tabs.size])
                }
            }
            // Swallow both DOWN and UP so Android never adjusts volume or shows the volume popup.
            return true
        }
        if (code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                volDownLongPressFired = false
                clockHandler.removeCallbacks(volDownToggleRunnable)
                clockHandler.postDelayed(volDownToggleRunnable, 3_000L)
            } else if (event.action == KeyEvent.ACTION_UP) {
                clockHandler.removeCallbacks(volDownToggleRunnable)
                if (!volDownLongPressFired) {
                    val tabs = Tab.entries
                    val currentIdx = tabs.indexOf(activeTab).coerceAtLeast(0)
                    applyTab(tabs[(currentIdx - 1 + tabs.size) % tabs.size])
                }
            }
            // Swallow both DOWN and UP so Android never adjusts volume or shows the volume popup.
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun handleCustomJoystickKey(event: KeyEvent, binding: BikeJoystickBinding) {
        val code = event.keyCode
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) {
                    joyCustomRunnables.remove(code)?.let { clockHandler.removeCallbacks(it) }
                    joyCustomLongFired.remove(code)
                    val longAction = binding.long
                    val runnable = Runnable {
                        joyCustomRunnables.remove(code)
                        joyCustomLongFired.add(code)
                        bikeRoot.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                        executeJoystickAction(longAction, code, longPress = true)
                    }
                    joyCustomRunnables[code] = runnable
                    clockHandler.postDelayed(runnable, joyCustomLongPressMs)
                }
            }
            KeyEvent.ACTION_UP -> {
                joyCustomRunnables.remove(code)?.let { clockHandler.removeCallbacks(it) }
                val longFired = joyCustomLongFired.remove(code)
                if (!longFired) {
                    executeJoystickAction(binding.short, code, longPress = false)
                }
            }
            KeyEvent.ACTION_CANCEL -> {
                joyCustomRunnables.remove(code)?.let { clockHandler.removeCallbacks(it) }
                joyCustomLongFired.remove(code)
            }
        }
    }

    private fun cancelCustomJoystickPresses() {
        joyCustomRunnables.values.forEach { clockHandler.removeCallbacks(it) }
        joyCustomRunnables.clear()
        joyCustomLongFired.clear()
    }

    private fun executeJoystickAction(action: BikeJoystickAction, keyCode: Int, longPress: Boolean) {
        when (action) {
            BikeJoystickAction.Default -> executeDefaultJoystickAction(keyCode, longPress)
            BikeJoystickAction.DoNothing -> Unit
            BikeJoystickAction.ToggleMode -> toggleJoystickMode(haptic = !longPress)
            BikeJoystickAction.NextTab -> stepTab(+1)
            BikeJoystickAction.PreviousTab -> stepTab(-1)
            is BikeJoystickAction.OpenTab -> applyJoystickTab(action.tab)
            is BikeJoystickAction.AaKey -> sendAaJoystickKey(action.keyCode)
            is BikeJoystickAction.LaunchApp -> {
                if (!AppLauncher.launch(this, action.target)) {
                    Toast.makeText(this, R.string.joystick_buttons_launch_failed, Toast.LENGTH_SHORT).show()
                }
            }
            BikeJoystickAction.ToggleNavigationFit -> {
                val newMode = projectionController.toggleFitMode()
                navigationFitMode = newMode
                updateFitModeChip(newMode)
            }
            BikeJoystickAction.ReconnectObd -> reconnectObdFromJoystick()
            BikeJoystickAction.ToggleTheme -> toggleLightDarkFromJoystick()
        }
    }

    private fun executeDefaultJoystickAction(code: Int, longPress: Boolean) {
        when (code) {
            KeyEvent.KEYCODE_CALL,
            KeyEvent.KEYCODE_ENDCALL,
            KeyEvent.KEYCODE_HEADSETHOOK -> AapService.sendMediaKey(this, code)
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ->
                if (joystickUiMode) handleJoystickContextAction()
                else AapService.sendMediaKey(this, code)
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> when {
                longPress -> toggleJoystickMode(haptic = false)
                joystickUiMode -> stepTab(-1)
                else -> AapService.sendMediaKey(this, code)
            }
            KeyEvent.KEYCODE_MEDIA_NEXT ->
                if (joystickUiMode) stepTab(+1)
                else AapService.sendMediaKey(this, code)
            KeyEvent.KEYCODE_VOLUME_UP -> when {
                joystickUiMode -> when (activeTab) {
                    Tab.NAVIGATION -> {
                        val newMode = projectionController.toggleFitMode()
                        navigationFitMode = newMode
                        updateFitModeChip(newMode)
                    }
                    Tab.SETTINGS -> settingsScrollRoot.smoothScrollBy(0, -240)
                    else -> stepTab(+1)
                }
                settings.bikeJoystickVolumeToAa -> AapService.sendMediaKey(this, code, forceToAa = true)
                else -> adjustSystemVolume(AudioManager.ADJUST_RAISE)
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> when {
                joystickUiMode -> when (activeTab) {
                    Tab.SETTINGS -> settingsScrollRoot.smoothScrollBy(0, 240)
                    else -> stepTab(-1)
                }
                settings.bikeJoystickVolumeToAa -> AapService.sendMediaKey(this, code, forceToAa = true)
                else -> adjustSystemVolume(AudioManager.ADJUST_LOWER)
            }
        }
    }

    private fun sendAaJoystickKey(keyCode: Int) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            AapService.sendMediaKey(this, keyCode, forceToAa = true)
        } else {
            AapService.sendMediaKey(this, keyCode)
        }
    }

    private fun toggleJoystickMode(haptic: Boolean) {
        if (haptic) {
            bikeRoot.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        }
        joystickUiMode = !joystickUiMode
        showJoyModePopup(joystickUiMode)
    }

    private fun stepTab(delta: Int) {
        val tabs = Tab.entries
        val currentIdx = tabs.indexOf(activeTab).coerceAtLeast(0)
        val next = ((currentIdx + delta) % tabs.size + tabs.size) % tabs.size
        applyTab(tabs[next])
    }

    private fun applyJoystickTab(tab: BikeJoystickTab) {
        when (tab) {
            BikeJoystickTab.DASHBOARD -> applyTab(Tab.DASHBOARD)
            BikeJoystickTab.CLUSTER -> applyTab(Tab.CLUSTER)
            BikeJoystickTab.NAVIGATION -> applyTab(Tab.NAVIGATION)
            BikeJoystickTab.ADVANCED_CLUSTER -> applyTab(Tab.ADVANCED_CLUSTER)
            BikeJoystickTab.TELEMETRY -> applyTab(Tab.TELEMETRY)
            BikeJoystickTab.MEDIA -> applyTab(Tab.MEDIA)
            BikeJoystickTab.DIAGNOSTICS -> applyTab(Tab.DIAGNOSTICS)
            BikeJoystickTab.SETTINGS -> applyTab(Tab.SETTINGS)
        }
    }

    private fun reconnectObdFromJoystick() {
        val addr = settings.obdDeviceAddress
        val name = settings.obdDeviceName.ifBlank { "OBD-II" }
        if (addr.isBlank()) {
            Toast.makeText(this, "Select an OBD-II device in Settings first", Toast.LENGTH_SHORT).show()
        } else {
            telemetryRepo.connectBluetooth(addr, name)
            Toast.makeText(this, "Connecting to $name…", Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleLightDarkFromJoystick() {
        val nextLight = !isLightMode
        settings.bikeLightMode = nextLight
        applyColorTheme(nextLight)
        Toast.makeText(
            this,
            if (nextLight) "Light Mode enabled" else "Dark Mode enabled",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun adjustSystemVolume(direction: Int) {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
        } catch (_: Throwable) {
        }
    }

    private fun applyColorTheme(light: Boolean) {
        isLightMode = light
        themeHelper.applyTree(bikeRoot, light, themeSkipIds)
        rpmBarDashboard.setLightMode(light)
        clusterRpmBar.setLightMode(light)
        clusterShiftLights.setLightMode(light)
        clusterEcoIndicator.setLightMode(light)
        dashEcoIndicator.setLightMode(light)
        tachStylePreview.setLightMode(light)
        refreshTachTargetButtonStyles()
        refreshTachStyleButtonStyles()
        refreshTachAccentButtonStyles()
        refreshSettingsTabStyles()
        refreshJoystickModeButtonStyles()
        chartRpm.setLightMode(light)
        chartSpeed.setLightMode(light)
        chartTemp.setLightMode(light)
        chartThrottle.setLightMode(light)
        updateAdvPidPickerChipStyles()
        rebuildGearLearnButtons(currentProfile)
        updateGearCalPreview()
        updateAaCornerMask()

        // Force live dynamic colors to refresh cleanly in the new theme.
        resetRenderCaches()

        updateBottomNavStyles(activeTab)
        renderTelemetry(latestTelemetry, currentProfile)
        renderAaState(latestAaState)
        if (activeTab == Tab.DIAGNOSTICS) {
            renderDiagnostics(latestTelemetry)
        }
    }

    private fun resetRenderCaches() {
        lastTempColor = 0
        lastBattColor = 0
        lastScoreColor = 0
        lastObdIconColor = 0
        lastJoyIconColor = 0
        updateJoystickStatusIcon()
        lastWarmupColor = 0
        lastWarmupVis = -1
        lastAlertLevel = ShiftAlertLevel.NONE
        lastClusterBattColor = 0
        lastClusterTempColor = 0
        lastClusterSpeedStr = ""
        lastClusterGearStr = ""
        lastClusterGearLabelStr = ""
        lastClusterSlotMode = ""
        lastClusterTile1Mode = ""
        lastClusterTile1LabelStr = ""
        lastClusterTile1ValueStr = ""
        lastClusterTile2Mode = ""
        lastClusterTile2LabelStr = ""
        lastClusterTile2ValueStr = ""
        lastClusterThrStr = ""
        lastDashGearLabelStr = ""
        lastDashSlotMode = ""
        lastClusterOdoStr = ""
        lastClusterTrip1Str = ""
        lastClusterBattStr = ""
        lastClusterTempStr = ""
        lastClusterAvgFuelStr = ""
        lastClusterInstFuelStr = ""
        lastSpeedStr = ""
        lastGearStr = ""
        lastScoreStr = ""
        lastThrStr = ""
        lastOdoStr = ""
        lastTripAStr = ""
        lastBattStr = ""
        lastTempStr = ""
        lastFuelStr = ""
        lastRangeStr = ""
        // Raw-value gates (force one clean re-render after theme/profile changes)
        lastDashScoreRaw = Float.NaN
        lastDashSpeedRaw = Float.NaN
        lastDashSpeedUnit = null
        lastDashThrInt = Int.MIN_VALUE
        lastDashOdoInt = Int.MIN_VALUE
        lastDashTripKm = Float.NaN
        lastDashTripUnit = null
        lastDashBattVolt = Float.NaN
        lastDashTempC = Int.MIN_VALUE
        lastDashTempUnit = null
        lastDashTempWarnC = Int.MIN_VALUE
        lastDashFuelKmL = Float.NaN
        lastDashFuelUnit = null
        lastDashRangeKm = Int.MIN_VALUE
        lastDashRangeUnit = null
        lastClusterSpeedRaw = Float.NaN
        lastClusterSpeedUnit = null
        lastClusterThrInt = Int.MIN_VALUE
        lastClusterOdoInt = Int.MIN_VALUE
        lastClusterOdoUnit = null
        lastClusterTripKm = Float.NaN
        lastClusterTripUnit = null
        lastClusterBattVolt = Float.NaN
        lastClusterTempC = Int.MIN_VALUE
        lastClusterTempUnit = null
        lastClusterTempWarnC = Int.MIN_VALUE
        lastClusterAvgFuelKmL = Float.NaN
        lastClusterAvgFuelUnit = null
        lastClusterInstFuelKmL = Float.NaN
        lastClusterInstFuelUnit = null
        dashSlotBinding.reset()
        clusterGearSlotBinding.reset()
        clusterTile1SlotBinding.reset()
        clusterTile2SlotBinding.reset()
        for (holder in pidRowViews.values) {
            holder.lastEntry = null
        }
        // Advanced Cluster caches
        lastAdvSumRpm = Int.MIN_VALUE
        lastAdvSumSpeedKmh = Float.NaN
        lastAdvSumSpeedUnit = null
        lastAdvSumAvgFuelKmL = Float.NaN
        lastAdvSumAvgFuelUnit = null
        lastAdvSumInstFuelKmL = Float.NaN
        lastAdvSumInstFuelUnit = null
        lastAdvSumFuelUsedL = Float.NaN
        lastAdvSumAltM = null
        lastAdvHealthSeverity = null
        lastAdvHealthTitle = null
        lastAdvHealthDetail = null
        lastAdvElevGainM = Int.MIN_VALUE
        lastAdvSlopePct = Float.NaN
        for (holder in advCardViews.values) {
            holder.reset()
        }
        // Settings helper caches
        lastSettingsExportCount = -1
        lastTpsPreviewSeen = false
        lastTpsPreviewMin = Float.NaN
        lastTpsPreviewMax = Float.NaN
        lastTpsPreviewLive = Float.NaN
        lastGearPreviewGears = -1
        lastGearPreviewCsv = null
        lastGearPreviewLiveActive = null
        lastGearPreviewLiveRatio = Float.NaN
        gearPreviewBase = ""
        gearPreviewLiveSuffix = ""
        lastFuelCalSeen = false
        lastFuelCalFactor = Float.NaN
        lastFuelCalFuel = Float.NaN
        lastFuelCalBest = Float.NaN
        lastTelMaxRpmStr = ""
        lastTelMaxSpeedStr = ""
        lastTelPeakTempStr = ""
        lastTelTripStr = ""
        lastTelVoltStr = ""
        lastTelLoadStr = ""
        lastTelIntakeStr = ""
        lastTelTimeStr = ""
        lastPerf060Str = ""
        lastPerf0100Str = ""
        lastPerf4080Str = ""
        lastPerfElevStr = ""
        lastPerfLeanStr = ""
        lastDiagMilFault = null
        lastDiagHealthText = ""
        lastDiagHealthColor = 0
        lastDiagHealthSeverity = null
        lastDiagHealthTitle = null
        lastDiagHealthDetail = null
        lastDiagAlertVis = -1
        lastDiagHealthAlertColor = 0
        lastDiagFuelTrimBadge = ""
        lastDiagFuelTrimSummary = ""
        lastDiagFuelTrimColor = 0
        lastDiagFuelTrimStatus = null
        lastDiagFuelTrimSummaryRaw = null
        lastDiagCrankStr = ""
        lastDiagCrankColor = 0
        lastDiagCrankWeak = null
        lastDiagCrankMinVolt = Float.NaN
        lastDiagFreezeStr = ""
        lastDiagFreezeSeen = false
        lastDiagFreezeFrame = null
        lastDiagDtcCodes = null
        lastSettingsObdStatus = ""
        lastEffectiveTopRpm = 0
        lastEffectiveAmberRpm = 0
        lastEffectiveRedlineRpm = 0
        lastSoftRedlineActive = false
    }

    @Suppress("DEPRECATION")
    private fun applyImmersiveFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val lp = window.attributes
            if (lp.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES) {
                lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                window.attributes = lp
            }
        }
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
        bikeRoot = findViewById(R.id.bike_root)
        bikeTopBar = findViewById(R.id.bike_top_bar)
        bikeTopBarDivider = findViewById(R.id.bike_top_bar_divider)
        bikeBottomNav = findViewById(R.id.bike_bottom_nav)
        tvTopClock = findViewById(R.id.tv_top_clock)
        tvTopVehicle = findViewById(R.id.tv_top_vehicle)
        bikeSideStatusRail = findViewById(R.id.bike_side_status_rail)
        ivSideObdStatus = findViewById(R.id.iv_side_obd_status)
        ivSideAaStatus = findViewById(R.id.iv_side_aa_status)
        ivSideJoyStatus = findViewById(R.id.iv_side_joy_status)
        findViewById<View>(R.id.side_btn_joy_status).setOnClickListener {
            applyTab(Tab.SETTINGS)
            selectSettingsTab(SettingsTab.CONNECT)
        }
        inputManager = getSystemService(Context.INPUT_SERVICE) as? InputManager
        inputManager?.registerInputDeviceListener(inputDeviceListener, clockHandler)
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
        aaCornerMask = findViewById(R.id.aa_corner_mask)

        viewTabDashboard = findViewById(R.id.view_tab_dashboard)
        viewTabCluster = findViewById(R.id.view_tab_cluster)
        viewTabAdvCluster = findViewById(R.id.view_tab_adv_cluster)
        viewTabTelemetry = findViewById(R.id.view_tab_telemetry)
        viewTabMedia = findViewById(R.id.view_tab_media)
        viewTabDiagnostics = findViewById(R.id.view_tab_diagnostics)
        viewTabSettings = findViewById(R.id.view_tab_settings)

        // Advanced Cluster
        tvAdvSumRpm = findViewById(R.id.tv_adv_sum_rpm)
        tvAdvSumSpeed = findViewById(R.id.tv_adv_sum_speed)
        tvAdvSumAvgFuel = findViewById(R.id.tv_adv_sum_avg_fuel)
        tvAdvSumInstFuel = findViewById(R.id.tv_adv_sum_inst_fuel)
        tvAdvSumFuelUsed = findViewById(R.id.tv_adv_sum_fuel_used)
        tvAdvSumAlt = findViewById(R.id.tv_adv_sum_alt)
        advClusterGridContainer = findViewById(R.id.adv_cluster_grid_container)
        tvAdvClusterEmpty = findViewById(R.id.tv_adv_cluster_empty)
        advPidPickerContainer = findViewById(R.id.adv_pid_picker_container)
        tvAdvPidsCount = findViewById(R.id.tv_adv_pids_count)

        // Cluster
        clusterRpmBar = findViewById(R.id.cluster_rpm_bar)
        clusterShiftLights = findViewById(R.id.cluster_shift_lights)
        clusterEcoIndicator = findViewById(R.id.cluster_eco_indicator)
        clusterEcoIndicator.setCompact(false)
        tvClusterSpeed = findViewById(R.id.tv_cluster_speed)
        tvClusterSpeedUnit = findViewById(R.id.tv_cluster_speed_unit)
        cellClusterGear = findViewById(R.id.cell_cluster_gear)
        tvClusterGearLabel = findViewById(R.id.tv_cluster_gear_label)
        tvClusterGear = findViewById(R.id.tv_cluster_gear)
        tvClusterThrottle = findViewById(R.id.tv_cluster_throttle)
        tvClusterOdometer = findViewById(R.id.tv_cluster_odometer)
        tvClusterTrip1 = findViewById(R.id.tv_cluster_trip1)
        tvClusterBattery = findViewById(R.id.tv_cluster_battery)
        tvClusterTemp = findViewById(R.id.tv_cluster_temp)
        tvClusterAvgFuel = findViewById(R.id.tv_cluster_avg_fuel)
        tvClusterInstFuel = findViewById(R.id.tv_cluster_inst_fuel)
        tvClusterTile1Label = findViewById(R.id.tv_cluster_tile1_label)
        tvClusterTile1Value = findViewById(R.id.tv_cluster_tile1_value)
        tvClusterTile2Label = findViewById(R.id.tv_cluster_tile2_label)
        tvClusterTile2Value = findViewById(R.id.tv_cluster_tile2_value)

        findViewById<View>(R.id.side_btn_obd_status).setOnClickListener { applyTab(Tab.DIAGNOSTICS) }
        findViewById<View>(R.id.side_btn_aa_status).setOnClickListener { applyTab(Tab.NAVIGATION) }
        chipBackToSplit.setOnClickListener { applyTab(Tab.DASHBOARD) }
        chipAaFitMode.setOnClickListener {
            val newMode = projectionController.toggleFitMode()
            navigationFitMode = newMode
            updateFitModeChip(newMode)
        }

        // Dashboard
        rpmBarDashboard = findViewById(R.id.rpm_bar_dashboard)
        dashEcoIndicator = findViewById(R.id.dash_eco_indicator)
        dashEcoIndicator.setCompact(true)
        cardDashGear = findViewById(R.id.card_gear)
        slotDashGearChip = findViewById(R.id.slot_dash_gear_chip)
        tvGearLabel = findViewById(R.id.tv_gear_label)
        tvGearValue = findViewById(R.id.tv_gear_value)
        tvDashScore = findViewById(R.id.tv_dash_score)
        tvSpeedValue = findViewById(R.id.tv_speed_value)
        tvSpeedUnit = findViewById(R.id.tv_speed_unit)
        tvSpeedSubline = findViewById(R.id.tv_speed_subline)
        tvDashOdo = findViewById(R.id.tv_dash_odo)
        tvDashTripA = findViewById(R.id.tv_dash_trip_a)
        tvDashBatt = findViewById(R.id.tv_dash_batt)
        tvDashThr = findViewById(R.id.tv_dash_thr)
        tvTempValue = findViewById(R.id.tv_temp_value)
        tvFuelValue = findViewById(R.id.tv_fuel_value)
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
        etProfileSpeedScale = findViewById(R.id.et_profile_speed_scale)
        etProfileSpeedOffset = findViewById(R.id.et_profile_speed_offset)
        tvSpeedCalPreview = findViewById(R.id.tv_speed_cal_preview)
        etProfileThrMin = findViewById(R.id.et_profile_thr_min)
        etProfileThrMax = findViewById(R.id.et_profile_thr_max)
        tvTpsCalPreview = findViewById(R.id.tv_tps_cal_preview)
        switchDataLogging = findViewById(R.id.switch_data_logging)
        tvExportStatus = findViewById(R.id.tv_export_status)
        gearLearnButtonsRow = findViewById(R.id.gear_learn_buttons_row)
        tvGearCalPreview = findViewById(R.id.tv_gear_cal_preview)
        viewShiftAlertBar = findViewById(R.id.view_shift_alert_bar)
        tvTopWarmupPill = findViewById(R.id.tv_top_warmup_pill)
        tvAdvHealthTitle = findViewById(R.id.tv_adv_health_title)
        tvAdvHealthDetail = findViewById(R.id.tv_adv_health_detail)
        tvAdvElevSlope = findViewById(R.id.tv_adv_elev_slope)
        tvPerf060 = findViewById(R.id.tv_perf_0_60)
        tvPerf0100 = findViewById(R.id.tv_perf_0_100)
        tvPerf4080 = findViewById(R.id.tv_perf_40_80)
        tvPerfElev = findViewById(R.id.tv_perf_elev)
        tvPerfLean = findViewById(R.id.tv_perf_lean)
        tvDiagHealthVerdict = findViewById(R.id.tv_diag_health_verdict)
        tvDiagHealthAlert = findViewById(R.id.tv_diag_health_alert)
        tvDiagFuelTrimBadge = findViewById(R.id.tv_diag_fuel_trim_badge)
        tvDiagFuelTrimSummary = findViewById(R.id.tv_diag_fuel_trim_summary)
        tvDiagCrankStatus = findViewById(R.id.tv_diag_crank_status)
        tvDiagFreezeFrame = findViewById(R.id.tv_diag_freeze_frame)
        switchShiftAlert = findViewById(R.id.switch_shift_alert)
        switchAutoReconnectObd = findViewById(R.id.switch_auto_reconnect_obd)
        switchPollEnabledOnly = findViewById(R.id.switch_poll_enabled_only)
        switchLeanAngleEnabled = findViewById(R.id.switch_lean_angle_enabled)
        switchShiftLights = findViewById(R.id.switch_shift_lights)
        switchColdRedline = findViewById(R.id.switch_cold_redline)
        switchDashEcoBar = findViewById(R.id.switch_dash_eco_bar)
        switchClusterEcoBar = findViewById(R.id.switch_cluster_eco_bar)
        tachStylePreview = findViewById(R.id.tach_style_preview)
        tvTachStyleDesc = findViewById(R.id.tv_tach_style_desc)
        btnTachTargetCluster = findViewById(R.id.btn_tach_target_cluster)
        btnTachTargetDashboard = findViewById(R.id.btn_tach_target_dashboard)
        btnTachTargetBoth = findViewById(R.id.btn_tach_target_both)
        settingsScrollRoot = findViewById(R.id.settings_scroll_root)
        settingsSaveFooter = findViewById(R.id.settings_save_footer)
        btnSettingsTabConnect = findViewById(R.id.btn_settings_tab_connect)
        btnSettingsTabBike = findViewById(R.id.btn_settings_tab_bike)
        btnSettingsTabCalibrate = findViewById(R.id.btn_settings_tab_calibrate)
        btnSettingsTabDisplay = findViewById(R.id.btn_settings_tab_display)
        btnSettingsTabData = findViewById(R.id.btn_settings_tab_data)
        settingsSectionConnect = findViewById(R.id.settings_section_connect)
        joyModePopup = findViewById(R.id.joy_mode_popup)
        ivJoyPopupIcon = findViewById(R.id.iv_joy_popup_icon)
        tvJoyPopupTitle = findViewById(R.id.tv_joy_popup_title)
        tvJoyPopupSub = findViewById(R.id.tv_joy_popup_sub)
        switchJoystickEnabled = findViewById(R.id.switch_joystick_enabled)
        switchJoystickVolAa = findViewById(R.id.switch_joystick_vol_aa)
        btnJoyDefaultMedia = findViewById(R.id.btn_joy_default_media)
        btnJoyDefaultUi = findViewById(R.id.btn_joy_default_ui)
        tvJoyLastKey = findViewById(R.id.tv_joy_last_key)
        settingsSectionBike = findViewById(R.id.settings_section_bike)
        settingsSectionCalibrate = findViewById(R.id.settings_section_calibrate)
        settingsSectionDisplay = findViewById(R.id.settings_section_display)
        settingsSectionData = findViewById(R.id.settings_section_data)
        tachStyleButtonsRow1 = findViewById(R.id.tach_style_buttons_row_1)
        tachStyleButtonsRow2 = findViewById(R.id.tach_style_buttons_row_2)
        tachAccentRow = findViewById(R.id.tach_accent_row)
        tvFuelCalStatus = findViewById(R.id.tv_fuel_cal_status)
    }

    private fun setupDisplayCutoutInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(bikeRoot) { _, insets ->
            val cutout = insets.displayCutout
            val newLeft = cutout?.safeInsetLeft ?: 0
            val newRight = cutout?.safeInsetRight ?: 0
            if (newLeft != cutoutInsetLeftPx || newRight != cutoutInsetRightPx) {
                cutoutInsetLeftPx = newLeft
                cutoutInsetRightPx = newRight
                applyCutoutSafePadding()
                if (activeTab == Tab.DASHBOARD || activeTab == Tab.NAVIGATION) {
                    updateAaContainerLayout(activeTab)
                }
            }
            insets
        }
        applyCutoutSafePadding()
        ViewCompat.requestApplyInsets(bikeRoot)
    }

    private fun applyCutoutSafePadding() {
        val d = resources.displayMetrics.density
        val pad10 = (10f * d).toInt()
        val pad8 = (8f * d).toInt()
        val pad6 = (6f * d).toInt()
        val pad4 = (4f * d).toInt()
        val safeL = cutoutInsetLeftPx
        val safeR = cutoutInsetRightPx

        bikeTopBar.setPadding(
            maxOf(pad10, safeL + pad4),
            bikeTopBar.paddingTop,
            maxOf(pad10, safeR + pad4),
            bikeTopBar.paddingBottom
        )
        bikeBottomNav.setPadding(safeL, 0, safeR, 0)

        viewTabDashboard.setPadding(maxOf(pad4, safeL), pad4, maxOf(pad4, safeR), pad4)
        viewTabCluster.setPadding(safeL, 0, safeR, 0)
        viewTabAdvCluster.setPadding(maxOf(pad8, safeL), pad6, maxOf(pad8, safeR), pad6)
        viewTabTelemetry.setPadding(maxOf(pad8, safeL), pad6, maxOf(pad8, safeR), pad6)
        viewTabMedia.setPadding(maxOf(pad10, safeL), pad10, maxOf(pad10, safeR), pad10)
        viewTabDiagnostics.setPadding(maxOf(pad8, safeL), pad6, maxOf(pad8, safeR), pad6)
        viewTabSettings.setPadding(safeL, 0, safeR, 0)

        val chipLp = aaNavChipsRow.layoutParams as? FrameLayout.LayoutParams
        if (chipLp != null) {
            // Generous top/left inset so circular Fit/Fill & Split View buttons never clip the bezel/top border.
            chipLp.leftMargin = maxOf((12f * d).toInt(), safeL + (10f * d).toInt())
            chipLp.topMargin = (14f * d).toInt()
            aaNavChipsRow.layoutParams = chipLp
        }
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
                Tab.ADVANCED_CLUSTER,
                findViewById(R.id.tab_adv_cluster),
                findViewById(R.id.tab_ind_adv_cluster),
                findViewById(R.id.tab_icon_adv_cluster),
                findViewById(R.id.tab_label_adv_cluster)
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
        val style = TachometerStyle.fromId(settings.bikeDashTachStyle)
        val accent = TachAccentColor.fromId(settings.bikeTachAccentColor)
        rpmBarDashboard.setStyle(style)
        rpmBarDashboard.setAccentColor(accent)
        rpmBarDashboard.setShowRpmReadout(true)
        findViewById<View>(R.id.card_dash_odo).setOnClickListener {
            showEditOdometerDialog()
        }
        dashEcoIndicator.visibility = if (settings.bikeDashEcoBarEnabled) View.VISIBLE else View.GONE
        cardDashGear.setOnClickListener {
            showSlotPickerDialog(EditableSlot.DASH_GEAR)
        }
        findViewById<View>(R.id.cell_dash_avg_fuel).setOnClickListener {
            showResetAvgFuelDialog()
        }
        findViewById<View>(R.id.card_dash_trip_a).setOnClickListener {
            AlertDialog.Builder(this, themeHelper.dialogStyle(isLightMode))
                .setTitle(R.string.bike_cluster_reset_trip1_title)
                .setMessage(R.string.bike_cluster_reset_trip_msg)
                .setNegativeButton(R.string.bike_cancel, null)
                .setPositiveButton(R.string.bike_reset) { _, _ ->
                    telemetryRepo.resetTrip1()
                }
                .show()
        }
        applyProfileToDashboard(currentProfile)
    }

    private fun setupClusterViews() {
        val accent = TachAccentColor.fromId(settings.bikeTachAccentColor)
        clusterRpmBar.setStyle(TachometerStyle.fromId(settings.bikeClusterTachStyle))
        clusterRpmBar.setAccentColor(accent)
        clusterRpmBar.setProfile(currentProfile.topRpm, currentProfile.amberRpm, currentProfile.redlineRpm)
        clusterShiftLights.setProfile(currentProfile.topRpm, currentProfile.amberRpm, currentProfile.redlineRpm)
        clusterShiftLights.setLightMode(isLightMode)
        clusterShiftLights.setEnabledStrip(settings.bikeShiftLightsEnabled)

        findViewById<View>(R.id.cell_cluster_odometer).setOnClickListener {
            showEditOdometerDialog()
        }
        clusterEcoIndicator.visibility = if (settings.bikeClusterEcoBarEnabled) View.VISIBLE else View.GONE
        cellClusterGear.setOnClickListener {
            showSlotPickerDialog(EditableSlot.CLUSTER_GEAR)
        }
        findViewById<View>(R.id.cell_cluster_tile1).setOnClickListener {
            showSlotPickerDialog(EditableSlot.CLUSTER_TILE1)
        }
        findViewById<View>(R.id.cell_cluster_tile2).setOnClickListener {
            showSlotPickerDialog(EditableSlot.CLUSTER_TILE2)
        }
        findViewById<View>(R.id.cell_cluster_avg_fuel).setOnClickListener {
            showResetAvgFuelDialog()
        }
        findViewById<View>(R.id.cell_cluster_trip1).setOnClickListener {
            AlertDialog.Builder(this, themeHelper.dialogStyle(isLightMode))
                .setTitle(R.string.bike_cluster_reset_trip1_title)
                .setMessage(R.string.bike_cluster_reset_trip_msg)
                .setNegativeButton(R.string.bike_cancel, null)
                .setPositiveButton(R.string.bike_reset) { _, _ ->
                    telemetryRepo.resetTrip1()
                }
                .show()
        }
    }

    private fun showResetAvgFuelDialog() {
        AlertDialog.Builder(this, themeHelper.dialogStyle(isLightMode))
            .setTitle(R.string.bike_cluster_reset_avg_title)
            .setMessage(R.string.bike_cluster_reset_avg_msg)
            .setNegativeButton(R.string.bike_cancel, null)
            .setPositiveButton(R.string.bike_reset) { _, _ ->
                telemetryRepo.resetAvgFuel()
            }
            .show()
    }

    private fun showResetFuelUsedDialog() {
        AlertDialog.Builder(this, themeHelper.dialogStyle(isLightMode))
            .setTitle(R.string.bike_cluster_reset_fuel_used_title)
            .setMessage(R.string.bike_cluster_reset_fuel_used_msg)
            .setNegativeButton(R.string.bike_cancel, null)
            .setPositiveButton(R.string.bike_reset) { _, _ ->
                telemetryRepo.resetFuelUsed()
            }
            .show()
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
            setTextColor(themeHelper.textPrimary(isLightMode))
            setHintTextColor(themeHelper.textMuted(isLightMode))
            setBackgroundResource(R.drawable.bike_input_bg)
            val padH = (12f * resources.displayMetrics.density).toInt()
            val padV = (10f * resources.displayMetrics.density).toInt()
            setPadding(padH, padV, padH, padV)
        }
        if (isLightMode) {
            themeHelper.applyTree(input, true)
        }
        val wrapper = FrameLayout(this).apply {
            val pad = (18f * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        AlertDialog.Builder(this, themeHelper.dialogStyle(isLightMode))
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
        findViewById<View>(R.id.btn_imu_calibrate).setOnClickListener {
            if (!settings.bikeLeanAngleEnabled) {
                Toast.makeText(this, "Enable Lean Angle Sensor in Settings first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            sensorTracker.calibrateZero()
            Toast.makeText(this, "Lean angle zeroed to current upright position", Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.btn_telem_history).setOnClickListener {
            showRideHistoryDialog()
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

    private fun updateFuelCalStatus() {
        val factor = settings.bikeFuelCorrectionFactor
        val fuel = latestTelemetry.tripFuelUsedL
        val best = latestTelemetry.best0to60Sec
        if (lastFuelCalSeen && factor == lastFuelCalFactor && fuel == lastFuelCalFuel && best == lastFuelCalBest) {
            return
        }
        lastFuelCalSeen = true
        lastFuelCalFactor = factor
        lastFuelCalFuel = fuel
        lastFuelCalBest = best
        tvFuelCalStatus.text = String.format(
            Locale.US,
            "Fuel Correction: %.2f× · Tank Used: %.2f L · 0–60 Best: %s",
            factor,
            fuel,
            if (best > 0f) String.format(Locale.US, "%.1fs", best) else "--"
        )
    }

    private fun showFillUpDialog() {
        if (latestTelemetry.connectionState == ObdConnectionState.DEMO) {
            Toast.makeText(this, "Fill-up calibration is unavailable in Demo Mode", Toast.LENGTH_SHORT).show()
            return
        }
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            hint = "Liters pumped (e.g. 9.4)"
            setTextColor(themeHelper.textPrimary(isLightMode))
            setHintTextColor(themeHelper.textMuted(isLightMode))
            val pad = (16f * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val est = String.format(Locale.US, "%.2f L", latestTelemetry.tripFuelUsedL)
        AlertDialog.Builder(this, themeHelper.dialogStyle(isLightMode))
            .setTitle("Full Tank Fill-Up Calibration")
            .setMessage("OBD estimated $est used since last reset. Enter actual liters pumped to calibrate exact km/L:")
            .setView(input)
            .setNegativeButton(R.string.bike_cancel, null)
            .setPositiveButton("Calibrate & Reset") { _, _ ->
                val liters = input.text.toString().toFloatOrNull() ?: return@setPositiveButton
                val newF = telemetryRepo.recordFullTankFillUp(liters)
                if (newF != null) {
                    updateFuelCalStatus()
                    Toast.makeText(this, String.format(Locale.US, "Calibrated! Factor: %.2f×", newF), Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, "Enter a valid amount (0.5–40 L)", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    private fun showServiceTrackerDialog() {
        val statuses = telemetryRepo.getServiceStatuses()
        val lines = statuses.map { s ->
            val rem = s.remainingKm.toInt()
            val badge = when {
                s.overdue -> "OVERDUE by ${-rem} km"
                s.dueSoon -> "DUE SOON ($rem km left)"
                else -> "$rem km left"
            }
            "${s.spec.label} (${s.spec.intervalKm} km) — $badge"
        }.toTypedArray()
        AlertDialog.Builder(this, themeHelper.dialogStyle(isLightMode))
            .setTitle("Service Tracker (ODO ${latestTelemetry.odometerKm.toInt()} km)")
            .setItems(lines) { _, which ->
                val picked = statuses[which]
                AlertDialog.Builder(this, themeHelper.dialogStyle(isLightMode))
                    .setTitle("Mark ${picked.spec.label} Done?")
                    .setMessage("Resets countdown from current ODO (${latestTelemetry.odometerKm.toInt()} km).")
                    .setNegativeButton(R.string.bike_cancel, null)
                    .setPositiveButton("Mark Done") { _, _ ->
                        telemetryRepo.markServiceDone(picked.spec.id)
                        Toast.makeText(this, "${picked.spec.label} reset!", Toast.LENGTH_SHORT).show()
                    }
                    .show()
            }
            .setPositiveButton("Close", null)
            .show()
    }

    private fun showRideHistoryDialog() {
        val rides = telemetryRepo.getRideHistory()
        if (rides.isEmpty()) {
            AlertDialog.Builder(this, themeHelper.dialogStyle(isLightMode))
                .setTitle("Ride History")
                .setMessage("No completed rides saved yet. Rides save automatically on ignition-off or disconnect (>= 0.2 km or >= 1 min).")
                .setPositiveButton("Close", null)
                .show()
            return
        }
        val fmt = SimpleDateFormat("dd MMM HH:mm", Locale.US)
        val lines = rides.map { r ->
            val mins = (r.durationSec / 60L).coerceAtLeast(1L)
            String.format(
                Locale.US,
                "%s · %.1f km · %dm · %.1f km/L · %.1f/10 · Peak %d km/h · +%dm",
                fmt.format(Date(r.timestampMs)), r.distanceKm, mins, r.avgFuelKmL, r.rideScore, r.maxSpeedKmh, r.elevGainM
            )
        }.toTypedArray()
        AlertDialog.Builder(this, themeHelper.dialogStyle(isLightMode))
            .setTitle("Saved Rides (${rides.size})")
            .setItems(lines, null)
            .setNegativeButton("Clear All") { _, _ ->
                telemetryRepo.clearRideHistory()
                Toast.makeText(this, "Ride history cleared", Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton("Close", null)
            .show()
    }

    private fun shareDiagnosticReport() {
        val t = latestTelemetry
        val sb = StringBuilder()
        sb.appendLine("BikePilot Diagnostic Report — ${currentProfile.vehicleName}")
        sb.appendLine("ODO: ${t.odometerKm.toInt()} km | Trip: ${String.format(Locale.US, "%.1f", t.tripDistanceKm)} km")
        sb.appendLine("Health: ${t.healthVerdict.title} (${t.healthVerdict.detail})")
        sb.appendLine("Warm-Up: ${t.warmUp.label} (${t.warmUp.progressPct}%) | Voltage: ${String.format(Locale.US, "%.2fV", t.batteryVoltageV)}")
        t.advanced.ltftPct?.let { sb.appendLine("LTFT: ${String.format(Locale.US, "%+.1f%%", it)}") }
        t.advanced.stftPct?.let { sb.appendLine("STFT: ${String.format(Locale.US, "%+.1f%%", it)}") }
        t.freezeFrame?.let { ff ->
            ff.vin?.let { sb.appendLine("VIN: $it") }
            ff.freezeDtc?.let { sb.appendLine("Freeze DTC: $it") }
        }
        if (t.dtcCodes.isEmpty()) {
            sb.appendLine("DTCs: None stored")
        } else {
            sb.appendLine("DTCs:")
            for (d in t.dtcCodes) sb.appendLine(" - ${d.code}: ${d.description}")
        }
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "BikePilot Diagnostic Report")
            putExtra(Intent.EXTRA_TEXT, sb.toString())
        }
        startActivity(Intent.createChooser(shareIntent, "Share Diagnostic Report"))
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
            AlertDialog.Builder(this, themeHelper.dialogStyle(isLightMode))
                .setTitle(R.string.bike_diag_clear_confirm_title)
                .setMessage(R.string.bike_diag_clear_confirm_msg)
                .setNegativeButton(R.string.bike_cancel, null)
                .setPositiveButton(R.string.bike_clear) { _, _ ->
                    telemetryRepo.clearDtcs()
                }
                .show()
        }
        findViewById<View>(R.id.btn_share_diag).setOnClickListener {
            shareDiagnosticReport()
        }
    }

    private fun setupSettingsViews() {
        setupSettingsTabs()
        setupJoystickSettings()
        switchShiftAlert.isChecked = settings.bikeShiftAlertEnabled
        switchShiftAlert.setOnCheckedChangeListener { _, isChecked ->
            settings.bikeShiftAlertEnabled = isChecked
        }
        switchAutoReconnectObd.isChecked = settings.bikeAutoReconnectObd
        switchAutoReconnectObd.setOnCheckedChangeListener { _, isChecked ->
            settings.bikeAutoReconnectObd = isChecked
        }
        switchPollEnabledOnly.isChecked = settings.bikePollOnlyEnabledPids
        switchPollEnabledOnly.setOnCheckedChangeListener { _, isChecked ->
            settings.bikePollOnlyEnabledPids = isChecked
            telemetryRepo.refreshSecondaryPidFilter()
        }
        switchLeanAngleEnabled.isChecked = settings.bikeLeanAngleEnabled
        switchLeanAngleEnabled.setOnCheckedChangeListener { _, isChecked ->
            settings.bikeLeanAngleEnabled = isChecked
            if (isChecked) {
                if (activeTab == Tab.TELEMETRY) {
                    sensorTracker.start()
                }
            } else {
                sensorTracker.stop()
                tvPerfLean.text = "OFF"
                lastPerfLeanStr = "OFF"
            }
        }
        switchShiftLights.isChecked = settings.bikeShiftLightsEnabled
        switchShiftLights.setOnCheckedChangeListener { _, isChecked ->
            settings.bikeShiftLightsEnabled = isChecked
            clusterShiftLights.setEnabledStrip(isChecked)
        }
        switchColdRedline.isChecked = settings.bikeDynamicColdRedline
        switchColdRedline.setOnCheckedChangeListener { _, isChecked ->
            settings.bikeDynamicColdRedline = isChecked
            lastEffectiveTopRpm = 0
            renderTelemetry(latestTelemetry, currentProfile)
        }
        switchDashEcoBar.isChecked = settings.bikeDashEcoBarEnabled
        switchDashEcoBar.setOnCheckedChangeListener { _, isChecked ->
            settings.bikeDashEcoBarEnabled = isChecked
            dashEcoIndicator.visibility = if (isChecked) View.VISIBLE else View.GONE
            if (isChecked) renderTelemetry(latestTelemetry, currentProfile)
        }
        switchClusterEcoBar.isChecked = settings.bikeClusterEcoBarEnabled
        switchClusterEcoBar.setOnCheckedChangeListener { _, isChecked ->
            settings.bikeClusterEcoBarEnabled = isChecked
            clusterEcoIndicator.visibility = if (isChecked) View.VISIBLE else View.GONE
            if (isChecked) renderTelemetry(latestTelemetry, currentProfile)
        }
        setupTachStylePicker()
        findViewById<View>(R.id.btn_fillup_calibrate).setOnClickListener { showFillUpDialog() }
        findViewById<View>(R.id.btn_service_tracker).setOnClickListener { showServiceTrackerDialog() }
        findViewById<View>(R.id.btn_ride_history).setOnClickListener { showRideHistoryDialog() }
        findViewById<View>(R.id.btn_reset_accel_bests).setOnClickListener {
            telemetryRepo.resetAccelBests()
            Toast.makeText(this, "Acceleration best times reset", Toast.LENGTH_SHORT).show()
        }
        updateFuelCalStatus()

        // Protocol spinner
        val protoAdapter = createThemedSpinnerAdapter(obdProtocolOptions.map { it.second })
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

        // Speedometer calibration controls
        val calWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                updateSpeedCalPreview()
            }
        }
        etProfileSpeedScale.addTextChangedListener(calWatcher)
        etProfileSpeedOffset.addTextChangedListener(calWatcher)

        findViewById<View>(R.id.btn_speed_scale_minus).setOnClickListener {
            val currentPct = etProfileSpeedScale.text.toString().toFloatOrNull() ?: 100f
            val next = (currentPct - 1f).coerceIn(50f, 150f)
            etProfileSpeedScale.setText(String.format(Locale.US, "%.1f", next))
        }
        findViewById<View>(R.id.btn_speed_scale_plus).setOnClickListener {
            val currentPct = etProfileSpeedScale.text.toString().toFloatOrNull() ?: 100f
            val next = (currentPct + 1f).coerceIn(50f, 150f)
            etProfileSpeedScale.setText(String.format(Locale.US, "%.1f", next))
        }
        findViewById<View>(R.id.btn_speed_offset_minus).setOnClickListener {
            val currentOff = etProfileSpeedOffset.text.toString().toFloatOrNull() ?: 0f
            val next = (currentOff - 1f).coerceIn(-30f, 30f)
            etProfileSpeedOffset.setText(String.format(Locale.US, "%.1f", next))
        }
        findViewById<View>(R.id.btn_speed_offset_plus).setOnClickListener {
            val currentOff = etProfileSpeedOffset.text.toString().toFloatOrNull() ?: 0f
            val next = (currentOff + 1f).coerceIn(-30f, 30f)
            etProfileSpeedOffset.setText(String.format(Locale.US, "%.1f", next))
        }
        findViewById<View>(R.id.btn_speed_cal_reset).setOnClickListener {
            etProfileSpeedScale.setText("100.0")
            etProfileSpeedOffset.setText("0.0")
        }

        setupAdvancedPidSelector()
        setupThrottleCalibrationAndExport()
        setupGearRatioCalibration()
    }

    private fun setupGearRatioCalibration() {
        findViewById<View>(R.id.btn_gear_cal_reset).setOnClickListener {
            telemetryRepo.resetGearRatiosToDefault()
            updateGearCalPreview()
            Toast.makeText(this, "Gear ratios reset to Scram 411 factory defaults", Toast.LENGTH_SHORT).show()
        }
        rebuildGearLearnButtons(currentProfile)
        updateGearCalPreview()
    }

    private fun rebuildGearLearnButtons(profile: VehicleProfile) {
        gearLearnButtonsRow.removeAllViews()
        val count = profile.totalGears.coerceIn(1, 8)
        val d = resources.displayMetrics.density
        val margin = (2.5f * d).toInt()
        for (g in 1..count) {
            val btn = TextView(this).apply {
                text = "Learn G$g"
                textSize = 9.2f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                maxLines = 1
                isClickable = true
                isFocusable = true
                tag = "bg_btn_secondary"
                background = themeHelper.btnSecondaryBg(isLightMode).let {
                    it.constantState?.newDrawable()?.mutate() ?: it
                }
                setTextColor(themeHelper.textPrimary(isLightMode))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    setMargins(margin, 0, margin, 0)
                }
                setOnClickListener {
                    val learned = telemetryRepo.learnGearRatio(g)
                    if (learned == null) {
                        Toast.makeText(
                            this@BikeDashboardActivity,
                            "Ride steadily above 8 km/h in G$g to learn ratio",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        updateGearCalPreview()
                        Toast.makeText(
                            this@BikeDashboardActivity,
                            String.format(Locale.US, "Saved G%d ratio: %.1f RPM/km/h", g, learned),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
            gearLearnButtonsRow.addView(btn)
        }
    }

    private fun updateGearCalPreview() {
        val gears = currentProfile.totalGears
        val csv = currentProfile.gearRatiosCsv
        val rawSpeed = latestTelemetry.rawSpeedKmh
        val rpm = latestTelemetry.rpm
        val liveActive = rawSpeed >= 4f && rpm >= 800
        val liveRatio = if (liveActive) rpm / rawSpeed else 0f
        var changed = false
        if (lastGearPreviewGears != gears || lastGearPreviewCsv != csv) {
            lastGearPreviewGears = gears
            lastGearPreviewCsv = csv
            val ratios = BikeCalculations.resolveGearRatios(currentProfile)
            gearPreviewBase = ratios.mapIndexed { idx, r ->
                String.format(Locale.US, "G%d %.1f", idx + 1, r)
            }.joinToString(" · ")
            changed = true
        }
        if (lastGearPreviewLiveActive != liveActive || (liveActive && liveRatio != lastGearPreviewLiveRatio)) {
            lastGearPreviewLiveActive = liveActive
            lastGearPreviewLiveRatio = liveRatio
            gearPreviewLiveSuffix = if (liveActive) {
                String.format(Locale.US, "  |  live: %.1f", liveRatio)
            } else {
                ""
            }
            changed = true
        }
        if (changed) {
            tvGearCalPreview.text = gearPreviewBase + gearPreviewLiveSuffix
        }
    }

    private fun setupThrottleCalibrationAndExport() {
        val tpsWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                updateTpsCalPreview()
            }
        }
        etProfileThrMin.addTextChangedListener(tpsWatcher)
        etProfileThrMax.addTextChangedListener(tpsWatcher)

        findViewById<View>(R.id.btn_tps_set_min).setOnClickListener {
            val raw = latestTelemetry.rawThrottlePct.coerceIn(0f, 60f)
            etProfileThrMin.setText(String.format(Locale.US, "%.1f", raw))
            Toast.makeText(this, "Idle set to ${String.format(Locale.US, "%.1f%%", raw)} — tap Save & Apply", Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.btn_tps_set_max).setOnClickListener {
            val minV = etProfileThrMin.text.toString().toFloatOrNull() ?: 0f
            val raw = latestTelemetry.rawThrottlePct.coerceIn(minV + 5f, 100f)
            etProfileThrMax.setText(String.format(Locale.US, "%.1f", raw))
            Toast.makeText(this, "Full WOT set to ${String.format(Locale.US, "%.1f%%", raw)} — tap Save & Apply", Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.btn_tps_cal_reset).setOnClickListener {
            etProfileThrMin.setText("0.0")
            etProfileThrMax.setText("100.0")
        }

        switchDataLogging.isChecked = settings.bikeDataLoggingEnabled
        switchDataLogging.setOnCheckedChangeListener { _, isChecked ->
            settings.bikeDataLoggingEnabled = isChecked
        }
        findViewById<View>(R.id.btn_export_clear).setOnClickListener {
            telemetryRepo.dataLogger.clear()
            lastSettingsExportCount = 0
            tvExportStatus.text = "0 rows logged"
            Toast.makeText(this, "Ride log cleared", Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.btn_export_csv).setOnClickListener {
            exportRideData(asJson = false)
        }
        findViewById<View>(R.id.btn_export_json).setOnClickListener {
            exportRideData(asJson = true)
        }
    }

    private fun updateTpsCalPreview() {
        val minP = (etProfileThrMin.text.toString().toFloatOrNull() ?: 0f).coerceIn(0f, 60f)
        val maxP = (etProfileThrMax.text.toString().toFloatOrNull() ?: 100f).coerceIn(minP + 5f, 100f)
        val liveRaw = latestTelemetry.rawThrottlePct
        if (lastTpsPreviewSeen && minP == lastTpsPreviewMin && maxP == lastTpsPreviewMax && liveRaw == lastTpsPreviewLive) {
            return
        }
        lastTpsPreviewSeen = true
        lastTpsPreviewMin = minP
        lastTpsPreviewMax = maxP
        lastTpsPreviewLive = liveRaw
        tvTpsCalPreview.text = String.format(
            Locale.US,
            "Raw %.1f%% → 0%%  |  Raw %.1f%% → 100%%  (live raw: %.1f%%)",
            minP, maxP, liveRaw
        )
    }

    private fun exportRideData(asJson: Boolean) {
        val logger = telemetryRepo.dataLogger
        if (logger.count == 0) {
            Toast.makeText(this, "No ride data logged yet — connect OBD-II or Demo first", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val ext = if (asJson) "json" else "csv"
            val mime = if (asJson) "application/json" else "text/csv"
            val content = if (asJson) logger.exportJson(currentProfile, latestTelemetry) else logger.exportCsv()
            val dir = File(getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS), "bikepilot_logs").apply { mkdirs() }
            val file = File(dir, "bikepilot_ride_$stamp.$ext")
            file.writeText(content)
            lastSettingsExportCount = -1
            tvExportStatus.text = "Saved ${file.name} (${logger.count} rows)"

            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "BikePilot Ride Telemetry ($stamp)")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "Share Ride Data for AI"))
        } catch (e: Exception) {
            Toast.makeText(this, "Export failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun setupAdvancedPidSelector() {
        enabledAdvPids = AdvancedPidItem.decodeEnabled(settings.bikeAdvancedClusterPidsCsv).toMutableSet()
        rebuildAdvPidPickerChips()
        rebuildAdvClusterGrid()

        findViewById<View>(R.id.cell_adv_sum_fuel_used).setOnClickListener {
            showResetFuelUsedDialog()
        }

        findViewById<View>(R.id.btn_adv_pids_all).setOnClickListener {
            enabledAdvPids = AdvancedPidItem.entries.toMutableSet()
            persistAndRefreshAdvPids()
        }
        findViewById<View>(R.id.btn_adv_pids_live).setOnClickListener {
            enabledAdvPids = AdvancedPidItem.entries.filter { it.isLive }.toMutableSet()
            persistAndRefreshAdvPids()
        }
        findViewById<View>(R.id.btn_adv_pids_none).setOnClickListener {
            enabledAdvPids.clear()
            persistAndRefreshAdvPids()
        }
    }

    private fun persistAndRefreshAdvPids() {
        settings.bikeAdvancedClusterPidsCsv = AdvancedPidItem.encodeEnabled(enabledAdvPids)
        telemetryRepo.refreshSecondaryPidFilter()
        updateAdvPidPickerChipStyles()
        rebuildGearLearnButtons(currentProfile)
        updateGearCalPreview()
        rebuildAdvClusterGrid()
        renderAdvancedCluster(latestTelemetry, currentProfile)
    }

    private fun rebuildAdvPidPickerChips() {
        advPidPickerContainer.removeAllViews()
        advPickerChips.clear()
        val d = resources.displayMetrics.density
        val padH = (8f * d).toInt()
        val chipH = (30f * d).toInt()
        val margin = (3f * d).toInt()
        val cols = 3
        val items = AdvancedPidItem.entries
        var row: LinearLayout? = null
        for ((idx, item) in items.withIndex()) {
            if (idx % cols == 0) {
                row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                advPidPickerContainer.addView(row)
            }
            val chip = TextView(this).apply {
                text = "${item.label}  ·  ${item.pidCode}"
                textSize = 9.2f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.CENTER_VERTICAL
                setPadding(padH, 0, padH, 0)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, chipH, 1f).apply {
                    setMargins(margin, margin, margin, margin)
                }
                setOnClickListener {
                    if (enabledAdvPids.contains(item)) {
                        enabledAdvPids.remove(item)
                    } else {
                        enabledAdvPids.add(item)
                    }
                    persistAndRefreshAdvPids()
                }
            }
            advPickerChips[item] = chip
            row?.addView(chip)
        }
        // Pad last row so chip widths remain equal.
        val rem = items.size % cols
        if (rem != 0 && row != null) {
            repeat(cols - rem) {
                val spacer = View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, chipH, 1f).apply {
                        setMargins(margin, margin, margin, margin)
                    }
                }
                row.addView(spacer)
            }
        }
        updateAdvPidPickerChipStyles()
        rebuildGearLearnButtons(currentProfile)
        updateGearCalPreview()
    }

    private fun updateAdvPidPickerChipStyles() {
        val activeBg = themeHelper.btnPrimaryBg(isLightMode)
        val inactiveBg = themeHelper.btnSecondaryBg(isLightMode)
        val activeText = themeHelper.btnPrimaryText(isLightMode)
        val inactiveText = themeHelper.textMuted(isLightMode)
        for ((item, chip) in advPickerChips) {
            val on = enabledAdvPids.contains(item)
            chip.background = if (on) activeBg.constantState?.newDrawable()?.mutate() ?: activeBg
            else inactiveBg.constantState?.newDrawable()?.mutate() ?: inactiveBg
            chip.setTextColor(if (on) activeText else inactiveText)
        }
        tvAdvPidsCount.text = "${enabledAdvPids.size} / ${AdvancedPidItem.entries.size} shown"
    }

    private fun makeSlotBinding(slotKey: String): SlotBinding {
        return when (slotKey) {
            "NONE" -> SlotBinding(SlotKind.NONE, null, "")
            "GEAR" -> SlotBinding(SlotKind.GEAR, null, getString(R.string.bike_gear_short))
            else -> {
                val item = AdvancedPidItem.entries.firstOrNull { it.name == slotKey }
                if (item != null) {
                    SlotBinding(SlotKind.PID, item, shortAdvPidLabel(item))
                } else {
                    SlotBinding(SlotKind.GEAR, null, getString(R.string.bike_gear_short))
                }
            }
        }
    }

    private fun refreshSlotBindings() {
        dashSlotBinding = makeSlotBinding(settings.bikeDashGearSlot)
        clusterGearSlotBinding = makeSlotBinding(settings.bikeClusterGearSlot)
        clusterTile1SlotBinding = makeSlotBinding(settings.bikeClusterTile1Slot)
        clusterTile2SlotBinding = makeSlotBinding(settings.bikeClusterTile2Slot)
    }

    private fun resolveSlotValue(binding: SlotBinding, t: BikeTelemetry, profile: VehicleProfile): String {
        return when (binding.kind) {
            SlotKind.NONE -> "+"
            SlotKind.GEAR -> {
                val useNumber = profile.hasPrnd && t.gearNumber > 0
                if (binding.gearUseNumber != useNumber ||
                    (useNumber && binding.gearNumber != t.gearNumber) ||
                    (!useNumber && binding.gearLabel != t.gearLabel)
                ) {
                    binding.gearUseNumber = useNumber
                    binding.gearNumber = t.gearNumber
                    binding.gearLabel = t.gearLabel
                    binding.gearValue = if (useNumber) t.gearNumber.toString() else t.gearLabel
                }
                binding.gearValue
            }
            SlotKind.PID -> {
                updateAdvPidCache(binding.item!!, t, profile, binding.pidCache)
                binding.pidCache.value
            }
        }
    }

    private fun sameCacheFloat(a: Float, b: Float): Boolean = java.lang.Float.compare(a, b) == 0

    /**
     * Collects the raw inputs for an advanced PID, compares them against the cached snapshot,
     * and only formats value/sub strings when something actually changed.
     */
    private fun updateAdvPidCache(
        item: AdvancedPidItem,
        t: BikeTelemetry,
        profile: VehicleProfile,
        cache: AdvPidCache
    ): Boolean {
        val adv = t.advanced
        var f1 = Float.NaN
        var f2 = Float.NaN
        var i1 = Int.MIN_VALUE
        var i2 = Int.MIN_VALUE
        var s1: String? = null
        var unit = 0
        when (item) {
            AdvancedPidItem.TIMING_ADVANCE -> f1 = adv.timingAdvanceDeg ?: Float.NaN
            AdvancedPidItem.STFT -> f1 = adv.stftPct ?: Float.NaN
            AdvancedPidItem.LTFT -> f1 = adv.ltftPct ?: Float.NaN
            AdvancedPidItem.BARO_KPA -> i1 = adv.baroKpa ?: Int.MIN_VALUE
            AdvancedPidItem.ALTITUDE_M -> i1 = adv.altitudeM ?: Int.MIN_VALUE
            AdvancedPidItem.ENGINE_RUN_TIME -> i1 = adv.runTimeSec ?: Int.MIN_VALUE
            AdvancedPidItem.FUEL_SYSTEM -> s1 = adv.fuelSystemStatus
            AdvancedPidItem.CMD_LAMBDA -> f1 = adv.commandedLambda ?: Float.NaN
            AdvancedPidItem.WB_O2_LAMBDA -> {
                f1 = adv.widebandO2Lambda ?: Float.NaN
                f2 = adv.widebandO2VoltageV ?: Float.NaN
            }
            AdvancedPidItem.ABS_LOAD -> f1 = adv.absLoadPct ?: Float.NaN
            AdvancedPidItem.REL_THROTTLE -> f1 = adv.relThrottlePct ?: Float.NaN
            AdvancedPidItem.INJ_TIMING -> f1 = adv.injectionTimingDeg ?: Float.NaN
            AdvancedPidItem.EVAP_PURGE -> f1 = adv.evapPurgePct ?: Float.NaN
            AdvancedPidItem.NB_O2_S1 -> {
                f1 = adv.narrowbandO2VoltageV ?: Float.NaN
                f2 = adv.narrowbandO2TrimPct ?: Float.NaN
            }
            AdvancedPidItem.CMD_THROTTLE -> f1 = adv.cmdThrottlePct ?: Float.NaN
            AdvancedPidItem.OIL_TEMP -> {
                i1 = adv.oilTempC ?: Int.MIN_VALUE
                unit = profile.tempUnit.ordinal
            }
            AdvancedPidItem.MAP_KPA -> i1 = adv.mapKpa ?: Int.MIN_VALUE
            AdvancedPidItem.MAF_GPS -> f1 = t.mafGps
            AdvancedPidItem.INST_FUEL -> {
                f1 = t.instantFuelKmL
                unit = profile.fuelUnit.ordinal
            }
            AdvancedPidItem.FUEL_USED -> f1 = t.tripFuelUsedL
            AdvancedPidItem.DIST_SINCE_CLEAR -> i1 = adv.distSinceClearKm ?: Int.MIN_VALUE
            AdvancedPidItem.TIME_SINCE_CLEAR -> i1 = adv.timeSinceClearMin ?: Int.MIN_VALUE
            AdvancedPidItem.WARMUPS_SINCE_CLEAR -> i1 = adv.warmupsSinceClear ?: Int.MIN_VALUE
            AdvancedPidItem.DIST_MIL_ON -> i1 = adv.distMilOnKm ?: Int.MIN_VALUE
            AdvancedPidItem.TIME_MIL_ON -> i1 = adv.timeMilOnMin ?: Int.MIN_VALUE
            AdvancedPidItem.FUEL_TYPE -> s1 = adv.fuelTypeLabel
            AdvancedPidItem.OBD_STANDARD -> s1 = adv.obdStandardLabel
            AdvancedPidItem.SEC_AIR_STATUS -> s1 = adv.secAirStatusHex
            AdvancedPidItem.O2_SENSORS -> s1 = adv.o2SensorsHex
            AdvancedPidItem.MONITOR_CYCLE -> s1 = adv.monitorCycleLabel
        }
        if (cache.seen &&
            sameCacheFloat(f1, cache.f1) &&
            sameCacheFloat(f2, cache.f2) &&
            i1 == cache.i1 &&
            i2 == cache.i2 &&
            s1 == cache.s1 &&
            unit == cache.unit
        ) {
            return false
        }
        cache.seen = true
        cache.f1 = f1
        cache.f2 = f2
        cache.i1 = i1
        cache.i2 = i2
        cache.s1 = s1
        cache.unit = unit

        var value = "--"
        var sub = ""
        when (item) {
            AdvancedPidItem.TIMING_ADVANCE -> {
                if (!f1.isNaN()) value = String.format(Locale.US, "%+.1f°", f1)
                sub = "before TDC"
            }
            AdvancedPidItem.STFT -> {
                if (!f1.isNaN()) value = String.format(Locale.US, "%+.1f%%", f1)
                sub = "short-term trim"
            }
            AdvancedPidItem.LTFT -> {
                if (!f1.isNaN()) value = String.format(Locale.US, "%+.1f%%", f1)
                sub = "long-term trim"
            }
            AdvancedPidItem.BARO_KPA -> {
                if (i1 != Int.MIN_VALUE) value = "$i1 kPa"
                sub = "ambient pressure"
            }
            AdvancedPidItem.ALTITUDE_M -> {
                if (i1 != Int.MIN_VALUE) value = "$i1 m"
                sub = "from baro 0133"
            }
            AdvancedPidItem.ENGINE_RUN_TIME -> {
                value = BikeCalculations.formatRunTime(if (i1 == Int.MIN_VALUE) null else i1)
                sub = "since start"
            }
            AdvancedPidItem.FUEL_SYSTEM -> value = s1 ?: "--"
            AdvancedPidItem.CMD_LAMBDA -> {
                if (!f1.isNaN()) {
                    value = String.format(Locale.US, "%.2f λ", f1)
                    sub = String.format(Locale.US, "AFR %.1f:1", f1 * 14.7f)
                }
            }
            AdvancedPidItem.WB_O2_LAMBDA -> {
                if (!f1.isNaN()) value = String.format(Locale.US, "%.2f λ", f1)
                if (!f2.isNaN()) sub = String.format(Locale.US, "%.2f V", f2)
            }
            AdvancedPidItem.ABS_LOAD -> if (!f1.isNaN()) value = String.format(Locale.US, "%.1f%%", f1)
            AdvancedPidItem.REL_THROTTLE -> {
                if (!f1.isNaN()) value = String.format(Locale.US, "%.1f%%", f1)
                sub = "zero-adjusted"
            }
            AdvancedPidItem.INJ_TIMING -> if (!f1.isNaN()) value = String.format(Locale.US, "%.1f°", f1)
            AdvancedPidItem.EVAP_PURGE -> if (!f1.isNaN()) value = String.format(Locale.US, "%.1f%%", f1)
            AdvancedPidItem.NB_O2_S1 -> {
                if (!f1.isNaN()) value = String.format(Locale.US, "%.3f V", f1)
                if (!f2.isNaN()) sub = String.format(Locale.US, "trim %+.1f%%", f2)
            }
            AdvancedPidItem.CMD_THROTTLE -> if (!f1.isNaN()) value = String.format(Locale.US, "%.1f%%", f1)
            AdvancedPidItem.OIL_TEMP -> {
                if (i1 != Int.MIN_VALUE) value = BikeCalculations.formatTemp(i1, profile.tempUnit)
            }
            AdvancedPidItem.MAP_KPA -> {
                if (i1 != Int.MIN_VALUE) value = "$i1 kPa"
                sub = "manifold pressure"
            }
            AdvancedPidItem.MAF_GPS -> {
                if (f1 > 0f) value = String.format(Locale.US, "%.2f g/s", f1)
                sub = "airflow"
            }
            AdvancedPidItem.INST_FUEL -> {
                val fmt = BikeCalculations.formatFuel(f1, profile.fuelUnit)
                value = if (fmt == "--") "--" else "$fmt ${profile.fuelUnit.label}"
                sub = "live economy"
            }
            AdvancedPidItem.FUEL_USED -> {
                value = String.format(Locale.US, "%.3f L", f1)
                sub = "trip cumulative"
            }
            AdvancedPidItem.DIST_SINCE_CLEAR -> {
                if (i1 != Int.MIN_VALUE) value = String.format(Locale.US, "%,d km", i1)
                sub = "since DTC clear"
            }
            AdvancedPidItem.TIME_SINCE_CLEAR -> {
                if (i1 != Int.MIN_VALUE) {
                    value = String.format(Locale.US, "%.1f hrs", i1 / 60f)
                    sub = "$i1 min"
                }
            }
            AdvancedPidItem.WARMUPS_SINCE_CLEAR -> {
                if (i1 != Int.MIN_VALUE) value = i1.toString()
                sub = "max 255"
            }
            AdvancedPidItem.DIST_MIL_ON -> {
                if (i1 != Int.MIN_VALUE) value = "$i1 km"
                sub = "check engine on"
            }
            AdvancedPidItem.TIME_MIL_ON -> {
                if (i1 != Int.MIN_VALUE) value = "$i1 min"
                sub = "check engine on"
            }
            AdvancedPidItem.FUEL_TYPE -> value = s1 ?: "--"
            AdvancedPidItem.OBD_STANDARD -> value = s1 ?: "--"
            AdvancedPidItem.SEC_AIR_STATUS -> value = s1 ?: "--"
            AdvancedPidItem.O2_SENSORS -> value = s1 ?: "--"
            AdvancedPidItem.MONITOR_CYCLE -> {
                value = s1 ?: "--"
                sub = "this drive cycle"
            }
        }
        cache.value = value
        cache.sub = sub
        return true
    }

    private fun rebuildAdvClusterGrid() {
        advClusterGridContainer.removeAllViews()
        advCardViews.clear()
        val selected = AdvancedPidItem.entries.filter { enabledAdvPids.contains(it) }
        tvAdvClusterEmpty.visibility = if (selected.isEmpty()) View.VISIBLE else View.GONE
        if (selected.isEmpty()) return

        val inflater = LayoutInflater.from(this)
        val cols = 4
        var row: LinearLayout? = null
        for ((idx, item) in selected.withIndex()) {
            if (idx % cols == 0) {
                row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    isBaselineAligned = false
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                advClusterGridContainer.addView(row)
            }
            val card = inflater.inflate(R.layout.item_bike_adv_pid_card, row, false)
            card.findViewById<TextView>(R.id.tv_adv_card_label).text = item.label
            card.findViewById<TextView>(R.id.tv_adv_card_pid).text = item.pidCode
            val tvValue = card.findViewById<TextView>(R.id.tv_adv_card_value)
            val tvSub = card.findViewById<TextView>(R.id.tv_adv_card_sub)
            if (item == AdvancedPidItem.FUEL_USED) {
                tvValue.textSize = 24f
                card.isClickable = true
                card.isFocusable = true
                card.setOnClickListener { showResetFuelUsedDialog() }
            }
            if (isLightMode) {
                themeHelper.applyTree(card, true)
            }
            advCardViews[item] = AdvCardHolder(item, tvValue, tvSub)
            row?.addView(card)
        }
        val rem = selected.size % cols
        if (rem != 0 && row != null) {
            val margin = (3f * resources.displayMetrics.density).toInt()
            repeat(cols - rem) {
                val spacer = View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, 1, 1f).apply {
                        setMargins(margin, margin, margin, margin)
                    }
                }
                row.addView(spacer)
            }
        }
    }

    private fun renderAdvancedCluster(t: BikeTelemetry, profile: VehicleProfile) {
        if (t.rpm != lastAdvSumRpm) {
            lastAdvSumRpm = t.rpm
            tvAdvSumRpm.text = t.rpm.toString()
        }
        if (lastAdvSumSpeedKmh.isNaN() ||
            !sameCacheFloat(t.speedKmh, lastAdvSumSpeedKmh) ||
            profile.speedUnit != lastAdvSumSpeedUnit
        ) {
            lastAdvSumSpeedKmh = t.speedKmh
            lastAdvSumSpeedUnit = profile.speedUnit
            tvAdvSumSpeed.text = "${BikeCalculations.formatSpeed(t.speedKmh, profile.speedUnit)} ${profile.speedUnit.label}"
        }
        if (lastAdvSumAvgFuelKmL.isNaN() ||
            !sameCacheFloat(t.avgFuelKmL, lastAdvSumAvgFuelKmL) ||
            profile.fuelUnit != lastAdvSumAvgFuelUnit
        ) {
            lastAdvSumAvgFuelKmL = t.avgFuelKmL
            lastAdvSumAvgFuelUnit = profile.fuelUnit
            val avgFmt = BikeCalculations.formatFuel(t.avgFuelKmL, profile.fuelUnit)
            tvAdvSumAvgFuel.text = if (avgFmt == "--") "--" else "$avgFmt ${profile.fuelUnit.label}"
        }
        if (lastAdvSumInstFuelKmL.isNaN() ||
            !sameCacheFloat(t.instantFuelKmL, lastAdvSumInstFuelKmL) ||
            profile.fuelUnit != lastAdvSumInstFuelUnit
        ) {
            lastAdvSumInstFuelKmL = t.instantFuelKmL
            lastAdvSumInstFuelUnit = profile.fuelUnit
            val instFmt = BikeCalculations.formatFuel(t.instantFuelKmL, profile.fuelUnit)
            tvAdvSumInstFuel.text = if (instFmt == "--") "--" else "$instFmt ${profile.fuelUnit.label}"
        }
        if (lastAdvSumFuelUsedL.isNaN() || !sameCacheFloat(t.tripFuelUsedL, lastAdvSumFuelUsedL)) {
            lastAdvSumFuelUsedL = t.tripFuelUsedL
            tvAdvSumFuelUsed.text = String.format(Locale.US, "%.2f L", t.tripFuelUsedL)
        }
        val altitudeM = t.advanced.altitudeM
        if (altitudeM != lastAdvSumAltM) {
            lastAdvSumAltM = altitudeM
            tvAdvSumAlt.text = altitudeM?.let { "$it m" } ?: "-- m"
        }

        val v = t.healthVerdict
        if (v.severity != lastAdvHealthSeverity || v.title != lastAdvHealthTitle || v.detail != lastAdvHealthDetail) {
            lastAdvHealthSeverity = v.severity
            lastAdvHealthTitle = v.title
            lastAdvHealthDetail = v.detail
            val vColor = when (v.severity) {
                HealthSeverity.OK -> themeHelper.green(isLightMode)
                HealthSeverity.INFO -> themeHelper.textSecondary(isLightMode)
                HealthSeverity.WARN -> themeHelper.amber(isLightMode)
                HealthSeverity.CRIT -> themeHelper.red(isLightMode)
            }
            tvAdvHealthTitle.text = v.title
            tvAdvHealthTitle.setTextColor(vColor)
            tvAdvHealthDetail.text = v.detail
        }
        if (lastAdvSlopePct.isNaN() ||
            t.elevGainM != lastAdvElevGainM ||
            !sameCacheFloat(t.slopePct, lastAdvSlopePct)
        ) {
            lastAdvElevGainM = t.elevGainM
            lastAdvSlopePct = t.slopePct
            tvAdvElevSlope.text = String.format(Locale.US, "CLIMB %dm · %+.1f%%", t.elevGainM, t.slopePct)
        }

        for (holder in advCardViews.values) {
            if (!updateAdvPidCache(holder.item, t, profile, holder.cache)) continue
            val valueStr = holder.cache.value
            val subStr = holder.cache.sub
            if (holder.appliedValue != valueStr) {
                holder.appliedValue = valueStr
                holder.valueView.text = valueStr
            }
            if (subStr.isNotEmpty()) {
                if (holder.appliedSub != subStr) {
                    holder.appliedSub = subStr
                    holder.subView.text = subStr
                }
                if (holder.subView.visibility != View.VISIBLE) {
                    holder.subView.visibility = View.VISIBLE
                }
            } else {
                holder.appliedSub = ""
                if (holder.subView.visibility != View.GONE) {
                    holder.subView.visibility = View.GONE
                }
            }
        }
    }

    private fun shortAdvPidLabel(item: AdvancedPidItem): String = when (item) {
        AdvancedPidItem.TIMING_ADVANCE -> "TIMING"
        AdvancedPidItem.STFT -> "STFT"
        AdvancedPidItem.LTFT -> "LTFT"
        AdvancedPidItem.BARO_KPA -> "BARO"
        AdvancedPidItem.ALTITUDE_M -> "ALT"
        AdvancedPidItem.ENGINE_RUN_TIME -> "RUN TIME"
        AdvancedPidItem.FUEL_SYSTEM -> "LOOP"
        AdvancedPidItem.CMD_LAMBDA -> "CMD λ"
        AdvancedPidItem.WB_O2_LAMBDA -> "WB O₂"
        AdvancedPidItem.ABS_LOAD -> "ABS LOAD"
        AdvancedPidItem.REL_THROTTLE -> "REL THR"
        AdvancedPidItem.INJ_TIMING -> "INJ TIM"
        AdvancedPidItem.EVAP_PURGE -> "EVAP"
        AdvancedPidItem.NB_O2_S1 -> "O₂ S1"
        AdvancedPidItem.CMD_THROTTLE -> "CMD THR"
        AdvancedPidItem.OIL_TEMP -> "OIL TEMP"
        AdvancedPidItem.MAP_KPA -> "MAP"
        AdvancedPidItem.MAF_GPS -> "MAF"
        AdvancedPidItem.INST_FUEL -> "INST FUEL"
        AdvancedPidItem.FUEL_USED -> "FUEL USED"
        AdvancedPidItem.DIST_SINCE_CLEAR -> "CLR DIST"
        AdvancedPidItem.TIME_SINCE_CLEAR -> "CLR TIME"
        AdvancedPidItem.WARMUPS_SINCE_CLEAR -> "WARMUPS"
        AdvancedPidItem.DIST_MIL_ON -> "MIL DIST"
        AdvancedPidItem.TIME_MIL_ON -> "MIL TIME"
        AdvancedPidItem.FUEL_TYPE -> "FUEL"
        AdvancedPidItem.OBD_STANDARD -> "OBD STD"
        AdvancedPidItem.SEC_AIR_STATUS -> "SEC AIR"
        AdvancedPidItem.O2_SENSORS -> "O₂ MASK"
        AdvancedPidItem.MONITOR_CYCLE -> "MONITORS"
    }

    private fun showSlotPickerDialog(slot: EditableSlot) {
        val current = when (slot) {
            EditableSlot.DASH_GEAR -> settings.bikeDashGearSlot
            EditableSlot.CLUSTER_GEAR -> settings.bikeClusterGearSlot
            EditableSlot.CLUSTER_TILE1 -> settings.bikeClusterTile1Slot
            EditableSlot.CLUSTER_TILE2 -> settings.bikeClusterTile2Slot
        }
        val title = when (slot) {
            EditableSlot.DASH_GEAR -> "Dashboard Slot Metric"
            EditableSlot.CLUSTER_GEAR -> "Cluster Slot Metric"
            EditableSlot.CLUSTER_TILE1 -> "Cluster Tile 1 Metric"
            EditableSlot.CLUSTER_TILE2 -> "Cluster Tile 2 Metric"
        }
        val keys = ArrayList<String>(AdvancedPidItem.entries.size + 2)
        val labels = ArrayList<String>(AdvancedPidItem.entries.size + 2)
        keys.add("GEAR")
        labels.add("Gear Position (default)")
        keys.add("NONE")
        labels.add("Empty (+ button)")
        for (item in AdvancedPidItem.entries) {
            keys.add(item.name)
            labels.add("${item.label} (${item.pidCode})")
        }
        val checkedIdx = keys.indexOf(current).coerceAtLeast(0)
        AlertDialog.Builder(this, themeHelper.dialogStyle(isLightMode))
            .setTitle(title)
            .setSingleChoiceItems(labels.toTypedArray(), checkedIdx) { dialog, which ->
                val chosen = keys[which]
                when (slot) {
                    EditableSlot.DASH_GEAR -> {
                        settings.bikeDashGearSlot = chosen
                        lastDashSlotMode = ""
                        lastGearStr = ""
                        lastDashGearLabelStr = ""
                    }
                    EditableSlot.CLUSTER_GEAR -> {
                        settings.bikeClusterGearSlot = chosen
                        lastClusterSlotMode = ""
                        lastClusterGearStr = ""
                        lastClusterGearLabelStr = ""
                    }
                    EditableSlot.CLUSTER_TILE1 -> {
                        settings.bikeClusterTile1Slot = chosen
                        lastClusterTile1Mode = ""
                        lastClusterTile1LabelStr = ""
                        lastClusterTile1ValueStr = ""
                    }
                    EditableSlot.CLUSTER_TILE2 -> {
                        settings.bikeClusterTile2Slot = chosen
                        lastClusterTile2Mode = ""
                        lastClusterTile2LabelStr = ""
                        lastClusterTile2ValueStr = ""
                    }
                }
                telemetryRepo.refreshSecondaryPidFilter()
                refreshSlotBindings()
                renderTelemetry(latestTelemetry, currentProfile)
                dialog.dismiss()
            }
            .setNegativeButton(R.string.bike_cancel, null)
            .show()
    }

    private fun updateSpeedCalPreview() {
        val scalePct = (etProfileSpeedScale.text.toString().toFloatOrNull() ?: 100f).coerceIn(50f, 150f)
        val offsetKmh = (etProfileSpeedOffset.text.toString().toFloatOrNull() ?: 0f).coerceIn(-30f, 30f)
        val previewProfile = VehicleProfile(speedScale = scalePct / 100f, speedOffsetKmh = offsetKmh)
        val shown = kotlin.math.round(previewProfile.calibrateSpeedKmh(100f)).toInt()
        tvSpeedCalPreview.text = "100 km/h OBD  →  $shown km/h shown"
    }

    private fun createThemedSpinnerAdapter(items: List<String>): ArrayAdapter<String> {
        return object : ArrayAdapter<String>(this, R.layout.item_bike_spinner, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getView(position, convertView, parent)
                (view as? TextView)?.setTextColor(themeHelper.textPrimary(isLightMode))
                return view
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getDropDownView(position, convertView, parent)
                view.setBackgroundColor(themeHelper.dropdownBg(isLightMode))
                (view as? TextView)?.setTextColor(themeHelper.textPrimary(isLightMode))
                return view
            }
        }.apply {
            setDropDownViewResource(R.layout.item_bike_spinner_dropdown)
        }
    }

    private fun setupSimpleSpinner(spinner: Spinner, items: List<String>) {
        spinner.adapter = createThemedSpinnerAdapter(items)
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
        etProfileSpeedScale.setText(String.format(Locale.US, "%.1f", profile.speedScale * 100f))
        etProfileSpeedOffset.setText(String.format(Locale.US, "%.1f", profile.speedOffsetKmh))
        etProfileThrMin.setText(String.format(Locale.US, "%.1f", profile.throttleMinPct))
        etProfileThrMax.setText(String.format(Locale.US, "%.1f", profile.throttleMaxPct))
        updateSpeedCalPreview()
        updateTpsCalPreview()
    }

    private fun saveProfileFromEditor() {
        val type = VehicleType.entries.getOrElse(spinnerVehicleType.selectedItemPosition) { VehicleType.MOTORCYCLE }
        val speedUnit = SpeedUnit.entries.getOrElse(spinnerSpeedUnit.selectedItemPosition) { SpeedUnit.KMH }
        val tempUnit = TempUnit.entries.getOrElse(spinnerTempUnit.selectedItemPosition) { TempUnit.C }
        val fuelUnit = FuelUnit.entries.getOrElse(spinnerFuelUnit.selectedItemPosition) { FuelUnit.KM_L }
        val parsedScale = etProfileSpeedScale.text.toString().toFloatOrNull()?.div(100f) ?: currentProfile.speedScale
        val parsedOffset = etProfileSpeedOffset.text.toString().toFloatOrNull() ?: currentProfile.speedOffsetKmh
        val parsedThrMin = etProfileThrMin.text.toString().toFloatOrNull() ?: currentProfile.throttleMinPct
        val parsedThrMax = etProfileThrMax.text.toString().toFloatOrNull() ?: currentProfile.throttleMaxPct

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
            gearRatiosCsv = currentProfile.gearRatiosCsv,
            speedScale = parsedScale,
            speedOffsetKmh = parsedOffset,
            throttleMinPct = parsedThrMin,
            throttleMaxPct = parsedThrMax
        )
        telemetryRepo.updateProfile(updated)
        populateProfileEditor(telemetryRepo.profile.value)
        Toast.makeText(this, R.string.bike_settings_saved, Toast.LENGTH_SHORT).show()
    }

    private fun updateFitModeChip(mode: Settings.VideoFitMode) {
        val isFill = mode == Settings.VideoFitMode.COVER
        chipAaFitMode.setImageResource(
            if (isFill) R.drawable.bike_ic_fit else R.drawable.bike_ic_expand
        )
        chipAaFitMode.contentDescription = getString(
            if (isFill) R.string.bike_aa_fit else R.string.bike_aa_fill
        )
    }

    private fun applyTab(tab: Tab) {
        if (tab != Tab.SETTINGS) cancelJoystickLearning()
        activeTab = tab

        val showTopBar = tab != Tab.NAVIGATION && tab != Tab.CLUSTER
        bikeTopBar.visibility = if (showTopBar) View.VISIBLE else View.GONE
        bikeTopBarDivider.visibility = if (showTopBar) View.VISIBLE else View.GONE

        viewTabDashboard.visibility = if (tab == Tab.DASHBOARD) View.VISIBLE else View.GONE
        viewTabCluster.visibility = if (tab == Tab.CLUSTER) View.VISIBLE else View.GONE
        viewTabAdvCluster.visibility = if (tab == Tab.ADVANCED_CLUSTER) View.VISIBLE else View.GONE
        viewTabTelemetry.visibility = if (tab == Tab.TELEMETRY) View.VISIBLE else View.GONE
        viewTabMedia.visibility = if (tab == Tab.MEDIA) View.VISIBLE else View.GONE
        viewTabDiagnostics.visibility = if (tab == Tab.DIAGNOSTICS) View.VISIBLE else View.GONE
        viewTabSettings.visibility = if (tab == Tab.SETTINGS) View.VISIBLE else View.GONE

        if (settings.bikeLeanAngleEnabled && tab == Tab.TELEMETRY) {
            sensorTracker.start()
        } else {
            sensorTracker.stop()
        }

        // Adapt ELM327 secondary PID polling cadence to active tab (never turns secondary PIDs off).
        telemetryRepo.setActiveTabMode(
            when (tab) {
                Tab.ADVANCED_CLUSTER -> ActiveTabMode.FULL_ADV
                Tab.NAVIGATION -> ActiveTabMode.NAV_LIGHT
                else -> ActiveTabMode.NORMAL
            }
        )

        // Immediately refresh the newly visible tab from cached telemetry so there is zero stale text.
        renderTelemetry(latestTelemetry, currentProfile)
        if (tab == Tab.TELEMETRY) {
            updateRpmChart(telemetryRepo.rpmHistory.value)
            updateSpeedChart(telemetryRepo.speedHistory.value)
            updateTempChart(telemetryRepo.tempHistory.value)
            updateThrottleChart(telemetryRepo.throttleHistory.value)
        }

        // Keep the single persistent AA projection host mounted and VISIBLE across all tabs.
        // INVISIBLE/GONE on a SurfaceView's parent destroys its Surface on API 29 and leaves the
        // decoder without a valid output target; non-AA tabs cover the host with their own opaque
        // full-screen view instead.
        if (tab == Tab.DASHBOARD || tab == Tab.NAVIGATION) {
            aaHostContainer.visibility = View.VISIBLE
            updateAaContainerLayout(tab)
            if (tab == Tab.NAVIGATION) {
                projectionController.setVideoContentMarginsEnabled(true)
                projectionController.setFitMode(navigationFitMode)
                updateFitModeChip(navigationFitMode)
            } else {
                // DASHBOARD uses COVER + UpdateUiConfigRequest margins to eliminate top/bottom
                // black bars and enlarge AA text while keeping UI inward and touch aligned.
                projectionController.setVideoContentMarginsEnabled(true)
                projectionController.setFitMode(Settings.VideoFitMode.COVER)
            }
            projectionController.setProjectionVisible(true)
            aaHostContainer.bringToFront()
        } else {
            projectionController.setVideoContentMarginsEnabled(false)
            projectionController.setFitMode(Settings.VideoFitMode.CONTAIN)
            aaHostContainer.visibility = View.VISIBLE
            projectionController.setProjectionVisible(false)
            val activeTabView = when (tab) {
                Tab.CLUSTER -> viewTabCluster
                Tab.ADVANCED_CLUSTER -> viewTabAdvCluster
                Tab.TELEMETRY -> viewTabTelemetry
                Tab.MEDIA -> viewTabMedia
                Tab.DIAGNOSTICS -> viewTabDiagnostics
                Tab.SETTINGS -> viewTabSettings
                else -> null
            }
            activeTabView?.bringToFront()
        }

        updateBottomNavStyles(tab)
    }

    private var cachedNavLightMode: Boolean? = null
    private val cachedNavActiveBgs = ArrayList<Drawable>()
    private val cachedNavInactiveBgs = ArrayList<Drawable>()
    private var cachedNavActiveTint: ColorStateList? = null
    private var cachedNavInactiveTint: ColorStateList? = null

    private fun ensureNavCaches() {
        if (cachedNavLightMode == isLightMode && cachedNavActiveBgs.size == navTabs.size) return
        cachedNavLightMode = isLightMode
        cachedNavActiveBgs.clear()
        cachedNavInactiveBgs.clear()
        val activeTemplate = themeHelper.tabActiveBg(isLightMode)
        val inactiveTemplate = themeHelper.tabInactiveBg(isLightMode)
        for (i in navTabs.indices) {
            cachedNavActiveBgs.add(activeTemplate.constantState?.newDrawable()?.mutate() ?: activeTemplate)
            cachedNavInactiveBgs.add(inactiveTemplate.constantState?.newDrawable()?.mutate() ?: inactiveTemplate)
        }
        cachedNavActiveTint = ColorStateList.valueOf(themeHelper.accentPrimary(isLightMode))
        cachedNavInactiveTint = ColorStateList.valueOf(themeHelper.textMuted(isLightMode))
    }

    private fun updateBottomNavStyles(tab: Tab) {
        ensureNavCaches()
        val activeText = themeHelper.textPrimary(isLightMode)
        val inactiveText = themeHelper.textMuted(isLightMode)
        val activeTint = cachedNavActiveTint ?: ColorStateList.valueOf(themeHelper.accentPrimary(isLightMode))
        val inactiveTint = cachedNavInactiveTint ?: ColorStateList.valueOf(inactiveText)

        for (i in navTabs.indices) {
            val item = navTabs[i]
            val isSelected = item.tab == tab
            item.container.background = if (isSelected) cachedNavActiveBgs[i] else cachedNavInactiveBgs[i]
            item.indicator.visibility = if (isSelected) View.VISIBLE else View.INVISIBLE
            item.label.setTextColor(if (isSelected) activeText else inactiveText)
            ImageViewCompat.setImageTintList(item.icon, if (isSelected) activeTint else inactiveTint)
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
            aaCornerMask.visibility = View.GONE
            aaNavChipsRow.visibility = View.VISIBLE
            projectionController.setCornerRadiusDp(0f)
        } else {
            val d = resources.displayMetrics.density
            val totalW = bikeContentArea.width
            val padL = maxOf((4f * d).toInt(), cutoutInsetLeftPx)
            val padR = maxOf((4f * d).toInt(), cutoutInsetRightPx)
            val padV = (4f * d).toInt()
            val gap = (4f * d).toInt()
            lp.width = if (totalW > 0) {
                ((totalW - padL - padR - gap) * 0.60f).toInt()
            } else {
                (470f * d).toInt()
            }
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT
            lp.gravity = Gravity.END or Gravity.CENTER_VERTICAL
            lp.setMargins(0, padV, padR, padV)
            aaBorderOverlay.visibility = View.VISIBLE
            aaNavChipsRow.visibility = View.GONE
            projectionController.setCornerRadiusDp(10f)
            updateAaCornerMask()
        }
        aaHostContainer.layoutParams = lp
    }

    /** In Light Mode only, mask the square SurfaceView corners so the tile reads as rounded. */
    private fun updateAaCornerMask() {
        if (!::aaCornerMask.isInitialized) return
        val show = isLightMode && activeTab != Tab.NAVIGATION
        if (show) {
            aaCornerMask.setCornerRadiusDp(10f)
            aaCornerMask.setMaskColor(BikeThemeHelper.COLOR_LIGHT_BG)
            aaCornerMask.visibility = View.VISIBLE
        } else {
            aaCornerMask.visibility = View.GONE
        }
    }

    private fun minMaxInto(data: FloatArray, out: FloatArray) {
        if (data.isEmpty()) {
            out[0] = 0f
            out[1] = 0f
            return
        }
        var minV = data[0]
        var maxV = minV
        for (i in 1 until data.size) {
            val v = data[i]
            if (v < minV) minV = v
            if (v > maxV) maxV = v
        }
        out[0] = minV
        out[1] = maxV
    }

    private fun updateRpmChart(data: FloatArray) {
        val cur = latestTelemetry.rpm
        minMaxInto(data, chartMinMax)
        chartRpm.setData(
            data,
            cur.toString(),
            "MIN ${chartMinMax[0].toInt()} • MAX ${chartMinMax[1].toInt()}"
        )
    }

    private fun updateSpeedChart(data: FloatArray) {
        val unit = currentProfile.speedUnit
        val converted: FloatArray
        if (unit == SpeedUnit.MPH) {
            if (speedChartBuf.size != data.size) speedChartBuf = FloatArray(data.size)
            val buf = speedChartBuf
            for (i in data.indices) buf[i] = BikeCalculations.convertSpeed(data[i], unit)
            converted = buf
        } else {
            converted = data
        }
        val curLabel = BikeCalculations.formatSpeed(latestTelemetry.speedKmh, unit)
        minMaxInto(converted, chartMinMax)
        chartSpeed.setData(
            converted,
            "$curLabel ${unit.label}",
            "MIN ${chartMinMax[0].toInt()} • MAX ${chartMinMax[1].toInt()}"
        )
    }

    private fun updateTempChart(data: FloatArray) {
        val unit = currentProfile.tempUnit
        val converted: FloatArray
        if (unit == TempUnit.F) {
            if (tempChartBuf.size != data.size) tempChartBuf = FloatArray(data.size)
            val buf = tempChartBuf
            for (i in data.indices) {
                buf[i] = BikeCalculations.convertTemp(data[i].toInt(), unit).toFloat()
            }
            converted = buf
        } else {
            converted = data
        }
        val curLabel = BikeCalculations.formatTemp(latestTelemetry.coolantTempC, unit)
        minMaxInto(converted, chartMinMax)
        chartTemp.setData(
            converted,
            curLabel,
            "MIN ${chartMinMax[0].toInt()} • MAX ${chartMinMax[1].toInt()}"
        )
    }

    private fun updateThrottleChart(data: FloatArray) {
        val curPct = latestTelemetry.throttlePct.toInt()
        minMaxInto(data, chartMinMax)
        chartThrottle.setData(
            data,
            "$curPct%",
            "MIN ${chartMinMax[0].toInt()}% • MAX ${chartMinMax[1].toInt()}%"
        )
    }

    private fun observeStateFlows() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    telemetryRepo.profile.collect { profile ->
                        currentProfile = profile
                        applyProfileToDashboard(profile)
                        configureTelemetryCharts(profile)
                        rebuildGearLearnButtons(profile)
                        updateGearCalPreview()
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
                        if (activeTab == Tab.TELEMETRY) updateRpmChart(data)
                    }
                }
                launch {
                    telemetryRepo.speedHistory.collect { data ->
                        if (activeTab == Tab.TELEMETRY) updateSpeedChart(data)
                    }
                }
                launch {
                    telemetryRepo.tempHistory.collect { data ->
                        if (activeTab == Tab.TELEMETRY) updateTempChart(data)
                    }
                }
                launch {
                    telemetryRepo.throttleHistory.collect { data ->
                        if (activeTab == Tab.TELEMETRY) updateThrottleChart(data)
                    }
                }
                launch {
                    AapService.aaHostStateFlow.collect { aaState ->
                        latestAaState = aaState
                        renderAaState(aaState)
                    }
                }
                launch {
                    sensorTracker.imu.collect { imu ->
                        if (!settings.bikeLeanAngleEnabled) {
                            if (activeTab == Tab.TELEMETRY) {
                                tvPerfLean.text = "OFF"
                            }
                            return@collect
                        }
                        telemetryRepo.updateImu(imu)
                        if (activeTab == Tab.TELEMETRY) {
                            tvPerfLean.text = String.format(
                                Locale.US, "%.0f° · %.0f°/%.0f° · %.1fG",
                                imu.leanDeg, imu.peakLeftDeg, imu.peakRightDeg, imu.longG
                            )
                        }
                    }
                }
            }
        }
    }

    private fun applyProfileToDashboard(profile: VehicleProfile) {
        tvTopVehicle.text = profile.vehicleName
        rpmBarDashboard.setProfile(profile.topRpm, profile.amberRpm, profile.redlineRpm)
        clusterRpmBar.setProfile(profile.topRpm, profile.amberRpm, profile.redlineRpm)
        clusterShiftLights.setProfile(profile.topRpm, profile.amberRpm, profile.redlineRpm)
        tachStylePreview.setProfile(profile.topRpm, profile.amberRpm, profile.redlineRpm)
        lastEffectiveTopRpm = 0
        val unitLabel = BikeCalculations.speedUnitLabel(profile.speedUnit)
        tvSpeedUnit.text = unitLabel
        tvClusterSpeedUnit.text = unitLabel
    }

    private fun setupTachStylePicker() {
        val currentAccent = TachAccentColor.fromId(settings.bikeTachAccentColor)
        val initialStyle = currentTargetStyle()
        tachStylePreview.setShowRpmReadout(true)
        tachStylePreview.setProfile(currentProfile.topRpm, currentProfile.amberRpm, currentProfile.redlineRpm)
        tachStylePreview.setStyle(initialStyle)
        tachStylePreview.setAccentColor(currentAccent)
        tachStylePreview.setRpm((currentProfile.topRpm * 0.74f).toInt(), animate = false)
        tvTachStyleDesc.text = initialStyle.subtitle

        btnTachTargetCluster.setOnClickListener { selectTachTarget(TachTarget.CLUSTER) }
        btnTachTargetDashboard.setOnClickListener { selectTachTarget(TachTarget.DASHBOARD) }
        btnTachTargetBoth.setOnClickListener { selectTachTarget(TachTarget.BOTH) }

        tachStyleButtonsRow1.removeAllViews()
        tachStyleButtonsRow2.removeAllViews()
        tachStyleButtons.clear()
        val margin = (2f * resources.displayMetrics.density).toInt()
        val allStyles = TachometerStyle.entries
        for (i in allStyles.indices) {
            val style = allStyles[i]
            val btn = TextView(this).apply {
                text = style.shortLabel
                textSize = 9.0f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    setMargins(margin, 0, margin, 0)
                }
                setOnClickListener {
                    applySelectedTachStyle(style)
                }
            }
            tachStyleButtons.add(btn)
            if (i < 5) {
                tachStyleButtonsRow1.addView(btn)
            } else {
                tachStyleButtonsRow2.addView(btn)
            }
        }

        tachAccentRow.removeAllViews()
        tachAccentButtons.clear()
        val accentMargin = (2f * resources.displayMetrics.density).toInt()
        for (accent in TachAccentColor.entries) {
            val btn = TextView(this).apply {
                text = if (accent == TachAccentColor.AUTO) "Auto" else "● ${accent.label}"
                textSize = 8.6f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    setMargins(accentMargin, 0, accentMargin, 0)
                }
                setOnClickListener {
                    settings.bikeTachAccentColor = accent.id
                    clusterRpmBar.setAccentColor(accent)
                    rpmBarDashboard.setAccentColor(accent)
                    tachStylePreview.setAccentColor(accent)
                    tachStylePreview.pulseDemo((currentProfile.topRpm * 0.78f).toInt())
                    refreshTachAccentButtonStyles()
                }
            }
            tachAccentButtons.add(btn)
            tachAccentRow.addView(btn)
        }

        refreshTachTargetButtonStyles()
        refreshTachStyleButtonStyles()
        refreshTachAccentButtonStyles()
    }

    private fun currentTargetStyle(): TachometerStyle {
        val id = when (selectedTachTarget) {
            TachTarget.CLUSTER -> settings.bikeClusterTachStyle
            TachTarget.DASHBOARD -> settings.bikeDashTachStyle
            TachTarget.BOTH -> settings.bikeClusterTachStyle
        }
        return TachometerStyle.fromId(id)
    }

    private fun selectTachTarget(target: TachTarget) {
        selectedTachTarget = target
        val style = currentTargetStyle()
        tachStylePreview.setStyle(style)
        tvTachStyleDesc.text = style.subtitle
        tachStylePreview.pulseDemo((currentProfile.topRpm * 0.74f).toInt())
        refreshTachTargetButtonStyles()
        refreshTachStyleButtonStyles()
    }

    private fun applySelectedTachStyle(style: TachometerStyle) {
        when (selectedTachTarget) {
            TachTarget.CLUSTER -> {
                settings.bikeClusterTachStyle = style.id
                clusterRpmBar.setStyle(style)
            }
            TachTarget.DASHBOARD -> {
                settings.bikeDashTachStyle = style.id
                rpmBarDashboard.setStyle(style)
            }
            TachTarget.BOTH -> {
                settings.bikeTachStyle = style.id
                settings.bikeClusterTachStyle = style.id
                settings.bikeDashTachStyle = style.id
                clusterRpmBar.setStyle(style)
                rpmBarDashboard.setStyle(style)
            }
        }
        tachStylePreview.setStyle(style)
        tvTachStyleDesc.text = style.subtitle
        tachStylePreview.pulseDemo((currentProfile.topRpm * 0.78f).toInt())
        refreshTachStyleButtonStyles()
    }

    private fun setupJoystickSettings() {
        joystickUiMode = settings.bikeJoystickDefaultMode.equals("UI", ignoreCase = true)
        switchJoystickEnabled.isChecked = settings.bikeJoystickEnabled
        switchJoystickEnabled.setOnCheckedChangeListener { _, isChecked ->
            settings.bikeJoystickEnabled = isChecked
            joyLearnMode = false
            joyLearnSwallowUp = false
            updateJoystickLearnLabel()
            updateJoystickStatusIcon()
            if (isChecked) {
                showJoyModePopup(joystickUiMode)
            } else {
                clockHandler.removeCallbacks(hideJoyPopupRunnable)
                joyModePopup.animate().cancel()
                joyModePopup.visibility = View.GONE
            }
        }
        updateJoystickLearnLabel()
        tvJoyLastKey.setOnClickListener {
            if (!settings.bikeJoystickEnabled) {
                Toast.makeText(this, "Enable Joystick Routing first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            joyLearnMode = !joyLearnMode
            joyLearnSwallowUp = false
            updateJoystickLearnLabel()
        }
        tvJoyLastKey.setOnLongClickListener {
            settings.bikeJoystickDeviceKey = ""
            settings.bikeJoystickDeviceName = ""
            joyLearnMode = false
            joyLearnSwallowUp = false
            updateJoystickLearnLabel()
            updateJoystickStatusIcon()
            Toast.makeText(this, "Joystick binding cleared", Toast.LENGTH_SHORT).show()
            true
        }
        updateJoystickStatusIcon()
        switchJoystickVolAa.isChecked = settings.bikeJoystickVolumeToAa
        switchJoystickVolAa.setOnCheckedChangeListener { _, isChecked ->
            settings.bikeJoystickVolumeToAa = isChecked
        }
        btnJoyDefaultMedia.setOnClickListener {
            settings.bikeJoystickDefaultMode = "MEDIA"
            joystickUiMode = false
            refreshJoystickModeButtonStyles()
            if (settings.bikeJoystickEnabled) showJoyModePopup(false)
        }
        btnJoyDefaultUi.setOnClickListener {
            settings.bikeJoystickDefaultMode = "UI"
            joystickUiMode = true
            refreshJoystickModeButtonStyles()
            if (settings.bikeJoystickEnabled) showJoyModePopup(true)
        }
        refreshJoystickModeButtonStyles()
    }

    private fun isExternalJoystickConnected(): Boolean =
        BikeJoystickDevicePolicy.isConnected(settings)

    private fun updateJoystickStatusIcon() {
        if (!::ivSideJoyStatus.isInitialized) return
        val connected = isExternalJoystickConnected()
        val color = when {
            connected && settings.bikeJoystickEnabled -> themeHelper.green(isLightMode)
            connected -> themeHelper.amber(isLightMode)
            else -> themeHelper.red(isLightMode)
        }
        if (color != lastJoyIconColor) {
            lastJoyIconColor = color
            ImageViewCompat.setImageTintList(ivSideJoyStatus, ColorStateList.valueOf(color))
        }
    }

    private fun refreshJoystickModeButtonStyles() {
        if (!::btnJoyDefaultMedia.isInitialized) return
        val defaultUi = settings.bikeJoystickDefaultMode.equals("UI", ignoreCase = true)
        val pairs = listOf(
            btnJoyDefaultMedia to !defaultUi,
            btnJoyDefaultUi to defaultUi
        )
        for ((btn, isActive) in pairs) {
            btn.tag = if (isActive) "bg_btn_primary" else "bg_btn_secondary"
            val bg = if (isActive) themeHelper.btnPrimaryBg(isLightMode) else themeHelper.btnSecondaryBg(isLightMode)
            btn.background = bg.constantState?.newDrawable()?.mutate() ?: bg
            btn.setTextColor(if (isActive) themeHelper.btnPrimaryText(isLightMode) else themeHelper.textSecondary(isLightMode))
        }
    }

    private fun setupSettingsTabs() {
        btnSettingsTabConnect.setOnClickListener { selectSettingsTab(SettingsTab.CONNECT) }
        btnSettingsTabBike.setOnClickListener { selectSettingsTab(SettingsTab.BIKE) }
        btnSettingsTabCalibrate.setOnClickListener { selectSettingsTab(SettingsTab.CALIBRATE) }
        btnSettingsTabDisplay.setOnClickListener { selectSettingsTab(SettingsTab.DISPLAY) }
        btnSettingsTabData.setOnClickListener { selectSettingsTab(SettingsTab.DATA) }
        selectSettingsTab(activeSettingsTab)
    }

    private fun selectSettingsTab(tab: SettingsTab) {
        if (tab != SettingsTab.CONNECT) cancelJoystickLearning()
        activeSettingsTab = tab
        settingsSectionConnect.visibility = if (tab == SettingsTab.CONNECT) View.VISIBLE else View.GONE
        settingsSectionBike.visibility = if (tab == SettingsTab.BIKE) View.VISIBLE else View.GONE
        settingsSectionCalibrate.visibility = if (tab == SettingsTab.CALIBRATE) View.VISIBLE else View.GONE
        settingsSectionDisplay.visibility = if (tab == SettingsTab.DISPLAY) View.VISIBLE else View.GONE
        settingsSectionData.visibility = if (tab == SettingsTab.DATA) View.VISIBLE else View.GONE
        settingsSaveFooter.visibility =
            if (tab == SettingsTab.BIKE || tab == SettingsTab.CALIBRATE) View.VISIBLE else View.GONE
        settingsScrollRoot.scrollTo(0, 0)
        refreshSettingsTabStyles()
    }

    private fun refreshSettingsTabStyles() {
        val map = listOf(
            btnSettingsTabConnect to SettingsTab.CONNECT,
            btnSettingsTabBike to SettingsTab.BIKE,
            btnSettingsTabCalibrate to SettingsTab.CALIBRATE,
            btnSettingsTabDisplay to SettingsTab.DISPLAY,
            btnSettingsTabData to SettingsTab.DATA
        )
        for ((btn, tab) in map) {
            val isActive = activeSettingsTab == tab
            btn.tag = if (isActive) "bg_btn_primary" else "bg_btn_secondary"
            val bg = if (isActive) themeHelper.btnPrimaryBg(isLightMode) else themeHelper.btnSecondaryBg(isLightMode)
            btn.background = bg.constantState?.newDrawable()?.mutate() ?: bg
            btn.setTextColor(if (isActive) themeHelper.btnPrimaryText(isLightMode) else themeHelper.textSecondary(isLightMode))
        }
    }

    private fun refreshTachTargetButtonStyles() {
        val map = listOf(
            btnTachTargetCluster to TachTarget.CLUSTER,
            btnTachTargetDashboard to TachTarget.DASHBOARD,
            btnTachTargetBoth to TachTarget.BOTH
        )
        for ((btn, target) in map) {
            val isActive = selectedTachTarget == target
            btn.tag = if (isActive) "bg_btn_primary" else "bg_btn_secondary"
            val bg = if (isActive) themeHelper.btnPrimaryBg(isLightMode) else themeHelper.btnSecondaryBg(isLightMode)
            btn.background = bg.constantState?.newDrawable()?.mutate() ?: bg
            btn.setTextColor(if (isActive) themeHelper.btnPrimaryText(isLightMode) else themeHelper.textPrimary(isLightMode))
        }
    }

    private fun refreshTachStyleButtonStyles() {
        val activeId = currentTargetStyle().id
        val allStyles = TachometerStyle.entries
        for (i in tachStyleButtons.indices) {
            val btn = tachStyleButtons[i]
            val style = allStyles.getOrNull(i) ?: continue
            val isActive = style.id == activeId
            btn.tag = if (isActive) "bg_btn_primary" else "bg_btn_secondary"
            val bg = if (isActive) themeHelper.btnPrimaryBg(isLightMode) else themeHelper.btnSecondaryBg(isLightMode)
            btn.background = bg.constantState?.newDrawable()?.mutate() ?: bg
            btn.setTextColor(if (isActive) themeHelper.btnPrimaryText(isLightMode) else themeHelper.textPrimary(isLightMode))
        }
    }

    private fun refreshTachAccentButtonStyles() {
        val activeId = settings.bikeTachAccentColor
        val allAccents = TachAccentColor.entries
        for (i in tachAccentButtons.indices) {
            val btn = tachAccentButtons[i]
            val accent = allAccents.getOrNull(i) ?: continue
            val isActive = accent.id == activeId
            btn.tag = if (isActive) "bg_btn_primary" else "bg_btn_secondary"
            val bg = if (isActive) themeHelper.btnPrimaryBg(isLightMode) else themeHelper.btnSecondaryBg(isLightMode)
            btn.background = bg.constantState?.newDrawable()?.mutate() ?: bg
            val textColor = when {
                isActive -> themeHelper.btnPrimaryText(isLightMode)
                accent == TachAccentColor.AUTO -> themeHelper.textPrimary(isLightMode)
                else -> if (isLightMode) accent.lightHex else accent.darkHex
            }
            btn.setTextColor(textColor)
        }
    }

    private fun renderTelemetry(t: BikeTelemetry, profile: VehicleProfile) {
        // Side icon-only OBD-II indicator (diff-cached)
        val obdColor = when (t.connectionState) {
            ObdConnectionState.CONNECTED -> themeHelper.green(isLightMode)
            ObdConnectionState.DEMO, ObdConnectionState.CONNECTING -> themeHelper.amber(isLightMode)
            ObdConnectionState.ERROR, ObdConnectionState.DISCONNECTED -> themeHelper.red(isLightMode)
        }
        if (obdColor != lastObdIconColor) {
            lastObdIconColor = obdColor
            ImageViewCompat.setImageTintList(
                ivSideObdStatus,
                ColorStateList.valueOf(obdColor)
            )
        }

        // Dynamic Cold Redline effective bounds (diff-cached)
        val effAmber = if (t.effectiveRedlineRpm > 0) t.effectiveAmberRpm else profile.amberRpm
        val effRed = if (t.effectiveRedlineRpm > 0) t.effectiveRedlineRpm else profile.redlineRpm
        val softActive = t.coldRedlineActive
        if (profile.topRpm != lastEffectiveTopRpm ||
            effAmber != lastEffectiveAmberRpm ||
            effRed != lastEffectiveRedlineRpm ||
            softActive != lastSoftRedlineActive
        ) {
            lastEffectiveTopRpm = profile.topRpm
            lastEffectiveAmberRpm = effAmber
            lastEffectiveRedlineRpm = effRed
            lastSoftRedlineActive = softActive
            rpmBarDashboard.setProfile(profile.topRpm, effAmber, effRed)
            rpmBarDashboard.setSoftRedline(softActive)
            clusterRpmBar.setProfile(profile.topRpm, effAmber, effRed)
            clusterRpmBar.setSoftRedline(softActive)
            clusterShiftLights.setProfile(profile.topRpm, effAmber, effRed)
        }

        val distSuffix = if (profile.speedUnit == SpeedUnit.MPH) "mi" else "km"

        // Sync switches without triggering listeners
        suppressSwitchCallbacks = true
        if (activeTab == Tab.DIAGNOSTICS && switchDemoFault.isChecked != t.demoFaultActive) {
            switchDemoFault.isChecked = t.demoFaultActive
        }
        val demoActive = t.connectionState == ObdConnectionState.DEMO
        if (switchSettingsDemoMode.isChecked != demoActive && activeTab != Tab.SETTINGS) {
            switchSettingsDemoMode.isChecked = demoActive
        }
        suppressSwitchCallbacks = false

        // --- TAB-GATED: DASHBOARD ---
        if (activeTab == Tab.DASHBOARD) {
            rpmBarDashboard.setRpm(t.rpm)
            if (settings.bikeDashEcoBarEnabled) {
                dashEcoIndicator.updateEco(t.ecoPct, t.ecoState, t.ecoHint)
            }

            val dashBinding = dashSlotBinding
            val dashMode = dashBinding.mode
            val dashLabel = dashBinding.label
            val dashVal = resolveSlotValue(dashBinding, t, profile)
            if (dashMode != lastDashSlotMode) {
                lastDashSlotMode = dashMode
                val d = resources.displayMetrics.density
                val lp = tvGearValue.layoutParams as? LinearLayout.LayoutParams
                when (dashMode) {
                    "NONE" -> {
                        slotDashGearChip.orientation = LinearLayout.HORIZONTAL
                        tvGearLabel.visibility = View.GONE
                        lp?.leftMargin = 0
                        tvGearValue.textSize = 22f
                        tvGearValue.setTextColor(themeHelper.textMuted(isLightMode))
                    }
                    "PID" -> {
                        slotDashGearChip.orientation = LinearLayout.VERTICAL
                        tvGearLabel.visibility = View.VISIBLE
                        tvGearLabel.textSize = 8f
                        lp?.leftMargin = 0
                        tvGearValue.textSize = 13.5f
                        tvGearValue.setTextColor(themeHelper.textPrimary(isLightMode))
                    }
                    else -> {
                        slotDashGearChip.orientation = LinearLayout.HORIZONTAL
                        tvGearLabel.visibility = View.VISIBLE
                        tvGearLabel.textSize = 10f
                        lp?.leftMargin = (6f * d).toInt()
                        tvGearValue.textSize = 27f
                        tvGearValue.setTextColor(themeHelper.textPrimary(isLightMode))
                    }
                }
                if (lp != null) tvGearValue.layoutParams = lp
            }
            if (dashLabel != lastDashGearLabelStr) {
                lastDashGearLabelStr = dashLabel
                tvGearLabel.text = dashLabel
            }
            if (dashVal != lastGearStr) {
                lastGearStr = dashVal
                tvGearValue.text = dashVal
            }

            if (lastDashScoreRaw.isNaN() || !sameCacheFloat(t.rideScore, lastDashScoreRaw)) {
                lastDashScoreRaw = t.rideScore
                val scoreStr = String.format(Locale.US, "%.1f", t.rideScore)
                if (scoreStr != lastScoreStr) {
                    lastScoreStr = scoreStr
                    tvDashScore.text = scoreStr
                }
                val scoreColor = when {
                    t.rideScore >= 7.5f -> themeHelper.green(isLightMode)
                    t.rideScore >= 5.0f -> themeHelper.amber(isLightMode)
                    else -> themeHelper.red(isLightMode)
                }
                if (scoreColor != lastScoreColor) {
                    lastScoreColor = scoreColor
                    tvDashScore.setTextColor(scoreColor)
                }
            }

            if (lastDashSpeedRaw.isNaN() ||
                !sameCacheFloat(t.speedKmh, lastDashSpeedRaw) ||
                profile.speedUnit != lastDashSpeedUnit
            ) {
                lastDashSpeedRaw = t.speedKmh
                lastDashSpeedUnit = profile.speedUnit
                val speedStr = BikeCalculations.formatSpeed(t.speedKmh, profile.speedUnit)
                if (speedStr != lastSpeedStr) {
                    lastSpeedStr = speedStr
                    tvSpeedValue.text = speedStr
                }
            }

            val thrInt = t.throttlePct.toInt()
            if (thrInt != lastDashThrInt) {
                lastDashThrInt = thrInt
                val thrPctStr = "$thrInt%"
                if (thrPctStr != lastThrStr) {
                    lastThrStr = thrPctStr
                    tvDashThr.text = thrPctStr
                    tvSpeedSubline.text = "THR $thrPctStr"
                }
            }

            val odoConverted = BikeCalculations.convertSpeed(t.odometerKm, profile.speedUnit).toInt()
            if (odoConverted != lastDashOdoInt) {
                lastDashOdoInt = odoConverted
                val odoStr = String.format(Locale.US, "%,d", odoConverted)
                if (odoStr != lastOdoStr) {
                    lastOdoStr = odoStr
                    tvDashOdo.text = odoStr
                }
            }

            if (lastDashTripKm.isNaN() ||
                !sameCacheFloat(t.tripDistanceKm, lastDashTripKm) ||
                profile.speedUnit != lastDashTripUnit
            ) {
                lastDashTripKm = t.tripDistanceKm
                lastDashTripUnit = profile.speedUnit
                val tripAStr = "${BikeCalculations.formatDistance(t.tripDistanceKm, profile.speedUnit)} $distSuffix"
                if (tripAStr != lastTripAStr) {
                    lastTripAStr = tripAStr
                    tvDashTripA.text = tripAStr
                }
            }

            if (lastDashBattVolt.isNaN() || !sameCacheFloat(t.batteryVoltageV, lastDashBattVolt)) {
                lastDashBattVolt = t.batteryVoltageV
                val battStr = String.format(Locale.US, "%.1fV", t.batteryVoltageV)
                if (battStr != lastBattStr) {
                    lastBattStr = battStr
                    tvDashBatt.text = battStr
                }
                val battColor = if (t.batteryVoltageV <= 11.8f) {
                    themeHelper.red(isLightMode)
                } else {
                    themeHelper.textPrimary(isLightMode)
                }
                if (battColor != lastBattColor) {
                    lastBattColor = battColor
                    tvDashBatt.setTextColor(battColor)
                }
            }

            if (lastDashTempC == Int.MIN_VALUE ||
                t.coolantTempC != lastDashTempC ||
                profile.tempUnit != lastDashTempUnit ||
                profile.coolantWarnC != lastDashTempWarnC
            ) {
                lastDashTempC = t.coolantTempC
                lastDashTempUnit = profile.tempUnit
                lastDashTempWarnC = profile.coolantWarnC
                val tempStr = BikeCalculations.formatTemp(t.coolantTempC, profile.tempUnit)
                if (tempStr != lastTempStr) {
                    lastTempStr = tempStr
                    tvTempValue.text = tempStr
                }
                val tempColor = when {
                    t.coolantTempC >= profile.coolantWarnC -> themeHelper.red(isLightMode)
                    t.coolantTempC >= profile.coolantWarnC - 10 -> themeHelper.amber(isLightMode)
                    else -> themeHelper.textPrimary(isLightMode)
                }
                if (tempColor != lastTempColor) {
                    lastTempColor = tempColor
                    tvTempValue.setTextColor(tempColor)
                }
            }

            if (lastDashFuelKmL.isNaN() ||
                !sameCacheFloat(t.avgFuelKmL, lastDashFuelKmL) ||
                profile.fuelUnit != lastDashFuelUnit
            ) {
                lastDashFuelKmL = t.avgFuelKmL
                lastDashFuelUnit = profile.fuelUnit
                val fuelFormatted = BikeCalculations.formatFuel(t.avgFuelKmL, profile.fuelUnit)
                val fuelStr = if (fuelFormatted == "--") "--" else "$fuelFormatted ${profile.fuelUnit.label}"
                if (fuelStr != lastFuelStr) {
                    lastFuelStr = fuelStr
                    tvFuelValue.text = fuelStr
                }
            }

            if (lastDashRangeKm == Int.MIN_VALUE ||
                t.estimatedRangeKm != lastDashRangeKm ||
                profile.speedUnit != lastDashRangeUnit
            ) {
                lastDashRangeKm = t.estimatedRangeKm
                lastDashRangeUnit = profile.speedUnit
                val rangeStr = BikeCalculations.formatRange(t.estimatedRangeKm, profile.speedUnit)
                if (rangeStr != lastRangeStr) {
                    lastRangeStr = rangeStr
                    tvRangeValue.text = rangeStr
                }
            }
        }

        // --- TAB-GATED: CLUSTER ---
        if (activeTab == Tab.CLUSTER) {
            clusterRpmBar.setRpm(t.rpm)
            clusterShiftLights.setRpm(t.rpm)
            if (settings.bikeClusterEcoBarEnabled) {
                clusterEcoIndicator.updateEco(t.ecoPct, t.ecoState, t.ecoHint)
            }

            if (lastClusterSpeedRaw.isNaN() ||
                !sameCacheFloat(t.speedKmh, lastClusterSpeedRaw) ||
                profile.speedUnit != lastClusterSpeedUnit
            ) {
                lastClusterSpeedRaw = t.speedKmh
                lastClusterSpeedUnit = profile.speedUnit
                val cSpeedStr = BikeCalculations.formatSpeed(t.speedKmh, profile.speedUnit)
                if (cSpeedStr != lastClusterSpeedStr) {
                    lastClusterSpeedStr = cSpeedStr
                    tvClusterSpeed.text = cSpeedStr
                }
            }

            val clusterGearBinding = clusterGearSlotBinding
            val cMode = clusterGearBinding.mode
            val cLabel = clusterGearBinding.label
            val cVal = resolveSlotValue(clusterGearBinding, t, profile)
            if (cMode != lastClusterSlotMode) {
                lastClusterSlotMode = cMode
                val d = resources.displayMetrics.density
                val lp = tvClusterGear.layoutParams as? LinearLayout.LayoutParams
                when (cMode) {
                    "NONE" -> {
                        tvClusterGearLabel.visibility = View.GONE
                        lp?.leftMargin = 0
                        tvClusterGear.textSize = 28f
                        tvClusterGear.setTextColor(themeHelper.textMuted(isLightMode))
                    }
                    "PID" -> {
                        tvClusterGearLabel.visibility = View.VISIBLE
                        lp?.leftMargin = (10f * d).toInt()
                        tvClusterGear.textSize = 24f
                        tvClusterGear.setTextColor(themeHelper.textPrimary(isLightMode))
                    }
                    else -> {
                        tvClusterGearLabel.visibility = View.VISIBLE
                        lp?.leftMargin = (10f * d).toInt()
                        tvClusterGear.textSize = 34f
                        tvClusterGear.setTextColor(themeHelper.textPrimary(isLightMode))
                    }
                }
                if (lp != null) tvClusterGear.layoutParams = lp
            }
            if (cLabel != lastClusterGearLabelStr) {
                lastClusterGearLabelStr = cLabel
                tvClusterGearLabel.text = cLabel
            }
            if (cVal != lastClusterGearStr) {
                lastClusterGearStr = cVal
                tvClusterGear.text = cVal
            }

            val tile1Binding = clusterTile1SlotBinding
            val t1Mode = tile1Binding.mode
            val t1Label = tile1Binding.label
            val t1Val = resolveSlotValue(tile1Binding, t, profile)
            if (t1Mode != lastClusterTile1Mode) {
                lastClusterTile1Mode = t1Mode
                val empty = t1Mode == "NONE"
                val labelColor = themeHelper.textMuted(isLightMode)
                tvClusterTile1Label.setTextColor(labelColor)
                tvClusterTile1Value.setTextColor(if (empty) labelColor else themeHelper.textPrimary(isLightMode))
            }
            val t1LabelText = if (t1Label.isEmpty()) clusterTileAddLabel else t1Label
            if (t1LabelText != lastClusterTile1LabelStr) {
                lastClusterTile1LabelStr = t1LabelText
                tvClusterTile1Label.text = t1LabelText
            }
            if (t1Val != lastClusterTile1ValueStr) {
                lastClusterTile1ValueStr = t1Val
                tvClusterTile1Value.text = t1Val
            }

            val tile2Binding = clusterTile2SlotBinding
            val t2Mode = tile2Binding.mode
            val t2Label = tile2Binding.label
            val t2Val = resolveSlotValue(tile2Binding, t, profile)
            if (t2Mode != lastClusterTile2Mode) {
                lastClusterTile2Mode = t2Mode
                val empty = t2Mode == "NONE"
                val labelColor = themeHelper.textMuted(isLightMode)
                tvClusterTile2Label.setTextColor(labelColor)
                tvClusterTile2Value.setTextColor(if (empty) labelColor else themeHelper.textPrimary(isLightMode))
            }
            val t2LabelText = if (t2Label.isEmpty()) clusterTileAddLabel else t2Label
            if (t2LabelText != lastClusterTile2LabelStr) {
                lastClusterTile2LabelStr = t2LabelText
                tvClusterTile2Label.text = t2LabelText
            }
            if (t2Val != lastClusterTile2ValueStr) {
                lastClusterTile2ValueStr = t2Val
                tvClusterTile2Value.text = t2Val
            }

            val clusterThrInt = t.throttlePct.toInt()
            if (lastClusterThrInt == Int.MIN_VALUE || clusterThrInt != lastClusterThrInt) {
                lastClusterThrInt = clusterThrInt
                val thrPctStr = "$clusterThrInt%"
                if (thrPctStr != lastClusterThrStr) {
                    lastClusterThrStr = thrPctStr
                    tvClusterThrottle.text = thrPctStr
                }
            }

            val odoDisplay = BikeCalculations.convertSpeed(t.odometerKm.coerceAtLeast(0f), profile.speedUnit).toInt()
            if (lastClusterOdoInt == Int.MIN_VALUE ||
                odoDisplay != lastClusterOdoInt ||
                profile.speedUnit != lastClusterOdoUnit
            ) {
                lastClusterOdoInt = odoDisplay
                lastClusterOdoUnit = profile.speedUnit
                val cOdoStr = "$odoDisplay $distSuffix"
                if (cOdoStr != lastClusterOdoStr) {
                    lastClusterOdoStr = cOdoStr
                    tvClusterOdometer.text = cOdoStr
                }
            }

            if (lastClusterTripKm.isNaN() ||
                !sameCacheFloat(t.tripDistanceKm, lastClusterTripKm) ||
                profile.speedUnit != lastClusterTripUnit
            ) {
                lastClusterTripKm = t.tripDistanceKm
                lastClusterTripUnit = profile.speedUnit
                val cTrip1Str = "${BikeCalculations.formatDistance(t.tripDistanceKm, profile.speedUnit)} $distSuffix"
                if (cTrip1Str != lastClusterTrip1Str) {
                    lastClusterTrip1Str = cTrip1Str
                    tvClusterTrip1.text = cTrip1Str
                }
            }

            if (lastClusterBattVolt.isNaN() || !sameCacheFloat(t.batteryVoltageV, lastClusterBattVolt)) {
                lastClusterBattVolt = t.batteryVoltageV
                val cBattStr = String.format(Locale.US, "%.1f V", t.batteryVoltageV)
                if (cBattStr != lastClusterBattStr) {
                    lastClusterBattStr = cBattStr
                    tvClusterBattery.text = cBattStr
                }
                val batteryColor = when {
                    t.batteryVoltageV <= 0.1f || t.batteryVoltageV <= 11.8f ->
                        themeHelper.red(isLightMode)
                    t.batteryVoltageV >= 13.0f ->
                        themeHelper.green(isLightMode)
                    else ->
                        themeHelper.textSecondary(isLightMode)
                }
                if (batteryColor != lastClusterBattColor) {
                    lastClusterBattColor = batteryColor
                    tvClusterBattery.setTextColor(batteryColor)
                }
            }

            if (lastClusterTempC == Int.MIN_VALUE ||
                t.coolantTempC != lastClusterTempC ||
                profile.tempUnit != lastClusterTempUnit ||
                profile.coolantWarnC != lastClusterTempWarnC
            ) {
                lastClusterTempC = t.coolantTempC
                lastClusterTempUnit = profile.tempUnit
                lastClusterTempWarnC = profile.coolantWarnC
                val cTempStr = BikeCalculations.formatTemp(t.coolantTempC, profile.tempUnit)
                if (cTempStr != lastClusterTempStr) {
                    lastClusterTempStr = cTempStr
                    tvClusterTemp.text = cTempStr
                }
                val clusterTempColor = when {
                    t.coolantTempC >= profile.coolantWarnC ->
                        themeHelper.red(isLightMode)
                    t.coolantTempC >= profile.coolantWarnC - 10 ->
                        themeHelper.amber(isLightMode)
                    else ->
                        themeHelper.green(isLightMode)
                }
                if (clusterTempColor != lastClusterTempColor) {
                    lastClusterTempColor = clusterTempColor
                    tvClusterTemp.setTextColor(clusterTempColor)
                }
            }

            if (lastClusterAvgFuelKmL.isNaN() ||
                !sameCacheFloat(t.avgFuelKmL, lastClusterAvgFuelKmL) ||
                profile.fuelUnit != lastClusterAvgFuelUnit
            ) {
                lastClusterAvgFuelKmL = t.avgFuelKmL
                lastClusterAvgFuelUnit = profile.fuelUnit
                val fuelFormatted = BikeCalculations.formatFuel(t.avgFuelKmL, profile.fuelUnit)
                val cAvgFuelStr = if (fuelFormatted == "--") "--" else "$fuelFormatted ${profile.fuelUnit.label}"
                if (cAvgFuelStr != lastClusterAvgFuelStr) {
                    lastClusterAvgFuelStr = cAvgFuelStr
                    tvClusterAvgFuel.text = cAvgFuelStr
                }
            }

            if (lastClusterInstFuelKmL.isNaN() ||
                !sameCacheFloat(t.instantFuelKmL, lastClusterInstFuelKmL) ||
                profile.fuelUnit != lastClusterInstFuelUnit
            ) {
                lastClusterInstFuelKmL = t.instantFuelKmL
                lastClusterInstFuelUnit = profile.fuelUnit
                val instFuelFormatted = BikeCalculations.formatFuel(t.instantFuelKmL, profile.fuelUnit)
                val cInstFuelStr = if (instFuelFormatted == "--") "--" else "$instFuelFormatted ${profile.fuelUnit.label}"
                if (cInstFuelStr != lastClusterInstFuelStr) {
                    lastClusterInstFuelStr = cInstFuelStr
                    tvClusterInstFuel.text = cInstFuelStr
                }
            }
        }

        // --- TAB-GATED: TELEMETRY ---
        if (activeTab == Tab.TELEMETRY) {
            val sMaxRpm = t.maxRpm.toString()
            if (sMaxRpm != lastTelMaxRpmStr) { lastTelMaxRpmStr = sMaxRpm; tvStatMaxRpm.text = sMaxRpm }
            val sMaxSpd = "${BikeCalculations.formatSpeed(t.maxSpeedKmh.toFloat(), profile.speedUnit)} ${profile.speedUnit.label}"
            if (sMaxSpd != lastTelMaxSpeedStr) { lastTelMaxSpeedStr = sMaxSpd; tvStatMaxSpeed.text = sMaxSpd }
            val sPeakTmp = BikeCalculations.formatTemp(t.peakTempC, profile.tempUnit)
            if (sPeakTmp != lastTelPeakTempStr) { lastTelPeakTempStr = sPeakTmp; tvStatPeakTemp.text = sPeakTmp }
            val sTrip = "${BikeCalculations.formatDistance(t.tripDistanceKm, profile.speedUnit)} $distSuffix"
            if (sTrip != lastTelTripStr) { lastTelTripStr = sTrip; tvStatTrip.text = sTrip }
            val sVolt = String.format(Locale.US, "%.1f V", t.batteryVoltageV)
            if (sVolt != lastTelVoltStr) { lastTelVoltStr = sVolt; tvStatVoltage.text = sVolt }
            val sLoad = "${t.engineLoadPct.toInt()}%"
            if (sLoad != lastTelLoadStr) { lastTelLoadStr = sLoad; tvStatLoad.text = sLoad }
            val sIntake = BikeCalculations.formatTemp(t.intakeTempC, profile.tempUnit)
            if (sIntake != lastTelIntakeStr) { lastTelIntakeStr = sIntake; tvStatIntake.text = sIntake }
            val sTime = formatDuration(t.sessionElapsedSec)
            if (sTime != lastTelTimeStr) { lastTelTimeStr = sTime; tvStatTime.text = sTime }

            val p060 = if (t.best0to60Sec > 0f) String.format(Locale.US, "%.1f s", t.best0to60Sec) else "-- s"
            if (p060 != lastPerf060Str) { lastPerf060Str = p060; tvPerf060.text = p060 }
            val p0100 = if (t.best0to100Sec > 0f) String.format(Locale.US, "%.1f s", t.best0to100Sec) else "-- s"
            if (p0100 != lastPerf0100Str) { lastPerf0100Str = p0100; tvPerf0100.text = p0100 }
            val p4080 = if (t.best40to80Sec > 0f) String.format(Locale.US, "%.1f s", t.best40to80Sec) else "-- s"
            if (p4080 != lastPerf4080Str) { lastPerf4080Str = p4080; tvPerf4080.text = p4080 }
            val pElev = String.format(Locale.US, "%dm · %+.1f%%", t.elevGainM, t.slopePct)
            if (pElev != lastPerfElevStr) { lastPerfElevStr = pElev; tvPerfElev.text = pElev }
            val pLean = if (!settings.bikeLeanAngleEnabled) {
                "OFF"
            } else {
                val im = t.imu
                String.format(
                    Locale.US, "%.0f° · %.0f°/%.0f° · %.1fG",
                    im.leanDeg, im.peakLeftDeg, im.peakRightDeg, im.longG
                )
            }
            if (pLean != lastPerfLeanStr) { lastPerfLeanStr = pLean; tvPerfLean.text = pLean }
        }

        // Top-edge peripheral shift / over-temp / low-voltage alert strip (diff-cached)
        if (t.safetyAlert != lastAlertLevel) {
            lastAlertLevel = t.safetyAlert
            when (t.safetyAlert) {
                ShiftAlertLevel.NONE -> viewShiftAlertBar.visibility = View.INVISIBLE
                ShiftAlertLevel.AMBER -> {
                    viewShiftAlertBar.setBackgroundColor(themeHelper.amber(isLightMode))
                    viewShiftAlertBar.visibility = View.VISIBLE
                }
                ShiftAlertLevel.RED, ShiftAlertLevel.OVER_TEMP, ShiftAlertLevel.LOW_VOLT -> {
                    viewShiftAlertBar.setBackgroundColor(themeHelper.red(isLightMode))
                    viewShiftAlertBar.visibility = View.VISIBLE
                }
            }
        }

        // Top warm-up readiness pill (diff-cached)
        val newWarmupVis = if (t.warmUp.stage == WarmUpStage.OFF) View.GONE else View.VISIBLE
        if (newWarmupVis != lastWarmupVis) {
            lastWarmupVis = newWarmupVis
            tvTopWarmupPill.visibility = newWarmupVis
        }
        if (newWarmupVis == View.VISIBLE) {
            val wText = if (t.warmUp.stage == WarmUpStage.READY) "READY" else "${t.warmUp.label} ${t.warmUp.progressPct}%"
            if (wText != lastWarmupText) {
                lastWarmupText = wText
                tvTopWarmupPill.text = wText
            }
            val wc = when (t.warmUp.stage) {
                WarmUpStage.READY -> themeHelper.green(isLightMode)
                WarmUpStage.WARMING -> themeHelper.amber(isLightMode)
                WarmUpStage.COLD -> themeHelper.textSecondary(isLightMode)
                WarmUpStage.OFF -> themeHelper.textMuted(isLightMode)
            }
            if (wc != lastWarmupColor) {
                lastWarmupColor = wc
                tvTopWarmupPill.setTextColor(wc)
            }
        }

        // --- TAB-GATED: SETTINGS ---
        if (activeTab == Tab.SETTINGS) {
            if (t.connectionMessage != lastSettingsObdStatus) {
                lastSettingsObdStatus = t.connectionMessage
                tvSettingsObdStatus.text = t.connectionMessage
            }
            val rowCount = telemetryRepo.dataLogger.count
            if (rowCount != lastSettingsExportCount) {
                lastSettingsExportCount = rowCount
                tvExportStatus.text = "$rowCount rows logged"
            }
            updateTpsCalPreview()
            updateGearCalPreview()
            updateFuelCalStatus()
        }

        // --- TAB-GATED: ADVANCED CLUSTER ---
        if (activeTab == Tab.ADVANCED_CLUSTER) {
            renderAdvancedCluster(t, profile)
        }

        // --- TAB-GATED: DIAGNOSTICS ---
        if (activeTab == Tab.DIAGNOSTICS) {
            renderDiagnostics(t)
        }
    }

    private fun renderDiagnostics(t: BikeTelemetry) {
        val faultPresent = t.milOn || t.dtcCodes.isNotEmpty()
        if (lastDiagMilFault != faultPresent) {
            lastDiagMilFault = faultPresent
            val milColor = if (faultPresent) themeHelper.red(isLightMode) else themeHelper.green(isLightMode)
            tvDiagMilStatus.setText(if (faultPresent) R.string.bike_diag_mil_on else R.string.bike_diag_mil_ok)
            tvDiagMilStatus.setTextColor(milColor)
            ImageViewCompat.setImageTintList(ivDiagMilIcon, ColorStateList.valueOf(milColor))
        }

        val hv = t.healthVerdict
        if (hv.severity != lastDiagHealthSeverity ||
            hv.title != lastDiagHealthTitle ||
            hv.detail != lastDiagHealthDetail
        ) {
            lastDiagHealthSeverity = hv.severity
            lastDiagHealthTitle = hv.title
            lastDiagHealthDetail = hv.detail
            val hvColor = when (hv.severity) {
                HealthSeverity.OK -> themeHelper.green(isLightMode)
                HealthSeverity.INFO -> themeHelper.textSecondary(isLightMode)
                HealthSeverity.WARN -> themeHelper.amber(isLightMode)
                HealthSeverity.CRIT -> themeHelper.red(isLightMode)
            }
            val hvText = if (hv.detail.isNotBlank()) "HEALTH: ${hv.title} — ${hv.detail}" else "HEALTH: ${hv.title}"
            if (hvText != lastDiagHealthText) {
                lastDiagHealthText = hvText
                tvDiagHealthVerdict.text = hvText
            }
            if (hvColor != lastDiagHealthColor) {
                lastDiagHealthColor = hvColor
                tvDiagHealthVerdict.setTextColor(hvColor)
            }
        }

        // Fuel Trim Health Badge
        if (t.fuelTrimStatus != lastDiagFuelTrimStatus ||
            t.fuelTrimSummary != lastDiagFuelTrimSummaryRaw
        ) {
            lastDiagFuelTrimStatus = t.fuelTrimStatus
            lastDiagFuelTrimSummaryRaw = t.fuelTrimSummary
            val ftBadge = t.fuelTrimStatus.label
            val ftSummary = t.fuelTrimSummary
            val ftColor = when (t.fuelTrimStatus) {
                FuelTrimStatus.OK -> themeHelper.green(isLightMode)
                FuelTrimStatus.UNKNOWN -> themeHelper.textMuted(isLightMode)
                FuelTrimStatus.RUNNING_LEAN, FuelTrimStatus.RUNNING_RICH -> themeHelper.amber(isLightMode)
                FuelTrimStatus.AIR_LEAK -> themeHelper.red(isLightMode)
            }
            if (ftBadge != lastDiagFuelTrimBadge) {
                lastDiagFuelTrimBadge = ftBadge
                tvDiagFuelTrimBadge.text = ftBadge
            }
            if (ftSummary != lastDiagFuelTrimSummary) {
                lastDiagFuelTrimSummary = ftSummary
                tvDiagFuelTrimSummary.text = ftSummary
            }
            if (ftColor != lastDiagFuelTrimColor) {
                lastDiagFuelTrimColor = ftColor
                tvDiagFuelTrimBadge.setTextColor(ftColor)
            }
        }

        // Last Crank Dip Test
        if (lastDiagCrankWeak == null ||
            t.crankWeak != lastDiagCrankWeak ||
            java.lang.Float.compare(t.crankMinVolt, lastDiagCrankMinVolt) != 0
        ) {
            lastDiagCrankWeak = t.crankWeak
            lastDiagCrankMinVolt = t.crankMinVolt
            val crankStr = when {
                t.crankMinVolt <= 0.1f -> "--"
                t.crankWeak -> String.format(Locale.US, "%.1f V · WEAK BATTERY!", t.crankMinVolt)
                else -> String.format(Locale.US, "%.1f V · HEALTHY", t.crankMinVolt)
            }
            val crankColor = when {
                t.crankMinVolt <= 0.1f -> themeHelper.textMuted(isLightMode)
                t.crankWeak -> themeHelper.red(isLightMode)
                else -> themeHelper.green(isLightMode)
            }
            if (crankStr != lastDiagCrankStr) {
                lastDiagCrankStr = crankStr
                tvDiagCrankStatus.text = crankStr
            }
            if (crankColor != lastDiagCrankColor) {
                lastDiagCrankColor = crankColor
                tvDiagCrankStatus.setTextColor(crankColor)
            }
        }

        // Subtle HEALTH alert pill
        val showHealthAlert = t.crankWeak ||
            t.fuelTrimStatus == FuelTrimStatus.RUNNING_LEAN ||
            t.fuelTrimStatus == FuelTrimStatus.RUNNING_RICH ||
            t.fuelTrimStatus == FuelTrimStatus.AIR_LEAK
        val alertVis = if (showHealthAlert) View.VISIBLE else View.GONE
        if (alertVis != lastDiagAlertVis) {
            lastDiagAlertVis = alertVis
            tvDiagHealthAlert.visibility = alertVis
        }
        if (showHealthAlert) {
            val alertColor = if (t.crankWeak || t.fuelTrimStatus == FuelTrimStatus.AIR_LEAK) {
                themeHelper.red(isLightMode)
            } else {
                themeHelper.amber(isLightMode)
            }
            if (alertColor != lastDiagHealthAlertColor) {
                lastDiagHealthAlertColor = alertColor
                tvDiagHealthAlert.setTextColor(alertColor)
            }
        }

        val ff = t.freezeFrame
        if (!lastDiagFreezeSeen || ff != lastDiagFreezeFrame) {
            lastDiagFreezeSeen = true
            lastDiagFreezeFrame = ff
            val ffText = if (ff == null) {
                "VIN / Freeze-Frame (Mode 02): Tap Read DTCs while connected"
            } else {
                val parts = ArrayList<String>()
                ff.vin?.let { parts.add("VIN $it") }
                ff.freezeDtc?.let { parts.add("DTC $it") }
                ff.rpm?.let { parts.add("$it RPM") }
                ff.speedKmh?.let { parts.add("$it km/h") }
                ff.coolantTempC?.let { parts.add("${it}°C") }
                ff.throttlePct?.let { parts.add(String.format(Locale.US, "THR %.0f%%", it)) }
                ff.ltftPct?.let { parts.add(String.format(Locale.US, "LTFT %+.1f%%", it)) }
                if (parts.isEmpty()) "VIN / Freeze-Frame: None stored by ECU" else parts.joinToString(" · ")
            }
            if (ffText != lastDiagFreezeStr) {
                lastDiagFreezeStr = ffText
                tvDiagFreezeFrame.text = ffText
            }
        }

        // DTC list
        val dtcCodes = t.dtcCodes
        if (lastDiagDtcCodes != dtcCodes) {
            lastDiagDtcCodes = dtcCodes
            // Remove all dynamic rows except tvDtcEmpty
            for (i in dtcListContainer.childCount - 1 downTo 0) {
                val child = dtcListContainer.getChildAt(i)
                if (child.id != R.id.tv_dtc_empty) {
                    dtcListContainer.removeViewAt(i)
                }
            }
            if (dtcCodes.isEmpty()) {
                tvDtcEmpty.visibility = View.VISIBLE
            } else {
                tvDtcEmpty.visibility = View.GONE
                val inflater = LayoutInflater.from(this)
                for (dtc in dtcCodes) {
                    addDtcRow(inflater, dtc)
                }
            }
        }

        // Raw PID rows (reused by PID key to avoid inflation churn)
        val inflater = LayoutInflater.from(this)
        for (entry in t.rawPids) {
            val holder = pidRowViews[entry.pid] ?: run {
                val created = inflater.inflate(R.layout.item_bike_pid_row, pidListContainer, false)
                if (isLightMode) {
                    themeHelper.applyTree(created, true)
                }
                val createdHolder = PidRowHolder(
                    created.findViewById<TextView>(R.id.tv_pid_code),
                    created.findViewById<TextView>(R.id.tv_pid_name),
                    created.findViewById<TextView>(R.id.tv_pid_value),
                    created.findViewById<TextView>(R.id.tv_pid_hex)
                )
                pidRowViews[entry.pid] = createdHolder
                pidListContainer.addView(created)
                createdHolder
            }
            if (holder.lastEntry != entry) {
                holder.lastEntry = entry
                bindPidRow(holder, entry)
            }
        }
    }

    private fun addDtcRow(inflater: LayoutInflater, dtc: DtcCode) {
        val row = inflater.inflate(R.layout.item_bike_dtc, dtcListContainer, false)
        if (isLightMode) {
            themeHelper.applyTree(row, true)
        }
        val accent = when (dtc.severity) {
            DtcSeverity.CRITICAL -> themeHelper.red(isLightMode)
            DtcSeverity.WARNING -> themeHelper.amber(isLightMode)
            DtcSeverity.INFO -> themeHelper.textSecondary(isLightMode)
        }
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

    private fun bindPidRow(holder: PidRowHolder, entry: RawPidEntry) {
        holder.code.text = entry.pid
        holder.name.text = entry.name
        holder.value.text = entry.valueDisplay
        holder.hex.text = entry.rawHex
    }

    private fun renderAaState(state: AaHostState) {
        val hasLocalError = state.connectionState == AaConnectionState.DISCONNECTED &&
            !localAaErrorMessage.isNullOrBlank()
        if (state.connectionState != AaConnectionState.DISCONNECTED) {
            localAaErrorMessage = null
        }

        val effectiveState = if (hasLocalError) AaConnectionState.ERROR else state.connectionState
        // Side icon-only AA indicator (green = connected, amber = connecting/scanning, red = disconnected/error)
        val aaColor = when (effectiveState) {
            AaConnectionState.CONNECTED -> themeHelper.green(isLightMode)
            AaConnectionState.CONNECTING, AaConnectionState.SCANNING -> themeHelper.amber(isLightMode)
            AaConnectionState.ERROR, AaConnectionState.DISCONNECTED -> themeHelper.red(isLightMode)
        }
        ImageViewCompat.setImageTintList(
            ivSideAaStatus,
            ColorStateList.valueOf(aaColor)
        )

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
            val statusColor = when (effectiveState) {
                AaConnectionState.ERROR -> themeHelper.red(isLightMode)
                AaConnectionState.SCANNING, AaConnectionState.CONNECTING -> themeHelper.amber(isLightMode)
                AaConnectionState.CONNECTED -> themeHelper.green(isLightMode)
                AaConnectionState.DISCONNECTED -> themeHelper.textMuted(isLightMode)
            }
            tvAaIdleSubtitle.setTextColor(statusColor)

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

        if (state.negotiatedWidth > 0 && state.negotiatedHeight > 0 &&
            (state.negotiatedWidth != lastNegotiatedVideoW || state.negotiatedHeight != lastNegotiatedVideoH)
        ) {
            lastNegotiatedVideoW = state.negotiatedWidth
            lastNegotiatedVideoH = state.negotiatedHeight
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
