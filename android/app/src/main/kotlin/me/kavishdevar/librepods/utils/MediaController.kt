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

@file:OptIn(ExperimentalEncodingApi::class)

package me.kavishdevar.librepods.utils

import android.app.Activity
import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import kotlin.io.encoding.ExperimentalEncodingApi

// TODO: fragile play/pause, don't refactor unless needed. userPlayedMedia and iPaused etc. probably should not be here
object MediaController {
    private var initialVolume: Int? = null
    private lateinit var audioManager: AudioManager
    private var appContext: Context? = null
    private var bluetoothPackageName: String? = null
    var iPausedTheMedia = false
    var userPlayedTheMedia = false
    private lateinit var sharedPreferences: SharedPreferences
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var preferenceChangeListener: SharedPreferences.OnSharedPreferenceChangeListener

    var pausedWhileTakingOver = false
    var pausedForOtherDevice = false

    private var lastSelfActionAt: Long = 0L
    private var lastSelfActionExpectedActive: Boolean? = null
    private const val SELF_ACTION_IGNORE_MS = 700L
    private const val PLAYBACK_START_DEBOUNCE_MS = 15L
    private const val PLAYBACK_STOP_DEBOUNCE_MS = 150L
    private var lastKnownIsMusicActive: Boolean? = null
    private var pendingPlaybackRunnable: Runnable? = null

    private val mediaAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    fun isMediaRoutedTo(mac: MacAddress): Boolean {
        if (!this::audioManager.isInitialized) return false
        return try {
            audioManager.getAudioDevicesForAttributes(mediaAttributes).any { info ->
                info.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP &&
                    (info.address.isBlank() || info.address.equals(mac.value, ignoreCase = true))
            }
        } catch (_: Exception) {
            false
        }
    }
    private val postPauseDrainCheckRunnable = Runnable {
        if (this::audioManager.isInitialized && !audioManager.isMusicActive) {
            if (lastKnownIsMusicActive == true) {
                Log.d("MediaController", "Deep-buffer drain completed; resetting lastKnownIsMusicActive=false")
                lastKnownIsMusicActive = false
                if (!iPausedTheMedia) {
                    onPlaybackStateChanged(false)
                }
            }
        }
    }

    private var relativeVolume: Boolean = false
    private var conversationAwarenessVolume: Int = 2
    private var conversationAwarenessPauseMusic: Boolean = false

    var recentlyLostOwnership: Boolean = false
    private var pendingTakeoverAfterCooldown: Boolean = false
    private val mutedForHandoff = java.util.concurrent.atomic.AtomicBoolean(false)
    private val registered = java.util.concurrent.atomic.AtomicBoolean(false)
    private val handoffMuteGen = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile
    private var lastHandoffUnmutedAtMs: Long = 0L
    private val unmuteHandoffRunnable = Runnable {
        unmuteStreamAfterHandoff()
    }

    fun muteStreamBrieflyForHandoff(maxMs: Long = 3500L) {
        ensureStreamMutedForHandoff(maxMs)
    }

    fun ensureStreamMutedForHandoff(maxMs: Long = 3500L, requireLiveCheck: Boolean = false) {
        if (!this::audioManager.isInitialized) return
        if (mutedForHandoff.get()) {
            if (!requireLiveCheck) {
                handler.removeCallbacks(unmuteHandoffRunnable)
                handler.postDelayed(unmuteHandoffRunnable, maxMs)
            }
            return
        }
        if (requireLiveCheck) {
            val now = SystemClock.uptimeMillis()
            if (now - lastHandoffUnmutedAtMs < 400L) return
            if (!isHandoffInProgress() && !needsAudioRoute()) return
        }
        try {
            // Do not hold a lock across adjustStreamVolume() — HyperOS AudioService can stall
            // 200-400ms during A2DP route transitions, which deadlocks unmute and starves MainLooper.
            val alreadyMuted = audioManager.isStreamMute(AudioManager.STREAM_MUSIC)
            if (alreadyMuted) {
                return
            }
            val gen = handoffMuteGen.incrementAndGet()
            if (!mutedForHandoff.compareAndSet(false, true)) {
                return
            }
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
            Log.d("MediaController", "Muted STREAM_MUSIC for zero-leak handoff (max ${maxMs}ms)")
            if (handoffMuteGen.get() != gen && !mutedForHandoff.get()) {
                // unmuteStreamAfterHandoff() ran while adjustStreamVolume(MUTE) was in flight.
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
                Log.d("MediaController", "Reverted late in-flight handoff mute")
                return
            }
            handler.removeCallbacks(unmuteHandoffRunnable)
            handler.postDelayed(unmuteHandoffRunnable, maxMs)
        } catch (e: Exception) {
            mutedForHandoff.set(false)
            Log.w("MediaController", "Failed to mute STREAM_MUSIC for handoff: ${e.message}")
        }
    }

