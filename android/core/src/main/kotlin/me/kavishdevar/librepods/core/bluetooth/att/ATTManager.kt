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

package me.kavishdevar.librepods.core.bluetooth.att

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.os.ParcelUuid
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.core.devices.Device
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

enum class ATTHandle(val value: Int) {
    TRANSPARENCY(0x18),
    LOUD_SOUND_REDUCTION(0x1B),
    HEARING_AID(0x2A)
}

private const val ATT_PSM = 0x1F

private const val OP_ERROR_RSP: Byte = 0x01
private const val OP_READ_REQ: Byte = 0x0A
private const val OP_READ_RSP: Byte = 0x0B
private const val OP_WRITE_REQ: Byte = 0x12
private const val OP_WRITE_RSP: Byte = 0x13
private const val OP_HANDLE_VALUE_NTF: Byte = 0x1B
private const val OP_HANDLE_VALUE_IND: Byte = 0x1D
private const val OP_HANDLE_VALUE_CFM: Byte = 0x1E

private const val LOCAL_MTU = 512
private const val ERR_INVALID_HANDLE: Byte = 0x01
private const val ERR_REQUEST_NOT_SUPPORTED: Byte = 0x06
private const val ERR_ATTRIBUTE_NOT_FOUND: Byte = 0x0A

private const val RESPONSE_TIMEOUT_MS = 2000L
private const val RELISTEN_DELAY_MS = 300L

/**
 * ATT client & BR/EDR L2CAP PSM 0x1F listener for AirPods firmware 9A348+ / 9503472 (#782).
 *
 * When presenting Apple VendorID (0x004C), AirPods expect to open the BR/EDR ATT channel (PSM 0x1F)
 * from the accessory side:
 * - Keeping a host-opened client socket open causes AirPods to drop the entire BR/EDR ACL ~35 s later.
 * - Opening, reading, and closing without listening causes AirPods to send `ConnReq psm=0x001F`
 *   25-40 s later; when Android rejects with "PSM not supported", AirPods retry twice and drop ACL.
 * - Listening on PSM 0x1F (`listenUsingInsecureL2capOn(0x1F)`), adopting the peer's channel, and
 *   answering symmetric peer ATT PDUs keeps the dual-device ACL link alive indefinitely.
 */
