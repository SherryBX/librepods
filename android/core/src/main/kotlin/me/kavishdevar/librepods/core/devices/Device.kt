package me.kavishdevar.librepods.core.devices

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Context.RECEIVER_EXPORTED
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.ParcelUuid
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.createBluetoothSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds

internal object DeviceAudioRoutingState {
    private val desiredByMac = ConcurrentHashMap<MacAddress, AtomicBoolean>()

    fun setDesired(mac: MacAddress, desired: Boolean) {
        desiredByMac.computeIfAbsent(mac) { AtomicBoolean(desired) }.set(desired)
    }

    fun isDesired(mac: MacAddress): Boolean =
        desiredByMac[mac]?.get() ?: true
}

sealed interface Device<S: DeviceState, T: DeviceSettings, M: DeviceMetadata> {
    private val TAG: String
        get() = "LibrePodsDevice<${macAddress.toRedactedString()}>"

    // todo: somehow remove context from here. maybe get Profile from service?
    val context: Context

    val macAddress: MacAddress

    val bluetoothAdapter: BluetoothAdapter
    val bluetoothDevice: BluetoothDevice

    val connectionState: StateFlow<ConnectionState>

    val state: StateFlow<S>
    val settings: StateFlow<T>
    val metadata: StateFlow<M>

    val connectionNumber: StateFlow<Int>

    fun connect(): Boolean

    fun disconnect(disconnectBluetooth: Boolean = true)

    fun createSocket(uuid: ParcelUuid, psm: Int) = createBluetoothSocket(
        adapter = bluetoothAdapter,
        device = bluetoothDevice,
        uuid = uuid,
        psm = psm
    )