    fun unmuteStreamAfterHandoff() {
        handoffMuteGen.incrementAndGet()
        handler.removeCallbacks(unmuteHandoffRunnable)
        if (!this::audioManager.isInitialized) {
            mutedForHandoff.set(false)
            return
        }
        if (mutedForHandoff.compareAndSet(true, false)) {
            lastHandoffUnmutedAtMs = SystemClock.uptimeMillis()
            try {
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
                Log.d("MediaController", "Unmuted STREAM_MUSIC after A2DP handoff")
            } catch (e: Exception) {
                Log.w("MediaController", "Failed to unmute STREAM_MUSIC after handoff: ${e.message}")
            }
        }
    }

    fun markPausedForOtherDevice(cooldownMs: Long = 900L) {
        lastPlayWithReplay = false
        pausedWhileTakingOver = false
        pausedForOtherDevice = true
        recentlyLostOwnership = true
        pendingTakeoverAfterCooldown = false
        handler.removeCallbacks(clearPausedForOtherDeviceRunnable)
        handler.postDelayed(clearPausedForOtherDeviceRunnable, cooldownMs)
    }

    fun clearOwnershipCooldown() {
        handler.removeCallbacks(clearPausedForOtherDeviceRunnable)
        pausedForOtherDevice = false
        recentlyLostOwnership = false
        pendingTakeoverAfterCooldown = false
    }

    private val clearPausedForOtherDeviceRunnable = Runnable {
        pausedForOtherDevice = false
        recentlyLostOwnership = false
        Log.d("MediaController", "Cleared pausedForOtherDevice + recentlyLostOwnership after timeout (pendingTakeover=$pendingTakeoverAfterCooldown)")
        if (pendingTakeoverAfterCooldown) {
            pendingTakeoverAfterCooldown = false
            onOwnershipCooldownEnded()
        }
    }

    private var lastPlayWithReplay: Boolean = false
    private var lastPlayTime: Long = 0L

    private var localMac: String? = null

    private var musicPlayed: () -> Unit = {}
    private var onPlaybackStateChanged: (Boolean) -> Unit = {}
    private var needsAudioRoute: () -> Boolean = { false }
    private var isHandoffInProgress: () -> Boolean = { false }

    private fun resolveBluetoothPackageName(context: Context): String? =
        listOf("com.google.android.bluetooth", "com.android.bluetooth").firstOrNull { pkg ->
            try {
                context.packageManager.getPackageInfo(pkg, 0)
                true
            } catch (_: Exception) {
                false
            }
        }

    fun resetLastKnownPlaybackState() {
        lastKnownIsMusicActive = false
        pendingTakeoverAfterCooldown = false
    }

    fun updateLocalMac(localMac: String?) {
        if (!localMac.isNullOrBlank()) {
            this.localMac = localMac
        }
    }

    fun initialize(
        context: Context,
        audioManager: AudioManager,
        sharedPreferences: SharedPreferences,
        localMac: String?,
        musicPlayed: () -> Unit,
        onPlaybackStateChanged: (Boolean) -> Unit = {},
        needsAudioRoute: () -> Boolean = { false },
        isHandoffInProgress: () -> Boolean = { false }
    ) {
        if (appContext == null) {
            appContext = context.applicationContext
            bluetoothPackageName = resolveBluetoothPackageName(context.applicationContext)
        }
        if (!localMac.isNullOrBlank()) {
            this.localMac = localMac
        }
        this.musicPlayed = musicPlayed
        this.onPlaybackStateChanged = onPlaybackStateChanged
        this.needsAudioRoute = needsAudioRoute
        this.isHandoffInProgress = isHandoffInProgress
        this.audioManager = audioManager
        this.sharedPreferences = sharedPreferences
        if (!registered.compareAndSet(false, true)) {
            return
        }
        Log.d("MediaController", "Initializing MediaController")
        relativeVolume = sharedPreferences.getBoolean("relative_conversation_awareness_volume", false)
        conversationAwarenessVolume = sharedPreferences.getInt("conversation_awareness_volume", (audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) / 0.4).toInt())
        conversationAwarenessPauseMusic = sharedPreferences.getBoolean("conversation_awareness_pause_music", false)

        preferenceChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                "relative_conversation_awareness_volume" -> {
                    relativeVolume = sharedPreferences.getBoolean("relative_conversation_awareness_volume", false)
                }
                "conversation_awareness_volume" -> {
                    conversationAwarenessVolume = sharedPreferences.getInt("conversation_awareness_volume", (audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) * 0.4).toInt())
                }
                "conversation_awareness_pause_music" -> {
                    conversationAwarenessPauseMusic = sharedPreferences.getBoolean("conversation_awareness_pause_music", false)
                }
            }
        }

        sharedPreferences.registerOnSharedPreferenceChangeListener(preferenceChangeListener)

        audioManager.registerAudioPlaybackCallback(cb, null)
    }

    fun detach() {
        musicPlayed = {}
        onPlaybackStateChanged = {}
        needsAudioRoute = { false }
        isHandoffInProgress = { false }
        pendingPlaybackRunnable?.let { handler.removeCallbacks(it) }
        pendingPlaybackRunnable = null
        handler.removeCallbacks(postPauseDrainCheckRunnable)
        handler.removeCallbacks(clearPausedForOtherDeviceRunnable)
        handler.removeCallbacks(unmuteHandoffRunnable)
        if (!registered.compareAndSet(true, false)) {
            return
        }
        if (this::sharedPreferences.isInitialized && this::preferenceChangeListener.isInitialized) {
            try {
                sharedPreferences.unregisterOnSharedPreferenceChangeListener(preferenceChangeListener)
            } catch (_: Exception) {}
        }
        if (this::audioManager.isInitialized) {
            try {
                audioManager.unregisterAudioPlaybackCallback(cb)
            } catch (_: Exception) {}
        }
    }

    val cb = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            super.onPlaybackConfigChanged(configs)
            // Synchronous 0ms speaker mute on the very first playback callback frame — including
            // when scrolling through short videos (WeChat Channels / Douyin / Bilibili) before or
            // during an active A2DP takeover handoff!
            if (this@MediaController::audioManager.isInitialized &&
                !mutedForHandoff.get() &&
                !recentlyLostOwnership &&
                audioManager.isMusicActive
            ) {
                if (isHandoffInProgress()) {
                    ensureStreamMutedForHandoff(6500L, requireLiveCheck = true)
                } else if (needsAudioRoute()) {
                    ensureStreamMutedForHandoff(4500L, requireLiveCheck = true)
                }
            }
            val snapshot = configs?.toList()
            pendingPlaybackRunnable?.let { handler.removeCallbacks(it) }
            val task = Runnable {
                processPlaybackConfigChanged(snapshot)
            }
            pendingPlaybackRunnable = task
            val debounceMs = if (this@MediaController::audioManager.isInitialized &&
                audioManager.isMusicActive &&
                lastKnownIsMusicActive != true
            ) {
                PLAYBACK_START_DEBOUNCE_MS
            } else {
                PLAYBACK_STOP_DEBOUNCE_MS
            }
            handler.postDelayed(task, debounceMs)
        }

        private fun processPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>?) {
            val now = SystemClock.uptimeMillis()
            val isActive = audioManager.isMusicActive
            Log.d("MediaController", "Playback config changed, iPausedTheMedia: $iPausedTheMedia, isActive: $isActive, pausedForOtherDevice: $pausedForOtherDevice, lastKnownIsMusicActive: $lastKnownIsMusicActive")

            if (!isActive &&
                lastPlayWithReplay &&
                !pausedForOtherDevice &&
                !recentlyLostOwnership &&
                !pausedWhileTakingOver &&
                now - lastPlayTime < 900L
            ) {
                Log.d("MediaController", "Music paused shortly after play with replay; retrying play once")
                lastPlayWithReplay = false
                sendPlay(force = true)
                lastKnownIsMusicActive = true
                return
            }

            // Direction-aware self-action filter: a PAUSE self-action can never cause isActive=true,
            // and a PLAY self-action can never cause isActive=false.
            if (now - lastSelfActionAt < SELF_ACTION_IGNORE_MS && isActive == lastSelfActionExpectedActive) {
                Log.d("MediaController", "Ignoring expected self-action playback callback (isActive=$isActive, ${now - lastSelfActionAt}ms since last self-action)")
                lastKnownIsMusicActive = isActive
                return
            }

            val hasNewMusicOrMovie = configs?.any { config ->
                val attrs = config.audioAttributes ?: return@any false
                val isMediaUsage = attrs.usage == android.media.AudioAttributes.USAGE_MEDIA ||
                    attrs.usage == android.media.AudioAttributes.USAGE_GAME
                val isMediaContent = attrs.contentType == android.media.AudioAttributes.CONTENT_TYPE_MUSIC ||
                    attrs.contentType == android.media.AudioAttributes.CONTENT_TYPE_MOVIE ||
                    attrs.contentType == android.media.AudioAttributes.CONTENT_TYPE_SPEECH
                val isSonification = attrs.contentType == android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION ||
                    attrs.usage == android.media.AudioAttributes.USAGE_ASSISTANCE_SONIFICATION ||
                    attrs.usage == android.media.AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY ||
                    attrs.usage == android.media.AudioAttributes.USAGE_NOTIFICATION ||
                    attrs.usage == android.media.AudioAttributes.USAGE_NOTIFICATION_RINGTONE ||
                    attrs.usage == android.media.AudioAttributes.USAGE_ALARM
                !isSonification && (isMediaUsage || isMediaContent)
            } ?: false

            // On Android 14-17 without MODIFY_AUDIO_ROUTING, AudioPlaybackConfiguration may omit or
            // anonymize deep-buffer/offload media tracks (usage=UNKNOWN). audioManager.isMusicActive
            // is AudioFlinger's authoritative STREAM_MUSIC active state (false for SoundPool/UI/notifs).
            val mediaActive = isActive
            Log.d("MediaController", "Has new music or movie: $hasNewMusicOrMovie (mediaActive=$mediaActive)")

            if (mediaActive) {
                iPausedTheMedia = false
            }

            if (pausedForOtherDevice) {
                val isPauseDrainTail = iPausedTheMedia &&
                    !hasNewMusicOrMovie &&
                    lastSelfActionExpectedActive == false &&
                    now - lastSelfActionAt < 1200L
                if (isPauseDrainTail) {
                    Log.d("MediaController", "Ignoring deep-buffer drain tail after yield pause (${now - lastSelfActionAt}ms since PAUSE)")
                    lastKnownIsMusicActive = false
                } else if (mediaActive && !recentlyLostOwnership) {
                    Log.d("MediaController", "Detected play while pausedForOtherDevice; attempting to take over")
                    handler.removeCallbacks(clearPausedForOtherDeviceRunnable)
                    pausedForOtherDevice = false
                    userPlayedTheMedia = true
                    if (!pausedWhileTakingOver) {
                        musicPlayed()
                    }
                    lastKnownIsMusicActive = true
                } else {
                    Log.d("MediaController", "Deferring play during pausedForOtherDevice/cooldown (mediaActive=$mediaActive, recentlyLostOwnership=$recentlyLostOwnership)")
                    if (mediaActive && recentlyLostOwnership) {
                        pendingTakeoverAfterCooldown = true
                    }
                    lastKnownIsMusicActive = false
                }
                return
            }

            if (configs != null && !iPausedTheMedia) {
                onPlaybackStateChanged(mediaActive)
                Log.d("MediaController", "User changed media state themselves; will wait for ear detection pause before auto-play")
                handler.postDelayed({
                    userPlayedTheMedia = audioManager.isMusicActive
                    if (audioManager.isMusicActive) {
                        pausedForOtherDevice = false
                    }
                }, 7)
            }

            if (mediaActive && !hasNewMusicOrMovie) {
                handler.removeCallbacks(postPauseDrainCheckRunnable)
                handler.postDelayed(postPauseDrainCheckRunnable, 700L)
            } else if (!mediaActive) {
                handler.removeCallbacks(postPauseDrainCheckRunnable)
            }

            Log.d("MediaController", "pausedWhileTakingOver: $pausedWhileTakingOver")
            if (!pausedWhileTakingOver && mediaActive) {
                if (lastKnownIsMusicActive != true || needsAudioRoute()) {
                    if (!recentlyLostOwnership) {
                        Log.d("MediaController", "Music/movie is active and not pausedWhileTakingOver; requesting takeOver (wasActive=$lastKnownIsMusicActive)")
                        musicPlayed()
                        lastKnownIsMusicActive = true
                    } else {
                        Log.d("MediaController", "Deferring take-over until recent ownership loss cooldown ends")
                        pendingTakeoverAfterCooldown = true
                        lastKnownIsMusicActive = false
                    }
                }
            } else {
                lastKnownIsMusicActive = mediaActive
            }
        }
    }

    fun onOwnershipCooldownEnded() {
        if (!this::audioManager.isInitialized) return
        val recentPause = iPausedTheMedia &&
            lastSelfActionExpectedActive == false &&
            SystemClock.uptimeMillis() - lastSelfActionAt < 1200L
        if (!recentPause &&
            !recentlyLostOwnership &&
            !pausedWhileTakingOver &&
            audioManager.isMusicActive &&
            (lastKnownIsMusicActive != true || needsAudioRoute())
        ) {
            Log.d("MediaController", "Ownership cooldown ended with active playback; requesting takeOver")
            lastKnownIsMusicActive = true
            musicPlayed()
        }
    }

    @Synchronized
    fun getMusicActive(): Boolean {
        return audioManager.isMusicActive
    }

    @Synchronized
    fun sendPlayPause() {
        if (audioManager.isMusicActive) {
            Log.d("MediaController", "Sending pause because music is active")
            sendPause()
        } else {
            Log.d("MediaController", "Sending play because music is not active")
            sendPlay()
        }
    }

    private fun dispatchMediaKeyLocally(keyCode: Int) {
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        lastSelfActionAt = SystemClock.uptimeMillis()
    }

    private fun dispatchMediaKey(keyCode: Int) {
        lastSelfActionAt = SystemClock.uptimeMillis()
        val context = appContext
        val bluetoothPkg = bluetoothPackageName
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
            context == null ||
            bluetoothPkg == null
        ) {
            dispatchMediaKeyLocally(keyCode)
            return
        }
        try {
            context.sendOrderedBroadcast(
                Intent(ACTION_DISPATCH_MEDIA_KEY)
                    .setPackage(bluetoothPkg)
                    .putExtra(EXTRA_MEDIA_KEY_CODE, keyCode),
                null,
                BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle(),
                object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context?, intent: Intent?) {
                        if (resultCode == Activity.RESULT_OK) {
                            lastSelfActionAt = SystemClock.uptimeMillis()
                        } else {
                            Log.d("MediaController", "MediaKeyBridge did not handle keyCode=$keyCode; dispatching locally")
                            dispatchMediaKeyLocally(keyCode)
                        }
                    }
                },
                handler,
                Activity.RESULT_CANCELED,
                null,
                null
            )
        } catch (e: Exception) {
            Log.w("MediaController", "MediaKeyBridge broadcast failed (${e.message}); dispatching locally")
            dispatchMediaKeyLocally(keyCode)
        }
    }

    @Synchronized
    fun sendPreviousTrack() {
        Log.d("MediaController", "Sending previous track")
        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
    }

    @Synchronized
    fun sendNextTrack() {
        Log.d("MediaController", "Sending next track")
        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
    }

    @Synchronized
    fun sendPause(force: Boolean = false) {
        Log.d("MediaController", "Sending pause with iPausedTheMedia: $iPausedTheMedia, userPlayedTheMedia: $userPlayedTheMedia, isMusicActive: ${audioManager.isMusicActive}, force: $force")
        lastPlayWithReplay = false
        if ((audioManager.isMusicActive) && (!userPlayedTheMedia || force)) {
            iPausedTheMedia = if (force) audioManager.isMusicActive else true
            userPlayedTheMedia = false
            lastSelfActionExpectedActive = false
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
        }
    }

    @Synchronized
    fun sendPlay(
        replayWhenPaused: Boolean = false,
        force: Boolean = false,
        onlyIfNotActive: Boolean = false
    ) {
        Log.d("MediaController", "Sending play with iPausedTheMedia: $iPausedTheMedia, replayWhenPaused: $replayWhenPaused, force: $force, onlyIfNotActive: $onlyIfNotActive, isMusicActive: ${audioManager.isMusicActive}")
        if (onlyIfNotActive && audioManager.isMusicActive) {
            iPausedTheMedia = false
            pausedWhileTakingOver = false
            lastKnownIsMusicActive = true
            return
        }
        if (replayWhenPaused) {
            lastPlayWithReplay = true
            lastPlayTime = SystemClock.uptimeMillis()
        }
        if (iPausedTheMedia || force) { // very creative, ik. thanks.
            Log.d("MediaController", "Sending play and setting userPlayedTheMedia to false")
            userPlayedTheMedia = false
            lastSelfActionExpectedActive = true
            lastKnownIsMusicActive = true
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
        }
        if (!audioManager.isMusicActive) {
            Log.d("MediaController", "Setting iPausedTheMedia to false")
            iPausedTheMedia = false
        }
        if (pausedWhileTakingOver) {
            Log.d("MediaController", "Setting pausedWhileTakingOver to false")
            pausedWhileTakingOver = false
        }
    }

