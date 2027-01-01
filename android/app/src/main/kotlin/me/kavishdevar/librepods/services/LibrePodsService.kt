package me.kavishdevar.librepods.services

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.appwidget.AppWidgetManager
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelUuid
import android.os.ext.SdkExtensions
import android.provider.Settings
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.HeartRateRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.audio.EldDecoder
import me.kavishdevar.librepods.audio.WavWriter
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AppleEvent
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSourceType
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MagicKeyType
import me.kavishdevar.librepods.core.bluetooth.ble.BLEManager
import me.kavishdevar.librepods.core.data.apple.AccessoryState
import me.kavishdevar.librepods.core.data.heartrate.HeartRateSample
import me.kavishdevar.librepods.core.data.recording.Recording
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.BaseCapability
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.core.devices.ComponentStatus
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.Device
import me.kavishdevar.librepods.core.devices.DeviceComponent
import me.kavishdevar.librepods.core.devices.DeviceComponentState
import me.kavishdevar.librepods.core.devices.format
import me.kavishdevar.librepods.core.devices.hasSameState
import me.kavishdevar.librepods.core.utils.redactMac
import me.kavishdevar.librepods.data.app.LibrePodsIntents
import me.kavishdevar.librepods.data.xposed.XposedRemotePrefProvider
import me.kavishdevar.librepods.database.app.AppSettingsEntity
import me.kavishdevar.librepods.presentation.activities.MainActivity
import me.kavishdevar.librepods.presentation.overlays.IslandType
import me.kavishdevar.librepods.presentation.overlays.IslandWindow
import me.kavishdevar.librepods.presentation.overlays.ProximityCardWindow
import me.kavishdevar.librepods.presentation.widgets.BatteryWidget
import me.kavishdevar.librepods.utils.MediaController
import me.kavishdevar.librepods.utils.calculateLevel
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import kotlin.collections.getOrNull
import kotlin.time.Duration
import kotlin.time.toJavaInstant

private const val TAG = "LibrePodsService"

@SuppressLint("MissingPermission")
class LibrePodsService: Service() {
    inner class LocalBinder : Binder() {
        fun getService(): LibrePodsService = this@LibrePodsService
    }

    private val binder = LocalBinder()

    private val _devices = MutableStateFlow<Map<MacAddress, Device<*, *, *>>>(emptyMap())
    val devices = _devices.asStateFlow()

    private val serviceCoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    val irkMap = ConcurrentHashMap<MacAddress, ByteArray>()
    val encKeyMap = ConcurrentHashMap<MacAddress, ByteArray>()

    private val eldDecoder = EldDecoder()

    private enum class TakeoverPhase {
        CONNECTING_AACP,
        HIJACK_SENT,
        CONNECTING_A2DP
    }

