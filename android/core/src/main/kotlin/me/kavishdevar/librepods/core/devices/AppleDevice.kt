package me.kavishdevar.librepods.core.devices

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.AACPManager
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorServiceType
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AppleEvent
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.att.ATTHandle
import me.kavishdevar.librepods.core.bluetooth.att.ATTManager
import me.kavishdevar.librepods.core.data.StemAction
import me.kavishdevar.librepods.core.data.apple.BuddyState
import me.kavishdevar.librepods.core.data.audio.MicrophoneFrame
import me.kavishdevar.librepods.core.data.audio.MicrophoneState
import me.kavishdevar.librepods.core.data.recording.Recording
import me.kavishdevar.librepods.core.data.recording.RecordingState
import me.kavishdevar.librepods.core.utils.GestureDetector
import me.kavishdevar.librepods.core.utils.HeadTracking
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val TAG = "AppleDevice"

@SuppressLint("MissingPermission")
class AppleDevice(
    override val context: Context,
    override val bluetoothAdapter: BluetoothAdapter,
    override val bluetoothDevice: BluetoothDevice,
    currentState: ConnectionState
) : Device<AppleState, AppleSettings, AppleMetadata> {
    override val macAddress = MacAddress(bluetoothDevice.address)
    private val _state = MutableStateFlow(AppleState())
    override val state = _state.asStateFlow()

    private val _settings = MutableStateFlow(AppleSettings())
    override val settings = _settings.asStateFlow()

    private val _metadata = MutableStateFlow(AppleMetadata())
    override val metadata = _metadata.asStateFlow()

    private val _connectionState = MutableStateFlow(currentState)
    override val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _events = MutableSharedFlow<AppleEvent>()
    val events = _events.asSharedFlow()

    private val _microphoneFrames = MutableSharedFlow<MicrophoneFrame>(
        extraBufferCapacity = 64
    )
    val microphoneFrames = _microphoneFrames.asSharedFlow()

    private val _connectionNumber = MutableStateFlow(0)
    override val connectionNumber = _connectionNumber.asStateFlow()

    fun loadInitialState(state: AppleState, settings: AppleSettings, metadata: AppleMetadata) {
        _state.update { current ->
            current.copy(
                capabilities = current.capabilities.ifEmpty { state.capabilities },
                magicKeys = current.magicKeys.ifEmpty { state.magicKeys },
                controlStates = current.controlStates.ifEmpty { state.controlStates },
            )
        }
        _settings.value = settings
        _metadata.update { current ->
            metadata.copy(
                name = metadata.name.ifBlank { current.name },
                color = if (current.color != me.kavishdevar.librepods.core.data.apple.DeviceColor.Unknown) current.color else metadata.color
            )
        }
    }

    // exists because audio processing is done by Service and other parts use Device as source of truth for microphone state and I didn't want to make whole updateState public
    fun updateMicrophoneState(
        transform: (MicrophoneState) -> MicrophoneState
    ) {
        _state.update {
            it.copy(
                microphoneState = transform(it.microphoneState)
            )
        }
    }

    // should use applestate.state which gives the actual state from proximity instead of creating our own ConnectionSTate.AVAILABLE... well
    internal fun updateConnectionState(
        connectionState: ConnectionState
    ) = _connectionState.update { current ->
        if (current == ConnectionState.DISCONNECTED || current == ConnectionState.AVAILABLE) {
            connectionState
        } else {
            current
        }
    }

    internal inline fun updateState(
        transform: (AppleState) -> AppleState
    ) {
        _state.update(transform)
    }

    internal inline fun updateMetadata(
        transform: (AppleMetadata) -> AppleMetadata
    ) {
        _metadata.update(transform)
    }

    fun updateSettings(
        transform: (AppleSettings) -> AppleSettings
    ) {
        _settings.update(transform)
    }

    internal suspend fun emitEvent(event: AppleEvent) {
        _events.emit(event)
    }

    internal fun emitMicrophoneFrame(frame: MicrophoneFrame) {
        if (!_microphoneFrames.tryEmit(frame)) Log.w("AppleDevice", "mic frame buffer full, dropped ts=${frame.timestamp}")
    }

    val aacp = AACPManager(this)
    val att = ATTManager(this)
    private val attScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var attInitJob: Job? = null

    val isAacpConnected: Boolean
        get() = aacp.isConnected

    internal fun onAacpSocketClosed() {
        Log.i(TAG, "AACP socket closed for ${macAddress.toRedactedString()}; stopping ATT and resetting connectionState to DISCONNECTED")
        attInitJob?.cancel()
        attInitJob = null
        att.stop()
        _state.update {
            it.copy(
                lastDisconnected = System.currentTimeMillis(),
                owns = true,
                connectedDevices = emptyList(),
                audioSource = me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSource(
                    MacAddress("00:00:00:00:00:00"),
                    me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSourceType.NONE
                )
            )
        }
        if (_connectionState.value == ConnectionState.CONNECTED || _connectionState.value == ConnectionState.CONNECTING) {
            _connectionState.update { ConnectionState.DISCONNECTED }
        }
    }


    // ik, probably wrong place. TODO
    private val gestureDetector by lazy {
        GestureDetector()
    }

    private val connectLock = Any()
    @Volatile
    private var inFlightConnect: CompletableDeferred<Boolean>? = null

    init {
        updateMetadata {
            it.copy(
                name = bluetoothDevice.alias ?: bluetoothDevice.name ?: "Unknown"
            )
        }
    }

    suspend fun awaitConnect(): Boolean {
        var existing: CompletableDeferred<Boolean>? = null
        var ownedDeferred: CompletableDeferred<Boolean>? = null
        var preparedSocket: android.bluetooth.BluetoothSocket? = null

        synchronized(connectLock) {
            if (_connectionState.value == ConnectionState.CONNECTED && aacp.isConnected) {
                return true
            }
            val inFlight = inFlightConnect
            if (inFlight != null && inFlight.isActive) {
                existing = inFlight
            } else {
                val channel = aacp.prepareSocket()
                if (channel == null) {
                    _connectionState.value = ConnectionState.DISCONNECTED
                    return false
                }
                val deferred = CompletableDeferred<Boolean>()
                inFlightConnect = deferred
                ownedDeferred = deferred
                preparedSocket = channel
                _connectionState.value = ConnectionState.CONNECTING
            }
        }

        existing?.let {
            Log.d(TAG, "Joining in-flight AACP connection for ${macAddress.toRedactedString()}")
            return it.await()
        }

        val socket = preparedSocket!!
        val deferred = ownedDeferred!!
        var success = false
        try {
            success = aacp.connect(socket)
            synchronized(connectLock) {
                if (!aacp.ownsSocket(socket) || _connectionState.value != ConnectionState.CONNECTING) {
                    success = false
                } else {
                    _connectionState.value = if (success) ConnectionState.CONNECTED else ConnectionState.DISCONNECTED
                    if (success) {
                        _connectionNumber.update { it + 1 }
                    }
                }
                if (inFlightConnect === deferred) {
                    inFlightConnect = null
                }
            }
        } finally {
            deferred.complete(success)
        }

        return success
    }

    fun startATT() {
        attInitJob?.cancel()
        att.start()
        attInitJob = attScope.launch {
            delay(900.milliseconds)
            if (!aacp.isConnected) return@launch
            val caps = AirPodsSpecs.getSpec(metadata.value.model).baseCapabilities
            val handles = buildList {
                if (caps.contains(BaseCapability.LOUD_SOUND_REDUCTION)) add(ATTHandle.LOUD_SOUND_REDUCTION)
                add(ATTHandle.TRANSPARENCY)
                if (caps.contains(BaseCapability.HEARING_AID)) add(ATTHandle.HEARING_AID)
            }
            val values = att.readCharacteristics(handles)
            if (!aacp.isConnected || values.isEmpty()) return@launch
            val lsr = values[ATTHandle.LOUD_SOUND_REDUCTION]?.let { it.getOrNull(0)?.toInt() == 1 }
            val transparency = values[ATTHandle.TRANSPARENCY]
            val hearingAid = values[ATTHandle.HEARING_AID]
            _state.update {
                it.copy(
                    loudSoundReductionEnabled = lsr ?: it.loudSoundReductionEnabled,
                    transparencyData = transparency ?: it.transparencyData,
                    hearingAidData = hearingAid ?: it.hearingAidData
                )
            }
        }
    }

    override fun connect(): Boolean = runBlocking(Dispatchers.IO) {
        awaitConnect()
    }

    override fun disconnect(disconnectBluetooth: Boolean) {
        synchronized(connectLock) {
            if (_connectionState.value == ConnectionState.DISCONNECTING) return
            _connectionState.value = ConnectionState.DISCONNECTING
            inFlightConnect?.complete(false)
            inFlightConnect = null
        }
        _state.update {
            it.copy(
                lastDisconnected = System.currentTimeMillis()
            )
        }

        attInitJob?.cancel()
        attInitJob = null
        aacp.disconnect()
        att.stop()

        if (disconnectBluetooth && Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
            try {
                bluetoothDevice.disconnect()
            } catch (_: SecurityException) {
                Log.d(TAG, "Skipping BluetoothDevice.disconnect(): no CDM association")
            } catch (e: Exception) {
                Log.e(TAG, "couldn't disconnect bluetooth device", e)
            }
        }

        _connectionState.update {
            ConnectionState.DISCONNECTED
        }
    }

    fun setControlCommand(identifier: ControlCommandIdentifier, value: ByteArray): Boolean = aacp.sendControlCommand(identifier.value, value)
    fun setControlCommand(identifier: ControlCommandIdentifier, value: Byte): Boolean = aacp.sendControlCommand(identifier.value, value)
    fun setControlCommand(identifier: ControlCommandIdentifier, value: Int): Boolean = aacp.sendControlCommand(identifier.value, value)
    fun setControlCommand(identifier: ControlCommandIdentifier, value: Boolean): Boolean = aacp.sendControlCommand(identifier.value, value)

    fun setOwnsConnection(owns: Boolean): Boolean {
        _state.update { it.copy(owns = owns) }
        return aacp.sendControlCommand(
            ControlCommandIdentifier.OWNS_CONNECTION.value,
            if (owns) byteArrayOf(0x01) else byteArrayOf(0x00)
        )
    }

    fun sendMediaInformationNewDevice(selfMac: String, targetMac: String): Boolean =
        aacp.sendMediaInformationNewDevice(selfMac, targetMac)

    fun sendAddTiPiDevice(selfMac: String, targetMac: String): Boolean =
        aacp.sendAddTiPiDevice(selfMac, targetMac)

    fun sendMediaInformation(selfMac: String, streamingState: Boolean = false): Boolean =
        aacp.sendMediaInformataion(selfMac, streamingState)

    fun sendSmartRoutingShowUI(selfMac: String): Boolean =
        aacp.sendSmartRoutingShowUI(selfMac)

    fun sendHijackRequest(selfMac: String): Boolean =
        aacp.sendHijackRequest(selfMac)

    fun sendHijackReversed(selfMac: String): Boolean =
        aacp.sendHijackReversed(selfMac)

    suspend fun writeATTCharacteristic(handle: ATTHandle, value: ByteArray): Boolean {
        val success = att.writeCharacteristic(handle, value)
        if (success) {
            when (handle) {
                ATTHandle.LOUD_SOUND_REDUCTION -> _state.update { it.copy(loudSoundReductionEnabled = value.getOrNull(0)?.toInt() == 1) }
                ATTHandle.TRANSPARENCY -> _state.update { it.copy(transparencyData = value) }
                ATTHandle.HEARING_AID -> _state.update { it.copy(hearingAidData = value) }
            }
        }
        return success
    }

    // can't use att notifications; keeping ATT connected causes airpods to disconnect every few seconds for some reason
    // we will poll the characteristic every 1 seconds instead.
    fun observeATTCharacteristic(handle: ATTHandle): Job = CoroutineScope(Dispatchers.IO).launch {
        while (true) {
            val value = readATTCharacteristic(handle)
            if (value != null) {
                when (handle) {
                    ATTHandle.LOUD_SOUND_REDUCTION -> _state.update { it.copy(loudSoundReductionEnabled = value.getOrNull(0)?.toInt() == 1) }
                    ATTHandle.TRANSPARENCY -> _state.update { it.copy(transparencyData = value) }
                    ATTHandle.HEARING_AID -> _state.update { it.copy(hearingAidData = value) }
                }
            }
            delay(1000.milliseconds)
        }
    }

    suspend fun readATTCharacteristic(handle: ATTHandle): ByteArray? = att.readCharacteristic(handle)

    fun requestMicrophoneStream() = aacp.requestMicrophoneStream()
    fun endMicrophoneStream() {
        aacp.endMicrophoneStream()
        reconnectA2dp()
    }

    fun startRecording(recording: Recording) {
        requestMicrophoneStream()
        updateState {
            it.copy(
                recordingState = RecordingState(
                    isRecording = true,
                    recording = recording
                )
            )
        }
    }
    fun stopRecording() {
        endMicrophoneStream()
        updateState {
            it.copy(
                recordingState = RecordingState(
                    isRecording = false,
                    recording = null
                ),
                microphoneState = MicrophoneState(),
            )
        }
    }

    fun toggleListeningMode(modeBit: Int) {
        val currentByte = state.value.controlStates[ControlCommandIdentifier.LISTENING_MODE_CONFIGS]?.get(0)?.toInt() ?: 0
        val newValue = if ((currentByte and modeBit) != 0) {
            val temp = currentByte and modeBit.inv()
            if (countEnabledModes(temp) >= 2) temp else currentByte
        } else {
            currentByte or modeBit
        }
        setControlCommand(ControlCommandIdentifier.LISTENING_MODE_CONFIGS, newValue)
    }

    fun setLongPressAction(side: String, action: StemAction) {
        _settings.update {
            if (side.lowercase() == "left") it.copy(leftLongPressAction = action) else it.copy(rightLongPressAction = action)
        }
    }

    fun renameDevice(newName: String) {
        aacp.sendRename(newName)
        _metadata.update {
            it.copy(name = newName)
        }
    }

    private fun resolveHeadTrackingSensorService(): SensorServiceType {
        val majorVersion = metadata.value.firmwareMajorVersion() ?: 8
        return when (metadata.value.model) {
            AirPodsModel.AIRPODS_5,
            AirPodsModel.AIRPODS_5_WCC -> SensorServiceType.CMA_COMMAND
            AirPodsModel.AIRPODS_MAX_2 -> SensorServiceType.DEVMOTION6
            else -> if (majorVersion >= 8) SensorServiceType.DEVMOTION6 else SensorServiceType.ACTIVITY
        }
    }

    fun startHeadTracking() {
        val sensorServiceType = resolveHeadTrackingSensorService()
        aacp.setSensorServiceReportInterval(
            sensorServiceType = sensorServiceType,
            interval = _settings.value.headTrackingInterval
        )
        _state.update {
            it.copy(
                headTrackingState = BuddyState.WAITING
            )
        }
    }

    fun stopHeadTracking() {
        val sensorServiceType = resolveHeadTrackingSensorService()
        aacp.setSensorServiceReportInterval(
            sensorServiceType = sensorServiceType,
            interval = Duration.ZERO
        )
        _state.update {
            it.copy(
                headTrackingState = BuddyState.INACTIVE,
            )
        }
        gestureDetector.stopDetection()
    }

    // TODO: multiple callbacks
    fun detectHeadGestures(callback: (Boolean) -> Unit) {
        if (state.value.headTrackingState != BuddyState.ACTIVE) startHeadTracking()
        val started = gestureDetector.startDetection(HeadTracking.motionReport, callback)
        if (!started) {
            Log.w(TAG, "Failed to start gesture detection, probably because already running.")
        }
    }

    fun setHeadGesturesEnabled(enabled: Boolean) {
        _settings.update {
            it.copy(headGesturesEnabled = enabled)
        }
    }

    fun setHeadTrackingInterval(interval: Duration) {
        _settings.update {
            it.copy(headTrackingInterval = interval)
        }
        startHeadTracking()
    }

    fun setPostureAlertEnabled(enabled: Boolean) {
        _settings.update {
            it.copy(postureAlertEnabled = enabled)
        }
    }

    fun setPostureAlertThreshold(threshold: Int) {
        _settings.update {
            it.copy(postureAlertThreshold = threshold)
        }
    }

    fun setCustomEqEnabled(enabled: Boolean) {
        aacp.setCustomEq(_state.value.customEq.copy(state = if(enabled) 2 else 1))
    }

    fun setCustomEq(low: Int, mid: Int, high: Int) {
        require(low in 0..100)
        require(mid in 0..100)
        require(high in 0..100)
        aacp.setCustomEq(_state.value.customEq.copy(low = low, mid = mid, high = high))
    }

    // AACPManager sets hrmActive true when a valid reading is received
    fun startHr(): Boolean {
        val majorVersion = metadata.value.firmwareMajorVersion() ?: 8
        val success = aacp.setSensorServiceReportInterval(
            sensorServiceType = if (majorVersion >= 9) SensorServiceType.HEARTRATE_COMMAND else SensorServiceType.HEARTRATE,
            interval = 1.seconds
        )
        if (success) {
            _state.update {
                it.copy(
                    hrmState = BuddyState.WAITING
                )
            }
        }
        return success
    }
    fun stopHr(): Boolean {
        val majorVersion = metadata.value.firmwareMajorVersion() ?: 8
        val success = aacp.setSensorServiceReportInterval(
            sensorServiceType = if (majorVersion >= 9) SensorServiceType.HEARTRATE_COMMAND else SensorServiceType.HEARTRATE,
            interval = Duration.ZERO
        )
        if (state.value.hrmState != BuddyState.INACTIVE && success) _state.update {
            it.copy(
                hrmState = BuddyState.INACTIVE,
                currentHeartRate = null
            )
        }
        return success
    }

    fun sendRawPacket(data: ByteArray): Boolean = aacp.sendRawPacket(data)

////    private val _cameraAction = MutableStateFlow(
////        sharedPreferences.getString("camera_action", null)
////            ?.let { value -> StemPressType.entries.find { it.name == value } })
////
////    val cameraAction: StateFlow<StemPressType?> = _cameraAction
////
////    fun setCameraAction(action: StemPressType?) {
////        sharedPreferences.edit {
////            if (action == null) remove("camera_action")
////            else putString("camera_action", action.name)
////        }
////        _cameraAction.value = action
////    }

}

private fun countEnabledModes(byteValue: Int): Int {
    var count = 0
    if ((byteValue and 0x01) != 0) count++
    if ((byteValue and 0x02) != 0) count++
    if ((byteValue and 0x04) != 0) count++
    if ((byteValue and 0x08) != 0) count++
    return count
}
