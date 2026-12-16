package com.carlink.app.ui

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.carlink.app.F150Profile
import com.carlink.app.linkswell.LinkswellMusicControls
import com.carlink.app.entry.HomeLauncher
import com.carlink.app.ui.theme.RenderingMode
import com.carlink.app.ui.theme.RenderingPolicy
import com.carlink.app.ui.theme.ThemeMode
import com.carlink.app.ui.theme.UiProfileMode
import com.carlink.core.connection.Connection
import com.carlink.core.connection.DevicePreflight
import com.carlink.core.connection.toLinkState
import com.carlink.core.core.LinkStage
import com.carlink.core.core.LinkState
import com.carlink.core.entry.UsbWatcher
import com.carlink.core.settings.InterfaceSize
import com.carlink.core.settings.UnifiedSettingsStore
import com.carlink.core.settings.SystemBarPreferences
import com.carlink.core.audio.EqualizerController
import com.carlink.core.audio.EqualizerSettings
import com.shilapi.xcertplay.AirPlayPersistence
import com.shilapi.xcertplay.airplay.AirPlayPhysicalSizeBasis
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

data class DisplayPrefs(
    val themeMode: ThemeMode,
    val uiProfileMode: UiProfileMode,
    val interfaceScale: Float,
    val renderingMode: RenderingMode,
    val liteRendering: Boolean,
)

data class HomeState(val link: LinkState, val usbAttached: Boolean)
data class EntryRequest(val sequence: Long, val route: Route)

