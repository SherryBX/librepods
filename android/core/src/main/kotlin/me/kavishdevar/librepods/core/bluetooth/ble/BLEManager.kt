package me.kavishdevar.librepods.core.bluetooth.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.verifyRPA
import me.kavishdevar.librepods.core.data.apple.AccessoryState
import me.kavishdevar.librepods.core.data.apple.DeviceColor
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatterySource
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.core.devices.ComponentStatus
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.Device
import me.kavishdevar.librepods.core.devices.DeviceComponent
import me.kavishdevar.librepods.core.devices.DeviceComponentState
import me.kavishdevar.librepods.core.devices.format
import me.kavishdevar.librepods.core.devices.hasSameState
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.seconds

@SuppressLint("MissingPermission")
class BLEManager(
    private val context: Context,
    private val scope: CoroutineScope,

    private var scanMode: Int,
    private var reportDelay: Long,

    private val getDevices: () -> Map<MacAddress, Device<*, *, *>>,

    private var irkMap: Map<MacAddress, ByteArray>,
    private var encKeyMap: Map<MacAddress, ByteArray>,
) {
    companion object {
        private const val TAG = "BLEManager"
    }

    private val bluetoothAdapter: BluetoothAdapter? by lazy {
        context.getSystemService(BluetoothManager::class.java)?.adapter
    }

    private val rpasByPublicMac = ConcurrentHashMap<MacAddress, MutableSet<MacAddress>>()
    private val caseAddressByPublicMac = ConcurrentHashMap<MacAddress, MutableSet<MacAddress>>()
    private val cacheLock = Any()
    private val rejectedRandomMac: MutableSet<MacAddress> = java.util.Collections.newSetFromMap(
        object : LinkedHashMap<MacAddress, Boolean>(256, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<MacAddress, Boolean>?): Boolean =
                size > MAX_REJECTED_RANDOM_MACS
        }
    )

    private val lastSeenMap = ConcurrentHashMap<MacAddress, Long>()
    private val scanControlLock = Any()
    private val scanDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val scanChannel = Channel<ScanResult>(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val aesCipher: Cipher by lazy { Cipher.getInstance("AES/ECB/NoPadding") }
    private var scanWorkerJob: Job? = null
    private var connectionTimeoutJob: Job? = null
    private var retryJob: Job? = null
    @Volatile
    private var scanCallback: ScanCallback? = null
    @Volatile
    private var lastApplePacketOrStartAt: Long = SystemClock.elapsedRealtime()

    init {
        // Force real-time zero-delay delivery: reportDelay > 0 triggers Android hardware batch scan,
        // which Xiaomi HyperOS BtScan.ScanManager starves after ~60s and delays by 250-500ms.
        this.reportDelay = 0L
        startScanWorker()
        startTimeoutChecker()
    }

    private val timeoutDuration = 20.seconds
    private val proxConnectFreshnessMs = 35_000L
    private val scanWatchdogSilentMs = 40_000L
    private val MAX_REJECTED_RANDOM_MACS = 2048
    private val MAX_RPAS_PER_DEVICE = 64
    private val MAX_CASE_MACS_PER_DEVICE = 16

    private fun startScanWorker() {
        if (scanWorkerJob?.isActive == true) return
        scanWorkerJob = scope.launch(scanDispatcher) {
            for (result in scanChannel) {
                try {
                    processScanResult(result)
                } catch (e: Exception) {
                    Log.w(TAG, "Error processing BLE scan result: ${e.message}")
                }
            }
        }
    }

    private fun isRejected(mac: MacAddress): Boolean = synchronized(cacheLock) {
        rejectedRandomMac.contains(mac)
    }

    private fun markRejected(mac: MacAddress) = synchronized(cacheLock) {
        rejectedRandomMac.add(mac)
    }

    private fun clearRejected(mac: MacAddress? = null) = synchronized(cacheLock) {
        if (mac == null) rejectedRandomMac.clear() else rejectedRandomMac.remove(mac)
    }

    private fun rejectedCount(): Int = synchronized(cacheLock) {
        rejectedRandomMac.size
    }

    private fun newBoundedMacSet(limit: Int): MutableSet<MacAddress> = java.util.Collections.synchronizedSet(
        java.util.Collections.newSetFromMap(
            object : LinkedHashMap<MacAddress, Boolean>(16, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<MacAddress, Boolean>?): Boolean =
                    size > limit
            }
        )
    )

    private fun startTimeoutChecker() {
        if (connectionTimeoutJob?.isActive == true) return
        connectionTimeoutJob = scope.launch {
            while (isActive) {
                delay(timeoutDuration / 2)
                val currentTime = SystemClock.elapsedRealtime()

                getDevices().values.forEach { device ->
                    val lastSeen = lastSeenMap[device.macAddress] ?: 0L
                    if (lastSeen > 0 && currentTime - lastSeen > timeoutDuration.inWholeMilliseconds) {
                        when (device) {
                            is AppleDevice -> {
                                if (device.connectionState.value == ConnectionState.AVAILABLE) {
                                    Log.i(
                                        TAG,
                                        "Device ${device.macAddress.toRedactedString()} timed out (no BLE packets for ${timeoutDuration.inWholeSeconds}s). setting to DISCONNECTED"
                                    )
                                    device.updateConnectionState(ConnectionState.DISCONNECTED)
                                }
                            }
                        }
                    }
                }

                // Watchdog for Xiaomi HyperOS ScanManager periodic filter resets
                if (bluetoothAdapter?.state == BluetoothAdapter.STATE_ON &&
                    scanCallback != null &&
                    irkMap.isNotEmpty() &&
                    currentTime - lastApplePacketOrStartAt > scanWatchdogSilentMs
                ) {
                    Log.i(TAG, "No Apple BLE adverts seen for ${(currentTime - lastApplePacketOrStartAt) / 1000}s while BT is ON; refreshing BLE scanner")
                    synchronized(scanControlLock) {
                        stopScan()
                        startScan(canRetry = true)
                    }
                }
            }
        }
    }

    private inner class Callback(private val canRetry: Boolean) : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (scanCallback === this) {
                scanChannel.trySend(result)
            }
        }

        override fun onBatchScanResults(results: List<ScanResult?>?) {
            results?.forEach { result ->
                if (result != null && scanCallback === this) {
                    scanChannel.trySend(result)
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            // Never hold scanControlLock on MainLooper; schedule retry asynchronously on IO.
            if (scanCallback !== this) return
            Log.w(TAG, "BLE scan failed with errorCode=$errorCode")
            scanCallback = null
            if (canRetry && errorCode != SCAN_FAILED_FEATURE_UNSUPPORTED) {
                scheduleRetryScan(10.seconds)
            }
        }
    }

    private fun scheduleRetryScan(delayDuration: kotlin.time.Duration) {
        retryJob?.cancel()
        retryJob = scope.launch {
            delay(delayDuration)
            synchronized(scanControlLock) {
                if (isActive && bluetoothAdapter?.state == BluetoothAdapter.STATE_ON && scanCallback == null) {
                    startScan(canRetry = false)
                }
            }
        }
    }

    fun start() {
        synchronized(scanControlLock) {
            this.reportDelay = 0L
            startScanWorker()
            if (connectionTimeoutJob?.isActive != true) {
                startTimeoutChecker()
            }
            if (scanCallback == null && retryJob?.isActive != true) {
                startScan(canRetry = true)
            }
        }
    }

    private fun startScan(canRetry: Boolean = true) {
        val bleScanner = bluetoothAdapter?.bluetoothLeScanner
        if (bleScanner == null || bluetoothAdapter?.state != BluetoothAdapter.STATE_ON) {
            Log.w(TAG, "error starting BLE scanner: adapter off or scanner unavailable")
            return
        }

        // Always use reportDelay = 0L for real-time callback delivery on HyperOS / Android 17.
        val scanSettings = ScanSettings.Builder()
            .setScanMode(scanMode)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT)
            .setReportDelay(0L)
            .build()

        // Match all Apple Continuity (0x004C) advertisements like linux/rust (rust_le.rs):
        // AirPods Max 2 stops emitting 27-byte 0x07 proximity frames ~60s after putting them on
        // while connected to iPhone, switching to short IRK-signed 0x004C Continuity beacons.
        val appleFilter = ScanFilter.Builder()
            .setManufacturerData(0x004C, byteArrayOf())
            .build()

        val callback = Callback(canRetry)
        scanCallback = callback
        lastApplePacketOrStartAt = SystemClock.elapsedRealtime()
        try {
            bleScanner.startScan(listOf(appleFilter), scanSettings, callback)
            Log.i(TAG, "started real-time BLE scan: mode=${scanMode}, delay=0 (0x004C IRK filter)")
        } catch (e: Exception) {
            if (scanCallback === callback) {
                scanCallback = null
            }
            if (canRetry && e.message?.contains("too frequently") == true) {
                scheduleRetryScan(6.seconds)
            } else {
                Log.e(TAG, "error starting BLE scan", e)
            }
        }
    }

    fun stop() {
        synchronized(scanControlLock) {
            connectionTimeoutJob?.cancel()
            connectionTimeoutJob = null
            scanWorkerJob?.cancel()
            scanWorkerJob = null
            stopScan()
        }
    }

    private fun stopScan() {
        retryJob?.cancel()
        retryJob = null
        val callback = scanCallback ?: return
        scanCallback = null
        val bleScanner = bluetoothAdapter?.bluetoothLeScanner ?: return
        try {
            bleScanner.stopScan(callback)
            Log.i(TAG, "stopped BLE scan")
        } catch (e: Exception) {
            Log.e(TAG, "error stopping BLE scan", e)
        }
    }

    fun updateIrkMap(irkMap: Map<MacAddress, ByteArray>) {
        this.irkMap = irkMap
        clearRejected()
    }

    fun updateEncKeyMap(encKeyMap: Map<MacAddress, ByteArray>) {
        this.encKeyMap = encKeyMap
        clearRejected()
    }

    fun updateScanSettings(scanMode: Int, @Suppress("UNUSED_PARAMETER") requestedReportDelay: Long = 0L) {
        synchronized(scanControlLock) {
            if (this.scanMode == scanMode && this.reportDelay == 0L) return
            this.scanMode = scanMode
            this.reportDelay = 0L
            startScanWorker()
            if (connectionTimeoutJob?.isActive != true) {
                startTimeoutChecker()
            }
            stopScan()
            startScan(canRetry = true)
        }
    }

    fun updateScanMode(scanMode: Int) {
        updateScanSettings(scanMode, 0L)
    }

    fun updateReportDelay(@Suppress("UNUSED_PARAMETER") reportDelay: Long) {
        updateScanSettings(this.scanMode, 0L)
    }

    private var diagApplePackets = 0
    private var diagResolvedPackets = 0
    private var diagFullFrames = 0
    private var diagLastLen = 0
    private var diagLastType = -1
    private var diagWindowStartedAt = SystemClock.elapsedRealtime()

    private fun logDiagnosticsIfDue(now: Long) {
        if (now - diagWindowStartedAt < 30_000L) return
        val ages = lastSeenMap.entries.joinToString { (mac, seenAt) ->
            "${mac.toRedactedString()}=${(now - seenAt) / 1000}s"
        }
        Log.i(
            TAG,
            "BLE diag 30s: apple=$diagApplePackets resolved=$diagResolvedPackets full07=$diagFullFrames " +
                "lastResolvedLen=$diagLastLen type=0x%02X rejectedCache=${rejectedCount()} irks=${irkMap.size} lastSeen=[$ages]".format(diagLastType and 0xFF)
        )
        diagApplePackets = 0
        diagResolvedPackets = 0
        diagFullFrames = 0
        diagWindowStartedAt = now
    }

    fun lastSeenAgeMs(mac: MacAddress): Long? =
        lastSeenMap[mac]?.let { SystemClock.elapsedRealtime() - it }

    private fun processScanResult(result: ScanResult) {
        val manufacturerData = result.scanRecord?.getManufacturerSpecificData(0x004C) ?: return
        val now = SystemClock.elapsedRealtime()
        lastApplePacketOrStartAt = now
        diagApplePackets++
        logDiagnosticsIfDue(now)

        val macAddress = MacAddress(result.device.address)
        if (isRejected(macAddress)) return

        if (handleAppleCaseAdvertisement(macAddress, manufacturerData)) {
            return
        }

        val deviceMac = resolveDeviceMac(macAddress)
        if (deviceMac != null) {
            diagResolvedPackets++
            diagLastLen = manufacturerData.size
            diagLastType = manufacturerData.firstOrNull()?.toInt() ?: -1
            if (manufacturerData.size >= 27 && manufacturerData[0] == 0x07.toByte()) diagFullFrames++
            handleResolvedAppleBudsAdvertisement(deviceMac, manufacturerData)
            return
        }

        if (manufacturerData.size >= 5 && manufacturerData[0] == 0x07.toByte()) {
            val modelId = ((manufacturerData[3].toInt() and 0xFF) shl 8) or (manufacturerData[4].toInt() and 0xFF)
            Log.w(
                TAG,
                "unresolved proximity frame from ${result.device.address} len=${manufacturerData.size} model=0x%04X (IRK mismatch or foreign device)".format(modelId)
            )
        }
        markRejected(macAddress)
    }

    private fun resolveDeviceMac(bleMac: MacAddress): MacAddress? {
        val devices = getDevices()
        var deviceMac: MacAddress? = devices[bleMac]?.macAddress

        if (deviceMac == null) {
            rpasByPublicMac.forEach { (address, addresses) ->
                if (addresses.contains(bleMac)) deviceMac = address
            }
        }

        if (deviceMac == null) {
            irkMap.forEach { (macAddress, irk) ->
                if (verifyRPA(bleMac.value, irk)) {
                    Log.i(TAG, "new RPA verified for device ${macAddress.toRedactedString()}")
                    deviceMac = macAddress
                    rpasByPublicMac.computeIfAbsent(macAddress) { newBoundedMacSet(MAX_RPAS_PER_DEVICE) }.add(bleMac)
                }
            }
        }

        if (deviceMac == null) {
            markRejected(bleMac)
        }

        return devices[deviceMac]?.macAddress
    }

    @Suppress("unused", "UnusedVariable")
    private fun handleResolvedAppleBudsAdvertisement(
        publicMac: MacAddress,
        data: ByteArray
    ) {
        // Any packet reaching here has already been cryptographically authenticated via the device's IRK!
        // Always refresh liveness & AVAILABLE state even for short (<27-byte) Continuity beacons
        // emitted when AirPods Max 2 has been worn on iPhone for >60s.
        lastSeenMap[publicMac] = SystemClock.elapsedRealtime()
        val device = (getDevices()[publicMac] as? AppleDevice)
        if (device != null && device.connectionState.value == ConnectionState.DISCONNECTED) {
            device.updateConnectionState(ConnectionState.AVAILABLE)
        }

        // Only decode proximity pairing fields on full 27-byte Type 0x07 frames.
        if (data.size < 27 || data[0] != 0x07.toByte()) {
            return
        }

        val encrypted = data.copyOfRange(data.size - 16, data.size)

        val plaintext = try {
            aesCipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(encKeyMap[publicMac], "AES"))
            aesCipher.doFinal(encrypted)
        } catch (_: Exception) {
            Log.e(TAG, "error decrypting data for device ${publicMac.toRedactedString()}")
            return
        }

        if (plaintext == null) {
            Log.e(TAG, "decrypted data is null for device ${publicMac.toRedactedString()}")
            return
        }

        val paired = data[2].toInt() == 1
        val modelId = ((data[3].toInt() and 0xFF) shl 8) or (data[4].toInt() and 0xFF)
        val bleModel = AirPodsModel.fromBleModelId(modelId)

        val status = data[5].toInt() and 0xFF
        val lid = data[8].toInt() and 0xFF
        val rawColorCode = data[9].toInt() and 0xFF
        val color = DeviceColor.fromProximity(data[9], modelId)
        val state = AccessoryState.fromProximity(data[10])
        val sourceCount = AccessoryState.sourceCountFromProximity(data[10])

        val primaryLeft = ((status shr 5) and 0x01) == 1
        val thisInCase = ((status shr 6) and 0x01) == 1
        val xorFactor = primaryLeft xor thisInCase

        val isLeftInEar = if (xorFactor) (status and 0x08) != 0 else (status and 0x02) != 0
        val isRightInEar = if (xorFactor) (status and 0x02) != 0 else (status and 0x08) != 0

        val isFlipped = !primaryLeft

        val leftByteIndex = if (isFlipped) 2 else 1
        val rightByteIndex = if (isFlipped) 1 else 2

        val resolvedModel = when {
            device != null && device.metadata.value.model != AirPodsModel.UNKNOWN -> device.metadata.value.model
            bleModel != AirPodsModel.UNKNOWN -> bleModel
            else -> AirPodsModel.UNKNOWN
        }
        val isOverEar = AirPodsSpecs.getSpec(resolvedModel).isOverEar ||
            device?.state?.value?.battery?.any { it.component == BatteryComponent.HEADSET } == true ||
            device?.state?.value?.primaryComponent == DeviceComponent.HEADSET

        val batteries = buildSet {
            if (isOverEar) {
                for (index in listOf(leftByteIndex, rightByteIndex, 3)) {
                    val raw = plaintext[index].toInt() and 0xFF
                    val level = raw and 0x7F
                    if (raw == 0xFF || level > 100) continue
                    val charging = raw and 0x80 != 0
                    add(
                        Battery(
                            component = BatteryComponent.HEADSET,
                            level = level,
                            status = if (charging) BatteryStatus.CHARGING else BatteryStatus.NOT_CHARGING,
                            source = BatterySource.BUDS_ADVERT,
                            timestamp = System.currentTimeMillis()
                        )
                    )
                    break
                }
            } else {
                for ((component, index) in listOf(
                    BatteryComponent.CASE to 3,
                    BatteryComponent.LEFT to leftByteIndex,
                    BatteryComponent.RIGHT to rightByteIndex
                )) {
                    val raw = plaintext[index].toInt() and 0xFF
                    if (raw == 0xFF) continue
                    val charging = raw and 0x80 != 0
                    add(
                        Battery(
                            component = component,
                            level = raw and 0x7F,
                            status = if (charging) BatteryStatus.CHARGING else BatteryStatus.NOT_CHARGING,
                            source = BatterySource.BUDS_ADVERT,
                            timestamp = System.currentTimeMillis()
                        )
                    )
                }
            }
        }

        val caseCanBeOpen = !isOverEar && (!isLeftInEar || !isRightInEar) && batteries.any { it.status == BatteryStatus.CHARGING || it.status == BatteryStatus.OPTIMIZED_CHARGING }
        val lidOpen = !isOverEar && ((lid shr 3) and 0x01) == 0 && caseCanBeOpen

        if (device != null) {
            val previousState = device.state.value

            val updates = batteries.associateBy { it.component }
            val merged = if (isOverEar) {
                if (updates.isNotEmpty()) {
                    updates.values.toSet()
                } else {
                    previousState.battery.filter { it.component == BatteryComponent.HEADSET }.toSet()
                }
            } else {
                (previousState.battery.filterNot { it.component in updates || it.component == BatteryComponent.HEADSET } + updates.values).toSet()
            }

            val budInCase = batteries.find { it.component == BatteryComponent.LEFT }?.status != BatteryStatus.CHARGING ||
                    batteries.find { it.component == BatteryComponent.LEFT }?.status != BatteryStatus.OPTIMIZED_CHARGING ||
                    batteries.find { it.component == BatteryComponent.RIGHT }?.status != BatteryStatus.CHARGING ||
                    batteries.find { it.component == BatteryComponent.RIGHT }?.status != BatteryStatus.OPTIMIZED_CHARGING

            device.updateState { appleState ->
                appleState.copy(
                    battery = merged
                )
            }

            if (!previousState.battery.hasSameState(merged)) {
                Log.d(
                    TAG,
                    "battery changed for ${device.macAddress.toRedactedString()}: ${device.state.value.battery.format()}"
                )
            }

            if (isOverEar) {
                if (previousState.primaryComponent != DeviceComponent.HEADSET) {
                    device.updateState { it.copy(primaryComponent = DeviceComponent.HEADSET) }
                }
            } else if ((previousState.primaryComponent != if (primaryLeft) DeviceComponent.LEFT else DeviceComponent.RIGHT) && !budInCase) {
                device.updateState { appleState ->
                    appleState.copy(
                        primaryComponent = if (primaryLeft) DeviceComponent.LEFT else DeviceComponent.RIGHT
                    )
                }
                Log.d(TAG, "primary component changed for ${device.macAddress.toRedactedString()}: ${if (primaryLeft) DeviceComponent.LEFT else DeviceComponent.RIGHT}")
            }

            if (previousState.state != state || previousState.sourceCount != sourceCount) {
                device.updateState { appleState ->
                    appleState.copy(
                        state = state,
                        sourceCount = sourceCount
                    )
                }
                Log.d(TAG, "state changed for ${device.macAddress.toRedactedString()}: $state, sources=$sourceCount")
            }

            if (previousState.caseLidOpen != lidOpen) {
                device.updateState {
                    it.copy(
                        caseLidOpen = lidOpen
                    )
                }
                Log.d(TAG, "case lid open changed for ${device.macAddress.toRedactedString()}: $lidOpen")
            }

            if (device.metadata.value.model == AirPodsModel.UNKNOWN && bleModel != AirPodsModel.UNKNOWN) {
                val spec = AirPodsSpecs.getSpec(bleModel)
                device.updateMetadata {
                    it.copy(
                        model = bleModel,
                        modelName = it.modelName.ifBlank { spec.displayName }
                    )
                }
                Log.i(TAG, "resolved model from BLE for ${device.macAddress.toRedactedString()}: $bleModel (0x${modelId.toString(16)})")
            }

            if (previousState.bleColorCode != rawColorCode) {
                device.updateState {
                    it.copy(bleColorCode = rawColorCode)
                }
                Log.i(
                    TAG,
                    "BLE color byte for ${device.macAddress.toRedactedString()}: 0x%02X (modelId=0x%04X -> $color)".format(
                        rawColorCode,
                        modelId
                    )
                )
            }

            if (color != DeviceColor.Unknown && device.metadata.value.color != color) {
                device.updateMetadata {
                    it.copy(
                        color = color
                    )
                }
            }

            if (device.connectionState.value == ConnectionState.DISCONNECTED) {
                device.updateConnectionState(ConnectionState.AVAILABLE)
            }

            if (device.connectionState.value != ConnectionState.CONNECTED) {
                if (isOverEar) {
                    val onHead = (status and 0x02) != 0 || (status and 0x08) != 0
                    val headsetStatus = when {
                        onHead -> ComponentStatus.IN_EAR
                        thisInCase -> ComponentStatus.IN_CASE
                        else -> ComponentStatus.OUT_OF_EAR
                    }
                    device.updateState {
                        it.copy(
                            componentState = setOf(
                                DeviceComponentState(
                                    component = DeviceComponent.HEADSET,
                                    status = headsetStatus
                                )
                            )
                        )
                    }
                } else {
                    val leftCharging = batteries.any { it.component == BatteryComponent.LEFT && it.status == BatteryStatus.CHARGING }
                    val rightCharging = batteries.any { it.component == BatteryComponent.RIGHT && it.status == BatteryStatus.CHARGING }

                    device.updateState {
                        it.copy(
                            componentState = setOf(
                                DeviceComponentState(
                                    component = DeviceComponent.LEFT,
                                    status = if (isLeftInEar) ComponentStatus.IN_EAR else if (leftCharging) ComponentStatus.IN_CASE else ComponentStatus.OUT_OF_EAR
                                ),
                                DeviceComponentState(
                                    component = DeviceComponent.RIGHT,
                                    status = if (isRightInEar) ComponentStatus.IN_EAR else if (rightCharging) ComponentStatus.IN_CASE else ComponentStatus.OUT_OF_EAR
                                )
                            )
                        )
                    }
                }
            }
        } else {
            Log.w(
                TAG,
                "that's weird! (device is not apple but has magic keys?)"
            )
            Log.d(
                TAG,
                "received advertisement from ${publicMac.toRedactedString()}: " +
                    "lidOpen=$lidOpen, state=${if (state == AccessoryState.Unknown) data[10].toHexString() else state}, " +
                    "isLeftInEar=$isLeftInEar, isRightInEar=$isRightInEar" + ", batteries=$batteries"
            )
        }
    }

    private fun handleAppleCaseAdvertisement(caseMac: MacAddress, data: ByteArray): Boolean {
        var offset = 0
        while (offset + 2 <= data.size) {
            val kind = data[offset].toInt() and 0xFF
            val rawLength = data[offset + 1].toInt() and 0xFF
            val length = rawLength and 0x1F
            val payloadStart = offset + 2
            val payloadEnd = payloadStart + length

            if (payloadEnd > data.size) break

            if (kind == 0x07 && length >= 17 && data[payloadStart] == 0x06.toByte()) {
                val encrypted = data.copyOfRange(payloadStart + 1, payloadStart + 17)

                for ((publicMac, key) in encKeyMap.toMap()) {
                    val plaintext = try {
                        aesCipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
                        aesCipher.doFinal(encrypted)
                    } catch (_: Exception) {
                        continue
                    }

                    if (!isValidCasePlaintext(plaintext)) continue

                    caseAddressByPublicMac.computeIfAbsent(publicMac) { newBoundedMacSet(MAX_CASE_MACS_PER_DEVICE) }.add(caseMac)

                    clearRejected(caseMac)

                    val batteries = buildSet {
                        for ((component, index) in listOf(
                            BatteryComponent.CASE to 3,
                            BatteryComponent.LEFT to 4,
                            BatteryComponent.RIGHT to 5
                        )) {
                            val raw = plaintext[index].toInt() and 0xFF
                            if (raw == 0xFF) continue
                            val charging = raw and 0x80 != 0
                            add(
                                Battery(
                                    component,
                                    raw and 0x7F,
                                    if (charging) BatteryStatus.CHARGING else BatteryStatus.NOT_CHARGING,
                                    BatterySource.CASE_ADVERT,
                                    System.currentTimeMillis()
                                )
                            )
                        }
                    }

                    if (batteries.isNotEmpty()) {
                        val device = (getDevices()[publicMac] as? AppleDevice) ?: continue
                        val previousState = device.state.value

                        val updates = batteries.associateBy { it.component }
                        val merged = (previousState.battery.filterNot { it.component in updates } + updates.values).toSet()

                        device.updateState { state ->
                            state.copy(
                                battery = merged
                            )
                        }

                        if (!previousState.battery.hasSameState(merged)) {
                            Log.d(
                                TAG,
                                "battery changed for ${device.macAddress.toRedactedString()} from case: ${device.state.value.battery.format()}"
                            )
                        }
                    }

                    return true
                }
            }
            offset = payloadEnd
        }
        return false
    }

    private fun isValidCasePlaintext(pt: ByteArray): Boolean {
        if (pt.size != 16) return false
        if (pt[1] != 0x20.toByte() || pt[15] != 0.toByte()) return false
        return (3..5).all { index ->
            val battery = pt[index].toInt() and 0xFF
            battery == 0xFF || (battery and 0x7F) <= 100
        }
    }

    fun wasSeenRecently(mac: MacAddress, maxAgeMs: Long = proxConnectFreshnessMs): Boolean {
        val lastSeen = lastSeenMap[mac] ?: return false
        return (SystemClock.elapsedRealtime() - lastSeen) in 0..maxAgeMs
    }

    fun getCandidateDevicesForProxConnect(): List<Pair<AppleDevice, AccessoryState>> {
        val now = SystemClock.elapsedRealtime()
        return getDevices().values
            .filterIsInstance<AppleDevice>()
            .mapNotNull { device ->
                val lastSeen = lastSeenMap[device.macAddress] ?: return@mapNotNull null
                val stateSnap = device.state.value
                val accState = stateSnap.state

                val isFresh = (now - lastSeen) in 0..proxConnectFreshnessMs
                val isNotConnectedLocally = device.connectionState.value != ConnectionState.CONNECTED &&
                    device.connectionState.value != ConnectionState.CONNECTING
                val compState = stateSnap.componentState
                // Allow empty componentState (e.g. short IRK Continuity beacon before first 27-byte frame)
                val hasBudInEar = compState.isEmpty() || compState.any { it.status == ComponentStatus.IN_EAR }

                if (isFresh && isNotConnectedLocally && hasBudInEar) {
                    device to accState
                } else {
                    null
                }
            }
    }
}
