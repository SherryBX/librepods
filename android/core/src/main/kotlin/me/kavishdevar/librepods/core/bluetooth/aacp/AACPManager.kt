/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.core.bluetooth.aacp

import android.bluetooth.BluetoothSocket
import android.os.ParcelUuid
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.AACPPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.AACPPacketType
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.AudioSourcePacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.BatteryInfoPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.BudRolePacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.ConnectedDevicesPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.ControlCommandPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.CustomEqPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.EarDetectionResponsePacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.InformationPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.MagicKeyResponsePacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.RTBuddyPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.RenamePacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.StemPressPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorDataWX
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorServiceType
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AppleEvent
import me.kavishdevar.librepods.core.bluetooth.aacp.types.Capability
import me.kavishdevar.librepods.core.bluetooth.aacp.types.CapabilityEntry
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ConnectOpcode
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommand
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.aacp.types.CustomEq
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MagicKeyType
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MessageOpcode
import me.kavishdevar.librepods.core.bluetooth.aacp.types.RTBuddyDescriptor
import me.kavishdevar.librepods.core.bluetooth.aacp.types.SensorDataWxBuddyPayload
import me.kavishdevar.librepods.core.data.apple.BuddyState
import me.kavishdevar.librepods.core.data.audio.MicrophoneFrame
import me.kavishdevar.librepods.core.data.heartrate.HeartRateSample
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatterySource
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.core.devices.DeviceComponent
import me.kavishdevar.librepods.core.utils.HeadTracking
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val MAX_RETAINED_AACP_PACKETS = 120

private fun appendBoundedPacket(existing: List<AACPPacket>, packet: AACPPacket): List<AACPPacket> {
    if (existing.size < MAX_RETAINED_AACP_PACKETS) {
        return existing + packet
    }
    return ArrayList<AACPPacket>(MAX_RETAINED_AACP_PACKETS).apply {
        addAll(existing.subList(existing.size - (MAX_RETAINED_AACP_PACKETS - 1), existing.size))
        add(packet)
    }
}

class AACPManager(private val device: AppleDevice) {
    private val macParts = device.macAddress.value.split(":")
    private val TAG = "AACPManager[${macParts[0]}:${macParts[1]}:${macParts[2]}]"

    @Volatile
    private var socket: BluetoothSocket? = null
    private val socketAlive = AtomicBoolean(false)
    @Volatile
    private var service4AckDeferred = CompletableDeferred<Unit>()
    @Volatile
    private var featuresAckDeferred = CompletableDeferred<Unit>()
    private val receivedInitialData = AtomicBoolean(false)

    val isConnected: Boolean
        get() = socketAlive.get() && socket?.isConnected == true

    private val rtBuddyManager = RTBuddyManager(::sendPacket)

    internal fun ownsSocket(channel: BluetoothSocket): Boolean = socket === channel

    internal fun prepareSocket(): BluetoothSocket? {
        try {
            socket?.close()
        } catch (_: Exception) {}
        socket = null
        socketAlive.set(false)

        return try {
            device.createSocket(ParcelUuid.fromString("74ec2172-0bad-4d01-8f77-997b2be0722a"), 4097)
                .also { socket = it }
        } catch (e: Exception) {
            Log.e(TAG, "failed to create socket", e)
            null
        }
    }

    private suspend fun sendEventDrivenInitPackets(activeSocket: BluetoothSocket) {
        if (!ownsSocket(activeSocket) || !activeSocket.isConnected) return
        Log.i(TAG, "initializing connection (event-driven)")

        val s4Ack = CompletableDeferred<Unit>().also { service4AckDeferred = it }
        val featAck = CompletableDeferred<Unit>().also { featuresAckDeferred = it }

        connectService4()
        val acked = withTimeoutOrNull(2200L) { s4Ack.await() } != null
        if (!acked) {
            Log.w(TAG, "Service 4 ACK did not arrive within 2200ms; continuing init handshake")
        }
        if (!ownsSocket(activeSocket) || !isConnected) return

        sendSourceFeatureCapabilities()
        withTimeoutOrNull(220L) { featAck.await() }
        if (!ownsSocket(activeSocket) || !isConnected) return

        sendNotificationRequest()
        sendCountryCode()
        sendRequestMagicKeys((MagicKeyType.IRK.value + MagicKeyType.ENC_KEY.value).toByte())
    }

    fun connect(): Boolean {
        val prepared = prepareSocket() ?: return false
        return connect(prepared)
    }

    internal fun connect(newSocket: BluetoothSocket): Boolean {
        try {
            Log.i(TAG, "connecting...")
            newSocket.connect()
        } catch (e: Exception) {
            Log.e(TAG, "failed to connect", e)
            try { newSocket.close() } catch (_: Exception) {}
            if (socket === newSocket) socket = null
            return false
        }

        if (!ownsSocket(newSocket) || !newSocket.isConnected) {
            Log.w(TAG, "socket superseded or disconnected right after connect()")
            try { newSocket.close() } catch (_: Exception) {}
            return false
        }

        receivedInitialData.set(false)
        socketAlive.set(true)
        Log.i(TAG, "connected!")

        // Start reader BEFORE sending Service 4 connect so 01000400 & 0x2B ACKs wake init immediately.
        CoroutineScope(Dispatchers.IO).launch {
            Log.i(TAG, "starting to read data...")
            val buffer = ByteArray(2048)

            while (ownsSocket(newSocket) && socketAlive.get() && newSocket.isConnected) {
                try {
                    val bytesRead = newSocket.inputStream.read(buffer)
                    if (bytesRead > 0) {
                        val data = buffer.copyOfRange(0, bytesRead)
                        try {
                            if (ownsSocket(newSocket)) {
                                processPacket(data)
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Error processing received packet: ${e.message}")
                            e.printStackTrace()
                        }
                    } else if (bytesRead == -1) {
                        Log.i(TAG, "AACP socket closed by peer (bytesRead = -1)")
                        break
                    }
                } catch (e: Exception) {
                    Log.i(TAG, "AACP socket read error (${e.message}), closing socket")
                    break
                }
            }

            if (ownsSocket(newSocket)) {
                handleUnexpectedSocketClose(newSocket)
            }
        }

        CoroutineScope(Dispatchers.IO).launch {
            sendEventDrivenInitPackets(newSocket)
            delay(2500.milliseconds)
            if (ownsSocket(newSocket) && isConnected && !receivedInitialData.get()) {
                Log.i(TAG, "No initial AACP data after 2.5s; retrying event-driven handshake")
                sendEventDrivenInitPackets(newSocket)
            }
        }
        return true
    }

    private fun handleUnexpectedSocketClose(closedSocket: BluetoothSocket) {
        if (!socketAlive.compareAndSet(true, false)) return
        try {
            closedSocket.close()
        } catch (_: Exception) {}
        if (socket === closedSocket) {
            socket = null
        }
        device.onAacpSocketClosed()
    }

    fun sendRawPacket(data: ByteArray): Boolean {
        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.fromByte(data[4]),
            payload = data.copyOfRange(6, data.size),
            type = AACPPacketType.fromByte(data[0]),
            service = data[2]
        )
        return sendPacket(packet)
    }