@SuppressLint("MissingPermission")
class ATTManager(
    private val device: Device<*, *, *>
) {
    private val macParts = device.macAddress.value.split(":")
    private val TAG = "ATTManager[${macParts[0]}:${macParts[1]}:${macParts[2]}]"

    private val responseQueues = ConcurrentHashMap<Byte, LinkedBlockingQueue<ByteArray>>()
    private val lock = Any()
    private val bearerOpLock = Any()

    private var session = 0
    private var started = false
    private var bearer: BluetoothSocket? = null
    private var server: BluetoothServerSocket? = null

    fun start() {
        synchronized(lock) {
            tearDown()
            session++
            started = true
            startListening(session)
            Log.i(TAG, "ATT started and listening on PSM 0x1F")
        }
    }

    fun stop() {
        synchronized(lock) {
            if (!started && server == null && bearer == null) return
            session++
            started = false
            tearDown()
            Log.i(TAG, "ATT stopped")
        }
    }

    suspend fun readCharacteristic(handle: ATTHandle): ByteArray? = withContext(Dispatchers.IO) {
        transact(byteArrayOf(OP_READ_REQ, handle.value.toByte(), 0x00), OP_READ_RSP)
            ?.let { if (it.size > 1) it.copyOfRange(1, it.size) else ByteArray(0) }
    }

    suspend fun readCharacteristics(handles: List<ATTHandle>): Map<ATTHandle, ByteArray> =
        withContext(Dispatchers.IO) {
            if (handles.isEmpty()) return@withContext emptyMap()
            withBearer { socket ->
                val results = LinkedHashMap<ATTHandle, ByteArray>()
                for (handle in handles) {
                    val pdu = byteArrayOf(OP_READ_REQ, handle.value.toByte(), 0x00)
                    val rsp = transactOnSocket(socket, pdu, OP_READ_RSP)
                    if (rsp != null && rsp.size > 1) {
                        results[handle] = rsp.copyOfRange(1, rsp.size)
                    }
                }
                results
            } ?: emptyMap()
        }

    suspend fun writeCharacteristic(handle: ATTHandle, data: ByteArray): Boolean = withContext(Dispatchers.IO) {
        transact(byteArrayOf(OP_WRITE_REQ, handle.value.toByte(), 0x00) + data, OP_WRITE_RSP) != null
    }

    private fun transact(pdu: ByteArray, responseOpcode: Byte): ByteArray? = withBearer { socket ->
        transactOnSocket(socket, pdu, responseOpcode)
    }

    private fun transactOnSocket(
        socket: BluetoothSocket,
        pdu: ByteArray,
        responseOpcode: Byte
    ): ByteArray? {
        return try {
            responseQueues.remove(responseOpcode)
            responseQueues.remove(OP_ERROR_RSP)
            send(socket, pdu)
            Log.d(TAG, "sent ${pdu.joinToString(" ") { "%02X".format(it) }}")
            val response = waitForResponse(responseOpcode)
            if (response == null) {
                Log.w(TAG, "no response (0x${"%02X".format(responseOpcode)}) to ${pdu.toHexString()}")
            }
            response
        } catch (e: Exception) {
            Log.e(TAG, "ATT request failed: ${e.message}")
            null
        }
    }

    private fun <T> withBearer(block: (BluetoothSocket) -> T?): T? = synchronized(bearerOpLock) {
        val adopted = synchronized(lock) {
            if (!started) return null
            val existing = bearer
            if (existing != null && existing.isConnected) existing else null
        }
        if (adopted != null) {
            return block(adopted)
        }

        // Closing an app-owned L2CAP socket on PSM 0x1F unregisters the PSM in Fluoride,
        // including any active listener; stop before opening and re-listen 300ms after closing.
        // Release `lock` during blocking connect/wait/sleep so stop() never stalls.
        val currentSession = synchronized(lock) {
            if (!started) return null
            bearer = null
            stopListening()
            session
        }
        val own = try {
            device.createSocket(ParcelUuid.fromString("00000000-0000-0000-0000-000000000000"), ATT_PSM)
                .also { it.connect() }
        } catch (e: Exception) {
            Log.e(TAG, "could not open temporary ATT bearer: ${e.message}")
            synchronized(lock) { startListening(currentSession) }
            return null
        }
        val registered = synchronized(lock) {
            if (!started || session != currentSession) {
                false
            } else {
                bearer = own
                responseQueues.clear()
                true
            }
        }
        if (!registered) {
            close(own)
            return null
        }
        Log.d(TAG, "opened temporary own ATT bearer")
        Thread { runReaderLoop(own) }.apply {
            name = "ATT-OwnReader"
            isDaemon = true
            start()
        }
        try {
            block(own)
        } finally {
            synchronized(lock) {
                if (bearer === own) bearer = null
            }
            close(own)
            Log.d(TAG, "closed temporary own ATT bearer")
            if (synchronized(lock) { started && session == currentSession }) {
                try {
                    Thread.sleep(RELISTEN_DELAY_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                synchronized(lock) { startListening(currentSession) }
            }
        }
    }

    private fun openL2capServerSocket(): BluetoothServerSocket {
        return try {
            HiddenApiBypass.invoke(
                BluetoothAdapter::class.java,
                device.bluetoothAdapter,
                "listenUsingInsecureL2capOn",
                ATT_PSM
            ) as BluetoothServerSocket
        } catch (_: Throwable) {
            val method = BluetoothAdapter::class.java.getMethod(
                "listenUsingInsecureL2capOn",
                Int::class.javaPrimitiveType!!
            )
            method.isAccessible = true
            method.invoke(device.bluetoothAdapter, ATT_PSM) as BluetoothServerSocket
        }
    }

    /** Callers must hold [lock]. */
    private fun startListening(expectedSession: Int) {
        if (!started || this.session != expectedSession || this.server != null) return
        val serverSocket = try {
            openL2capServerSocket()
        } catch (t: Throwable) {
            Log.e(TAG, "cannot listen on ATT PSM 0x1F: $t")
            return
        }
        this.server = serverSocket
        Log.d(TAG, "listening on L2CAP PSM 0x1F")
        Thread { acceptLoop(expectedSession, serverSocket) }.apply {
            name = "ATT-Accept-0x1F"
            isDaemon = true
            start()
        }
    }

    /** Callers must hold [lock]. */
    private fun stopListening() {
        val currentServer = server ?: return
        this.server = null
        try {
            currentServer.close()
        } catch (e: Exception) {
            Log.w(TAG, "error closing ATT server socket: ${e.message}")
        }
    }

    /** Callers must hold [lock]. */
    private fun tearDown() {
        stopListening()
        bearer?.let { close(it) }
        bearer = null
        responseQueues.clear()
    }

    private fun acceptLoop(expectedSession: Int, serverSocket: BluetoothServerSocket) {
        while (true) {
            val peer = try {
                serverSocket.accept()
            } catch (_: Exception) {
                return
            }
            val adopted = synchronized(lock) {
                if (this.session != expectedSession || this.server !== serverSocket) {
                    false
                } else {
                    bearer?.let { if (it !== peer) close(it) }
                    bearer = peer
                    responseQueues.clear()
                    true
                }
            }
            if (!adopted) {
                close(peer)
                return
            }
            Log.i(TAG, "ATT bearer (PSM 0x1F) opened by AirPods (${peer.remoteDevice?.address})")

            runReaderLoop(peer)

            synchronized(lock) {
                if (bearer === peer) bearer = null
            }
            close(peer)
            Log.i(TAG, "ATT bearer from AirPods closed")
        }
    }

    private fun close(socket: BluetoothSocket) {
        try {
            socket.close()
        } catch (e: Exception) {
            Log.w(TAG, "error closing ATT socket: ${e.message}")
        }
    }

    private fun send(socket: BluetoothSocket, pdu: ByteArray) {
        val output = socket.outputStream
        synchronized(output) {
            output.write(pdu)
            output.flush()
        }
    }

    private fun runReaderLoop(socket: BluetoothSocket) {
        val buffer = ByteArray(1024)
        while (true) {
            val len = try {
                socket.inputStream.read(buffer)
            } catch (_: Exception) {
                break
            }
            if (len == -1) break
            if (len == 0) continue
            val data = buffer.copyOfRange(0, len)
            val opcode = data[0]
            Log.d(TAG, "received ${data.joinToString(" ") { "%02X".format(it) }}")

            val reply = respondToPeer(data)
            if (reply != null) {
                try {
                    send(socket, reply)
                    Log.d(TAG, "replied ${reply.joinToString(" ") { "%02X".format(it) }}")
                } catch (e: Exception) {
                    Log.w(TAG, "could not reply to peer ATT request: ${e.message}")
                }
            } else if (opcode != OP_HANDLE_VALUE_NTF) {
                responseQueues.computeIfAbsent(opcode) { LinkedBlockingQueue() }.offer(data)
            }
        }
    }

    private fun respondToPeer(pdu: ByteArray): ByteArray? {
        val opcode = pdu[0]
        fun handleAt(offset: Int): Int =
            if (pdu.size >= offset + 2) {
                (pdu[offset].toInt() and 0xFF) or ((pdu[offset + 1].toInt() and 0xFF) shl 8)
            } else {
                0
            }
        fun error(handle: Int, code: Byte) =
            byteArrayOf(OP_ERROR_RSP, opcode, (handle and 0xFF).toByte(), (handle shr 8).toByte(), code)

        return when (opcode.toInt() and 0xFF) {
            0x02 -> byteArrayOf(0x03, (LOCAL_MTU and 0xFF).toByte(), (LOCAL_MTU shr 8).toByte())
            0x04, 0x06, 0x08, 0x10 -> error(handleAt(1), ERR_ATTRIBUTE_NOT_FOUND)
            0x0A, 0x0C, 0x12, 0x16 -> error(handleAt(1), ERR_INVALID_HANDLE)
            0x0E, 0x18, 0x20 -> error(0, ERR_REQUEST_NOT_SUPPORTED)
            OP_HANDLE_VALUE_IND.toInt() -> byteArrayOf(OP_HANDLE_VALUE_CFM)
            else -> null
        }
    }

    private fun waitForResponse(opcode: Byte): ByteArray? {
        val deadline = System.currentTimeMillis() + RESPONSE_TIMEOUT_MS
        val queue = responseQueues.computeIfAbsent(opcode) { LinkedBlockingQueue() }
        val errors = responseQueues.computeIfAbsent(OP_ERROR_RSP) { LinkedBlockingQueue() }
        while (System.currentTimeMillis() < deadline) {
            queue.poll(50, TimeUnit.MILLISECONDS)?.let { return it }
            errors.poll()?.let {
                Log.w(TAG, "ATT error response: ${it.joinToString(" ") { "%02X".format(it) }}")
                return null
            }
        }
        return null
    }
}