//    @Synchronized
//    fun startSpeaking() {
//        Log.d("MediaController", "Starting speaking max vol: ${audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}, current vol: ${audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)}, conversationAwarenessVolume: $conversationAwarenessVolume, relativeVolume: $relativeVolume")
//
//        if (initialVolume == null) {
//            initialVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
//            Log.d("MediaController", "Initial Volume: $initialVolume")
//            val targetVolume = if (relativeVolume) {
//                (initialVolume!! * conversationAwarenessVolume / 100)
//            } else if (initialVolume!! > (audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) * conversationAwarenessVolume / 100)) {
//                (audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) * conversationAwarenessVolume / 100)
//            } else {
//                initialVolume!!
//            }
//            smoothVolumeTransition(initialVolume!!, targetVolume)
//            if (conversationAwarenessPauseMusic) {
//                sendPause(force = true)
//            }
//        }
//        Log.d("MediaController", "Initial Volume: $initialVolume")
//    }

//    @Synchronized
//    fun stopSpeaking() {
//        Log.d("MediaController", "Stopping speaking, initialVolume: $initialVolume")
//        if (initialVolume != null) {
//            smoothVolumeTransition(audioManager.getStreamVolume(AudioManager.STREAM_MUSIC), initialVolume!!)
//            if (conversationAwarenessPauseMusic) {
//                sendPlay()
//            }
//            initialVolume = null
//        }
//    }

    @Synchronized
    fun setVolume(volumePercent: Int) {
        val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val targetVolume = maxVolume * volumePercent / 100

        smoothVolumeTransition(
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC),
            targetVolume,
        )
    }

    @Synchronized
    fun startSpeaking() {
        if (initialVolume == null) {
            initialVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        }

        Log.d(
            "MediaController",
            "Starting speaking, initial volume: $initialVolume",
        )
    }


    @Synchronized
    fun stopSpeaking() {
        val original = initialVolume ?: return

        smoothVolumeTransition(
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC),
            original,
        )

        initialVolume = null
    }

    private fun smoothVolumeTransition(fromVolume: Int, toVolume: Int) {
        Log.d("MediaController", "Smooth volume transition from $fromVolume to $toVolume")
        val step = if (fromVolume < toVolume) 1 else -1
        val delay = 50L
        var currentVolume = fromVolume

        handler.post(object : Runnable {
            override fun run() {
                if (currentVolume != toVolume) {
                    currentVolume += step
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, currentVolume, 0)
                    handler.postDelayed(this, delay)
                }
            }
        })
    }
}