    fun sendPacket(packet: AACPPacket): Boolean {
        try {
            Log.d(TAG, "Sending packet: ${packet.rawPacket.joinToString(" ") { "%02X".format(it) }}")

            val socket = this.socket ?: run {
                Log.e(TAG, "Can't send packet: Socket is null")
                return false
            }

            if (socketAlive.get() && socket.isConnected) {
                socket.outputStream?.write(packet.rawPacket)
                socket.outputStream?.flush()

                device.updateState {
                    it.copy(
                        aacpPacketCount = it.aacpPacketCount + 1,
                        aacpPackets = appendBoundedPacket(it.aacpPackets, packet)
                    )
                }

                return true
            } else {
                Log.d(TAG, "Can't send packet: Socket not initialized or connected")
                handleUnexpectedSocketClose(socket)
                return false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error sending packet: ${e.message}")
            this.socket?.let { handleUnexpectedSocketClose(it) }
            return false
        }
    }

    @OptIn(ExperimentalStdlibApi::class)
    fun processPacket(packet: ByteArray) {
        val header = packet.toHexString(0, minOf(4, packet.size))
        if (header == "01000400") {
            Log.d(TAG, "Received Service 4 connect ACK")
            service4AckDeferred.complete(Unit)
            return
        }
        if (header != "04000400") {
            Log.w(
                TAG, "Received packet does not start with expected header: ${
                    packet.joinToString(" ") {
                        "%02X".format(it)
                    }
                }")
            return
        }
        if (packet.size < 6) {
            Log.w(
                TAG, "Received packet too short: ${packet.joinToString(" ") { "%02X".format(it) }}"
            )
            return
        }
//        Log.d(TAG, "received packet: ${packet.toHexString()}")
        val opcode = packet[4]
        if (opcode == 0x2B.toByte()) {
            featuresAckDeferred.complete(Unit)
        }
        when (MessageOpcode.fromByte(opcode)) {
            MessageOpcode.BUD_ROLE -> {
                val packet = BudRolePacket.parse(packet)

                device.updateState {
                    it.copy(
                        primaryComponent = packet.primary,
                        aacpPacketCount = it.aacpPacketCount + 1,
                        aacpPackets = appendBoundedPacket(it.aacpPackets, packet)
                    )
                }
            }
            MessageOpcode.CAPABILITIES -> {
                val payload = packet.copyOfRange(6, packet.size)
                val packet = AACPPacket.createUnknownPacket(
                    opcode = MessageOpcode.CAPABILITIES,
                    payload = payload
                )

                device.updateState {
                    it.copy(
                        capabilities = parseCapabilitiesResponse(packet.rawPacket),
                        aacpPacketCount = it.aacpPacketCount + 1,
                        aacpPackets = appendBoundedPacket(it.aacpPackets, packet)
                    )
                }
            }

            MessageOpcode.BATTERY_INFO -> {
                val batteryPacket = BatteryInfoPacket.parse(packet)
                val cacheDisconnectedComponentBattery =
                    device.settings.value.cacheDisconnectedComponentBattery
                val hasHeadsetBattery =
                    batteryPacket.batteries.any { it.component == BatteryComponent.HEADSET }

                device.updateState { state ->
                    val previous = state.battery.associateBy { it.component }

                    val updates = batteryPacket.batteries.associate { battery ->
                        val existing = previous[battery.component]

                        battery.component to if (
                            cacheDisconnectedComponentBattery &&
                            battery.status == BatteryStatus.DISCONNECTED &&
                            existing != null &&
                            battery.source == BatterySource.AACP
                        ) {
                            battery.copy(level = existing.level)
                        } else {
                            battery
                        }
                    }

                    val merged = if (hasHeadsetBattery) {
                        updates.values.filter { it.component == BatteryComponent.HEADSET }.toSet()
                    } else if (cacheDisconnectedComponentBattery) {
                        (state.battery.filterNot { it.component in updates || it.component == BatteryComponent.HEADSET } + updates.values).toSet()
                    } else {
                        updates.values.toSet()
                    }

                    state.copy(
                        battery = merged,
                        primaryComponent = if (hasHeadsetBattery) DeviceComponent.HEADSET else state.primaryComponent,
                        aacpPacketCount = state.aacpPacketCount + 1,
                        aacpPackets = appendBoundedPacket(state.aacpPackets, batteryPacket)
                    )
                }
            }

            MessageOpcode.CONTROL_COMMAND -> {
                val controlCommandPacket = try {
                    ControlCommandPacket.parse(packet)
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "Ignoring unknown control command packet: ${e.message}")
                    return
                }
                val controlCommand = controlCommandPacket.controlCommand

                Log.i(TAG, "Received control command: ${controlCommand.identifier}, value: ${controlCommand.value.toHexString()}")

                device.updateState {
                    if (it.controlStates[controlCommand.identifier]?.contentEquals(controlCommand.value) == true) {
                        it
                    } else {
                        it.copy(
                            controlStates = it.controlStates.toMutableMap().apply {
                                put(controlCommand.identifier, controlCommand.value.copyOf())
                            }
                        )
                    }
                }

                if (controlCommand.identifier == ControlCommandIdentifier.OWNS_CONNECTION) {
                    val owns = controlCommand.value[0] == 0x01.toByte()
                    device.updateState {
                        it.copy(
                            owns = owns
                        )
                    }
                    Log.i(TAG, "Owns connection: $owns")
                }

                device.updateState {
                    it.copy(
                        aacpPacketCount = it.aacpPacketCount + 1,
                        aacpPackets = appendBoundedPacket(it.aacpPackets, controlCommandPacket)
                    )
                }
            }

            MessageOpcode.EAR_DETECTION -> {
                val isOverEar = AirPodsSpecs.getSpec(device.metadata.value.model).isOverEar ||
                    device.state.value.primaryComponent == DeviceComponent.HEADSET ||
                    device.state.value.battery.any { it.component == BatteryComponent.HEADSET }
                val earDetectionResponsePacket = EarDetectionResponsePacket.parse(
                    packet = packet,
                    isLeftPrimary = device.state.value.primaryComponent == DeviceComponent.LEFT,
                    isOverEar = isOverEar
                )

                device.updateState {
                    it.copy(
                        componentState = earDetectionResponsePacket.componentStates,
                        aacpPacketCount = it.aacpPacketCount + 1,
                        aacpPackets = appendBoundedPacket(it.aacpPackets, earDetectionResponsePacket)
                    )
                }
            }

            MessageOpcode.CONVERSATION_AWARENESS -> {
                val payload = packet.copyOfRange(6, packet.size)
                val packet = AACPPacket.createUnknownPacket(
                    opcode = MessageOpcode.CONVERSATION_AWARENESS,
                    payload = packet.copyOfRange(6, packet.size)
                )
                device.updateState {
                    it.copy(
                        conversationAwarenessState = payload.getOrElse(3, {0}).toInt(),
                        aacpPacketCount = it.aacpPacketCount + 1,
                        aacpPackets = appendBoundedPacket(it.aacpPackets, packet)
                    )
                }
            }

            MessageOpcode.BUDDY_COMMAND -> {
                val packet = RTBuddyPacket.parse(packet)

                val rtBuddyPayload = packet.rtBuddyPayload

                rtBuddyManager.handlePacket(packet)

                when (rtBuddyPayload.descriptor) {
                    RTBuddyDescriptor.SENSOR_DATA_WX -> {
                        val sensorDataWxBuddyPayload = rtBuddyPayload as SensorDataWxBuddyPayload
                        val data = sensorDataWxBuddyPayload.data

                        handleSensorData(data)
                    } else -> {
                        Log.d(TAG, "Unhandled descriptor: ${rtBuddyPayload.descriptor}")
                    }
                }

//                device.updateState {
//                    it.copy(
//                        aacpPackets = it.aacpPackets + packet
//                    )
//                }
            }

            MessageOpcode.MAGIC_KEYS_RESPONSE -> {
                val packet = MagicKeyResponsePacket.parse(packet)

                device.updateState {
                    it.copy(magicKeys = packet.magicKeys)
                }

                device.updateState {
                    it.copy(
                        aacpPacketCount = it.aacpPacketCount + 1,
                        aacpPackets = appendBoundedPacket(it.aacpPackets, packet)
                    )
                }
            }

            MessageOpcode.STEM_PRESS -> {
                val packet = StemPressPacket.parse(packet)

                CoroutineScope(Dispatchers.IO).launch {
                    device.emitEvent(
                        AppleEvent.StemPress(
                            pressType = packet.stemPressType,
                            bud = packet.stemPressBud
                        )
                    )
                }

                device.updateState {
                    it.copy(
                        aacpPacketCount = it.aacpPacketCount + 1,
                        aacpPackets = appendBoundedPacket(it.aacpPackets, packet)
                    )
                }
            }

            MessageOpcode.AUDIO_SOURCE -> {
                try {
                    val packet = AudioSourcePacket.parse(packet)
                    Log.i(TAG, "Audio source changed: mac=${packet.audioSource.mac}, type=${packet.audioSource.type}")

                    device.updateState {
                        it.copy(
                            audioSource = packet.audioSource,
                            aacpPacketCount = it.aacpPacketCount + 1,
                            aacpPackets = appendBoundedPacket(it.aacpPackets, packet)
                        )
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error parsing audio source response: ${e.message}")
                }
            }

            MessageOpcode.CONNECTED_DEVICES -> {
                receivedInitialData.set(true)
                try {
                    val packet = ConnectedDevicesPacket.parse(packet, device.state.value.connectedDevices)

                    device.updateState { state ->
                        val merged = packet.connectedDevices.map { incoming ->
                            val existingType = state.connectedDevices.find { it.macAddress == incoming.macAddress }?.type
                            if (incoming.type == null && existingType != null) {
                                incoming.copy(type = existingType)
                            } else {
                                incoming
                            }
                        }
                        Log.i(TAG, "Connected devices (${merged.size}): ${merged.joinToString { "${it.macAddress}(${it.type ?: "?"},${"%02X".format(it.info1)}/${"%02X".format(it.info2)})" }}")
                        state.copy(
                            connectedDevices = merged,
                            aacpPacketCount = state.aacpPacketCount + 1,
                            aacpPackets = appendBoundedPacket(state.aacpPackets, packet)
                        )
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error parsing connected devices response: ${e.message}")
                }
            }

            MessageOpcode.SMART_ROUTING_RESPONSE -> {
                if (packet.size < 12) {
                    Log.w(TAG, "Ignoring truncated Smart Routing response (${packet.size} bytes)")
                    return
                }
                val packetString = packet.decodeToString()
                val sender =
                    packet.sliceArray(6..11).reversedArray().joinToString(":") { "%02X".format(it) }

                val parsedBtName = extractOpackString(packet, "btName")
                val resolvedType = when {
                    !parsedBtName.isNullOrBlank() -> parsedBtName
                    "iPad" in packetString -> "iPad"
                    "Mac" in packetString -> "Mac"
                    "iPhone" in packetString -> "iPhone"
                    "Linux" in packetString -> "Linux"
                    "Android" in packetString -> "Android"
                    else -> null
                }
                if (resolvedType != null) {
                    device.updateState { state ->
                        val updated = state.connectedDevices.map { dev ->
                            if (dev.macAddress.value == sender) dev.copy(type = resolvedType) else dev
                        }
                        state.copy(connectedDevices = updated)
                    }
                }
                Log.i(TAG, "Smart Routing Response from $sender: $packetString, type: ${resolvedType ?: device.state.value.connectedDevices.find { it.macAddress.value == sender }?.type}")
                if (packetString.contains("SetOwnershipToFalse")) {
                    CoroutineScope(Dispatchers.IO).launch {
                        device.emitEvent(
                            AppleEvent.OwnershipToFalseRequest(
                                sender = sender,
                                reverseTapped = packetString.contains("ReverseBannerTapped")
                            )
                        )
                    }
                }
                if (packetString.contains("ShowNearbyUI")) {
                    CoroutineScope(Dispatchers.IO).launch {
                        device.emitEvent(
                            AppleEvent.ShowNearbyUi(
                                sender = sender
                            )
                        )
                    }
                }

                val packet = AACPPacket.createUnknownPacket(
                    opcode = MessageOpcode.SMART_ROUTING_RESPONSE,
                    payload = packet.copyOfRange(6, packet.size)
                )

                device.updateState {
                    it.copy(
                        aacpPacketCount = it.aacpPacketCount + 1,
                        aacpPackets = appendBoundedPacket(it.aacpPackets, packet)
                    )
                }
            }

            MessageOpcode.HEADPHONE_ACCOMMODATION -> {
                if (packet.size != 140) {
                    Log.w(
                        TAG,
                        "Received HEADPHONE_ACCOMMODATION packet of unexpected size: ${packet.size}, expected 140"
                    )
                    return
                }
                if (packet[6] != 0x84.toByte()) {
                    Log.w(
                        TAG,
                        "Received HEADPHONE_ACCOMMODATION packet with unexpected identifier: ${packet[6].toHexString()}, expected 0x84"
                    )
                    return
                }

                val eqOnMedia = (packet[10] == 0x01.toByte())
                val eqOnPhone = (packet[11] == 0x01.toByte())
                // there are 4 eqs. i am not sure what those are for, maybe all 4 listening modes, or maybe phone+media left+right, but then there shouldn't be another flag for phone/media visible. just directly the EQ... weird.
                // the EQs are little endian floats
                val eq1 = ByteBuffer.wrap(packet, 12, 32).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                ByteBuffer.wrap(packet, 44, 32).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                ByteBuffer.wrap(packet, 76, 32).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                ByteBuffer.wrap(packet, 108, 32).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()

                // for now, taking just the first EQ
                val eqData = FloatArray(8) { i -> eq1.get(i) }

                Log.d(
                    TAG,
                    "EQ Data set to: ${eqData.toList()}, eqOnPhone: $eqOnPhone, eqOnMedia: $eqOnMedia"
                )

                val packet = AACPPacket.createUnknownPacket(
                    opcode = MessageOpcode.HEADPHONE_ACCOMMODATION,
                    payload = packet.copyOfRange(6, packet.size)
                )

                device.updateState {
                    it.copy(
                        headphoneAccommodation = eqData,
                        headphoneAccommodationEnabledForMedia = eqOnMedia,
                        headphoneAccommodationEnabledForPhone = eqOnPhone,
                        aacpPacketCount = it.aacpPacketCount + 1,
                        aacpPackets = appendBoundedPacket(it.aacpPackets, packet)
                    )
                }
            }

            MessageOpcode.INFORMATION -> {
                receivedInitialData.set(true)
                val informationPacket = InformationPacket.parse(packet)

                device.updateState {
                    it.copy(
                        aacpPacketCount = it.aacpPacketCount + 1,
                        aacpPackets = appendBoundedPacket(it.aacpPackets, informationPacket)
                    )
                }
                device.updateMetadata { previous ->
                    val parsed = informationPacket.metadata
                    val resolvedModel = if (parsed.model != AirPodsModel.UNKNOWN) parsed.model else previous.model
                    val resolvedModelName = if (parsed.model != AirPodsModel.UNKNOWN) {
                        parsed.modelName
                    } else {
                        previous.modelName.ifBlank { AirPodsSpecs.getSpec(resolvedModel).displayName }
                    }
                    parsed.copy(
                        name = parsed.name.ifBlank { previous.name },
                        model = resolvedModel,
                        modelName = resolvedModelName,
                        color = previous.color
                    )
                }
            }

            MessageOpcode.CUSTOM_EQ -> {
                try {
                    val customEqPacket = CustomEqPacket.parse(packet)

                    val customEq = customEqPacket.customEq

                    device.updateState {
                        it.copy(
                            customEq = customEq,
                            aacpPacketCount = it.aacpPacketCount + 1,
                            aacpPackets = appendBoundedPacket(it.aacpPackets, customEqPacket)
                        )
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to parse custom EQ packet", e)
                }
            }

            MessageOpcode.MICROPHONE_STREAM -> {
                try {
                    MicrophoneFrame.parsePacket(packet).forEach { frame ->
                        device.emitMicrophoneFrame(frame)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to parse microphoneState packet", e)
                }
            }

            MessageOpcode.MAC_ADDRESS -> {
                try {
                    val macAddress = packet.copyOfRange(6, 12).reversedArray().joinToString(":") { "%02X".format(it) }
                    val extra1 = packet[12]
                    val extra2 = packet[13]
                    Log.i(TAG, "Received MAC address packet: $macAddress, extra1: ${extra1.toHexString()}, extra2: ${extra2.toHexString()}")
                    device.updateState {
                        val macPacket = AACPPacket.createUnknownPacket(
                            opcode = MessageOpcode.MAC_ADDRESS,
                            payload = packet.copyOfRange(6, packet.size)
                        )
                        it.copy(
                            aacpPacketCount = it.aacpPacketCount + 1,
                            aacpPackets = appendBoundedPacket(it.aacpPackets, macPacket)
                        )
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to parse MAC address packet", e)
                }
            }

            else -> {
                val packet = AACPPacket.createUnknownPacket(
                    opcode = MessageOpcode.fromByte(opcode),
                    payload = packet.copyOfRange(6, packet.size)
                )
                device.updateState {
                    it.copy(
                        aacpPacketCount = it.aacpPacketCount + 1,
                        aacpPackets = appendBoundedPacket(it.aacpPackets, packet)
                    )
                }
                val preview = packet.payload.take(24).joinToString(" ") { "%02X".format(it) }
                Log.d(TAG, "Unhandled messageOpcode received: 0x${opcode.toHexString()} (len=${packet.payload.size}, head=$preview)")
            }
        }
    }

    fun sendControlCommand(identifier: Byte, value: ByteArray): Boolean {
        val id = ControlCommandIdentifier.fromByte(identifier) ?: return false
        val controlCommand = ControlCommand(id, value)

        val packet = ControlCommandPacket.create(controlCommand)

        device.updateState {
            if (it.controlStates[id]?.contentEquals(value) == true) {
                it
            } else {
                it.copy(
                    controlStates = it.controlStates.toMutableMap().apply {
                        put(id, value.copyOf())
                    }
                )
            }
        }

        return sendPacket(packet)
    }

    fun sendControlCommand(identifier: Byte, value: Byte): Boolean = sendControlCommand(identifier, byteArrayOf(value))
    fun sendControlCommand(identifier: Byte, value: Boolean): Boolean = sendControlCommand(identifier, if (value) byteArrayOf(0x01) else byteArrayOf(0x02))
    fun sendControlCommand(identifier: Byte, value: Int): Boolean = sendControlCommand(identifier, byteArrayOf(value.toByte()))

    fun sendRequestMagicKeys(type: Byte): Boolean {
        Log.d(TAG, "Requesting proximity keys of type: ${type.toString(16)}")

        val payload = byteArrayOf(type, 0x00)

        val packet = AACPPacket.createUnknownPacket(
            MessageOpcode.MAGIC_KEYS_REQUEST,
            payload
        )

        return sendPacket(packet)
    }

    fun sendNotificationRequest(): Boolean {
        // note to self #1: third byte is 0xfd when ear detection is disabled
        // note to self #2: this can be sent any time, not just at the start of the aacp connection
        val payload = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        val packet = AACPPacket.createUnknownPacket(
            MessageOpcode.REQUEST_NOTIFICATIONS,
            payload
        )

        return sendPacket(packet)
    }

    // todo: implement adaptive volume
    fun sendSourceFeatureCapabilities(): Boolean {
        val payload = byteArrayOf(0xd7.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SOURCE_FEATURE_CAPABILITIES,
            payload
        )
        return sendPacket(packet)
    }

    fun connectService4(): Boolean {
        val payload = byteArrayOf(0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
        val packet = AACPPacket.createUnknownPacket(
            type = AACPPacketType.CONNECT,
            opcode = ConnectOpcode.SOMETHING,
            payload = payload,
        )

        return sendPacket(packet)
    }

    fun setSensorServiceReportInterval(sensorServiceType: SensorServiceType, interval: Duration): Boolean = rtBuddyManager.setSensorServiceReportInterval(sensorServiceType, interval)

    fun sendRename(name: String): Boolean {
        val packet = RenamePacket.create(name)

        device.updateMetadata {
            it.copy(
                name = name
            )
        }

        return sendPacket(packet)
    }

    fun sendMediaInformationNewDevice(selfMacAddress: String, targetMacAddress: String): Boolean {
        if (selfMacAddress.length != 17 || !selfMacAddress.matches(Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")) || targetMacAddress.length != 17 || !targetMacAddress.matches(
                Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")
            )
        ) {
            Log.w(
                TAG,
                "Invalid MAC address format, got: selfMacAddress=$selfMacAddress, targetMacAddress=$targetMacAddress"
            )
            return false
        }

        Log.d(TAG, "SELFMAC: ${selfMacAddress}, TARGETMAC: $targetMacAddress")
        Log.d(TAG, "Sending Media Information packet to $targetMacAddress")

        val buffer = ByteBuffer.allocate(116)

        buffer.put(
            targetMacAddress.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.put(byteArrayOf(0x6C, 0x00))
        buffer.put(byteArrayOf(0x01, 0xE5.toByte(), 0x4A))
        buffer.put("playingApp".toByteArray())
        buffer.put(0x42)
        buffer.put("NA".toByteArray())
        buffer.put(0x52)
        buffer.put("hostStreamingState".toByteArray())
        buffer.put(0x42)
        buffer.put("NO".toByteArray())
        buffer.put(0x49)
        buffer.put("btAddress".toByteArray())
        buffer.put(0x51)
        buffer.put(selfMacAddress.toByteArray())
        buffer.put(0x46)
        buffer.put("btName".toByteArray())
        buffer.put(0x47)
        buffer.put("Android".toByteArray())
        buffer.put(0x58)
        buffer.put("otherDevice".toByteArray())
        buffer.put("AudioCategory".toByteArray())
        buffer.put(byteArrayOf(0x30, 0x64))

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SMART_ROUTING,
            payload = buffer.array()
        )

        return sendPacket(packet)
    }

    fun sendHijackRequest(selfMacAddress: String): Boolean {
        if (selfMacAddress.length != 17 || !selfMacAddress.matches(Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}"))) {
            Log.w(TAG, "Invalid MAC address format, got: selfMacAddress=$selfMacAddress")
            return false
        }
        var success = false
        for (connectedDevice in device.state.value.connectedDevices) {
            if (connectedDevice.macAddress.value != selfMacAddress) {
                Log.d(TAG, "Sending Hijack Request packet to ${connectedDevice.macAddress}")
                success = sendPacket(createHijackRequestPacket(connectedDevice.macAddress.value)) || success
            }
        }
        return success
    }

    fun createHijackRequestPacket(targetMacAddress: String): AACPPacket {
        val buffer = ByteBuffer.allocate(106)
        buffer.put(
            targetMacAddress.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.put(byteArrayOf(0x62, 0x00))
        buffer.put(byteArrayOf(0x01, 0xE5.toByte()))
        buffer.put(0x4A)
        buffer.put("localscore".toByteArray())
        buffer.put(byteArrayOf(0x30, 0x64))
        buffer.put(0x46)
        buffer.put("reason".toByteArray())
        buffer.put(0x48)
        buffer.put("Hijackv2".toByteArray())
        buffer.put(0x51)
        buffer.put("audioRoutingScore".toByteArray())
        buffer.put(byteArrayOf(0x31, 0x2D, 0x01, 0x5F))
        buffer.put("audioRoutingSetOwnershipToFalse".toByteArray())
        buffer.put(0x01)
        buffer.put(0x4B)
        buffer.put("remotescore".toByteArray())
        buffer.put(0xA5.toByte())

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SMART_ROUTING,
            payload = buffer.array()
        )

        return packet
    }

    fun sendMediaInformataion(selfMacAddress: String, streamingState: Boolean = false): Boolean {
        if (selfMacAddress.length != 17 || !selfMacAddress.matches(Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}"))) {
            Log.d(TAG, "Invalid MAC address format, got: selfMacAddress=$selfMacAddress")
            return false
        }
        Log.d(TAG, "SELFMAC: $selfMacAddress")
        val targets = device.state.value.connectedDevices
            .map { it.macAddress }
            .filter { it.value != selfMacAddress }
        if (targets.isEmpty()) {
            Log.w(TAG, "Cannot send Media Information packet: No connected peer device found")
            return false
        }
        var success = false
        for (targetMac in targets) {
            if (!streamingState) {
                // Report idle state (playingApp="NA", hostStreamingState="NO", otherDeviceAudioCategory=100)
                // so iOS Smart Routing is never blocked from auto-switching back.
                success = sendMediaInformationNewDevice(selfMacAddress, targetMac.value) || success
                continue
            }
            Log.d(TAG, "Sending Media Information packet to $targetMac (streaming=true)")
            val streamingBytes = "YES".toByteArray()
            val opackLen = 127 + streamingBytes.size // 130 for "YES"
            val buffer = ByteBuffer.allocate(8 + opackLen)
            buffer.put(
                targetMac.value.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
            )
            buffer.put(
                byteArrayOf(
                    (opackLen and 0xFF).toByte(),
                    ((opackLen shr 8) and 0xFF).toByte()
                )
            )
            buffer.put(byteArrayOf(0x01, 0xE5.toByte(), 0x4A))
            buffer.put("PlayingApp".toByteArray())
            buffer.put(0x56.toByte())
            buffer.put("com.google.ios.youtube".toByteArray())
            buffer.put(0x52.toByte())
            buffer.put("HostStreamingState".toByteArray())
            buffer.put((0x40 + streamingBytes.size).toByte())
            buffer.put(streamingBytes)
            buffer.put(0x49.toByte())
            buffer.put("btAddress".toByteArray())
            buffer.put(0x51.toByte())
            buffer.put(selfMacAddress.toByteArray())
            buffer.put(0x46.toByte())
            buffer.put("btName".toByteArray())
            buffer.put(0x47.toByte())
            buffer.put("Android".toByteArray())
            buffer.put(0x58.toByte())
            buffer.put("otherDeviceAudioCategory".toByteArray())
            buffer.put(byteArrayOf(0x31, 0x2D, 0x01))

            val packet = AACPPacket.createUnknownPacket(
                opcode = MessageOpcode.SMART_ROUTING,
                payload = buffer.array()
            )
            success = sendPacket(packet) || success
        }
        return success
    }

    fun sendSmartRoutingShowUI(selfMacAddress: String): Boolean {
        if (selfMacAddress.length != 17 || !selfMacAddress.matches(Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}"))) {
            Log.w(TAG, "Invalid MAC address format, got: selfMacAddress=$selfMacAddress")
            return false
        }

        val targets = device.state.value.connectedDevices
            .map { it.macAddress }
            .filter { it.value != selfMacAddress }
        if (targets.isEmpty()) {
            Log.w(TAG, "Cannot send Smart Routing Show UI packet: No connected peer device found")
            return false
        }
        var success = false
        for (targetMac in targets) {
            Log.d(TAG, "Sending Smart Routing Show UI packet to $targetMac")

            val buffer = ByteBuffer.allocate(134)
            buffer.put(
                targetMac.value.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
            )
            buffer.put(byteArrayOf(0x7E, 0x00))
            buffer.put(byteArrayOf(0x01, 0xE6.toByte(), 0x5B))
            buffer.put("SmartRoutingKeyShowNearbyUI".toByteArray())
            buffer.put(0x01)
            buffer.put(0x4A)
            buffer.put("localscore".toByteArray())
            buffer.put(byteArrayOf(0x31, 0x2D, 0x01))
            buffer.put(0x46)
            buffer.put("reason".toByteArray())
            buffer.put(0x48)
            buffer.put("Hijackv2".toByteArray())
            buffer.put(0x51.toByte())
            buffer.put("audioRoutingScore".toByteArray())
            buffer.put(0xA2.toByte())
            buffer.put(0x5F)
            buffer.put("audioRoutingSetOwnershipToFalse".toByteArray())
            buffer.put(0x01)
            buffer.put(0x4B)
            buffer.put("remotescore".toByteArray())
            buffer.put(0xA2.toByte())

            val packet = AACPPacket.createUnknownPacket(
                opcode = MessageOpcode.SMART_ROUTING,
                payload = buffer.array()
            )
            success = sendPacket(packet) || success
        }
        return success
    }

    fun sendHijackReversed(selfMacAddress: String): Boolean {
        var success = false
        for (connectedDevice in device.state.value.connectedDevices) {
            if (connectedDevice.macAddress.value != selfMacAddress) {
                Log.d(TAG, "Sending Hijack Reversed packet to ${connectedDevice.macAddress}")
                success = sendPacket(createHijackReversedPacket(connectedDevice.macAddress.value)) || success
            }
        }
        return success
    }

    fun createHijackReversedPacket(targetMacAddress: String): AACPPacket {
        val buffer = ByteBuffer.allocate(97)
        buffer.put(
            targetMacAddress.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.put(byteArrayOf(0x59, 0x00))
        buffer.put(byteArrayOf(0x01, 0xE3.toByte()))
        buffer.put(0x5F)
        buffer.put("audioRoutingSetOwnershipToFalse".toByteArray())
        buffer.put(0x01)
        buffer.put(0x59)
        buffer.put("audioRoutingShowReverseUI".toByteArray())
        buffer.put(0x01)
        buffer.put(0x46)
        buffer.put("reason".toByteArray())
        buffer.put(0x53)
        buffer.put("ReverseBannerTapped".toByteArray())

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SMART_ROUTING,
            payload = buffer.array()
        )

        return packet
    }

    fun sendAddTiPiDevice(selfMacAddress: String, targetMacAddress: String): Boolean {
        if (selfMacAddress.length != 17 || !selfMacAddress.matches(Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")) || targetMacAddress.length != 17 || !targetMacAddress.matches(
                Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")
            )
        ) {
            // throw IllegalArgumentException("MAC address must be 6 bytes")
            Log.w(
                TAG,
                "Invalid MAC address format, got: selfMacAddress=$selfMacAddress, targetMacAddress=$targetMacAddress"
            )
            return false
        }
        Log.d(TAG, "Sending Add TiPi Device packet to $targetMacAddress")

        val buffer = ByteBuffer.allocate(90)
        buffer.put(
            targetMacAddress.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.put(byteArrayOf(0x52, 0x00))
        buffer.put(byteArrayOf(0x01, 0xE5.toByte()))
        buffer.put(0x48) // 'H'
        buffer.put("idleTime".toByteArray())
        buffer.put(byteArrayOf(0x08, 0x47))
        buffer.put("newTipi".toByteArray())
        buffer.put(byteArrayOf(0x01, 0x49))
        buffer.put("btAddress".toByteArray())
        buffer.put(0x51)
        buffer.put(selfMacAddress.toByteArray())
        buffer.put(0x46)
        buffer.put("btName".toByteArray())
        buffer.put(0x47)
        buffer.put("Android".toByteArray())
        buffer.put(0x50)
        buffer.put("nearbyAudioScore".toByteArray())
        buffer.put(byteArrayOf(0x0E))

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SMART_ROUTING,
            payload = buffer.array()
        )

        return sendPacket(packet)
    }

    fun sendRawGesturesConfig(
        singlePressCustomized: Boolean = false,
        doublePressCustomized: Boolean = false,
        triplePressCustomized: Boolean = false,
        longPressCustomized: Boolean = false
    ): Boolean {
        val value = (
            (if (singlePressCustomized) 0x01 else 0) or
            (if (doublePressCustomized) 0x02 else 0) or
            (if (triplePressCustomized) 0x04 else 0) or
            (if (longPressCustomized) 0x08 else 0)
        ).toByte()

        return sendControlCommand(
            ControlCommandIdentifier.RAW_GESTURES_CONFIG.value, value
        )
    }

    fun sendPhoneMediaEQ(eq: FloatArray, phone: Byte = 0x02.toByte(), media: Byte = 0x02.toByte()) {
        if (eq.size != 8) throw IllegalArgumentException("EQ must be 8 floats")
        val header = byteArrayOf(
            0x84.toByte(),
            0x00.toByte(),
            0x02.toByte(),
            0x02.toByte(),
            phone,
            media
        )
        val buffer = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN)
        for (block in 0..3) {
            for (i in 0..7) {
                buffer.putFloat(eq[i])
            }
        }

        val payload = header + buffer.array()

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.HEADPHONE_ACCOMMODATION,
            payload = payload
        )

        sendPacket(packet)

        device.updateState {
            it.copy(
                headphoneAccommodation = eq.copyOf(),
                headphoneAccommodationEnabledForMedia = media == 0x01.toByte(),
                headphoneAccommodationEnabledForPhone = phone == 0x01.toByte()
            )
        }
    }

    fun sendCountryCode() {
        val payload = byteArrayOf(
            0x00, 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(),
        )

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SET_COUNTRY_CODE,
            payload = payload
        )

        sendPacket(packet)
    }

    private fun extractOpackString(packet: ByteArray, key: String): String? {
        val keyBytes = key.toByteArray(Charsets.UTF_8)
        outer@ for (i in 0..(packet.size - keyBytes.size - 2)) {
            for (j in keyBytes.indices) {
                if (packet[i + j] != keyBytes[j]) continue@outer
            }
            val tagPos = i + keyBytes.size
            val tag = packet[tagPos].toInt() and 0xFF
            if (tag in 0x41..0x60) {
                val len = tag - 0x40
                val start = tagPos + 1
                if (start + len <= packet.size) {
                    return packet.copyOfRange(start, start + len).decodeToString().trim()
                }
            } else if (tag == 0x61 && tagPos + 1 < packet.size) {
                val len = packet[tagPos + 1].toInt() and 0xFF
                val start = tagPos + 2
                if (len > 0 && start + len <= packet.size) {
                    return packet.copyOfRange(start, start + len).decodeToString().trim()
                }
            }
        }
        return null
    }

    fun disconnect() {
        socketAlive.set(false)
        receivedInitialData.set(false)
        try {
            socket?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing socket", e)
        }
        Log.i(TAG, "disconnected")
        socket = null
        device.updateState {
            it.copy(
                owns = true,
                audioSource = me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSource(
                    me.kavishdevar.librepods.core.bluetooth.MacAddress("00:00:00:00:00:00"),
                    me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSourceType.NONE
                ),
                battery = it.battery.map { battery ->
                    battery.copy(
                        status = BatteryStatus.DISCONNECTED
                    )
                }.toSet(),
                connectedDevices = emptyList(),
                aacpPacketCount = 0L,
                aacpPackets = emptyList(),
                headTrackingState = BuddyState.INACTIVE,
                hrmState = BuddyState.INACTIVE,
                currentHeartRate = null
            )
        }
    }

    fun setCustomEq(customEq: CustomEq): Boolean {
        device.updateState {
            it.copy(
                customEq = customEq
            )
        }

        val payload = customEq.toAACPPayload()

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.CUSTOM_EQ,
            payload = payload
        )

        return sendPacket(packet)
    }

    fun requestMicrophoneStream(): Boolean {
        val payload = byteArrayOf(
            0x00, 0x00,
            0x09, 0x00, // length
            0x00, 0x01,
            0x82.toByte(), 0x00,
            0x00, 0x00,
            0x04, 0x96.toByte(),
            0x00
        )

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.MICROPHONE_STREAM,
            payload = payload
        )

        return sendPacket(packet)
    }

    fun endMicrophoneStream(): Boolean {
        val payload = byteArrayOf(
            0x00, 0x00,
            0x02, 0x00, // length
            0x03, 0x01
        )

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.MICROPHONE_STREAM,
            payload = payload
        )

        return sendPacket(packet)
    }