/** USB status and the small set of preferences exposed by this truck's receiver. */
class CarLinkViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val session = Connection.get(app)
    internal val trackControls = (app as? com.carlink.app.CarLinkApplication)?.musicControls ?: LinkswellMusicControls(app)
    private val uiPreferences = UiPreferences(app)
    private val store = UnifiedSettingsStore(app)
    private val bars = SystemBarPreferences(app)
    private val _usbAttached = MutableStateFlow(UsbWatcher.get(app).hasIphone())
    private val _permissionsNeeded = MutableStateFlow(missingPermissions().isNotEmpty())
    private val _carPlayWidth = MutableStateFlow(AirPlayPersistence.loadWidthPhysicalMm(app))
    private val _entryRequests = MutableStateFlow<EntryRequest?>(null)
    private var entrySequence = 0L
    private val _usbStartupPending = MutableStateFlow(false)
    internal var launcherHomeRequested = false
        private set
    private val _visibleRoute = MutableStateFlow<Route?>(null)
    private var pendingEntryRoute: Route? = null
    private val _systemBars = MutableStateFlow(bars.load())
    private val _equalizer = MutableStateFlow(EqualizerController.loadSettings(app))
    private val _callEchoCancellation = MutableStateFlow(AirPlayPersistence.loadCallEchoCancellation(app))
    private val _automaticTrackControls = MutableStateFlow(uiPreferences.automaticTrackControls)
    internal val automaticTrackControls = _automaticTrackControls.asStateFlow()
    internal val automaticTrackResult = (app as? com.carlink.app.CarLinkApplication)?.automaticMusicControls?.result
        ?: MutableStateFlow<com.carlink.app.linkswell.TrackControlResult?>(null).asStateFlow()

    val display: StateFlow<DisplayPrefs> = MutableStateFlow(DisplayPrefs(
        uiPreferences.themeMode, uiPreferences.uiProfileMode, uiPreferences.interfaceScale,
        uiPreferences.renderingMode, RenderingPolicy.lite(app, uiPreferences.renderingMode),
    ))
    val link: StateFlow<LinkState> = session.state.map { it.toLinkState() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, session.state.value.toLinkState())
    val home: StateFlow<HomeState> = combine(link, _usbAttached, ::HomeState)
        .stateIn(viewModelScope, SharingStarted.Eagerly, HomeState(link.value, _usbAttached.value))
    val permissionsNeeded: StateFlow<Boolean> = _permissionsNeeded.asStateFlow()
    val carPlayWidth: StateFlow<Int> = _carPlayWidth.asStateFlow()
    val entryRequests = _entryRequests.asStateFlow()
    val systemBars = _systemBars.asStateFlow()
    val equalizer = _equalizer.asStateFlow()
    val callEchoCancellation = _callEchoCancellation.asStateFlow()
    /** Collected only while HomeActivity is RESUMED; route restoration must finish first. */
    internal val automaticProjectionReady = combine(link, _usbStartupPending, _visibleRoute) { state, pending, route ->
        pending && route == Route.HOME && state.stage == LinkStage.CONNECTED
    }
    internal val usbStartupPending: Boolean get() = _usbStartupPending.value
    internal val isHomeRouteVisible: Boolean get() = _visibleRoute.value == Route.HOME

    private val usbReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: Intent) {
            _usbAttached.value = UsbWatcher.get(app).hasIphone()
        }
    }

    init {
        (app as? com.carlink.app.CarLinkApplication)?.automaticMusicControls?.setEnabled(_automaticTrackControls.value)
        ContextCompat.registerReceiver(app, usbReceiver, android.content.IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onCleared() { app.unregisterReceiver(usbReceiver) }

    fun connectUsb() { launcherHomeRequested = false; session.connectUsb() }
    fun retry() { launcherHomeRequested = false; session.retry() }
    fun disconnect() { cancelAutomaticProjection(); session.disconnect() }
    fun openSettingsFromCar() {
        pendingEntryRoute = Route.SETTINGS
        onRouteShown(Route.SETTINGS)
        requestEntry(Route.SETTINGS)
    }

    internal fun openClockFromLauncher(suppressProjection: Boolean = true) {
        pendingEntryRoute = Route.HOME
        if (suppressProjection) suppressAutomaticProjectionForHome()
        else cancelAutomaticProjection() // Initial default-Home startup may still auto-open a found phone.
        onRouteShown(Route.HOME)
        requestEntry(Route.HOME)
    }

    private fun requestEntry(route: Route) {
        _entryRequests.value = EntryRequest(++entrySequence, route)
    }

    internal fun takeEntryRequest(request: EntryRequest): Boolean {
        if (_entryRequests.value != request) return false
        _entryRequests.value = null
        return true
    }

    internal fun requestUsbStartupProjection(fromUsbIntent: Boolean = false) {
        if (fromUsbIntent) launcherHomeRequested = false
        if (launcherHomeRequested) return
        if (_visibleRoute.value == null || _visibleRoute.value == Route.HOME) _usbStartupPending.value = true
    }

    internal fun suppressAutomaticProjectionForHome() {
        launcherHomeRequested = true
        cancelAutomaticProjection()
    }

    internal fun cancelAutomaticProjection() { _usbStartupPending.value = false }

    internal fun onRouteShown(route: Route) {
        // An old frame can precede a car-Settings or Android-Home navigation effect.
        // Keep the latest requested destination authoritative until its frame renders.
        if (pendingEntryRoute != null && route != pendingEntryRoute) return
        _visibleRoute.value = route
        if (route != Route.HOME) cancelAutomaticProjection()
    }

    internal fun onRouteRendered(route: Route) {
        if (route == pendingEntryRoute) pendingEntryRoute = null
        onRouteShown(route)
    }

    internal fun openStartupProjectionIfReady() {
        if (!_usbStartupPending.value || _visibleRoute.value != Route.HOME || link.value.stage != LinkStage.CONNECTED) return
        _usbStartupPending.value = false // Consume before launching: returning Home must not open it again.
        returnToProjection()
    }

    fun returnToProjection() {
        if (link.value.stage != LinkStage.CONNECTED) return
        cancelAutomaticProjection()
        HomeLauncher.returnToExistingProjection(app)
    }

    fun refresh() {
        _usbAttached.value = UsbWatcher.get(app).hasIphone()
        _permissionsNeeded.value = missingPermissions().isNotEmpty()
        _carPlayWidth.value = AirPlayPersistence.loadWidthPhysicalMm(app)
        _systemBars.value = bars.load()
        _equalizer.value = EqualizerController.loadSettings(app)
        _callEchoCancellation.value = AirPlayPersistence.loadCallEchoCancellation(app)
    }

    fun missingPermissions(): List<String> = DevicePreflight.requiredPermissions()
        .filter { app.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    fun recheckAfterFix() {
        refresh()
        if (link.value.stage == LinkStage.FAILED) retry()
    }

    /** The next session reads this value, so changing size never interrupts the current phone. */
    fun setCarPlayWidth(width: Int) {
        if (width !in F150Profile.carPlayWidths) return
        AirPlayPersistence.savePhysicalSizeBasis(app, AirPlayPhysicalSizeBasis.WIDTH)
        AirPlayPersistence.saveWidthPhysicalMm(app, width)
        _carPlayWidth.value = width
        store.save(store.load().copy(interfaceSize = InterfaceSize.CUSTOM))
    }

    fun showStatusBar(visible: Boolean) {
        bars.showStatusBar(visible)
        _systemBars.value = bars.load()
    }

    fun showBottomBar(visible: Boolean) {
        bars.showBottomBar(visible)
        _systemBars.value = bars.load()
    }

    fun setEqualizerEnabled(enabled: Boolean) = saveEqualizer(_equalizer.value.copy(enabled = enabled))

    fun setEqualizerBand(index: Int, gain: Float) {
        if (index !in EqualizerController.frequenciesHz.indices) return
        saveEqualizer(_equalizer.value.copy(bandGainsDb = _equalizer.value.bandGainsDb.mapIndexed { band, old ->
            if (band == index) gain else old
        }))
    }

    fun resetEqualizer() { _equalizer.value = EqualizerController.reset(app) }

    fun setCallEchoCancellation(enabled: Boolean) {
        AirPlayPersistence.saveCallEchoCancellation(app, enabled)
        _callEchoCancellation.value = enabled
    }

    fun setAutomaticTrackControls(enabled: Boolean) {
        uiPreferences.automaticTrackControls = enabled
        _automaticTrackControls.value = enabled
        (app as? com.carlink.app.CarLinkApplication)?.automaticMusicControls?.setEnabled(enabled)
    }

    private fun saveEqualizer(settings: EqualizerSettings) {
        _equalizer.value = EqualizerController.saveSettings(app, settings)
    }


}
