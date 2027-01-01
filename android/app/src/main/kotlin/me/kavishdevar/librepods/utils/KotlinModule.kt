package me.kavishdevar.librepods.utils

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.content.AttributionSource
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.widget.ImageView
import androidx.core.net.toUri
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "LibrePodsHook"
private const val LIBREPODS_PACKAGE = "me.kavishdevar.librepods"
const val ACTION_DISPATCH_MEDIA_KEY = "me.kavishdevar.librepods.DISPATCH_MEDIA_KEY"
const val EXTRA_MEDIA_KEY_CODE = "keyCode"
private val ALLOWED_MEDIA_KEY_CODES = setOf(
    KeyEvent.KEYCODE_MEDIA_PLAY,
    KeyEvent.KEYCODE_MEDIA_PAUSE,
    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
    KeyEvent.KEYCODE_MEDIA_NEXT,
    KeyEvent.KEYCODE_MEDIA_PREVIOUS
)

@SuppressLint("DiscouragedApi", "PrivateApi")
class KotlinModule: XposedModule() {
    private val mediaKeyBridgeRegistered = AtomicBoolean(false)
    override fun onModuleLoaded(param: ModuleLoadedParam) {
        log(Log.INFO, TAG, "module initialized at :: ${param.processName}")
        log(Log.INFO, TAG, "framework: $frameworkName($frameworkVersionCode) API $apiVersion")
    }

    @SuppressLint("UnsafeDynamicallyLoadedCode")
    override fun onPackageLoaded(param: PackageLoadedParam) {
        log(Log.INFO, TAG, "onPackageLoaded :: ${param.packageName}")

        if (param.packageName == "com.google.android.bluetooth" || param.packageName == "com.android.bluetooth") {
            log(Log.INFO, TAG, "Bluetooth app detected, hooking l2c_fcr_chk_chan_modes")
            try {
                if (param.isFirstPackage) {
                    val abi = android.os.Build.SUPPORTED_ABIS.first()
                    val soName = "libfluoride_hooks.so"

                    val candidates = buildList {
                        add("${moduleApplicationInfo.sourceDir}!/lib/$abi/$soName")

                        moduleApplicationInfo.splitSourceDirs?.forEach { split ->
                            add("$split!/lib/$abi/$soName")
                        }
                    }

                    var loaded = false

                    for (path in candidates) {
                        try {
                            log(Log.INFO, TAG, "Trying to load native lib from $path")
                            System.load(path)
                            log(Log.INFO, TAG, "Loaded native lib from $path")
                            loaded = true
                            break
                        } catch (e: Throwable) {
                            log(Log.WARN, TAG, "Failed to load from $path: ${e.message}")
                        }
                    }

                    if (!loaded) {
                        log(Log.ERROR, TAG, "Could not load $soName from base or splits")
                        return
                    }

                    val remotePrefValue = getRemotePreferences("me.kavishdevar.librepods").getBoolean("vendor_id_hook", false)
                    log(Log.INFO, TAG, "sdp hook enabled (remote pref): $remotePrefValue")
                    NativeBridge.setSdpHook(remotePrefValue)
                    log(Log.INFO, TAG, "Native library loaded successfully")

                    hookHeadsetXapl(param)
                    hookBluetoothPolicyForLibrePods(param)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        hookMediaKeyBridge(param)
                    }
                }
            } catch (e: Exception) {
                log(Log.ERROR, TAG, "Failed to load native library: ${e.message}")
            }
        }

        if (param.packageName == "com.google.android.settings") {
            hookSettingsController(param, "com.google.android.settings.bluetooth.AdvancedBluetoothDetailsHeaderController")
        }