    private class TakeoverSession(
        val startedAtMs: Long,
        @Volatile var phase: TakeoverPhase,
        @Volatile var hijackSentAtMs: Long = 0L,
        @Volatile var peerReleasedAudio: Boolean = false,
        @Volatile var localAudioConfirmed: Boolean = false,
        @Volatile var reassertedOwnership: Boolean = false,
        @Volatile var effectsActivated: Boolean = true,
        val a2dpActivated: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false)
    )

    private val wavWriters = ConcurrentHashMap<Recording, WavWriter>()
    private val otherDeviceTookOverByMac = ConcurrentHashMap<MacAddress, Boolean>()
    private val reversedBlockUntilByMac = ConcurrentHashMap<MacAddress, Long>()
    private val lastYieldAtByMac = ConcurrentHashMap<MacAddress, Long>()
    private val activeTakeovers = ConcurrentHashMap<MacAddress, TakeoverSession>()
    private val takeoverJobsByMac = ConcurrentHashMap<MacAddress, Job>()
    private val a2dpConnectedWaiters = ConcurrentHashMap<MacAddress, CompletableDeferred<Unit>>()
    private val connectingJobsByMac = ConcurrentHashMap<MacAddress, Job>()
    private val disconnectingJobsByMac = ConcurrentHashMap<MacAddress, Job>()
    private val a2dpConnectedByMac = ConcurrentHashMap<MacAddress, Boolean>()
    private val knownPeersByMac = ConcurrentHashMap<MacAddress, Set<MacAddress>>()
    private val peerNameCache = ConcurrentHashMap<String, String>()
    private val tipiAttemptedWhileWorn = ConcurrentHashMap.newKeySet<MacAddress>()
    @Volatile
    private var lastBlindPageAtMs = 0L
    private val lastConnectedAtByMac = ConcurrentHashMap<MacAddress, Long>()
    private val standbyRejoinTimesByMac = ConcurrentHashMap<MacAddress, MutableList<Long>>()
    private val standbyRejoinJobsByMac = ConcurrentHashMap<MacAddress, Job>()
    private val standbyRejoinBlockedUntilByMac = ConcurrentHashMap<MacAddress, Long>()
    @Volatile
    private var btTurningOff = false
    private val a2dpSeeded = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile
    private var telephonyRegistered = false
    @Volatile
    private var cachedVendorIdHook = false
    private val lastTipiAttemptByMac = ConcurrentHashMap<MacAddress, Long>()
    @Volatile
    private var cachedLocalMac: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun isValidBluetoothMac(mac: String?): Boolean {
        if (mac.isNullOrBlank()) return false
        val normalized = mac.uppercase()
        return normalized.matches(Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}")) &&
            normalized != "00:00:00:00:00:00" &&
            normalized != "02:00:00:00:00:00"
    }

    private fun saveLocalBluetoothMac(mac: String) {
        val normalized = mac.uppercase()
        if (!isValidBluetoothMac(normalized)) return
        if (cachedLocalMac != normalized) {
            cachedLocalMac = normalized
            getSharedPreferences("settings", MODE_PRIVATE)
                .edit()
                .putString("self_mac_address", normalized)
                .apply()
            MediaController.updateLocalMac(normalized)
            Log.i(TAG, "Cached local Bluetooth MAC: $normalized")
        }
    }

    private fun resolveLocalBluetoothMac(device: AppleDevice? = null): String? {
        if (isValidBluetoothMac(cachedLocalMac)) {
            return cachedLocalMac
        }
        val fromPrefs = getSharedPreferences("settings", MODE_PRIVATE)
            .getString("self_mac_address", null)
        if (isValidBluetoothMac(fromPrefs)) {
            cachedLocalMac = fromPrefs!!.uppercase()
            return cachedLocalMac
        }
        val fromSettings = try {
            Settings.Secure.getString(contentResolver, "bluetooth_address")
        } catch (_: Exception) {
            null
        }
        if (isValidBluetoothMac(fromSettings)) {
            saveLocalBluetoothMac(fromSettings!!)
            return cachedLocalMac
        }
        val fromAdapter = try {
            getSystemService(BluetoothManager::class.java)?.adapter?.address
        } catch (_: Exception) {
            null
        }
        if (isValidBluetoothMac(fromAdapter)) {
            saveLocalBluetoothMac(fromAdapter!!)
            return cachedLocalMac
        }
        // If only 1 device is connected to the AirPods right now, that MAC is guaranteed to be this host.
        val connected = device?.state?.value?.connectedDevices.orEmpty()
        if (connected.size == 1 && isValidBluetoothMac(connected[0].macAddress.value)) {
            saveLocalBluetoothMac(connected[0].macAddress.value)
            return cachedLocalMac
        }
        return null
    }

    private fun savePeerName(mac: String, name: String) {
        val normalized = mac.uppercase()
        val trimmed = name.trim()
        if (trimmed.isBlank() || trimmed == "Other device" || trimmed == "Apple device") return
        if (peerNameCache[normalized] != trimmed) {
            peerNameCache[normalized] = trimmed
            getSharedPreferences("settings", MODE_PRIVATE)
                .edit()
                .putString("peer_name_$normalized", trimmed)
                .apply()
        }
    }

    private fun resolvePeerName(device: AppleDevice, peerMac: String?): String? {
        val normalized = peerMac?.uppercase()
        val fromConnected = if (normalized != null) {
            device.state.value.connectedDevices.find { it.macAddress.value.uppercase() == normalized }?.type
        } else {
            val localMac = resolveLocalBluetoothMac(device)
            device.state.value.connectedDevices.firstOrNull { localMac == null || it.macAddress.value != localMac }?.type
        }
        if (!fromConnected.isNullOrBlank()) {
            if (normalized != null) savePeerName(normalized, fromConnected)
            return fromConnected
        }
        if (normalized != null) {
            peerNameCache[normalized]?.let { return it }
            val fromPrefs = getSharedPreferences("settings", MODE_PRIVATE)
                .getString("peer_name_$normalized", null)
            if (!fromPrefs.isNullOrBlank()) {
                peerNameCache[normalized] = fromPrefs
                return fromPrefs
            }
        }
        return "iPhone"
    }

    private fun isBlockedByRecentPeerReverse(mac: MacAddress): Boolean {
        val until = reversedBlockUntilByMac[mac] ?: return false
        if (System.currentTimeMillis() < until) return true
        reversedBlockUntilByMac.remove(mac, until)
        return false
    }

    private fun cancelActiveTakeover(mac: MacAddress) {
        activeTakeovers.remove(mac)
        a2dpConnectedWaiters.remove(mac)?.cancel()
        takeoverJobsByMac.remove(mac)?.cancel()
    }

    private fun yieldAudioToOtherDevice(
        device: AppleDevice,
        otherDeviceName: String?,
        reversed: Boolean = false,
        sendOwnershipFalse: Boolean = true,
        showPopup: Boolean = true
    ) {
        val now = System.currentTimeMillis()
        val lastYield = lastYieldAtByMac[device.macAddress] ?: 0L
        val recentlyYielded = now - lastYield < 900L
        lastYieldAtByMac[device.macAddress] = now

        Log.i(TAG, "Yielding audio on ${device.macAddress.toRedactedString()} to ${otherDeviceName ?: "other device"} (reversed=$reversed, recentlyYielded=$recentlyYielded)")
        cancelActiveTakeover(device.macAddress)
        otherDeviceTookOverByMac[device.macAddress] = true
        if (reversed) {
            reversedBlockUntilByMac[device.macAddress] = System.currentTimeMillis() + 5000L
        }
        MediaController.unmuteStreamAfterHandoff()
        MediaController.markPausedForOtherDevice(900L)
        MediaController.sendPause(force = true)

        if (sendOwnershipFalse) {
            device.setOwnsConnection(false)
        }
        // Atomically set policy=0 and disconnect A2DP/HFP while keeping BR/EDR ACL + AACP alive.
        device.releaseAudioProfiles()

        if (showPopup && !recentlyYielded) {
            showIsland(
                device = device,
                type = IslandType.MOVED_TO_OTHER_DEVICE,
                reversed = reversed,
                otherDeviceName = otherDeviceName ?: "Other device"
            )
        }
    }

    private fun shouldTakeOverForState(
        trigger: String,
        accessoryState: AccessoryState,
        settings: AppleSettings
    ): Boolean {
        // Note: AirPods Max 2 (A3454) regularly broadcasts data[10]=0x09 (mapped to HangingUp)
        // or Unknown during normal dual-connected idle/media states; only block media takeover
        // during an actual active phone call (Call / Ringing).
        return when (trigger) {
            "phone" -> when (accessoryState) {
                AccessoryState.Disconnected -> settings.connectOnPhoneWhenAccessoryDisconnected
                AccessoryState.Idle -> settings.connectOnPhoneWhenAccessoryIdle
                AccessoryState.Music -> settings.connectOnPhoneWhenAccessoryMusic
                AccessoryState.HangingUp, AccessoryState.Unknown ->
                    settings.connectOnPhoneWhenAccessoryIdle || settings.connectOnPhoneWhenAccessoryMusic
                else -> false
            }
            "media" -> when (accessoryState) {
                AccessoryState.Disconnected -> settings.connectOnMediaWhenAccessoryDisconnected
                AccessoryState.Idle -> settings.connectOnMediaWhenAccessoryIdle
                AccessoryState.Music -> settings.connectOnMediaWhenAccessoryMusic
                AccessoryState.HangingUp, AccessoryState.Unknown ->
                    settings.connectOnMediaWhenAccessoryIdle || settings.connectOnMediaWhenAccessoryMusic
                AccessoryState.Call, AccessoryState.Ringing -> false
            }
            else -> false
        }
    }

    private val appleRepository by lazy {
        (application as LibrePodsApplication).appleRepository
    }

    private val appDataRepository by lazy {
        (application as LibrePodsApplication).appDataRepository
    }

    private val widgetConfigRepository by lazy {
        (application as LibrePodsApplication).widgetConfigRepository
    }

    private val heartRateRepository by lazy {
        (application as LibrePodsApplication).heartRateRepository
    }


    private val bleManager by lazy {
        val settings = appDataRepository.settings.value
        BLEManager(
            context = this,
            scope = serviceCoroutineScope,

            scanMode = settings.bleScanMode,
            reportDelay = 0L,

            getDevices = { devices.value },

            irkMap = irkMap,
            encKeyMap = encKeyMap
        )
    }

    @Suppress("unused")
    private val recordingRepository by lazy {
        (application as LibrePodsApplication).recordingRepository
    }

    private val healthConnectClient by lazy {
        (application as LibrePodsApplication).healthConnectClient
    }

    private val islandWindow: IslandWindow by lazy {
        (application as LibrePodsApplication).islandWindow
    }

    private val proximityCardWindow: ProximityCardWindow by lazy {
        (application as LibrePodsApplication).proximityCardWindow
    }

    @Suppress("unused")
    private fun observeCameraState() {
        CoroutineScope(Dispatchers.IO).launch {
            LibrePodsAccessibilityService.isCameraOpen.collect { isCamera ->
                if (isCamera) {
                    Log.d(TAG, "Camera is open")
                } else {
                    Log.d(TAG, "Camera is closed")
                }
            }
        }
    }

    private var isCallRinging = false

    private val telephonyCallback = object: TelephonyCallback(), TelephonyCallback.CallStateListener {
        override fun onCallStateChanged(state: Int) {
            if (state == TelephonyManager.CALL_STATE_RINGING) {
                isCallRinging = true
                attemptConnect("phone")
                _devices.value.values.firstOrNull { device ->
                    device is AppleDevice &&
                    device.connectionState.value == ConnectionState.CONNECTED &&
                    device.state.value.componentState.any { it.status == ComponentStatus.IN_EAR }
                }?.let { device ->
                    (device as AppleDevice).detectHeadGestures { accept ->
                        if (!isCallRinging) return@detectHeadGestures

                        try {
                            val telecomManager = getSystemService(TelecomManager::class.java)

                            @Suppress("DEPRECATION")
                            if (accept) {
                                telecomManager?.acceptRingingCall(
                                    VideoProfile.STATE_AUDIO_ONLY
                                )
                                Toast.makeText(
                                    this@LibrePodsService,
                                    getString(R.string.call_accepted),
                                    Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                Toast.makeText(
                                    this@LibrePodsService,
                                    getString(R.string.call_rejected),
                                    Toast.LENGTH_SHORT
                                ).show()
                                telecomManager?.endCall()
                            }

                            isCallRinging = false
                            device.stopHeadTracking()

                        } catch (e: Exception) {
                            Log.e(TAG, "Error accepting call", e)
                        }
                    }
                }
            } else {
                if (isCallRinging) {
                    _devices.value.values.firstOrNull { device ->
                        device is AppleDevice &&
                        device.connectionState.value == ConnectionState.CONNECTED &&
                        device.state.value.componentState.any { it.status == ComponentStatus.IN_EAR }
                    }?.let { device ->
                        (device as AppleDevice).stopHeadTracking()
                    }
                }
            }
        }
    }

    private fun startSmartRoutingTakeover(
        device: AppleDevice,
        trigger: String,
        waitForPeers: Boolean,
        forceResumeMedia: Boolean = false,
        reversed: Boolean = false,
        bleConfirmedNearby: Boolean = true
    ) {
        if (takeoverJobsByMac[device.macAddress]?.isActive == true) {
            Log.d(TAG, "Takeover job already active for ${device.macAddress.toRedactedString()}, skipping duplicate ($trigger)")
            return
        }

        val isColdConnect = !device.isAacpConnected
        val deferEffectsUntilConnected = isColdConnect && !bleConfirmedNearby
        val initialPhase = if (isColdConnect) TakeoverPhase.CONNECTING_AACP else TakeoverPhase.HIJACK_SENT
        val session = TakeoverSession(
            startedAtMs = System.currentTimeMillis(),
            phase = initialPhase,
            effectsActivated = !deferEffectsUntilConnected
        )
        // Register active takeover synchronously BEFORE launching coroutine so incoming initial
        // 0x0F state dumps (AUDIO_SOURCE / OWNS_CONNECTION) can never trigger self-sabotage.
        activeTakeovers[device.macAddress] = session
        if (!deferEffectsUntilConnected) {
            otherDeviceTookOverByMac[device.macAddress] = false
            reversedBlockUntilByMac.remove(device.macAddress)
            MediaController.clearOwnershipCooldown()
        }

        val needsRouteHandoff = a2dpConnectedByMac[device.macAddress] != true ||
            !MediaController.isMediaRoutedTo(device.macAddress)
        var pausedForHandoff = forceResumeMedia
        if (!deferEffectsUntilConnected) {
            if (trigger == "media" && needsRouteHandoff) {
                // Mute STREAM_MUSIC synchronously for 0ms speaker leak.
                // On Tier 1 warm handoff (~350-450ms), keep video/music playing smoothly under mute
                // without sending KEYCODE_MEDIA_PAUSE (prevents short-video feeds from freezing or
                // tearing down deep-buffer AudioTracks mid-handoff). Only pause on Tier 2 cold connect.
                MediaController.ensureStreamMutedForHandoff(if (isColdConnect) 6500L else 3500L)
                if (isColdConnect && MediaController.getMusicActive()) {
                    MediaController.pausedWhileTakingOver = true
                    MediaController.sendPause(force = true)
                    pausedForHandoff = true
                }
            }
            showIsland(device = device, type = IslandType.TAKING_OVER)
        }

        val job = serviceCoroutineScope.launch {
            executeSmartRoutingTakeover(
                device = device,
                session = session,
                trigger = trigger,
                waitForPeers = waitForPeers,
                shouldResumeMedia = pausedForHandoff,
                reversed = reversed,
                bleConfirmedNearby = bleConfirmedNearby,
                deferredEffects = deferEffectsUntilConnected
            )
        }
        takeoverJobsByMac[device.macAddress] = job
    }

    private suspend fun waitForA2dpAndAudioRoute(
        device: AppleDevice,
        session: TakeoverSession,
        a2dpWaiter: CompletableDeferred<Unit>
    ): Boolean {
        var connected = a2dpConnectedByMac[device.macAddress] == true ||
            withTimeoutOrNull(1500L) { a2dpWaiter.await() } != null

        if (!connected && activeTakeovers[device.macAddress] === session && otherDeviceTookOverByMac[device.macAddress] != true) {
            Log.i(TAG, "A2DP not yet connected 1.5s after hijack for ${device.macAddress.toRedactedString()}; retrying acquireAudioProfiles() #1")
            device.acquireAudioProfiles(deferHeadsetMs = 450L) {
                a2dpConnectedByMac[device.macAddress] = true
                a2dpWaiter.complete(Unit)
            }
            connected = a2dpConnectedByMac[device.macAddress] == true ||
                withTimeoutOrNull(1600L) { a2dpWaiter.await() } != null
        }

        if (!connected && activeTakeovers[device.macAddress] === session && otherDeviceTookOverByMac[device.macAddress] != true) {
            Log.i(TAG, "A2DP not yet connected 3.1s after hijack for ${device.macAddress.toRedactedString()}; retrying acquireAudioProfiles() #2")
            device.acquireAudioProfiles(deferHeadsetMs = 450L) {
                a2dpConnectedByMac[device.macAddress] = true
                a2dpWaiter.complete(Unit)
            }
            connected = a2dpConnectedByMac[device.macAddress] == true ||
                withTimeoutOrNull(1800L) { a2dpWaiter.await() } != null
        }

        if (!connected || activeTakeovers[device.macAddress] !== session) {
            return false
        }

        // Promote AirPods as Android's active audio device exactly once per takeover session
        // and wait until AudioPolicyManager moves USAGE_MEDIA off speaker onto TYPE_BLUETOOTH_A2DP.
        if (session.a2dpActivated.compareAndSet(false, true)) {
            device.activateA2dpDevice()
        }
        val routeDeadline = System.currentTimeMillis() + 1200L
        while (activeTakeovers[device.macAddress] === session &&
            !MediaController.isMediaRoutedTo(device.macAddress) &&
            System.currentTimeMillis() < routeDeadline
        ) {
            delay(60)
        }
        return activeTakeovers[device.macAddress] === session && a2dpConnectedByMac[device.macAddress] == true
    }

    private suspend fun executeSmartRoutingTakeover(
        device: AppleDevice,
        session: TakeoverSession,
        trigger: String,
        waitForPeers: Boolean,
        shouldResumeMedia: Boolean,
        reversed: Boolean = false,
        bleConfirmedNearby: Boolean = true,
        deferredEffects: Boolean = false
    ) {
        try {
            if (!device.isAacpConnected) {
                session.phase = TakeoverPhase.CONNECTING_AACP
                Log.i(TAG, "Connecting AACP (single-flight, bleConfirmedNearby=$bleConfirmedNearby) before Smart Routing hijack for ${device.macAddress.toRedactedString()}")
                val connected = device.awaitConnect()
                if (activeTakeovers[device.macAddress] !== session) return
                if (!connected) {
                    if (!bleConfirmedNearby) {
                        // AirPods appear unreachable or asleep: back off to 20s total and do not disturb speaker audio.
                        lastBlindPageAtMs = System.currentTimeMillis() + 12_000L
                        Log.i(TAG, "Blind bonded page failed for ${device.macAddress.toRedactedString()}; leaving speaker audio untouched (20s backoff)")
                        return
                    }
                    Log.w(TAG, "AACP connect failed during takeover; attempting direct A2DP acquire")
                    session.phase = TakeoverPhase.CONNECTING_A2DP
                    val directWaiter = CompletableDeferred<Unit>().also {
                        a2dpConnectedWaiters[device.macAddress] = it
                    }
                    device.acquireAudioProfiles {
                        a2dpConnectedByMac[device.macAddress] = true
                        directWaiter.complete(Unit)
                    }
                    val routed = waitForA2dpAndAudioRoute(device, session, directWaiter)
                    MediaController.unmuteStreamAfterHandoff()
                    if (routed) {
                        if (trigger == "media" && (shouldResumeMedia || MediaController.pausedWhileTakingOver)) {
                            MediaController.sendPlay(replayWhenPaused = true, force = true, onlyIfNotActive = true)
                        }
                        showIsland(device = device, type = IslandType.CONNECTED)
                    } else {
                        MediaController.pausedWhileTakingOver = false
                    }
                    return
                }
                if (deferredEffects) {
                    session.effectsActivated = true
                    otherDeviceTookOverByMac[device.macAddress] = false
                    reversedBlockUntilByMac.remove(device.macAddress)
                    MediaController.clearOwnershipCooldown()
                    if (trigger == "media") {
                        MediaController.ensureStreamMutedForHandoff(5500L)
                    }
                    showIsland(device = device, type = IslandType.TAKING_OVER)
                }
            }

            var localMac = resolveLocalBluetoothMac(device)
            if (waitForPeers) {
                val deadline = System.currentTimeMillis() + 2400L
                var singleHostSeenAt = 0L
                while (System.currentTimeMillis() < deadline && activeTakeovers[device.macAddress] === session) {
                    localMac = resolveLocalBluetoothMac(device)
                    val connectedList = device.state.value.connectedDevices
                    val peers = connectedList
                        .map { it.macAddress }
                        .filter { localMac == null || it.value != localMac }
                    if (peers.isNotEmpty()) break
                    if (connectedList.isNotEmpty()) {
                        if (singleHostSeenAt == 0L) {
                            singleHostSeenAt = System.currentTimeMillis()
                        } else if (System.currentTimeMillis() - singleHostSeenAt >= 160L) {
                            // AirPods already reported ConnectedDevices with only this host connected.
                            break
                        }
                    }
                    delay(25)
                }
            }
            if (activeTakeovers[device.macAddress] !== session) return

            localMac = resolveLocalBluetoothMac(device)
            val peers = device.state.value.connectedDevices
                .map { it.macAddress }
                .filter { localMac == null || it.value != localMac }

            // 1. Tell AirPods + peer (iPhone) we are taking ownership BEFORE opening A2DP,
            //    so iPhone gracefully yields AVDTP while keeping its Bluetooth ACL connected.
            session.phase = TakeoverPhase.HIJACK_SENT
            session.hijackSentAtMs = System.currentTimeMillis()
            device.setOwnsConnection(true)

            if (localMac != null && peers.isNotEmpty()) {
                val known = knownPeersByMac.getOrPut(device.macAddress) { emptySet() }
                for (peerMac in peers) {
                    if (peerMac !in known) {
                        device.sendMediaInformationNewDevice(localMac, peerMac.value)
                        device.sendAddTiPiDevice(localMac, peerMac.value)
                    }
                }
                knownPeersByMac[device.macAddress] = known + peers
                device.sendMediaInformation(localMac, streamingState = false)
                if (reversed) {
                    device.sendHijackReversed(localMac)
                } else {
                    device.sendSmartRoutingShowUI(localMac)
                    device.sendHijackRequest(localMac)
                }

                // Wait for AirPods ConnectedDevices (0x2E) hardware ownership bit (info2 & 0x02)
                // to flip from peer (0x12->0x10) to this host (0x04->0x06), avoiding false early
                // exit on cold connect when initial audioSource is still NONE.
                val peerHadAudio = device.state.value.connectedDevices.any {
                    it.macAddress.value != localMac && (it.info2.toInt() and 0x02) != 0
                } || (device.state.value.audioSource.type != AudioSourceType.NONE &&
                    device.state.value.audioSource.mac.value != localMac)
                delay(65)
                if (peerHadAudio) {
                    val releaseDeadline = System.currentTimeMillis() + 380L
                    while (System.currentTimeMillis() < releaseDeadline && activeTakeovers[device.macAddress] === session) {
                        val devs = device.state.value.connectedDevices
                        val localOwnsInTable = devs.any {
                            it.macAddress.value == localMac && (it.info2.toInt() and 0x02) != 0
                        }
                        val peerReleasedInTable = devs.none {
                            it.macAddress.value != localMac && (it.info2.toInt() and 0x02) != 0
                        }
                        if (localOwnsInTable && peerReleasedInTable) {
                            session.peerReleasedAudio = true
                            break
                        }
                        delay(20)
                    }
                } else {
                    session.peerReleasedAudio = true
                }
            }
            if (activeTakeovers[device.macAddress] !== session) return

            // 2. Atomically set policy=100 + connect A2DP/HFP + promote active device.
            session.phase = TakeoverPhase.CONNECTING_A2DP
            val a2dpWaiter = CompletableDeferred<Unit>().also {
                a2dpConnectedWaiters[device.macAddress] = it
                if (a2dpConnectedByMac[device.macAddress] == true) {
                    it.complete(Unit)
                }
            }
            device.acquireAudioProfiles(
                deferHeadsetMs = if (trigger == "phone") 0L else 450L
            ) {
                a2dpConnectedByMac[device.macAddress] = true
                a2dpWaiter.complete(Unit)
            }

            // 3. Fast peer Smart Routing score reset (301 -> 100) right after peer releases,
            //    so iPhone can preempt back immediately even on rapid back-and-forth switching!
            if (localMac != null && peers.isNotEmpty()) {
                val macForReset = localMac
                val resetDelayMs = if (session.peerReleasedAudio) 180L else 500L
                serviceCoroutineScope.launch {
                    delay(resetDelayMs)
                    if (device.isAacpConnected &&
                        device.state.value.owns &&
                        otherDeviceTookOverByMac[device.macAddress] != true
                    ) {
                        Log.i(TAG, "Fast-resetting peer Smart Routing score (301->100) after hijack")
                        device.sendMediaInformation(macForReset, streamingState = false)
                    }
                }
            }

            // 4. Wait until A2DP is STATE_CONNECTED and AudioPolicyManager routes USAGE_MEDIA to AirPods.
            val routed = waitForA2dpAndAudioRoute(device, session, a2dpWaiter)
            if (activeTakeovers[device.macAddress] !== session) return

            // Remove active session BEFORE unmuting so any immediate playback callback sees
            // isHandoffInProgress() == false and doesn't briefly re-mute STREAM_MUSIC.
            activeTakeovers.remove(device.macAddress, session)
            MediaController.unmuteStreamAfterHandoff()
            if (routed) {
                if (trigger == "media" &&
                    (shouldResumeMedia || MediaController.pausedWhileTakingOver || !MediaController.getMusicActive())
                ) {
                    MediaController.sendPlay(replayWhenPaused = true, force = true, onlyIfNotActive = true)
                }
                showIsland(device = device, type = IslandType.CONNECTED)
            } else {
                Log.w(TAG, "Takeover A2DP route did not complete within budget for ${device.macAddress.toRedactedString()}; keeping media paused instead of leaking to speaker")
                MediaController.pausedWhileTakingOver = false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error during Smart Routing takeover", e)
        } finally {
            a2dpConnectedWaiters.remove(device.macAddress)
            if (activeTakeovers.remove(device.macAddress, session)) {
                MediaController.unmuteStreamAfterHandoff()
            }
        }
    }

    /**
     * @param requireBleFresh true for the synchronous speaker-mute decision (never mute the tablet
     * speaker for AirPods that are not provably nearby). false for the actual media takeover:
     * AirPods Max 2 emits no resolvable proximity adverts while steadily connected to iPhone
     * (verified: 0 resolved / ~230 Apple adverts per 30s), so BLE cannot gate re-acquisition.
     * A page to absent AirPods simply times out.
     */
    private fun getBondedFallbackCandidatesForMediaTakeover(
        requireBleFresh: Boolean = true
    ): List<Pair<AppleDevice, AccessoryState>> {
        return _devices.value.values
            .filterIsInstance<AppleDevice>()
            .mapNotNull { dev ->
                val connState = dev.connectionState.value
                if (connState == ConnectionState.CONNECTED || connState == ConnectionState.CONNECTING) {
                    return@mapNotNull null
                }
                val bleFresh = bleManager.wasSeenRecently(dev.macAddress, maxAgeMs = 90_000L)
                if (requireBleFresh && !bleFresh) {
                    return@mapNotNull null
                }
                if (isBlockedByRecentPeerReverse(dev.macAddress)) {
                    return@mapNotNull null
                }
                val snap = dev.state.value
                val comp = snap.componentState
                if (bleFresh && comp.isNotEmpty() && comp.all { it.status == ComponentStatus.IN_CASE }) {
                    return@mapNotNull null
                }
                if (bleFresh &&
                    dev.settings.value.disconnectWhenNotWearing &&
                    comp.isNotEmpty() &&
                    comp.none { it.status == ComponentStatus.IN_EAR }
                ) {
                    return@mapNotNull null
                }
                val fallbackAccState = when (snap.state) {
                    AccessoryState.Call, AccessoryState.Ringing -> snap.state
                    else -> AccessoryState.Idle
                }
                dev to fallbackAccState
            }
    }

    private fun attemptConnect(trigger: String) {
        if (trigger == "media" && (MediaController.recentlyLostOwnership || MediaController.pausedForOtherDevice)) {
            Log.d(TAG, "Ignoring media attemptConnect during yield cooldown (recentlyLostOwnership=${MediaController.recentlyLostOwnership}, pausedForOtherDevice=${MediaController.pausedForOtherDevice})")
            return
        }
        // Tier 1: Dual-device Smart Routing hijack when ACL + AACP is already connected in standby
        val connectedDevices = _devices.value.values
            .filterIsInstance<AppleDevice>()
            .filter { it.connectionState.value == ConnectionState.CONNECTED || it.isAacpConnected }

        for (device in connectedDevices) {
            if (trigger == "media" && isBlockedByRecentPeerReverse(device.macAddress)) {
                Log.d(TAG, "Skipping automatic media hijack on ${device.macAddress.toRedactedString()}: recent peer reverse cooldown")
                continue
            }
            val state = device.state.value
            val settings = device.settings.value
            val localMac = resolveLocalBluetoothMac(device)
            val otherTookOver = otherDeviceTookOverByMac[device.macAddress] == true
            val anotherDeviceIsAudioSource = state.audioSource.type != AudioSourceType.NONE &&
                (localMac == null || state.audioSource.mac.value != localMac)
            val aacpDead = !device.isAacpConnected
            val a2dpDisconnected = a2dpConnectedByMac[device.macAddress] != true ||
                !MediaController.isMediaRoutedTo(device.macAddress)
            val needsTakeover = !state.owns || otherTookOver || anotherDeviceIsAudioSource || aacpDead || a2dpDisconnected
            val isWorn = state.componentState.isEmpty() ||
                state.componentState.any { it.status == ComponentStatus.IN_EAR }

            if (!needsTakeover || !isWorn) continue

            // Prefer authoritative AACP audioSource over BLE proximity byte when connected
            val accessoryState = when (state.audioSource.type) {
                AudioSourceType.CALL -> AccessoryState.Call
                AudioSourceType.MEDIA -> AccessoryState.Music
                AudioSourceType.NONE -> if (state.state == AccessoryState.Call || state.state == AccessoryState.Ringing) {
                    state.state
                } else {
                    AccessoryState.Idle
                }
                else -> state.state
            }

            if (!shouldTakeOverForState(trigger, accessoryState, settings)) {
                Log.d(TAG, "Connected device ${device.macAddress.toRedactedString()} skipped Smart Routing hijack (trigger=$trigger, accessoryState=$accessoryState)")
                continue
            }

            Log.i(TAG, "Tier 1 Smart Routing hijack on connected ${device.macAddress.toRedactedString()} (trigger=$trigger, localMac=$localMac, aacpDead=$aacpDead)")
            startSmartRoutingTakeover(
                device = device,
                trigger = trigger,
                waitForPeers = aacpDead
            )
            return
        }

        // Tier 2: BLE proximity takeover (with bonded-worn fallback after 45s idle ACL drop)
        val bleCandidates = bleManager.getCandidateDevicesForProxConnect()
        val candidates = if (bleCandidates.isNotEmpty()) {
            bleCandidates
        } else if (trigger == "media") {
            val now = System.currentTimeMillis()
            if (now - lastBlindPageAtMs < 8_000L) {
                Log.d(TAG, "Skipping bonded page: last blind page ${now - lastBlindPageAtMs}ms ago")
                emptyList()
            } else {
                getBondedFallbackCandidatesForMediaTakeover(requireBleFresh = false).also {
                    if (it.isNotEmpty()) {
                        lastBlindPageAtMs = now
                        Log.i(TAG, "Using bonded fallback page for Tier 2 media takeover (${it.size} device(s), BLE-fresh=${it.map { (d, _) -> bleManager.wasSeenRecently(d.macAddress, 90_000L) }})")
                    }
                }
            }
        } else {
            emptyList()
        }

        if (candidates.isEmpty()) {
            val diag = _devices.value.values.filterIsInstance<AppleDevice>().joinToString { d ->
                "${d.macAddress.toRedactedString()}(conn=${d.connectionState.value}, aacp=${d.isAacpConnected}, " +
                    "bleAge=${bleManager.lastSeenAgeMs(d.macAddress)?.let { "${it / 1000}s" } ?: "never"}, " +
                    "comp=${d.state.value.componentState.map { it.status }})"
            }
            Log.i(TAG, "No valid BLE or bonded candidates found for $trigger takeover: [$diag]")
            return
        }

        for ((device, accessoryState) in candidates) {
            if (trigger == "media" && isBlockedByRecentPeerReverse(device.macAddress)) {
                continue
            }
            val settings = device.settings.value
            val shouldConnect = shouldTakeOverForState(trigger, accessoryState, settings)

            if (shouldConnect) {
                val bleFresh = bleManager.wasSeenRecently(device.macAddress, maxAgeMs = 90_000L)
                Log.i(
                    TAG,
                    "Tier 2 cold takeover connecting to ${device.macAddress.toRedactedString()} (state: $accessoryState, bleFresh=$bleFresh) for $trigger"
                )
                startSmartRoutingTakeover(
                    device = device,
                    trigger = trigger,
                    waitForPeers = accessoryState != AccessoryState.Disconnected,
                    forceResumeMedia = trigger == "media" && bleFresh,
                    bleConfirmedNearby = bleFresh
                )
                break
            }
        }
    }

    private fun hasTakeoverEligibleAppleDevice(): Boolean {
        val connectedNeedingTakeover = _devices.value.values
            .filterIsInstance<AppleDevice>()
            .any { dev ->
                if (dev.connectionState.value != ConnectionState.CONNECTED) return@any false
                val state = dev.state.value
                val localMac = resolveLocalBluetoothMac(dev)
                val otherTookOver = otherDeviceTookOverByMac[dev.macAddress] == true
                val anotherIsSource = state.audioSource.type != AudioSourceType.NONE &&
                    (localMac == null || state.audioSource.mac.value != localMac)
                val isWorn = state.componentState.isEmpty() ||
                    state.componentState.any { it.status == ComponentStatus.IN_EAR }
                val a2dpDown = a2dpConnectedByMac[dev.macAddress] != true
                val a2dpDisconnected = a2dpDown || (
                    !activeTakeovers.containsKey(dev.macAddress) &&
                    !MediaController.isMediaRoutedTo(dev.macAddress)
                )
                val blockedByReverse = isBlockedByRecentPeerReverse(dev.macAddress)
                isWorn && !blockedByReverse && (!state.owns || otherTookOver || anotherIsSource || !dev.isAacpConnected || a2dpDisconnected)
            }
        if (connectedNeedingTakeover) return true
        if (bleManager.getCandidateDevicesForProxConnect().isNotEmpty()) return true
        return getBondedFallbackCandidatesForMediaTakeover(requireBleFresh = true).isNotEmpty()
    }

    override fun onCreate() {
        super.onCreate()

        observeAppSettings()

        registerBluetoothReceivers()

        loadDevices()

        bleManager.start()

        MediaController.initialize(
            context = applicationContext,
            audioManager = getSystemService(AudioManager::class.java),
            sharedPreferences = getSharedPreferences("settings", MODE_PRIVATE),
            localMac = resolveLocalBluetoothMac(),
            musicPlayed = {
                attemptConnect("media")
            },
            onPlaybackStateChanged = { isPlaying ->
                if (!isPlaying) {
                    _devices.value.values
                        .filterIsInstance<AppleDevice>()
                        .filter { it.connectionState.value == ConnectionState.CONNECTED }
                        .forEach { dev ->
                            val localMac = resolveLocalBluetoothMac(dev) ?: return@forEach
                            if (dev.state.value.connectedDevices.any { it.macAddress.value != localMac }) {
                                serviceCoroutineScope.launch {
                                    dev.sendMediaInformation(localMac, streamingState = false)
                                }
                            }
                        }
                }
            },
            needsAudioRoute = {
                hasTakeoverEligibleAppleDevice()
            },
            isHandoffInProgress = {
                activeTakeovers.entries.any { (mac, session) ->
                    session.effectsActivated && a2dpConnectedByMac[mac] != true
                }
            }
        )

        cachedVendorIdHook = try {
            XposedRemotePrefProvider.create().getBoolean("vendor_id_hook", false)
        } catch (_: Exception) {
            false
        }

        if (
            checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
        ) {
            val telephonyManager = getSystemService(TelephonyManager::class.java)

            telephonyManager.registerTelephonyCallback(
                mainExecutor,
                telephonyCallback
            )
            telephonyRegistered = true
        }

        startForegroundNotification()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        cachedVendorIdHook = try {
            XposedRemotePrefProvider.create().getBoolean("vendor_id_hook", false)
        } catch (_: Exception) {
            cachedVendorIdHook
        }
        loadDevices()
        bleManager.start()
        if (intent != null) {
            when (intent.action) {
                LibrePodsIntents.ACTION_CONNECT -> {
                    val macAddress = intent.getStringExtra(LibrePodsIntents.Extras.MAC_ADDRESS)?.let { MacAddress(it) }
                    val device = devices.value[macAddress]
                    device?.let {
                        otherDeviceTookOverByMac[it.macAddress] = false
                        reversedBlockUntilByMac.remove(it.macAddress)
                        if (it is AppleDevice) {
                            startSmartRoutingTakeover(
                                device = it,
                                trigger = if (MediaController.getMusicActive()) "media" else "manual",
                                waitForPeers = !it.isAacpConnected
                            )
                        } else {
                            it.acquireAudioProfiles()
                            connectDevice(it)
                        }
                    }
                }
                LibrePodsIntents.ACTION_SET_ANC_MODE -> {
                    val appWidgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1)
                    val macAddress = intent.getStringExtra(LibrePodsIntents.Extras.MAC_ADDRESS)?.let { MacAddress(it) }

                    val ancMode = intent.getIntExtra(LibrePodsIntents.Extras.ANC_MODE, -1)
                    val device =
                        widgetConfigRepository.widgetConfigs.value.find { it.appWidgetId == appWidgetId }
                            ?.let { config ->
                                devices.value[config.macAddress]
                            } ?: devices.value[macAddress]
                        ?: devices.value.values.firstOrNull { it.connectionState.value == ConnectionState.CONNECTED }

                    if (device != null && ancMode != -1) {
                        Log.i(
                            TAG,
                            "Setting ANC mode to $ancMode for device ${device.macAddress.toRedactedString()}"
                        )
                        when (device) {
                            is AppleDevice -> device.setControlCommand(
                                ControlCommandIdentifier.LISTENING_MODE,
                                ancMode
                            )
                        }
                    } else {
                        Log.w(TAG, "No connected Apple device found or invalid ANC mode: $ancMode")
                    }
                }
            }
        }

        return super.onStartCommand(intent, flags, startId)
    }

    override fun onDestroy() {
        standbyRejoinJobsByMac.values.forEach { it.cancel() }
        standbyRejoinJobsByMac.clear()
        MediaController.unmuteStreamAfterHandoff()
        MediaController.detach()
        if (telephonyRegistered) {
            try {
                getSystemService(TelephonyManager::class.java).unregisterTelephonyCallback(telephonyCallback)
            } catch (_: Exception) {}
            telephonyRegistered = false
        }
        // Restore ALLOWED policy on any device disabled while another host owned it.
        devices.value.values.filterIsInstance<AppleDevice>().forEach { dev ->
            if (otherDeviceTookOverByMac[dev.macAddress] == true) {
                dev.enableAudio()
            }
        }
        unregisterBluetoothReceivers()
        bleManager.stop()
        serviceCoroutineScope.cancel("Service stopped")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    private fun connectDevice(device: Device<*, *, *>) {
        val mac = device.macAddress
        if (connectingJobsByMac[mac]?.isActive == true) return
        val closing = disconnectingJobsByMac[mac]
        connectingJobsByMac[mac] = serviceCoroutineScope.launch {
            closing?.join()
            val ok = if (device is AppleDevice) device.awaitConnect() else device.connect()
            if (device is AppleDevice && ok && device.settings.value.hrmAlertEnabled) {
                device.startHr()
            }
            Log.i(
                TAG,
                "Device connected: ${device.macAddress.toRedactedString()} (${device.javaClass.simpleName}, ok=$ok)"
            )
        }
    }

    private fun onDeviceConnected(bluetoothDevice: BluetoothDevice) {
        val mac = MacAddress(bluetoothDevice.address)
        val existing = devices.value[mac]
        if (connectingJobsByMac[mac]?.isActive == true ||
            (disconnectingJobsByMac[mac]?.isActive != true &&
                existing?.connectionState?.value == ConnectionState.CONNECTED &&
                (existing !is AppleDevice || existing.isAacpConnected))
        ) {
            Log.d(TAG, "Device already connected or connecting: ${bluetoothDevice.address}")
            return
        }

        val device = existing ?: createDevice(bluetoothDevice)
        if (device == null) {
            Log.d(TAG, "Unsupported device connected: ${bluetoothDevice.address}")
            return
        }

        if (existing == null) {
            _devices.update { it + (device.macAddress to device) }
        }
        connectDevice(device)
    }

    private fun onDeviceDisconnected(mac: MacAddress) {
        val device = devices.value[mac]
        val wasOtherOwner = otherDeviceTookOverByMac[mac] == true
        val wasActiveA2dp = a2dpConnectedByMac[mac] == true
        val connectedAt = lastConnectedAtByMac.remove(mac) ?: 0L
        val connectedDurationMs = if (connectedAt > 0L) System.currentTimeMillis() - connectedAt else -1L
        val wasInCase = (device as? AppleDevice)?.state?.value?.componentState?.let {
            it.isNotEmpty() && it.all { c -> c.status == ComponentStatus.IN_CASE }
        } ?: false
        Log.i(
            TAG,
            "Device disconnected: $mac (lived=${connectedDurationMs}ms, wasOtherOwner=$wasOtherOwner, wasActiveA2dp=$wasActiveA2dp, wasInCase=$wasInCase)"
        )
        if (connectedDurationMs >= 90_000L) {
            standbyRejoinTimesByMac.remove(mac)
        }
        standbyRejoinJobsByMac.remove(mac)?.cancel()
        tipiAttemptedWhileWorn.remove(mac)
        lastBlindPageAtMs = 0L
        cancelActiveTakeover(mac)
        connectingJobsByMac.remove(mac)?.cancel()
        a2dpConnectedByMac[mac] = false
        knownPeersByMac.remove(mac)
        MediaController.unmuteStreamAfterHandoff()
        MediaController.resetLastKnownPlaybackState()
        if (device == null) return
        if (disconnectingJobsByMac[mac]?.isActive != true) {
            disconnectingJobsByMac[mac] = serviceCoroutineScope.launch {
                device.disconnect(disconnectBluetooth = false)
                updateDeviceNotification(device = device)
            }
        }
        scheduleStandbyRejoinAfterDrop(
            device = device,
            wasOtherOwner = wasOtherOwner,
            wasActiveA2dp = wasActiveA2dp,
            wasInCase = wasInCase,
            connectedDurationMs = connectedDurationMs
        )
    }

    private fun scheduleStandbyRejoinAfterDrop(
        device: Device<*, *, *>,
        wasOtherOwner: Boolean,
        wasActiveA2dp: Boolean,
        wasInCase: Boolean,
        connectedDurationMs: Long
    ) {
        if (device !is AppleDevice) return
        val mac = device.macAddress
        if (btTurningOff || wasInCase || connectedDurationMs < 0L) return
        if (isBlockedByRecentPeerReverse(mac)) return
        if (!cachedVendorIdHook) return
        val now = System.currentTimeMillis()
        if (now < (standbyRejoinBlockedUntilByMac[mac] ?: 0L)) return

        val times = standbyRejoinTimesByMac.computeIfAbsent(mac) { mutableListOf() }
        val allowed = synchronized(times) {
            times.removeAll { now - it > 180_000L }
            if (times.size >= 3) {
                false
            } else {
                times.add(now)
                true
            }
        }
        if (!allowed) {
            Log.w(TAG, "Standby rejoin budget reached (3/180s) for ${mac.toRedactedString()}; awaiting user play or BLE")
            return
        }

        standbyRejoinJobsByMac[mac] = serviceCoroutineScope.launch {
            delay(2500L)
            if (btTurningOff) return@launch
            val adapter = getSystemService(BluetoothManager::class.java)?.adapter
            if (adapter?.isEnabled != true) return@launch
            if (device.connectionState.value == ConnectionState.CONNECTED ||
                device.isAacpConnected ||
                activeTakeovers.containsKey(mac) ||
                connectingJobsByMac[mac]?.isActive == true
            ) {
                return@launch
            }
            if (isBlockedByRecentPeerReverse(mac)) return@launch

            if (wasActiveA2dp && !wasOtherOwner && MediaController.getMusicActive()) {
                Log.i(TAG, "Active audio link dropped unexpectedly for ${mac.toRedactedString()}; recovering via blind takeover")
                startSmartRoutingTakeover(
                    device = device,
                    trigger = "media",
                    waitForPeers = true,
                    bleConfirmedNearby = false
                )
            } else {
                Log.i(TAG, "Rejoining ${mac.toRedactedString()} silently as standby TiPi host after remote ACL drop")
                otherDeviceTookOverByMac[mac] = true
                device.disableAudio()
                val ok = device.awaitConnect()
                if (!ok) {
                    standbyRejoinBlockedUntilByMac[mac] = System.currentTimeMillis() + 90_000L
                    Log.i(TAG, "Silent standby rejoin failed for ${mac.toRedactedString()}; pausing background rejoins for 90s")
                } else {
                    Log.i(TAG, "Silent standby rejoin succeeded for ${mac.toRedactedString()}")
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun loadDevices() {
        val bluetoothAdapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return
        if (!bluetoothAdapter.isEnabled) return
        val bondedDevices = try {
            bluetoothAdapter.bondedDevices
        } catch (_: Exception) {
            null
        } ?: return

        val isConnectedMethod = try {
            BluetoothDevice::class.java.getMethod("isConnected").apply { isAccessible = true }
        } catch (_: Exception) {
            null
        }

        bondedDevices.forEach { bluetoothDevice ->
            val mac = MacAddress(bluetoothDevice.address)
            val existing = _devices.value[mac]
            if (existing != null) {
                val aclConnected = try {
                    isConnectedMethod?.invoke(bluetoothDevice) as? Boolean ?: false
                } catch (_: Exception) {
                    false
                }
                if (aclConnected && (existing !is AppleDevice || !existing.isAacpConnected)) {
                    connectDevice(existing)
                }
                return@forEach
            }

            val device = createDevice(bluetoothDevice)
            if (device != null) {
                val notificationManager = getSystemService(NotificationManager::class.java)
                val channel = NotificationChannel(
                    "device_${device.macAddress}",
                    "Device ${device.metadata.value.name}",
                    NotificationManager.IMPORTANCE_LOW
                )
                notificationManager.createNotificationChannel(channel)

                _devices.update { it + (device.macAddress to device) }
                if (device.connectionState.value == ConnectionState.AVAILABLE) {
                    connectDevice(device)
                }
            }
        }

        // Seed initial A2DP connection state once per service lifecycle instead of on every onStartCommand.
        if (a2dpSeeded.compareAndSet(false, true)) {
            bluetoothAdapter.getProfileProxy(this, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    if (profile == BluetoothProfile.A2DP) {
                        try {
                            proxy.connectedDevices.forEach { btDev ->
                                a2dpConnectedByMac[MacAddress(btDev.address)] = true
                            }
                        } finally {
                            bluetoothAdapter.closeProfileProxy(BluetoothProfile.A2DP, proxy)
                        }
                    }
                }
                override fun onServiceDisconnected(profile: Int) {}
            }, BluetoothProfile.A2DP)
        }
    }

    private val bluetoothReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context?, intent: Intent) {
            val action = intent.action
            if (action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                    BluetoothAdapter.STATE_OFF -> {
                        btTurningOff = true
                        standbyRejoinJobsByMac.values.forEach { it.cancel() }
                        standbyRejoinJobsByMac.clear()
                        bleManager.stop()
                        _devices.value.keys.forEach { mac -> onDeviceDisconnected(mac) }
                    }
                    BluetoothAdapter.STATE_ON -> {
                        btTurningOff = false
                        standbyRejoinBlockedUntilByMac.clear()
                        loadDevices()
                        bleManager.start()
                        MediaController.updateLocalMac(resolveLocalBluetoothMac())
                    }
                }
                return
            }

            val bluetoothDevice = intent.getParcelableExtra(
                "android.bluetooth.device.extra.DEVICE",
                BluetoothDevice::class.java
            )

            if (bluetoothDevice != null) {
                when (action) {
                    BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                        val bondState = intent.getIntExtra(
                            BluetoothDevice.EXTRA_BOND_STATE,
                            BluetoothDevice.BOND_NONE
                        )
                        if (bondState == BluetoothDevice.BOND_BONDED) {
                            loadDevices()
                        }
                    }

                    BluetoothDevice.ACTION_ACL_CONNECTED -> {
                        if (bluetoothDevice.uuids == null) {
                            bluetoothDevice.fetchUuidsWithSdp()
                        } else {
                            onDeviceConnected(bluetoothDevice)
                        }
                    }

                    BluetoothDevice.ACTION_ACL_DISCONNECTED -> onDeviceDisconnected(
                        MacAddress(
                            bluetoothDevice.address
                        )
                    )

                    BluetoothDevice.ACTION_UUID -> onDeviceConnected(bluetoothDevice)

                    BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> {
                        val newState = intent.getIntExtra(
                            BluetoothProfile.EXTRA_STATE,
                            BluetoothProfile.STATE_DISCONNECTED
                        )
                        val mac = MacAddress(bluetoothDevice.address)
                        if (newState == BluetoothProfile.STATE_CONNECTED) {
                            a2dpConnectedByMac[mac] = true
                            a2dpConnectedWaiters[mac]?.complete(Unit)
                            val dev = devices.value[mac] as? AppleDevice
                            val takeover = activeTakeovers[mac]
                            // Promote active device once per takeover to avoid duplicate setActiveDevice()
                            // calls and portVolume flicker.
                            if (takeover == null || takeover.a2dpActivated.compareAndSet(false, true)) {
                                dev?.activateA2dpDevice()
                            }
                            if (takeover == null) {
                                // Only unmute immediately if no takeover coroutine is waiting on isMediaRoutedTo
                                MediaController.unmuteStreamAfterHandoff()
                            }
                            if (dev == null || !dev.isAacpConnected) {
                                Log.i(TAG, "A2DP connected while AACP is down; healing AACP for ${bluetoothDevice.address.redactMac()}")
                                onDeviceConnected(bluetoothDevice)
                            }
                        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                            a2dpConnectedByMac[mac] = false
                            Log.d(TAG, "A2DP disconnected for ${bluetoothDevice.address.redactMac()}")
                            val takeover = activeTakeovers[mac]
                            val dev = devices.value[mac] as? AppleDevice
                            if (takeover != null &&
                                takeover.phase == TakeoverPhase.CONNECTING_A2DP &&
                                dev != null &&
                                otherDeviceTookOverByMac[mac] != true
                            ) {
                                serviceCoroutineScope.launch {
                                    delay(200)
                                    if (activeTakeovers[mac] === takeover &&
                                        a2dpConnectedByMac[mac] != true &&
                                        otherDeviceTookOverByMac[mac] != true
                                    ) {
                                        Log.i(TAG, "Fast-retrying acquireAudioProfiles() 200ms after mid-takeover A2DP disconnect")
                                        dev.acquireAudioProfiles {
                                            a2dpConnectedByMac[mac] = true
                                            a2dpConnectedWaiters[mac]?.complete(Unit)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    fun registerBluetoothReceivers() {
        val intentFilter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction("android.bluetooth.device.action.ACL_CONNECTED")
            addAction("android.bluetooth.device.action.ACL_DISCONNECTED")
            addAction("android.bluetooth.device.action.UUID")
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
        }

        registerReceiver(bluetoothReceiver, intentFilter, RECEIVER_EXPORTED)
    }

    fun unregisterBluetoothReceivers() {
        unregisterReceiver(bluetoothReceiver)
    }

    private fun createDevice(
        bluetoothDevice: BluetoothDevice
    ): Device<*, *, *>? {

        val aacpUuid = ParcelUuid.fromString("74ec2172-0bad-4d01-8f77-997b2be0722a")

        val bluetoothManager = getSystemService(BluetoothManager::class.java)
        val bluetoothAdapter = bluetoothManager.adapter

        val isConnectedMethod = BluetoothDevice::class.java.getMethod("isConnected")
        isConnectedMethod.isAccessible = true

        val device = when {
            bluetoothDevice.uuids?.contains(aacpUuid) == true -> {
                Log.i(TAG, "Apple device detected: ${bluetoothDevice.address.redactMac()}")
                AppleDevice(
                    context = this,
                    bluetoothAdapter = bluetoothAdapter,
                    bluetoothDevice = bluetoothDevice,
                    currentState = if (isConnectedMethod.invoke(bluetoothDevice) as Boolean) ConnectionState.AVAILABLE else ConnectionState.DISCONNECTED
                )
            }

            else -> null
        }

        when (device) {
            is AppleDevice -> serviceCoroutineScope.launch {
                Log.i(TAG, "Loading device ${device.macAddress.toRedactedString()} from db")

                appleRepository.load(device.macAddress)?.let { entity ->
                    val cache = entity.cache

                    // load irk at the earliest so we can start parsing
                    val irk = entity.cache.magicKeys[MagicKeyType.IRK]
                    if (irk != null) {
                        irkMap[device.macAddress] = irk
                        bleManager.updateIrkMap(irkMap)
                        Log.d(TAG, "Loaded IRK for device ${device.macAddress.toRedactedString()}")
                    }

                    val encKey = entity.cache.magicKeys[MagicKeyType.ENC_KEY]
                    if (encKey != null) {
                        encKeyMap[device.macAddress] = encKey
                        bleManager.updateEncKeyMap(encKeyMap)
                        Log.d(TAG, "Loaded ENC_KEY for device ${device.macAddress.toRedactedString()}")
                    }

                    Log.i(
                        TAG,
                        "Loaded cached state for device ${device.macAddress.toRedactedString()}: $cache"
                    )
                    val settings = entity.settings
                    Log.i(
                        TAG,
                        "Loaded settings for device ${device.macAddress.toRedactedString()}: $settings"
                    )
                    val metadata = entity.metadata
                    Log.i(
                        TAG,
                        "Loaded metadata for device ${device.macAddress.toRedactedString()}: $metadata"
                    )

                    device.loadInitialState(
                        state = AppleState().copy(
                            capabilities = cache.capabilities,
                            magicKeys = cache.magicKeys,
                            controlStates = cache.controlStates,
                        ),
                        settings = settings,
                        metadata = metadata
                    )
                }

                observeAppleState(device)
                observeAppleEvents(device)
                observeAppleSettings(device)
                observeAppleMetadata(device)
                observeAppleMicrophoneFrames(device)
                observeTipiAutoConnect(device)
            }
        }

        if (device != null) observeConnectionState(device)

        return device
    }

    /**
     * Silently joins as the 2nd multipoint ("TiPi") host in standby when the AirPods are worn on
     * head and currently connected to only 1 host (e.g. iPhone), WITHOUT claiming audio ownership
     * or disturbing iPhone playback. Combined with ATTManager's PSM 0x1F listener, this keeps the
     * dual-device ACL + AACP link warm indefinitely so switching to Android is an instant Tier 1
     * handoff (~350-450ms) with zero cold-page delay.
     */
    private fun observeTipiAutoConnect(device: AppleDevice) {
        serviceCoroutineScope.launch {
            device.state.collect { state ->
                val mac = device.macAddress
                if (state.componentState.none { it.status == ComponentStatus.IN_EAR }) {
                    tipiAttemptedWhileWorn.remove(mac)
                    return@collect
                }
                if (state.sourceCount != 1 || state.state == AccessoryState.Disconnected) return@collect
                if (device.connectionState.value != ConnectionState.AVAILABLE) return@collect
                if (activeTakeovers.containsKey(mac) || connectingJobsByMac[mac]?.isActive == true) return@collect
                val now = System.currentTimeMillis()
                if (now - state.lastDisconnected < 8_000L) return@collect
                if (now - (lastTipiAttemptByMac[mac] ?: 0L) < 12_000L) return@collect
                if (!cachedVendorIdHook) return@collect
                if (!tipiAttemptedWhileWorn.add(mac)) return@collect

                lastTipiAttemptByMac[mac] = now
                Log.i(TAG, "AirPods ${mac.toRedactedString()} worn on 1 host (${state.state}); silently joining as 2nd TiPi standby host")
                // Keep A2DP/HFP policy=0 in standby so Android does not steal audio from iPhone.
                otherDeviceTookOverByMac[mac] = true
                device.disableAudio()

                val closing = disconnectingJobsByMac[mac]
                connectingJobsByMac[mac] = serviceCoroutineScope.launch {
                    closing?.join()
                    val ok = device.awaitConnect()
                    if (!ok) {
                        tipiAttemptedWhileWorn.remove(mac)
                    } else if (device.settings.value.hrmAlertEnabled) {
                        device.startHr()
                    }
                    Log.i(TAG, "Silent TiPi standby join finished for ${mac.toRedactedString()} (ok=$ok)")
                }
            }
        }
    }

    fun observeConnectionState(device: Device<*, *, *>) {
        serviceCoroutineScope.launch {
            var previousConnectionState = ConnectionState.DISCONNECTED
            device.connectionState.collect { connState ->
                if (proximityCardWindow.isVisible) proximityCardWindow.updateConnectionState(connState == ConnectionState.CONNECTED)

                if (device is AppleDevice &&
                    previousConnectionState != ConnectionState.CONNECTED &&
                    connState == ConnectionState.CONNECTED
                ) {
                    lastConnectedAtByMac[device.macAddress] = System.currentTimeMillis()
                    lastBlindPageAtMs = 0L
                    standbyRejoinBlockedUntilByMac.remove(device.macAddress)
                    if (cachedVendorIdHook) {
                        device.startATT()
                    }
                }

                if (previousConnectionState == ConnectionState.DISCONNECTED && connState == ConnectionState.AVAILABLE) {
                    when (device) {
                        is AppleDevice -> {
                            val settings = device.settings.value
                            val state = device.state.value
                            if (
                                settings.alwaysConnectWhenAccessoryDisconnected &&
                                otherDeviceTookOverByMac[device.macAddress] != true &&
                                state.state == AccessoryState.Disconnected &&
                                state.componentState.any { it.status == ComponentStatus.IN_EAR } &&
                                System.currentTimeMillis() - state.lastDisconnected > 8_000
                            ) {
                                Log.i(TAG, "device ${device.macAddress.toRedactedString()} is nearby, worn, and truly disconnected; connecting")
                                device.acquireAudioProfiles()
                                connectDevice(device)
                            }
                        }
                    }
                }

                previousConnectionState = connState
            }
        }
    }

    fun observeAppSettings(): Job {
        return serviceCoroutineScope.launch {
            appDataRepository.settings.collect { settings ->
                bleManager.updateScanSettings(settings.bleScanMode, 0L)
            }
        }
    }

    private fun hasSameControlStates(
        a: Map<ControlCommandIdentifier, ByteArray>,
        b: Map<ControlCommandIdentifier, ByteArray>
    ): Boolean {
        if (a === b) return true
        if (a.size != b.size) return false
        return a.all { (key, value) -> b[key]?.contentEquals(value) == true }
    }

    fun observeAppleState(device: AppleDevice) {
        serviceCoroutineScope.launch {
            var previousState = device.state.value

            device.state.collect { state ->
                val deviceSettings = device.settings.value

                if (state.aacpPacketCount != previousState.aacpPacketCount) {
                    if (!appDataRepository.state.value.hasConnectedToAACP) {
                        appDataRepository.updateState { it.copy(hasConnectedToAACP = true) }
                    }
                    if (appDataRepository.state.value.firstSuccessfulConnectionTime == null) {
                        appDataRepository.updateState { it.copy(firstSuccessfulConnectionTime = System.currentTimeMillis()) }
                    }
                }

                if (state.connectedDevices != previousState.connectedDevices) {
                    if (state.connectedDevices.size == 1 && !isValidBluetoothMac(cachedLocalMac)) {
                        saveLocalBluetoothMac(state.connectedDevices[0].macAddress.value)
                    }
                    val localMac = resolveLocalBluetoothMac(device)
                    if (localMac != null) {
                        val knownPeers = knownPeersByMac.getOrPut(device.macAddress) { emptySet() }
                        val readyPeers = state.connectedDevices
                            .filter { it.macAddress.value != localMac && it.info1.toInt() == 0x02 }
                            .map { it.macAddress }
                            .toSet()
                        val newPeers = readyPeers - knownPeers
                        knownPeersByMac[device.macAddress] = knownPeers.intersect(
                            state.connectedDevices.map { it.macAddress }.toSet()
                        ) + readyPeers

                        for (peer in state.connectedDevices) {
                            if (peer.macAddress.value != localMac && !peer.type.isNullOrBlank()) {
                                savePeerName(peer.macAddress.value, peer.type!!)
                            }
                        }
                        for (peerMac in newPeers) {
                            Log.i(TAG, "Dual-device peer ready (${peerMac.toRedactedString()}); sending TiPi + MediaInfo from $localMac")
                            device.sendMediaInformationNewDevice(localMac, peerMac.value)
                            device.sendAddTiPiDevice(localMac, peerMac.value)
                        }
                    }
                }

                if (state.audioSource != previousState.audioSource) {
                    val localMac = resolveLocalBluetoothMac(device)
                    val activeTakeover = activeTakeovers[device.macAddress]
                    if (localMac != null &&
                        state.audioSource.type != AudioSourceType.NONE &&
                        state.audioSource.mac.value != localMac
                    ) {
                        val isPreHijackStateDump = activeTakeover != null &&
                            !activeTakeover.localAudioConfirmed &&
                            (activeTakeover.hijackSentAtMs == 0L ||
                                System.currentTimeMillis() - activeTakeover.hijackSentAtMs < 3500L)
                        if (isPreHijackStateDump) {
                            Log.i(
                                TAG,
                                "Ignoring pre-hijack AUDIO_SOURCE dump (${state.audioSource.mac.toRedactedString()}/${state.audioSource.type}) while takeover is in ${activeTakeover.phase}"
                            )
                        } else {
                            val recentlyYieldedMs = System.currentTimeMillis() - (lastYieldAtByMac[device.macAddress] ?: 0L)
                            val alreadyYieldedOrStandby = otherDeviceTookOverByMac[device.macAddress] == true &&
                                (a2dpConnectedByMac[device.macAddress] != true || recentlyYieldedMs < 1500L)
                            if (alreadyYieldedOrStandby) {
                                if (state.owns) device.setOwnsConnection(false)
                            } else {
                                val peerName = resolvePeerName(device, state.audioSource.mac.value)
                                Log.i(TAG, "Audio source switched to peer ${state.audioSource.mac.toRedactedString()} (${peerName ?: "unknown"})")
                                yieldAudioToOtherDevice(
                                    device = device,
                                    otherDeviceName = peerName,
                                    sendOwnershipFalse = state.owns,
                                    showPopup = true
                                )
                            }
                        }
                    } else if (localMac != null && state.audioSource.mac.value == localMac) {
                        activeTakeover?.peerReleasedAudio = true
                        if (state.audioSource.type != AudioSourceType.NONE) {
                            activeTakeover?.localAudioConfirmed = true
                        }
                        otherDeviceTookOverByMac[device.macAddress] = false
                        if (state.audioSource.type == AudioSourceType.MEDIA &&
                            state.connectedDevices.any { it.macAddress.value != localMac }
                        ) {
                            val macForReset = localMac
                            serviceCoroutineScope.launch {
                                delay(350)
                                if (device.isAacpConnected &&
                                    device.state.value.owns &&
                                    device.state.value.audioSource.mac.value == macForReset &&
                                    otherDeviceTookOverByMac[device.macAddress] != true
                                ) {
                                    Log.d(TAG, "Active local MEDIA confirmed; ensuring peer Smart Routing score stays at 100 for instant iOS preemption")
                                    device.sendMediaInformation(macForReset, streamingState = false)
                                }
                            }
                        }
                    } else if (state.audioSource.type == AudioSourceType.NONE) {
                        if (localMac != null &&
                            previousState.audioSource.mac.value == localMac &&
                            state.connectedDevices.any { it.macAddress.value != localMac }
                        ) {
                            Log.i(TAG, "Local audio stopped; notifying peers that host is idle")
                            MediaController.resetLastKnownPlaybackState()
                            device.sendMediaInformation(localMac, streamingState = false)
                        }
                    }
                }

                val prevOwnsByte = previousState.controlStates[ControlCommandIdentifier.OWNS_CONNECTION]?.firstOrNull()
                val currOwnsByte = state.controlStates[ControlCommandIdentifier.OWNS_CONNECTION]?.firstOrNull()
                if (prevOwnsByte == 0x01.toByte() && currOwnsByte == 0x00.toByte() && otherDeviceTookOverByMac[device.macAddress] != true) {
                    val activeTakeover = activeTakeovers[device.macAddress]
                    val inProtectedTakeover = activeTakeover != null &&
                        !activeTakeover.localAudioConfirmed &&
                        (activeTakeover.hijackSentAtMs == 0L ||
                            System.currentTimeMillis() - activeTakeover.hijackSentAtMs < 3500L)
                    if (inProtectedTakeover) {
                        Log.i(TAG, "Ignoring stale OWNS_CONNECTION=00 dump during takeover (${activeTakeover.phase})")
                        if (!activeTakeover.reassertedOwnership && activeTakeover.phase != TakeoverPhase.CONNECTING_AACP) {
                            activeTakeover.reassertedOwnership = true
                            device.setOwnsConnection(true)
                        }
                    } else {
                        val localMac = resolveLocalBluetoothMac(device)
                        val peerMac = state.connectedDevices
                            .firstOrNull { localMac == null || it.macAddress.value != localMac }
                            ?.macAddress?.value
                        val peerName = resolvePeerName(device, peerMac)
                        yieldAudioToOtherDevice(
                            device = device,
                            otherDeviceName = peerName,
                            sendOwnershipFalse = false,
                            showPopup = true
                        )
                    }
                }

                if (state.state != previousState.state) {
                    if (state.state == AccessoryState.Disconnected) {
                        if (deviceSettings.alwaysConnectWhenAccessoryDisconnected &&
                            otherDeviceTookOverByMac[device.macAddress] != true &&
                            state.componentState.any { it.status == ComponentStatus.IN_EAR } &&
                            System.currentTimeMillis() - state.lastDisconnected > 8_000
                        ) {
                            Log.d(TAG, "device ${device.macAddress.toRedactedString()} is now truly disconnected while worn, connecting")
                            device.acquireAudioProfiles()
                            connectDevice(device)
                        }
                    }

                    if (MediaController.getMusicActive() &&
                        !MediaController.recentlyLostOwnership &&
                        !MediaController.pausedForOtherDevice &&
                        !MediaController.pausedWhileTakingOver
                    ) {
                        attemptConnect("media")
                    }
                }

                if (state.caseLidOpen != previousState.caseLidOpen) {
                    if (state.caseLidOpen) {
                        if (appDataRepository.settings.value.proximityCardSettings.requireBothBudsInCase) {
                            val leftInCase = state.componentState.find { it.component == DeviceComponent.LEFT }?.status == ComponentStatus.IN_CASE ||
                                state.battery.find { it.component == BatteryComponent.LEFT }?.status == BatteryStatus.CHARGING ||
                                state.battery.find { it.component == BatteryComponent.LEFT }?.status == BatteryStatus.OPTIMIZED_CHARGING

                            val rightInCase = state.componentState.find { it.component == DeviceComponent.RIGHT }?.status == ComponentStatus.IN_CASE ||
                                state.battery.find { it.component == BatteryComponent.RIGHT }?.status == BatteryStatus.CHARGING ||
                                state.battery.find { it.component == BatteryComponent.RIGHT }?.status == BatteryStatus.OPTIMIZED_CHARGING

                            if (state.componentState.all { it.status == ComponentStatus.IN_CASE } || (leftInCase && rightInCase)) {
                                proximityCardWindow.show(
                                    name = device.metadata.value.name,
                                    batteries = state.battery,
                                    spec = AirPodsSpecs.getSpec(device.metadata.value.model),
                                    color = deviceSettings.colorOverride ?: device.metadata.value.color,
                                    onConnect = {
                                        connectDevice(device)
                                    },
                                    airPodsConnected = device.connectionState.value == ConnectionState.CONNECTED
                                )
                            } else proximityCardWindow.close()
                        } else {
                            proximityCardWindow.show(
                                name = device.metadata.value.name,
                                batteries = state.battery,
                                spec = AirPodsSpecs.getSpec(device.metadata.value.model),
                                color = deviceSettings.colorOverride ?: device.metadata.value.color,
                                onConnect = {
                                    device.connect()
                                },
                                airPodsConnected = device.connectionState.value == ConnectionState.CONNECTED
                            )
                        }
                    } else proximityCardWindow.close()
                }

                if (state.capabilities != previousState.capabilities) {
                    Log.i(
                        TAG,
                        "capabilities changed for device ${device.macAddress.toRedactedString()}"
                    )
                    Log.d(TAG, "capabilities: ${state.capabilities}")

                    if (state.capabilities.isNotEmpty()) {
                        appleRepository.saveCacheFromState(device.macAddress, state)
                    }
                }

                if (!state.battery.hasSameState(previousState.battery)) {
                    Log.i(
                        TAG,
                        "battery state changed for device ${device.macAddress.toRedactedString()}"
                    )
                    Log.d(TAG, "battery state: ${state.battery.format()}. prev: ${previousState.battery.format()}")

                    Log.d(TAG, "updating widgets")
                    updateWidgets()

                    if (islandWindow.isVisible) {
                        Log.d(TAG, "updating island window")
                        islandWindow.updateBattery(primaryDisplayBatteryLevel(state.battery))
                    }

                    if (proximityCardWindow.isVisible) proximityCardWindow.updateBatteries(state.battery)

                    updateDeviceNotification(device = device)
                }

                if (state.componentState != previousState.componentState) {
                    Log.i(
                        TAG,
                        "component state changed for device ${device.macAddress.toRedactedString()}"
                    )
                    Log.d(TAG, "component state: ${state.componentState}")

                    val newlyWorn = previousState.componentState.none { it.status == ComponentStatus.IN_EAR } &&
                        state.componentState.any { it.status == ComponentStatus.IN_EAR }
                    if (device.connectionState.value == ConnectionState.AVAILABLE &&
                        newlyWorn &&
                        deviceSettings.alwaysConnectWhenAccessoryDisconnected &&
                        state.state == AccessoryState.Disconnected &&
                        System.currentTimeMillis() - state.lastDisconnected > 5_000
                    ) {
                        Log.i(TAG, "device ${device.macAddress.toRedactedString()} newly worn while truly disconnected, connecting")
                        otherDeviceTookOverByMac[device.macAddress] = false
                        device.acquireAudioProfiles()
                        connectDevice(device)
                    }

                    val earDetectionCtrlCmdValue =
                        state.controlStates[ControlCommandIdentifier.EAR_DETECTION_CONFIG]
                            ?: byteArrayOf(0x01.toByte())
                    Log.d(
                        TAG,
                        "ear detection control command value: ${earDetectionCtrlCmdValue.toHexString()}"
                    )
                    val earDetectionEnabled = earDetectionCtrlCmdValue[0] == 0x01.toByte() || deviceSettings.earDetectionEnabled // temporary, cache broken (?)
                    Log.d(TAG, "ear detection enabled: $earDetectionEnabled")
                    if (earDetectionEnabled) {
                        processComponentStateChange(
                            device = device,
                            previousComponentState = previousState.componentState,
                            newComponentState = state.componentState,
                            disconnectWhenNotWearing = deviceSettings.disconnectWhenNotWearing
                        )
                    }

                    Log.d(TAG, "updating notification")
                    updateDeviceNotification(device = device)
                }

                if (!hasSameControlStates(state.controlStates, previousState.controlStates)) {
                    Log.i(
                        TAG,
                        "control states changed for device ${device.macAddress.toRedactedString()}"
                    )
                    Log.d(TAG, "control states: ${state.controlStates}")

                    if (state.controlStates.isNotEmpty()) {
                        appleRepository.saveCacheFromState(device.macAddress, state)
                    }

                    Log.d(TAG, "updating notification")
                    updateDeviceNotification(device = device)
                }

                if (state.conversationAwarenessState != previousState.conversationAwarenessState) {
                    Log.i(
                        TAG,
                        "conversation awareness state changed for device ${device.macAddress.toRedactedString()}"
                    )
                    Log.d(
                        TAG,
                        "conversation awareness state: ${state.conversationAwarenessState}"
                    )

                    when (state.conversationAwarenessState) {
                        1 -> {
                            MediaController.startSpeaking()
                            MediaController.setVolume(
                                deviceSettings.conversationAwarenessVolume.toInt()
                            )
                        }

                        2 -> {
                            MediaController.setVolume(
                                deviceSettings.conversationAwarenessReducedVolume.toInt()
                            )
                        }

                        3 -> {
                            MediaController.setVolume(
                                deviceSettings.conversationAwarenessVolume.toInt()
                            )
                        }

                        6, 7, 8, 9 -> {
                            MediaController.stopSpeaking()
                        }
                    }
                }

                if (state.currentHeartRate?.timestamp != previousState.currentHeartRate?.timestamp) {
                    state.currentHeartRate?.let { heartRateSample ->
                        Log.i(
                            TAG,
                            "current heart rate changed from device ${device.macAddress.toRedactedString()}"
                        )
                        Log.d(
                            TAG,
                            "current heart rate: ${heartRateSample.bpm} bpm, timestamp: ${heartRateSample.timestamp.toJavaInstant()}. processing."
                        )

                        processHeartRateSample(
                            heartRateSample = heartRateSample,
                            interval = state.heartRateInterval,
                            alertThreshold = deviceSettings.hrmAlertThreshold
                        )
                    }
                }

                if (state.recordingState != previousState.recordingState) {
                    Log.i(
                        TAG,
                        "recording state changed for device ${device.macAddress.toRedactedString()}"
                    )
                    Log.d(TAG, "recording state: ${state.recordingState}")
                    if (previousState.recordingState.isRecording && !state.recordingState.isRecording) {
                        previousState.recordingState.recording?.let { recording ->
                            wavWriters[recording]?.close()
                        }
                    } else if (!previousState.recordingState.isRecording && state.recordingState.isRecording) {
                        state.recordingState.recording?.let { recording ->
                            try {
                                val wavWriter = WavWriter(recording.file)
                                wavWriters[recording] = wavWriter
                            } catch (e: Exception) {
                                Log.e(TAG, "Failed to create WavWriter for recording: ${recording.file}", e)
                            }
                        }
                    } else {
                        Log.w(TAG, "Recording state changed but no action taken. previous: ${previousState.recordingState}, current: ${state.recordingState}")
                    }
                }
                previousState = state
            }
        }
    }

    fun observeAppleEvents(device: AppleDevice) {
        serviceCoroutineScope.launch {
            device.events.collect { event ->
                when (event) {
                    is AppleEvent.OwnershipToFalseRequest -> {
                        val senderName = resolvePeerName(device, event.sender)
                        Log.i(TAG, "Received OwnershipToFalseRequest from ${event.sender} ($senderName), reverseTapped=${event.reverseTapped}")
                        yieldAudioToOtherDevice(
                            device = device,
                            otherDeviceName = senderName,
                            reversed = event.reverseTapped,
                            sendOwnershipFalse = true,
                            showPopup = true
                        )
                    }

                    is AppleEvent.ShowNearbyUi -> {
                        val lastYield = lastYieldAtByMac[device.macAddress] ?: 0L
                        if (System.currentTimeMillis() - lastYield < 1200L) {
                            return@collect
                        }
                        val senderName = resolvePeerName(device, event.sender)
                        showIsland(
                            device = device,
                            type = IslandType.MOVED_TO_OTHER_DEVICE,
                            reversed = false,
                            otherDeviceName = senderName
                        )
                    }

                    else -> {}
                }
            }
        }
    }

    fun observeAppleSettings(device: AppleDevice) {
        serviceCoroutineScope.launch {
            var previousSettings = device.settings.value

            device.settings.collect { settings ->
                if (settings != previousSettings) {
                    Log.i(TAG, "settings changed for device ${device.macAddress.toRedactedString()}")
                    Log.d(TAG, "settings: $settings")

                    appleRepository.saveSettings(device.macAddress, settings)
                }
                previousSettings = settings
            }
        }
    }

    fun observeAppleMetadata(device: AppleDevice) {
        serviceCoroutineScope.launch {
            var previousMetadata = device.metadata.value

            device.metadata.collect { metadata ->
                if (metadata != previousMetadata) {
                    Log.i(TAG, "metadata changed for device ${device.macAddress.toRedactedString()}")
                    Log.d(TAG, "metadata: $metadata")

                    appleRepository.saveMetadata(device.macAddress, metadata)

                    setAppleBluetoothMetadata(device)

                    val notificationManager = getSystemService(NotificationManager::class.java)
                    val channel =
                        notificationManager.getNotificationChannel("device_${device.macAddress}")
                    channel?.name = "Device ${metadata.name}"
                    notificationManager.createNotificationChannel(channel)
                }
                previousMetadata = metadata
            }
        }
    }

    fun observeAppleMicrophoneFrames(device: AppleDevice) {
        serviceCoroutineScope.launch {
            device.microphoneFrames.collect { frame ->
                val state = device.state.value

                if (state.recordingState.isRecording) {
                    eldDecoder.decode(
                        accessUnit = frame.accessUnit
                    ) { pcm ->
                        wavWriters[state.recordingState.recording]?.write(pcm)

                        device.updateMicrophoneState {
                            it.copy(
                                isActive = true,
                                packetsReceived = it.packetsReceived + 1,
                                durationMs = it.durationMs + 30,
                                level = calculateLevel(pcm)
                            )
                        }
                    }
                }
            }
        }
    }

    fun showIsland(
        device: Device<*, *, *>,
        type: IslandType = IslandType.CONNECTED,
        reversed: Boolean = false,
        otherDeviceName: String? = null
    ) {
        Log.d(TAG, "Showing island window")

        val state = device.state.value
        val settings = device.settings.value

        when (state) {
            is AppleState -> {
                val device = device as AppleDevice
                val state = device.state.value
                val settings = settings as AppleSettings
                val metadata = device.metadata.value

                if (state.componentState.isEmpty() && type == IslandType.CONNECTED) {
                    Log.w(TAG, "No component state available, can't show island")
                    return
                }

                if (settings.showIslandPopup) {
                    if (!Settings.canDrawOverlays(this)) {
                        Log.w(TAG, "No permission for SYSTEM_ALERT_WINDOW")
                        return
                    }

                    Log.i(TAG, "Showing island for device ${device.macAddress.toRedactedString()}")

                    val batteryPercentage = primaryDisplayBatteryLevel(state.battery)
                    val effectiveColor = settings.colorOverride ?: metadata.color
                    val primaryImageRes = AirPodsSpecs.getPrimaryImageRes(metadata.model, effectiveColor)

                    islandWindow.show(
                        name = metadata.name,
                        batteryLevel = batteryPercentage,
                        type = type,
                        reversed = reversed,
                        otherDeviceName = otherDeviceName,
                        iconName = metadata.iconName,
                        primaryImageRes = primaryImageRes,
                        onReverseAction = {
                            val shouldResume = MediaController.iPausedTheMedia
                            startSmartRoutingTakeover(
                                device = device,
                                trigger = if (shouldResume || MediaController.getMusicActive()) "media" else "manual",
                                waitForPeers = !device.isAacpConnected,
                                forceResumeMedia = shouldResume,
                                reversed = true
                            )
                        },

                        openApp = {
                            val intent = Intent(
                                this,
                                MainActivity::class.java,
                            ).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            startActivity(intent)
                        },

                        showOffListeningMode = state.controlStates[ControlCommandIdentifier.ALLOW_OFF_OPTION]?.getOrNull(0)?.toInt() == 1,
                        noiseControlModeValue = state.controlStates[ControlCommandIdentifier.LISTENING_MODE]?.getOrNull(0)?.toInt() ?: 3,
                        onNoiseControlModeChanged = {
                            device.setControlCommand(
                                ControlCommandIdentifier.LISTENING_MODE, it
                            )
                        },
                        adaptiveStrength = state.controlStates[ControlCommandIdentifier.AUTO_ANC_STRENGTH]?.getOrNull(0)?.toInt() ?: 50,
                        onAdaptiveStrengthChanged = {
                            device.setControlCommand(
                                ControlCommandIdentifier.AUTO_ANC_STRENGTH, it
                            )
                        }
                    )
                }
            }

            else -> {
                Log.d(
                    TAG,
                    "Unsupported device state: ${device.state.value.javaClass.simpleName}, not showing island"
                )
                return
            }
        }
    }

    fun updateDeviceNotification(
        device: Device<*, *, *>
    ) {
        val notificationManager = getSystemService(NotificationManager::class.java)

        val notificationIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            notificationIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notificationId = device.macAddress.toNotificationId()

        if (device.connectionState.value == ConnectionState.CONNECTED || device.connectionState.value == ConnectionState.AVAILABLE) {
            when (device) {
                is AppleDevice -> {
                    Log.d(
                        TAG,
                        "Updating notification for Apple device ${device.macAddress.toRedactedString()}"
                    )

                    val spec = AirPodsSpecs.getSpec(device.metadata.value.model)
                    val batterySummary = device.state.value.battery.joinToString(" ") { battery ->
                        when (battery.component) {
                            BatteryComponent.HEADSET -> "${battery.level}%"
                            else -> "${battery.component.name[0]}: ${battery.level}%"
                        }
                    }

                    val updatedNotificationBuilder =
                        NotificationCompat.Builder(this, "device_${device.macAddress}")
                            .setSmallIcon(if (spec.isOverEar) R.drawable.ic_airpods_max else R.drawable.ic_airpods)
                            .setContentTitle(device.metadata.value.name)
                            .setContentText(batterySummary)
                            .setContentIntent(pendingIntent)
                            .setCategory(Notification.CATEGORY_STATUS)
                            .setPriority(NotificationCompat.PRIORITY_LOW)
                            .setOngoing(true)
                    if (device.connectionState.value == ConnectionState.CONNECTED) {
                        if (device.state.value.controlStates[ControlCommandIdentifier.ALLOW_OFF_OPTION]?.getOrNull(0) == 0x01.toByte()) {
                            updatedNotificationBuilder.addAction(
                                R.drawable.ic_noise_cancellation,
                                getString(R.string.off),
                                PendingIntent.getService(
                                    this,
                                    notificationId + 1,
                                    Intent(this, LibrePodsService::class.java).apply {
                                        action = LibrePodsIntents.ACTION_SET_ANC_MODE
                                        putExtra(LibrePodsIntents.Extras.MAC_ADDRESS, device.macAddress.toString())
                                        putExtra(LibrePodsIntents.Extras.ANC_MODE, 1)
                                    },
                                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                                ),
                            )
                        }
                        updatedNotificationBuilder
                            .addAction(
                                R.drawable.ic_transparency, // icon never shows up?? (tested on AOSP ROMs)
                                getString(R.string.transparency),
                                PendingIntent.getService(
                                    this,
                                    notificationId + 3,
                                    Intent(this, LibrePodsService::class.java).apply {
                                        action = LibrePodsIntents.ACTION_SET_ANC_MODE
                                        putExtra(LibrePodsIntents.Extras.MAC_ADDRESS, device.macAddress.toString())
                                        putExtra(LibrePodsIntents.Extras.ANC_MODE, 3)
                                    },
                                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                                ),
                            )
                        if (spec.baseCapabilities.contains(BaseCapability.ADAPTIVE_AUDIO)) {
                            updatedNotificationBuilder.addAction(
                                R.drawable.ic_adaptive,
                                getString(R.string.adaptive),
                                PendingIntent.getService(
                                    this,
                                    notificationId + 4,
                                    Intent(this, LibrePodsService::class.java).apply {
                                        action = LibrePodsIntents.ACTION_SET_ANC_MODE
                                        putExtra(LibrePodsIntents.Extras.MAC_ADDRESS, device.macAddress.toString())
                                        putExtra(LibrePodsIntents.Extras.ANC_MODE, 4)
                                    },
                                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                                ),
                            )
                        }
                        updatedNotificationBuilder
                            .addAction(
                                R.drawable.ic_noise_cancellation,
                                getString(R.string.noise_cancellation),
                                PendingIntent.getService(
                                    this,
                                    notificationId + 2,
                                    Intent(this, LibrePodsService::class.java).apply {
                                        action = LibrePodsIntents.ACTION_SET_ANC_MODE
                                        putExtra(LibrePodsIntents.Extras.MAC_ADDRESS, device.macAddress.toString())
                                        putExtra(LibrePodsIntents.Extras.ANC_MODE, 2)
                                    },
                                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                                ),
                            )
                    } else {
                        updatedNotificationBuilder.addAction(
                            R.drawable.ic_power,
                            getString(R.string.connect),
                            PendingIntent.getService(
                                this,
                                notificationId + 5,
                                Intent(this, LibrePodsService::class.java).apply {
                                    action = LibrePodsIntents.ACTION_CONNECT
                                    putExtra(LibrePodsIntents.Extras.MAC_ADDRESS, device.macAddress.toString())
                                },
                                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                            )
                        )
                    }

                    val updatedNotification = updatedNotificationBuilder.build()

                    notificationManager.notify(notificationId, updatedNotification)
                }
            }

        } else {
            notificationManager.cancel(notificationId)
        }
    }

    fun startForegroundNotification() {
        val disconnectedNotificationChannel = NotificationChannel(
            "foreground_service_status",
            getString(R.string.foreground_service_status),
            NotificationManager.IMPORTANCE_NONE
        )

        val hrmAlertChannel = NotificationChannel(
            "hrm_alert",
            getString(R.string.heart_rate_alert),
            NotificationManager.IMPORTANCE_HIGH
        )

        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(disconnectedNotificationChannel)
        notificationManager.createNotificationChannel(hrmAlertChannel)

        val notificationSettingsIntent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            putExtra(Settings.EXTRA_CHANNEL_ID, "foreground_service_status")
        }

        val pendingIntentNotifDisable = PendingIntent.getActivity(
            this,
            0,
            notificationSettingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, "foreground_service_status")
            .setSmallIcon(R.drawable.ic_airpods).setContentTitle(getString(R.string.service_running))
            .setContentText(getString(R.string.foreground_notification_description))
            .setContentIntent(pendingIntentNotifDisable).setCategory(Notification.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW).setOngoing(true).build()

        try {
            startForeground(1, notification)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun updateWidgets() {
        // TODO: Room
        val widgetMobileBatteryEnabled = getSharedPreferences(
            "settings",
            MODE_PRIVATE
        ).getBoolean("show_phone_battery_in_widget", false)

        val appWidgetManager = AppWidgetManager.getInstance(this)
        val componentName = ComponentName(this, BatteryWidget::class.java)
        val widgetIds = appWidgetManager.getAppWidgetIds(componentName)

        val remoteViews = RemoteViews(packageName, R.layout.battery_widget).also { it ->
            val openActivityIntent = PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            it.setOnClickPendingIntent(R.id.battery_widget, openActivityIntent)

            // TODO: device-specific widgets
            val device =
                devices.value.values.firstOrNull { it is AppleDevice && it.state.value.battery.any { it.level > 0 } } as? AppleDevice

            Log.d(TAG, "picked device: ${device?.macAddress?.toRedactedString()} for widget update")

            val headsetBattery =
                device?.state?.value?.battery?.find { it.component == BatteryComponent.HEADSET }
            val isOverEar = headsetBattery != null ||
                (device != null && AirPodsSpecs.getSpec(device.metadata.value.model).isOverEar)

            if (isOverEar) {
                it.setViewVisibility(R.id.headset_battery_widget_container, View.VISIBLE)
                it.setViewVisibility(R.id.left_battery_widget_container, View.GONE)
                it.setViewVisibility(R.id.right_battery_widget_container, View.GONE)
                it.setViewVisibility(R.id.case_battery_widget_container, View.GONE)

                it.setTextViewText(R.id.headset_battery_widget, headsetBattery?.let { b ->
                    "${b.level}%"
                } ?: "")
                it.setProgressBar(
                    R.id.headset_battery_progress, 100, headsetBattery?.level ?: 0, false
                )
                it.setViewVisibility(
                    R.id.headset_charging_icon,
                    if (headsetBattery?.status == BatteryStatus.CHARGING || headsetBattery?.status == BatteryStatus.OPTIMIZED_CHARGING) View.VISIBLE else View.GONE
                )
            } else {
                it.setViewVisibility(R.id.headset_battery_widget_container, View.GONE)
                it.setViewVisibility(R.id.left_battery_widget_container, View.VISIBLE)
                it.setViewVisibility(R.id.right_battery_widget_container, View.VISIBLE)
                it.setViewVisibility(R.id.case_battery_widget_container, View.VISIBLE)

                val leftBattery =
                    device?.state?.value?.battery?.find { it.component == BatteryComponent.LEFT }
                val rightBattery =
                    device?.state?.value?.battery?.find { it.component == BatteryComponent.RIGHT }
                val caseBattery =
                    device?.state?.value?.battery?.find { it.component == BatteryComponent.CASE }

                it.setTextViewText(R.id.left_battery_widget, leftBattery?.let { b ->
                    "${b.level}%"
                } ?: "")
                it.setProgressBar(
                    R.id.left_battery_progress, 100, leftBattery?.level ?: 0, false
                )
                it.setViewVisibility(
                    R.id.left_charging_icon,
                    if (leftBattery?.status == BatteryStatus.CHARGING || leftBattery?.status == BatteryStatus.OPTIMIZED_CHARGING) View.VISIBLE else View.GONE
                )

                it.setTextViewText(R.id.right_battery_widget, rightBattery?.let { b ->
                    "${b.level}%"
                } ?: "")
                it.setProgressBar(
                    R.id.right_battery_progress, 100, rightBattery?.level ?: 0, false
                )
                it.setViewVisibility(
                    R.id.right_charging_icon,
                    if (rightBattery?.status == BatteryStatus.CHARGING || rightBattery?.status == BatteryStatus.OPTIMIZED_CHARGING) View.VISIBLE else View.GONE
                )

                it.setTextViewText(R.id.case_battery_widget, caseBattery?.let { b ->
                    "${b.level}%"
                } ?: "")
                it.setProgressBar(
                    R.id.case_battery_progress, 100, caseBattery?.level ?: 0, false
                )
                it.setViewVisibility(
                    R.id.case_charging_icon,
                    if (caseBattery?.status == BatteryStatus.CHARGING || caseBattery?.status == BatteryStatus.OPTIMIZED_CHARGING) View.VISIBLE else View.GONE
                )
            }

            it.setViewVisibility(
                R.id.phone_battery_widget_container,
                if (widgetMobileBatteryEnabled) View.VISIBLE else View.GONE
            )
            if (widgetMobileBatteryEnabled) {
                val batteryManager = getSystemService(BatteryManager::class.java)
                val batteryLevel =
                    batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                val charging =
                    batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS) == BatteryManager.BATTERY_STATUS_CHARGING
                it.setTextViewText(
                    R.id.phone_battery_widget, "$batteryLevel%"
                )
                it.setViewVisibility(
                    R.id.phone_charging_icon, if (charging) View.VISIBLE else View.GONE
                )
                it.setProgressBar(
                    R.id.phone_battery_progress, 100, batteryLevel, false
                )
            }
        }
        appWidgetManager.updateAppWidget(widgetIds, remoteViews)
    }

    private fun processComponentStateChange(
        device: Device<*, *, *>,
        previousComponentState: Set<DeviceComponentState>,
        newComponentState: Set<DeviceComponentState>,
        disconnectWhenNotWearing: Boolean
    ) {
        // Never hijack A2DP or show "Connected" island from BLE adverts while not connected to this host.
        if (device.connectionState.value != ConnectionState.CONNECTED) {
            Log.d(TAG, "Ignoring ear-detection change while ${device.macAddress.toRedactedString()} is ${device.connectionState.value}")
            return
        }

        val old = earPresenceOf(previousComponentState)
        val new = earPresenceOf(newComponentState)
        if (old == new) return

        Log.d(TAG, "earPresence: $old -> $new")

        if (new == EarPresence.NONE && appDataRepository.settings.value.islandSettings.keepCompactVisible) {
            islandWindow.close()
        }

        val appleDevice = device as? AppleDevice
        val localMac = resolveLocalBluetoothMac(appleDevice)
        val otherOwns = appleDevice != null && (
            !appleDevice.state.value.owns ||
            otherDeviceTookOverByMac[appleDevice.macAddress] == true ||
            (appleDevice.state.value.audioSource.type != AudioSourceType.NONE &&
                localMac != null &&
                appleDevice.state.value.audioSource.mac.value != localMac)
        )
        if (otherOwns) {
            Log.i(TAG, "Ignoring ear-detection action while another device owns ${device.macAddress.toRedactedString()}")
            return
        }

        // new != NONE because old!=new
        if (old == EarPresence.NONE) {
            showIsland(
                device = device,
                type = IslandType.CONNECTED
            )
            Log.i(TAG, "User put in at least one component, showing island.")
        }

        var justEnabledA2dp = false

        when {
            old == EarPresence.NONE -> {
                Log.d(
                    TAG,
                    "User put in at least one component, acquiring audio profiles for device ${device.macAddress.toRedactedString()}"
                )
                justEnabledA2dp = true
                val resumeAfterRoute: () -> Unit = {
                    serviceCoroutineScope.launch {
                        device.activateA2dpDevice()
                        val deadline = System.currentTimeMillis() + 1200L
                        while (!MediaController.isMediaRoutedTo(device.macAddress) &&
                            System.currentTimeMillis() < deadline
                        ) {
                            delay(35)
                        }
                        if (a2dpConnectedByMac[device.macAddress] == true &&
                            otherDeviceTookOverByMac[device.macAddress] != true
                        ) {
                            MediaController.sendPlay(onlyIfNotActive = true)
                            MediaController.iPausedTheMedia = false
                        }
                    }
                }
                device.acquireAudioProfiles(onA2dpAlreadyConnected = resumeAfterRoute)
                device.waitForA2dpConnection(this) {
                    resumeAfterRoute()
                }

                if (MediaController.getMusicActive()) {
                    MediaController.userPlayedTheMedia = true
                }
            }

            new == EarPresence.NONE -> {
                MediaController.sendPause(force = true)
                if (disconnectWhenNotWearing) {
                    Log.d(
                        TAG,
                        "Releasing audio profiles for device ${device.macAddress.toRedactedString()} because user took out all components and disconnectWhenNotWearing is true"
                    )
                    device.releaseAudioProfiles()
                }
            }
        }

        when {
            new == EarPresence.FULL -> {
                Log.d("AirPodsParser", "User put in all components.")
                MediaController.userPlayedTheMedia = false
                if (!justEnabledA2dp) {
                    MediaController.sendPlay()
                    MediaController.iPausedTheMedia = false
                }
            }

            old == EarPresence.FULL -> {
                Log.d("AirPodsParser", "User took one out.")
                MediaController.userPlayedTheMedia = false
                if (new == EarPresence.PARTIAL) {
                    MediaController.sendPause()
                }
            }
        }
    }

    private fun processHeartRateSample(heartRateSample: HeartRateSample, interval: Duration, alertThreshold: Int) {
        serviceCoroutineScope.launch {
            Log.d(TAG, "inserting to local db")
            heartRateRepository.insert(heartRateSample)
        }

        serviceCoroutineScope.launch(Dispatchers.Default) {
            val notificationManager = getSystemService(NotificationManager::class.java)

            if (heartRateSample.bpm > alertThreshold) {
                val notification = NotificationCompat.Builder(this@LibrePodsService, "hrm_alert")
                    .setSmallIcon(R.drawable.ic_pulse_alert)
                    .setContentTitle(getString(R.string.high_heart_rate))
                    .setContentText(
                        getString(
                            R.string.high_heart_rate_notification_text,
                            heartRateSample.bpm
                        )
                    )
                    .setPriority(NotificationCompat.PRIORITY_MAX)
                    .setOngoing(true)
                    .build()

                notificationManager.notify(999, notification)
            } else {
                if (notificationManager.activeNotifications.any { it.id == 999 }) {
                    notificationManager.cancel(999)
                }
            }
        }

        serviceCoroutineScope.launch {
            if (SdkExtensions.getExtensionVersion(Build.VERSION_CODES.UPSIDE_DOWN_CAKE) >= 7) {
                if (checkSelfPermission(HealthPermission.getWritePermission(HeartRateRecord::class)) != PackageManager.PERMISSION_GRANTED) return@launch
                val healthConnectHeartRateSample = HeartRateRecord.Sample(
                    time = heartRateSample.timestamp.toJavaInstant(),
                    beatsPerMinute = heartRateSample.bpm.toLong()
                )

                val zoneOffset =
                    ZoneOffset.systemDefault().rules.getOffset(heartRateSample.timestamp.toJavaInstant())

                val heartRateRecord = HeartRateRecord(
                    startTime = (heartRateSample.timestamp - interval).toJavaInstant(),
                    endTime = heartRateSample.timestamp.toJavaInstant(),
                    startZoneOffset = zoneOffset,
                    endZoneOffset = zoneOffset,
                    samples = listOf(healthConnectHeartRateSample),
                    metadata = androidx.health.connect.client.records.metadata.Metadata.autoRecorded(
                        device = androidx.health.connect.client.records.metadata.Device(type = androidx.health.connect.client.records.metadata.Device.TYPE_HEARABLE)
                    )
                )

                if (healthConnectClient != null) {
                    try {
                        healthConnectClient!!.insertRecords(listOf(heartRateRecord))
                    } catch (e: Exception) {
                        Log.e(TAG, "Error inserting heart rate record", e)
                    }
                } else {
                    Log.w(TAG, "Health Connect client not available")
                }
            } else {
                Log.d(TAG, "U SDK Extension <7")
            }
        }
    }

    // TODO: Shizuku
    private fun setAppleBluetoothMetadata(
        @Suppress("unused") device: AppleDevice
    ) {
        /* val macAddress = device.macAddress.value
        val metadata = device.metadata.value
        val spec = AirPodsSpecs.getSpec(metadata.model)

        shizuku.setMetadata(
            macAddress,
            BluetoothMetadata.METADATA_MAIN_ICON,
            resToUri(spec.primaryImageRes).toString().toByteArray()
        )
        shizuku.setMetadata(
            macAddress, BluetoothMetadata.METADATA_MODEL_NAME, metadata.modelNumber.toByteArray()
        )
        shizuku.setMetadata(
            macAddress,
            BluetoothMetadata.METADATA_DEVICE_TYPE,
            BluetoothMetadata.DEVICE_TYPE_UNTETHERED_HEADSET.toByteArray()
        )
        spec.caseImageRes?.let {
            shizuku.setMetadata(
                macAddress,
                BluetoothMetadata.METADATA_UNTETHERED_CASE_ICON,
                resToUri(it).toString().toByteArray()
            )
        }
//        shizuku.setMetadata(
//            macAddress,
//            BluetoothMetadata.METADATA_UNTETHERED_RIGHT_ICON,
//            resToUri(spec.components.find { it.type == DeviceComponent.RIGHT }.imageRes).toString().toByteArray()
//        )
//        shizuku.setMetadata(
//            macAddress,
//            BluetoothMetadata.METADATA_UNTETHERED_LEFT_ICON,
//            resToUri(spec.components.find { it.type == DeviceComponent.LEFT }.imageRes).toString().toByteArray()
//        )
        shizuku.setMetadata(
            macAddress,
            BluetoothMetadata.METADATA_MANUFACTURER_NAME,
            metadata.manufacturer.toByteArray()
        )
        shizuku.setMetadata(
            macAddress, BluetoothMetadata.METADATA_COMPANION_APP, "me.kavishdevar.librepods".toByteArray()
        )
        shizuku.setMetadata(
            macAddress,
            BluetoothMetadata.METADATA_UNTETHERED_CASE_LOW_BATTERY_THRESHOLD,
            "20".toByteArray()
        )
        shizuku.setMetadata(
            macAddress,
            BluetoothMetadata.METADATA_UNTETHERED_LEFT_LOW_BATTERY_THRESHOLD,
            "20".toByteArray()
        )
        shizuku.setMetadata(
            macAddress,
            BluetoothMetadata.METADATA_UNTETHERED_RIGHT_LOW_BATTERY_THRESHOLD,
            "20".toByteArray()
        )
        Log.d(TAG, "Metadata set for apple device ${device.macAddress.toRedactedString()}")
     */
    }
}

// TODO: move out of this file
private enum class EarPresence { NONE, PARTIAL, FULL }

private fun primaryDisplayBatteryLevel(batteries: Set<Battery>): Int {
    val headset = batteries.find { it.component == BatteryComponent.HEADSET }
    if (headset != null) return headset.level

    val leftLevel = batteries.find { it.component == BatteryComponent.LEFT }?.level ?: 0
    val rightLevel = batteries.find { it.component == BatteryComponent.RIGHT }?.level ?: 0
    return when {
        leftLevel > 0 && rightLevel > 0 -> minOf(leftLevel, rightLevel)
        leftLevel > 0 -> leftLevel
        rightLevel > 0 -> rightLevel
        else -> 0
    }
}

private fun earPresenceOf(components: Set<DeviceComponentState>): EarPresence {
    if (components.isEmpty()) return EarPresence.NONE
    val inEarCount = components.count { it.status == ComponentStatus.IN_EAR }
    return when (inEarCount) {
        0 -> EarPresence.NONE
        components.size -> EarPresence.FULL
        else -> EarPresence.PARTIAL
    }
}