    fun parseCapabilitiesResponse(packet: ByteArray): Set<CapabilityEntry> {
        require(packet.size >= 7) { "Packet too short" }
        require(packet[4] == MessageOpcode.CAPABILITIES.value) {
            "Not a capabilities packet"
        }

        var offset = 6
        val capabilityCount = packet[offset++].toInt() and 0xFF
        Log.i(
            TAG,
            "Raw CAPABILITIES packet (${packet.size}B, count=$capabilityCount): ${packet.joinToString(" ") { "%02X".format(it) }}"
        )

        val capabilities = mutableSetOf<CapabilityEntry>()

        for (i in 0 until capabilityCount) {
            if (offset >= packet.size) {
                Log.w(TAG, "Capabilities packet ended early at index $i/$capabilityCount")
                break
            }

            val capabilityId = packet[offset++]
            val capability = Capability.fromByte(capabilityId)
            if (capability == null) {
                Log.w(
                    TAG,
                    "Unknown capability 0x%02X at offset ${offset - 1}; stopping parse with ${capabilities.size} capabilities".format(
                        capabilityId.toInt() and 0xFF
                    )
                )
                break
            }

            if (offset + capability.valueSize > packet.size) {
                Log.w(TAG, "Truncated capability value for ${capability.name}")
                break
            }

            capabilities += CapabilityEntry(
                capability,
                packet.copyOfRange(offset, offset + capability.valueSize)
            )

            offset += capability.valueSize
        }

        for (capability in capabilities) {
            Log.d(
                TAG,
                "Capability: ${capability.capability.name} - ${capability.value.joinToString(" ")}"
            )
        }

        return capabilities
    }