    /**
     * Atomically enables A2DP + HFP policy (100), connects both profiles in-order inside a single
     * proxy callback per profile, and promotes the device as Android's active A2DP sink.
     * Guarded by [DeviceAudioRoutingState] so a stale yield/release callback can never overwrite it.
     */
    fun acquireAudioProfiles(
        deferHeadsetMs: Long = 0L,
        onA2dpAlreadyConnected: (() -> Unit)? = null
    ) {
        DeviceAudioRoutingState.setDesired(macAddress, true)
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return

        adapter.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile != BluetoothProfile.A2DP) return
                try {
                    if (!DeviceAudioRoutingState.isDesired(macAddress)) {
                        Log.d(TAG, "Skipping A2DP acquire: superseded by release")
                        return
                    }
                    try {
                        val policyMethod = proxy.javaClass.getMethod(
                            "setConnectionPolicy",
                            BluetoothDevice::class.java,
                            Int::class.javaPrimitiveType!!
                        )
                        val policyOk = policyMethod.invoke(proxy, bluetoothDevice, 100) as? Boolean ?: false
                        Log.i(TAG, "A2DP.setConnectionPolicy(100) -> $policyOk")
                    } catch (e: Exception) {
                        Log.d(TAG, "A2DP.setConnectionPolicy(100) skipped: ${e.message}")
                    }
                    val state = proxy.getConnectionState(bluetoothDevice)
                    if (state == BluetoothProfile.STATE_CONNECTED) {
                        try {
                            val activeMethod = proxy.javaClass.getMethod("setActiveDevice", BluetoothDevice::class.java)
                            val activeOk = activeMethod.invoke(proxy, bluetoothDevice) as? Boolean ?: false
                            Log.i(TAG, "A2DP.setActiveDevice(alreadyConnected) -> $activeOk")
                        } catch (_: Exception) {}
                        onA2dpAlreadyConnected?.invoke()
                    } else if (state != BluetoothProfile.STATE_CONNECTING) {
                        val connectMethod = proxy.javaClass.getMethod("connect", BluetoothDevice::class.java)
                        val result = connectMethod.invoke(proxy, bluetoothDevice)
                        Log.i(TAG, "A2DP.connect() -> $result")
                    } else {
                        Log.d(TAG, "A2DP already STATE_CONNECTING")
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "acquireAudioProfiles(A2DP) failed: ${e.message}")
                } finally {
                    adapter.closeProfileProxy(BluetoothProfile.A2DP, proxy)
                }
            }

            override fun onServiceDisconnected(profile: Int) {}
        }, BluetoothProfile.A2DP)

        val connectHeadset = {
            if (DeviceAudioRoutingState.isDesired(macAddress)) {
                adapter.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                        if (profile != BluetoothProfile.HEADSET) return
                        try {
                            if (!DeviceAudioRoutingState.isDesired(macAddress)) {
                                Log.d(TAG, "Skipping HEADSET acquire: superseded by release")
                                return
                            }
                            try {
                                val policyMethod = proxy.javaClass.getMethod(
                                    "setConnectionPolicy",
                                    BluetoothDevice::class.java,
                                    Int::class.javaPrimitiveType!!
                                )
                                val policyOk = policyMethod.invoke(proxy, bluetoothDevice, 100) as? Boolean ?: false
                                Log.i(TAG, "HEADSET.setConnectionPolicy(100) -> $policyOk")
                            } catch (_: Exception) {}
                            val state = proxy.getConnectionState(bluetoothDevice)
                            if (state == BluetoothProfile.STATE_DISCONNECTED) {
                                val connectMethod = proxy.javaClass.getMethod("connect", BluetoothDevice::class.java)
                                val result = connectMethod.invoke(proxy, bluetoothDevice)
                                Log.i(TAG, "HEADSET.connect() -> $result")
                            }
                        } catch (e: Exception) {
                            val cause = (e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e
                            if (cause !is SecurityException) {
                                Log.w(TAG, "acquireAudioProfiles(HEADSET) failed: ${cause.message}")
                            }
                        } finally {
                            adapter.closeProfileProxy(BluetoothProfile.HEADSET, proxy)
                        }
                    }

                    override fun onServiceDisconnected(profile: Int) {}
                }, BluetoothProfile.HEADSET)
            }
        }

        if (deferHeadsetMs > 0L) {
            // Defer HFP enable/connect on media handoffs so A2DP connect_int doesn't stall ~1s
            // behind connectHfpNative inside Fluoride.
            CoroutineScope(Dispatchers.IO).launch {
                delay(deferHeadsetMs.milliseconds)
                connectHeadset()
            }
        } else {
            connectHeadset()
        }
    }

    /**
     * Atomically forbids A2DP + HFP auto-reconnect (policy=0) and disconnects both profiles inside
     * a single proxy callback per profile, guarded so it cannot run if superseded by a new takeover.
     */
    fun releaseAudioProfiles() {
        DeviceAudioRoutingState.setDesired(macAddress, false)
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return

        adapter.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile != BluetoothProfile.A2DP) return
                try {
                    if (DeviceAudioRoutingState.isDesired(macAddress)) {
                        Log.d(TAG, "Skipping A2DP release: superseded by acquire")
                        return
                    }
                    try {
                        val policyMethod = proxy.javaClass.getMethod(
                            "setConnectionPolicy",
                            BluetoothDevice::class.java,
                            Int::class.javaPrimitiveType!!
                        )
                        val ok = policyMethod.invoke(proxy, bluetoothDevice, 0) as? Boolean ?: false
                        Log.i(TAG, "A2DP.setConnectionPolicy(0) -> $ok")
                    } catch (_: Exception) {}
                    val disconnectMethod = proxy.javaClass.getMethod("disconnect", BluetoothDevice::class.java)
                    val result = disconnectMethod.invoke(proxy, bluetoothDevice)
                    Log.i(TAG, "A2DP.disconnect() -> $result")
                } catch (e: Exception) {
                    Log.w(TAG, "releaseAudioProfiles(A2DP) failed: ${e.message}")
                } finally {
                    adapter.closeProfileProxy(BluetoothProfile.A2DP, proxy)
                }
            }

            override fun onServiceDisconnected(profile: Int) {}
        }, BluetoothProfile.A2DP)

        adapter.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile != BluetoothProfile.HEADSET) return
                try {
                    if (DeviceAudioRoutingState.isDesired(macAddress)) {
                        Log.d(TAG, "Skipping HEADSET release: superseded by acquire")
                        return
                    }
                    try {
                        val policyMethod = proxy.javaClass.getMethod(
                            "setConnectionPolicy",
                            BluetoothDevice::class.java,
                            Int::class.javaPrimitiveType!!
                        )
                        val ok = policyMethod.invoke(proxy, bluetoothDevice, 0) as? Boolean ?: false
                        Log.i(TAG, "HEADSET.setConnectionPolicy(0) -> $ok")
                    } catch (_: Exception) {}
                    val disconnectMethod = proxy.javaClass.getMethod("disconnect", BluetoothDevice::class.java)
                    val result = disconnectMethod.invoke(proxy, bluetoothDevice)
                    Log.i(TAG, "HEADSET.disconnect() -> $result")
                } catch (e: Exception) {
                    Log.w(TAG, "releaseAudioProfiles(HEADSET) failed: ${e.message}")
                } finally {
                    adapter.closeProfileProxy(BluetoothProfile.HEADSET, proxy)
                }
            }

            override fun onServiceDisconnected(profile: Int) {}
        }, BluetoothProfile.HEADSET)
    }

    fun activateA2dpDevice() {
        if (!DeviceAudioRoutingState.isDesired(macAddress)) return
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        adapter.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile != BluetoothProfile.A2DP) return
                try {
                    if (DeviceAudioRoutingState.isDesired(macAddress) &&
                        proxy.getConnectionState(bluetoothDevice) == BluetoothProfile.STATE_CONNECTED
                    ) {
                        val activeMethod = proxy.javaClass.getMethod("setActiveDevice", BluetoothDevice::class.java)
                        val ok = activeMethod.invoke(proxy, bluetoothDevice) as? Boolean ?: false
                        Log.i(TAG, "A2DP.setActiveDevice() -> $ok")
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "A2DP.setActiveDevice() skipped: ${e.message}")
                } finally {
                    adapter.closeProfileProxy(BluetoothProfile.A2DP, proxy)
                }
            }

            override fun onServiceDisconnected(profile: Int) {}
        }, BluetoothProfile.A2DP)
    }

    fun disableAudio() {
        DeviceAudioRoutingState.setDesired(macAddress, false)
        disableA2dp()
        disableHeadset()
    }

    fun disableA2dp() {
        val bluetoothAdapter = context.getSystemService(BluetoothManager::class.java).adapter

        bluetoothAdapter?.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile == BluetoothProfile.A2DP) {
                    try {
                        val method = proxy.javaClass.getMethod("setConnectionPolicy", BluetoothDevice::class.java, Int::class.java)
                        val ok = method.invoke(proxy, bluetoothDevice, 0) as? Boolean ?: false
                        Log.i(TAG, "A2DP.setConnectionPolicy(0) -> $ok")
                    } catch (e: Exception) {
                        val cause = (e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e
                        if (cause is SecurityException) {
                            Log.d(TAG, "A2DP.setConnectionPolicy(0) unavailable (no privilege/hook), falling back to disconnect()")
                        } else {
                            Log.w(TAG, "A2DP.setConnectionPolicy(0) failed: ${cause.message}")
                        }
                    } finally {
                        bluetoothAdapter.closeProfileProxy(BluetoothProfile.A2DP, proxy)
                    }
                }
            }

            override fun onServiceDisconnected(profile: Int) {}
        }, BluetoothProfile.A2DP)
    }

    fun disableHeadset() {
        val bluetoothAdapter = context.getSystemService(BluetoothManager::class.java).adapter

        bluetoothAdapter?.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile == BluetoothProfile.HEADSET) {
                    try {
                        val method = proxy.javaClass.getMethod("setConnectionPolicy", BluetoothDevice::class.java, Int::class.java)
                        val ok = method.invoke(proxy, bluetoothDevice, 0) as? Boolean ?: false
                        Log.i(TAG, "HEADSET.setConnectionPolicy(0) -> $ok")
                    } catch (e: Exception) {
                        val cause = (e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e
                        if (cause is SecurityException) {
                            Log.d(TAG, "HEADSET.setConnectionPolicy(0) unavailable (no privilege/hook)")
                        } else {
                            Log.w(TAG, "HEADSET.setConnectionPolicy(0) failed: ${cause.message}")
                        }
                    } finally {
                        bluetoothAdapter.closeProfileProxy(BluetoothProfile.HEADSET, proxy)
                    }
                }
            }
            override fun onServiceDisconnected(profile: Int) {}
        }, BluetoothProfile.HEADSET)
    }

    fun enableAudio() {
        DeviceAudioRoutingState.setDesired(macAddress, true)
        enableA2dp()
        enableHeadset()
    }

    fun enableA2dp() {
        val bluetoothAdapter = context.getSystemService(BluetoothManager::class.java).adapter

        bluetoothAdapter?.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile == BluetoothProfile.A2DP) {
                    try {
                        val policyMethod = proxy.javaClass.getMethod("setConnectionPolicy", BluetoothDevice::class.java, Int::class.java)
                        val ok = policyMethod.invoke(proxy, bluetoothDevice, 100) as? Boolean ?: false
                        Log.i(TAG, "A2DP.setConnectionPolicy(100) -> $ok")
                    } catch (e: Exception) {
                        val cause = (e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e
                        if (cause is SecurityException) {
                            Log.d(TAG, "A2DP.setConnectionPolicy(100) unavailable (no privilege/hook)")
                        } else {
                            Log.w(TAG, "A2DP.setConnectionPolicy(100) failed: ${cause.message}")
                        }
                    } finally {
                        bluetoothAdapter.closeProfileProxy(BluetoothProfile.A2DP, proxy)
                    }
                }
            }

            override fun onServiceDisconnected(profile: Int) {}
        }, BluetoothProfile.A2DP)
    }

    fun enableHeadset() {
        val bluetoothAdapter = context.getSystemService(BluetoothManager::class.java).adapter

        bluetoothAdapter?.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile == BluetoothProfile.HEADSET) {
                    try {
                        val policyMethod = proxy.javaClass.getMethod(
                            "setConnectionPolicy",
                            BluetoothDevice::class.java,
                            Int::class.java
                        )
                        val ok = policyMethod.invoke(proxy, bluetoothDevice, 100) as? Boolean ?: false
                        Log.i(TAG, "HEADSET.setConnectionPolicy(100) -> $ok")
                    } catch (e: Exception) {
                        val cause = (e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e
                        if (cause is SecurityException) {
                            Log.d(TAG, "HEADSET.setConnectionPolicy(100) unavailable (no privilege/hook)")
                        } else {
                            Log.w(TAG, "HEADSET.setConnectionPolicy(100) failed: ${cause.message}")
                        }
                    } finally {
                        bluetoothAdapter.closeProfileProxy(BluetoothProfile.HEADSET, proxy)
                    }
                }
            }

            override fun onServiceDisconnected(profile: Int) {}
        }, BluetoothProfile.HEADSET)
    }

    fun connectAudio() {
        acquireAudioProfiles()
    }

    fun connectA2dp() {
        val bluetoothAdapter = context.getSystemService(BluetoothManager::class.java).adapter

        bluetoothAdapter?.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile == BluetoothProfile.A2DP) {
                    try {
                        // Ensure policy is ALLOWED before calling connect() in the same proxy callback
                        try {
                            val policyMethod = proxy.javaClass.getMethod("setConnectionPolicy", BluetoothDevice::class.java, Int::class.java)
                            val policyOk = policyMethod.invoke(proxy, bluetoothDevice, 100) as? Boolean ?: false
                            Log.i(TAG, "A2DP.setConnectionPolicy(100) -> $policyOk")
                        } catch (_: Exception) {}
                        val connectMethod = proxy.javaClass.getMethod("connect", BluetoothDevice::class.java)
                        val result = connectMethod.invoke(proxy, bluetoothDevice)
                        Log.i(TAG, "A2DP.connect() -> $result")
                    } catch (e: Exception) {
                        Log.w(TAG, "A2DP.connect() failed: ${e.message}")
                    } finally {
                        bluetoothAdapter.closeProfileProxy(BluetoothProfile.A2DP, proxy)
                    }
                }
            }

            override fun onServiceDisconnected(profile: Int) {}
        }, BluetoothProfile.A2DP)
    }

    fun connectHeadset() {
        val bluetoothAdapter = context.getSystemService(BluetoothManager::class.java).adapter

        bluetoothAdapter?.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile == BluetoothProfile.HEADSET) {
                    try {
                        try {
                            val policyMethod = proxy.javaClass.getMethod("setConnectionPolicy", BluetoothDevice::class.java, Int::class.java)
                            val policyOk = policyMethod.invoke(proxy, bluetoothDevice, 100) as? Boolean ?: false
                            Log.i(TAG, "HEADSET.setConnectionPolicy(100) -> $policyOk")
                        } catch (_: Exception) {}
                        val connectMethod = proxy.javaClass.getMethod("connect", BluetoothDevice::class.java)
                        val result = connectMethod.invoke(proxy, bluetoothDevice)
                        Log.i(TAG, "HEADSET.connect() -> $result")
                    } catch (e: Exception) {
                        val cause = (e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e
                        if (cause is SecurityException) {
                            Log.d(TAG, "HEADSET.connect() unavailable (no MODIFY_PHONE_STATE/hook)")
                        } else {
                            Log.w(TAG, "HEADSET.connect() failed: ${cause.message}")
                        }
                    } finally {
                        bluetoothAdapter.closeProfileProxy(BluetoothProfile.HEADSET, proxy)
                    }
                }
            }

            override fun onServiceDisconnected(profile: Int) {}
        }, BluetoothProfile.HEADSET)
    }

    fun disconnectAudio() {
        releaseAudioProfiles()
    }

    fun disconnectA2dp() {
        val bluetoothAdapter = context.getSystemService(BluetoothManager::class.java).adapter

        bluetoothAdapter?.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile == BluetoothProfile.A2DP) {
                    try {
                        val disconnectMethod = proxy.javaClass.getMethod("disconnect", BluetoothDevice::class.java)
                        val result = disconnectMethod.invoke(proxy, bluetoothDevice)
                        Log.i(TAG, "A2DP.disconnect() -> $result")
                    } catch (e: Exception) {
                        Log.w(TAG, "A2DP.disconnect() failed: ${e.message}")
                    } finally {
                        bluetoothAdapter.closeProfileProxy(BluetoothProfile.A2DP, proxy)
                    }
                }
            }

            override fun onServiceDisconnected(profile: Int) {}
        }, BluetoothProfile.A2DP)
    }

    fun disconnectHeadset() {
        val bluetoothAdapter = context.getSystemService(BluetoothManager::class.java).adapter

        bluetoothAdapter?.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile == BluetoothProfile.HEADSET) {
                    try {
                        val disconnectMethod = proxy.javaClass.getMethod("disconnect", BluetoothDevice::class.java)
                        val result = disconnectMethod.invoke(proxy, bluetoothDevice)
                        Log.i(TAG, "HEADSET.disconnect() -> $result")
                    } catch (e: Exception) {
                        Log.w(TAG, "HEADSET.disconnect() failed: ${e.message}")
                    } finally {
                        bluetoothAdapter.closeProfileProxy(BluetoothProfile.HEADSET, proxy)
                    }
                }
            }

            override fun onServiceDisconnected(profile: Int) {}
        }, BluetoothProfile.HEADSET)
    }

    fun waitForA2dpConnection(
        context: Context,
        timeoutMs: Long = 4000L,
        onConnected: () -> Unit
    ): BroadcastReceiver {
        val completed = java.util.concurrent.atomic.AtomicBoolean(false)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val state = intent.getIntExtra(
                    BluetoothProfile.EXTRA_STATE,
                    BluetoothProfile.STATE_DISCONNECTED
                )
                val previousState = intent.getIntExtra(
                    BluetoothProfile.EXTRA_PREVIOUS_STATE,
                    BluetoothProfile.STATE_DISCONNECTED
                )
                val device = intent.getParcelableExtra(
                    BluetoothDevice.EXTRA_DEVICE,
                    BluetoothDevice::class.java
                )

                if (
                    state == BluetoothProfile.STATE_CONNECTED &&
                    previousState != BluetoothProfile.STATE_CONNECTED &&
                    device?.address == macAddress.value &&
                    completed.compareAndSet(false, true)
                ) {
                    try {
                        context.unregisterReceiver(this)
                    } catch (_: IllegalArgumentException) {}
                    onConnected()
                }
            }
        }

        context.registerReceiver(
            receiver,
            IntentFilter(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED),
            RECEIVER_EXPORTED
        )

        CoroutineScope(Dispatchers.IO).launch {
            delay(timeoutMs)
            if (completed.compareAndSet(false, true)) {
                try {
                    context.unregisterReceiver(receiver)
                } catch (_: IllegalArgumentException) {}
            }
        }

        return receiver
    }

    fun reconnectA2dp() {
        bluetoothAdapter.getProfileProxy(
            context,
            object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(
                    profile: Int,
                    proxy: BluetoothProfile
                ) {
                    if (profile != BluetoothProfile.A2DP) return

                    val a2dp = proxy as BluetoothA2dp

                    try {
                        val connectMethod = proxy.javaClass.getMethod("connect", BluetoothDevice::class.java)
                        val disconnectMethod = proxy.javaClass.getMethod("disconnect", BluetoothDevice::class.java)

                        disconnectMethod.invoke(proxy, bluetoothDevice)

                        CoroutineScope(Dispatchers.IO).launch {
                            try {
                                delay(500.milliseconds)
                                connectMethod.invoke(proxy, bluetoothDevice)
                            } catch (e: Exception) {
                                Log.e(TAG, "Failed to reconnect A2DP", e)
                            } finally {
                                bluetoothAdapter.closeProfileProxy(
                                    BluetoothProfile.A2DP,
                                    a2dp
                                )
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to reconnect A2DP", e)
                        bluetoothAdapter.closeProfileProxy(
                            BluetoothProfile.A2DP,
                            a2dp
                        )
                    }
                }

                override fun onServiceDisconnected(profile: Int) {
                }
            },
            BluetoothProfile.A2DP
        )
    }
}

interface DeviceState
interface DeviceSettings
interface DeviceMetadata {
    val name: String
    val iconName: String
}