        if (param.packageName == "com.android.settings") {
            hookSettingsController(param, "com.android.settings.bluetooth.AdvancedBluetoothDetailsHeaderController")
        }
    }

    private fun hookSettingsController(param: PackageLoadedParam, className: String) {
        log(Log.INFO, TAG, "Settings app detected, hooking Bluetooth icon handling")
        try {
            val headerControllerClass = Class.forName(className, false, param.defaultClassLoader)
            val updateIconMethod = headerControllerClass.getDeclaredMethod(
                "updateIcon",
                ImageView::class.java,
                String::class.java
            )

            hook(updateIconMethod).intercept { chain ->
                try {
                    log(Log.INFO, TAG, "Bluetooth icon hook called with args: ${chain.args.joinToString(", ")}")
                    val imageView = chain.args[0] as? ImageView
                    val iconUri = chain.args[1] as? String

                    if (imageView == null || iconUri == null) {
                        return@intercept chain.proceed()
                    }

                    val uri = iconUri.toUri()
                    if (!uri.toString().startsWith("android.resource://me.kavishdevar.librepods")) {
                        return@intercept chain.proceed()
                    }

                    log(Log.INFO, TAG, "Handling AirPods icon URI: $uri")

                    Handler(Looper.getMainLooper()).post {
                        try {
                            val context = imageView.context
                            val packageName = uri.authority ?: return@post
                            val packageContext = context.createPackageContext(
                                packageName,
                                Context.CONTEXT_IGNORE_SECURITY
                            )

                            val resPath = uri.pathSegments
                            if (resPath.size >= 2 && resPath[0] == "drawable") {
                                val resourceName = resPath[1]
                                val resourceId = packageContext.resources.getIdentifier(
                                    resourceName, "drawable", packageName
                                )

                                if (resourceId != 0) {
                                    val drawable = packageContext.resources.getDrawable(
                                        resourceId, packageContext.theme
                                    )
                                    imageView.setImageDrawable(drawable)
                                    imageView.alpha = 1.0f
                                    log(Log.INFO, TAG, "Successfully loaded icon from resource: $resourceName")
                                } else {
                                    log(Log.ERROR, TAG, "Resource not found: $resourceName")
                                }
                            }
                        } catch (e: Exception) {
                            log(Log.ERROR, TAG, "Error loading resource from URI $uri: ${e.message}")
                        }
                    }
                    null
                } catch (e: Exception) {
                    log(Log.ERROR, TAG, "Error in Bluetooth icon hook: ${e.message}")
                    chain.proceed()
                }
            }

            log(Log.INFO, TAG, "Successfully hooked updateIcon method in Bluetooth settings")
        } catch (e: ClassNotFoundException) {
            log(Log.INFO, TAG, "Settings icon controller not present in ${param.packageName}: $className")
        } catch (e: NoSuchMethodException) {
            log(Log.INFO, TAG, "Settings updateIcon signature changed in ${param.packageName}: ${e.message}")
        } catch (e: Exception) {
            log(Log.ERROR, TAG, "Failed to hook Bluetooth icon handler: ${e.message}")
        }
    }

    // Android 17 audio hardening: MediaSessionService only grants While-In-Use FGS start privileges
    // to the target media player when the key dispatcher itself holds WIU privileges (like UID 1002
    // com.android.bluetooth for AVRCP). Dispatching media keys from UID 1002 prevents audioserver
    // from silently muting resumed players via opControlAudio.
    private fun hookMediaKeyBridge(param: PackageLoadedParam) {
        try {
            val adapterAppClass = Class.forName(
                "com.android.bluetooth.btservice.AdapterApp",
                false,
                param.defaultClassLoader
            )
            hook(adapterAppClass.getDeclaredMethod("onCreate")).intercept { chain ->
                val result = chain.proceed()
                val app = chain.thisObject as? Application ?: return@intercept result
                if (mediaKeyBridgeRegistered.compareAndSet(false, true)) {
                    app.registerReceiver(
                        object : BroadcastReceiver() {
                            override fun onReceive(context: Context, intent: Intent) {
                                if (sentFromPackage != LIBREPODS_PACKAGE) {
                                    log(Log.WARN, TAG, "MediaKeyBridge rejected sender=$sentFromPackage")
                                    return
                                }
                                val keyCode = intent.getIntExtra(EXTRA_MEDIA_KEY_CODE, -1)
                                if (keyCode !in ALLOWED_MEDIA_KEY_CODES) {
                                    log(Log.WARN, TAG, "MediaKeyBridge rejected keyCode=$keyCode")
                                    return
                                }
                                val am = context.getSystemService(AudioManager::class.java) ?: return
                                am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
                                am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
                                resultCode = Activity.RESULT_OK
                            }
                        },
                        IntentFilter(ACTION_DISPATCH_MEDIA_KEY),
                        Context.RECEIVER_EXPORTED
                    )
                    log(Log.INFO, TAG, "Registered Android 17 UID-1002 MediaKeyBridge in ${param.packageName}")
                }
                result
            }
        } catch (e: Throwable) {
            log(Log.WARN, TAG, "Failed to hook AdapterApp.onCreate for MediaKeyBridge: ${e.message}")
        }
    }

    // AirPods 9A/9B firmware (e.g. 9442752 / 9503472) sends AT+IPHONEACCEV without a trailing CR
    // when AG replies "+XAPL=iPhone,2", causing AOSP bta_ag_at to hang and RFCOMM to drop every ~10-20s.
    // Advertising feature mask 0 disables HFP battery reporting while AACP/BLE still provides battery.
    private fun hookHeadsetXapl(param: PackageLoadedParam) {
        try {
            val nativeInterfaceClass = Class.forName(
                "com.android.bluetooth.hfp.HeadsetNativeInterface",
                false,
                param.defaultClassLoader
            )
            val atResponseMethod = nativeInterfaceClass.getDeclaredMethod(
                "atResponseString",
                BluetoothDevice::class.java,
                String::class.java
            )
            hook(atResponseMethod).intercept { chain ->
                val response = chain.args.getOrNull(1) as? String
                if (response != null && response.startsWith("+XAPL=iPhone,") && response != "+XAPL=iPhone,0") {
                    log(Log.INFO, TAG, "Rewriting HFP $response -> +XAPL=iPhone,0")
                    return@intercept chain.proceed(arrayOf(chain.args[0], "+XAPL=iPhone,0"))
                }
                chain.proceed()
            }
            log(Log.INFO, TAG, "Hooked HeadsetNativeInterface.atResponseString for +XAPL workaround")
        } catch (e: Throwable) {
            log(Log.WARN, TAG, "Failed to hook HeadsetNativeInterface.atResponseString: ${e.message}")
        }
    }

    private fun resolveContext(serviceObj: Any): Context? {
        if (serviceObj is Context) return serviceObj
        return try {
            serviceObj.javaClass.getMethod("getAdapterService").invoke(serviceObj) as? Context
        } catch (_: Throwable) {
            null
        }
    }

    private fun isVerifiedLibrePodsCaller(serviceObj: Any?, attributionSource: Any?): Boolean {
        if (serviceObj == null || attributionSource == null) return false
        val pkg = try {
            (attributionSource as? AttributionSource)?.packageName
                ?: attributionSource.javaClass.getMethod("getPackageName").invoke(attributionSource) as? String
        } catch (_: Throwable) {
            null
        }
        if (pkg != LIBREPODS_PACKAGE) return false
        val ctx = resolveContext(serviceObj) ?: return false
        return try {
            val expectedUid = ctx.packageManager.getPackageUid(LIBREPODS_PACKAGE, 0)
            Binder.getCallingUid() == expectedUid
        } catch (_: Throwable) {
            false
        }
    }

    // Allows LibrePods to call setConnectionPolicy(FORBIDDEN/ALLOWED) on A2DP & HFP and HFP.connect()
    // without requiring /system/priv-app installation, preventing AirPods from force-reopening A2DP/HFP
    // back onto Android while iPhone owns the headphones.
    private fun hookBluetoothPolicyForLibrePods(param: PackageLoadedParam) {
        hookBinderPolicyMethod(
            param,
            "com.android.bluetooth.a2dp.A2dpServiceBinder",
            "setConnectionPolicy",
            arrayOf(BluetoothDevice::class.java, Int::class.javaPrimitiveType!!, AttributionSource::class.java)
        ) { service, args ->
            val device = args[0] as? BluetoothDevice ?: return@hookBinderPolicyMethod false
            val policy = args[1] as? Int ?: return@hookBinderPolicyMethod false
            val m = service.javaClass.getMethod("setConnectionPolicy", BluetoothDevice::class.java, Int::class.javaPrimitiveType!!)
            val ok = m.invoke(service, device, policy) as? Boolean ?: false
            log(Log.INFO, TAG, "LibrePods A2DP.setConnectionPolicy(${device.address.takeLast(5)}, $policy) -> $ok")
            ok
        }

        hookBinderPolicyMethod(
            param,
            "com.android.bluetooth.hfp.HeadsetServiceBinder",
            "setConnectionPolicy",
            arrayOf(BluetoothDevice::class.java, Int::class.javaPrimitiveType!!, AttributionSource::class.java)
        ) { service, args ->
            val device = args[0] as? BluetoothDevice ?: return@hookBinderPolicyMethod false
            val policy = args[1] as? Int ?: return@hookBinderPolicyMethod false
            val m = service.javaClass.getMethod("setConnectionPolicy", BluetoothDevice::class.java, Int::class.javaPrimitiveType!!)
            val ok = m.invoke(service, device, policy) as? Boolean ?: false
            log(Log.INFO, TAG, "LibrePods HFP.setConnectionPolicy(${device.address.takeLast(5)}, $policy) -> $ok")
            ok
        }

        hookBinderPolicyMethod(
            param,
            "com.android.bluetooth.hfp.HeadsetServiceBinder",
            "connect",
            arrayOf(BluetoothDevice::class.java, AttributionSource::class.java)
        ) { service, args ->
            val device = args[0] as? BluetoothDevice ?: return@hookBinderPolicyMethod false
            val m = service.javaClass.getMethod("connect", BluetoothDevice::class.java)
            val ok = m.invoke(service, device) as? Boolean ?: false
            log(Log.INFO, TAG, "LibrePods HFP.connect(${device.address.takeLast(5)}) -> $ok")
            ok
        }
    }

    private fun hookBinderPolicyMethod(
        param: PackageLoadedParam,
        binderClassName: String,
        methodName: String,
        paramTypes: Array<Class<*>>,
        handler: (service: Any, args: List<Any?>) -> Boolean
    ) {
        try {
            val binderClass = Class.forName(binderClassName, false, param.defaultClassLoader)
            val method = binderClass.getDeclaredMethod(methodName, *paramTypes)
            val serviceField = binderClass.getDeclaredField("mService").apply { isAccessible = true }
            val attrIndex = paramTypes.size - 1
            hook(method).intercept { chain ->
                val binder = chain.thisObject
                val service = if (binder != null) serviceField.get(binder) else null
                val attrSource = chain.args.getOrNull(attrIndex)
                if (service != null && isVerifiedLibrePodsCaller(service, attrSource)) {
                    val token = Binder.clearCallingIdentity()
                    return@intercept try {
                        handler(service, chain.args)
                    } catch (e: Throwable) {
                        log(Log.ERROR, TAG, "Policy hook error in $binderClassName.$methodName: ${e.message}")
                        false
                    } finally {
                        Binder.restoreCallingIdentity(token)
                    }
                }
                chain.proceed()
            }
            log(Log.INFO, TAG, "Hooked $binderClassName.$methodName for LibrePods")
        } catch (e: Throwable) {
            log(Log.WARN, TAG, "Failed to hook $binderClassName.$methodName: ${e.message}")
        }
    }
}


object NativeBridge {
    external fun setSdpHook(enabled: Boolean)
}