    private fun handleSensorData(data: SensorDataWX) {
        if (data.hasCommand()) {
            when (data.command.service) {
                SensorServiceType.ACTIVITY,
                SensorServiceType.CMA,
                SensorServiceType.DEVMOTION6 -> {
                    val payload = data.command.payload.toByteArray()
                    if (!HeadTracking.updateFromPayload(payload)) {
                        Log.d(TAG, "Ignoring invalid motion report: ${payload.toHexString()}")
                        return
                    }

                    if (device.state.value.headTrackingState != BuddyState.ACTIVE) {
                        device.updateState {
                            it.copy(headTrackingState = BuddyState.ACTIVE)
                        }
                    }
                }

                SensorServiceType.HEARTRATE,
                SensorServiceType.HEARTRATEv2 -> {
                    val payload = data.command.payload.toByteArray()
                    val timestamp = Clock.System.now()
                    if (payload.size == 18) {
                        if (payload[17].toInt() != 0) {
                            Log.i(
                                TAG,
                                "Skipping payload: ${payload.toHexString()}"
                            )
                            return
                        }

                        val heartRate = payload[1].toInt() and 0xFF

                        if (device.state.value.hrmState != BuddyState.ACTIVE) {
                            device.updateState {
                                it.copy(
                                    hrmState = BuddyState.ACTIVE
                                )
                            }
                        }

                        Log.i(
                            TAG,
                            "hr: $heartRate bpm"
                        )

                        val heartRateSample = HeartRateSample(
                            bpm = heartRate,
                            timestamp = timestamp
                        )

                        device.updateState {
                            it.copy(
                                currentHeartRate = heartRateSample
                            )
                        }

                    } else {
                        Log.w(
                            TAG,
                            "Unexpected payload size for HEARTRATEv2: ${payload.size}, payload: ${payload.toHexString()}"
                        )
                    }
                }

                else -> {
                    val payload = data.command.payload.toByteArray()
                    Log.d(
                        TAG,
                        "Unhandled sensor command service: ${data.command.service}, payload: ${payload.toHexString()}"
                    )
                }
            }
        }
    }
}
