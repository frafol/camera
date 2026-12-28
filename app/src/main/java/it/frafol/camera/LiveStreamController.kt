package it.frafol.camera

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.PeerConnectionFactory
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.AudioDeviceModule
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.atomic.AtomicBoolean

data class LiveShareLink(
    val url: String,
    val expiresAtElapsedMs: Long
)

data class LiveStreamStatus(
    val isStarting: Boolean = false,
    val isRunning: Boolean = false,
    val address: String? = null,
    val url: String? = null,
    val port: Int? = null,
    val connectedViewers: Int = 0,
    val resolution: LiveStreamResolution = LiveStreamResolution.FHD_1080,
    val fps: Int = 30,
    val bitrateBps: Int = 8_000_000,
    val error: String? = null,
    /** Pairing code for Camera Link desktop (USB and Wi-Fi), per session. */
    val pairingCode: String? = null,
    /** True while the microphone is actually capturing for the stream. */
    val microphoneActive: Boolean = false
)

class LiveStreamController(context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val settingsStore = LiveStreamSettingsStore(appContext)
    private val mutableStatus = MutableStateFlow(LiveStreamStatus())
    val status: StateFlow<LiveStreamStatus> = mutableStatus.asStateFlow()
    private val transmissionActive = AtomicBoolean(false)
    @Volatile private var eglBase: EglBase? = null
    @Volatile private var audioDeviceModule: AudioDeviceModule? = null
    @Volatile private var factory: PeerConnectionFactory? = null
    @Volatile private var videoSource: VideoSource? = null
    @Volatile private var videoTrack: VideoTrack? = null
    @Volatile private var audioSource: org.webrtc.AudioSource? = null
    @Volatile private var audioTrack: org.webrtc.AudioTrack? = null
    @Volatile private var server: LanStreamServer? = null
    @Volatile private var sessions: WebRtcSessionManager? = null
    // Manager whose teardown was requested from its own close thread:
    // factory/tracks/EGL must not be released until awaitClosed().
    @Volatile private var sessionsAwaitingTeardown: WebRtcSessionManager? = null
    @Volatile private var deferredCaptureRelease: Thread? = null
    @Volatile private var usbStreamer: UsbH264Streamer? = null
    @Volatile private var usbAudioCapture: UsbAudioCapture? = null
    // Desktop SetAudioEnabled state for the USB (ADB) microphone. Off by
    // default: capture starts only when Camera Link explicitly enables it.
    @Volatile private var usbAudioEnabledByDesktop = false
    // Desktop request tied to the viewer generation that sent it, so
    // rapid desktop/settings/disconnect sequences cannot resurrect
    // capture for a viewer that is already gone. Turning the in-app
    // switch on later resumes a gate-refused request.
    private val companionAudioState = CompanionAudioState()
    private val nextCompanionSession = java.util.concurrent.atomic.AtomicLong(0L)
    private val usbAudioLock = Any()
    @Volatile private var endpoint: LanStreamEndpoint? = null
    @Volatile private var pairingCode: PairingCode? = null
    @Volatile private var activeSettings: LiveStreamSettings? = null
    @Volatile private var networkJob: Job? = null

    fun loadSettings(): LiveStreamSettings = settingsStore.load()

    /**
     * Creates a five-minute viewer link for NFC/QR sharing. Only Wi-Fi
     * sharing is supported: a USB/ADB URL points at the computer's
     * forwarded loopback port, not at an address another phone can open.
     */
    fun createShareLink(): LiveShareLink? {
        val currentStatus = mutableStatus.value
        val currentEndpoint = endpoint ?: return null
        val currentServer = server ?: return null
        if (!currentStatus.isRunning ||
            activeSettings?.connectionMode != LiveConnectionMode.WIFI
        ) {
            return null
        }
        val address = currentStatus.address ?: currentEndpoint.address
        val (shareToken, expiresAt) = currentServer.issueShareToken(
            android.os.SystemClock.elapsedRealtime()
        )
        return LiveShareLink(
            url = LanAddressProvider.streamUrl(address, currentEndpoint.port, shareToken),
            expiresAtElapsedMs = expiresAt
        )
    }

    fun saveSettings(settings: LiveStreamSettings) = settingsStore.save(settings)

    @Synchronized
    fun prepareCapture(): EglBase.Context {
        deferredCaptureRelease?.let { reaper ->
            if (reaper !== Thread.currentThread()) {
                try { reaper.join() } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            if (!reaper.isAlive) deferredCaptureRelease = null
        }
        eglBase?.let { return it.eglBaseContext }
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(appContext).createInitializationOptions()
        )
        val sharedEgl = EglBase.create()
        var audioModule: AudioDeviceModule? = null
        try {
            audioModule = JavaAudioDeviceModule.builder(appContext).createAudioDeviceModule()
            val newFactory = PeerConnectionFactory.builder()
                .setAudioDeviceModule(audioModule)
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(sharedEgl.eglBaseContext, true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(sharedEgl.eglBaseContext))
                .createPeerConnectionFactory()
            val source = newFactory.createVideoSource(false)
            source.capturerObserver.onCapturerStarted(true)
            val track = newFactory.createVideoTrack("live-camera-video", source)
            eglBase = sharedEgl
            audioDeviceModule = audioModule
            factory = newFactory
            videoSource = source
            videoTrack = track
            return sharedEgl.eglBaseContext
        } catch (error: Exception) {
            try { audioModule?.release() } catch (_: Exception) {}
            sharedEgl.release()
            throw error
        }
    }

    /**
     * Creates the WebRTC audio source/track on first use, including when
     * audio is switched on after a Wi-Fi stream started without it.
     * Returns null when capture was never prepared or creation fails.
     */
    @Synchronized
    private fun ensureAudioTrack(): org.webrtc.AudioTrack? {
        audioTrack?.let { return it }
        val peerFactory = factory ?: return null
        return try {
            val source = peerFactory.createAudioSource(org.webrtc.MediaConstraints())
            val track = peerFactory.createAudioTrack("live-camera-audio", source)
            audioSource = source
            audioTrack = track
            track
        } catch (error: Exception) {
            AppLog.w("LiveStream", "Could not create the WebRTC audio track", error)
            null
        }
    }

    private fun microphonePermissionGranted(): Boolean =
        appContext.checkSelfPermission(
            android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    fun onCameraFrame(frame: VideoFrame) {
        if (transmissionActive.get()) videoSource?.capturerObserver?.onFrameCaptured(frame)
    }

    /**
     * Receives the USB encoder surface to render into, or null when it must be detached.
     * Set by the UI layer, which owns the Camera2/GL pipeline.
     */
    @Volatile var onUsbEncoderSurfaceChanged: ((android.view.Surface?) -> Unit)? = null

    fun start(
        settings: LiveStreamSettings,
        audioPermissionGranted: Boolean,
        outputWidth: Int = settings.resolution.width,
        outputHeight: Int = settings.resolution.height
    ): Boolean {
        if (mutableStatus.value.isRunning || mutableStatus.value.isStarting) return false
        // Wi-Fi audio is WebRTC and gated by the in-app toggle. USB (ADB) audio
        // is separate: the desktop companion switches it with SetAudioEnabled,
        // and a missing microphone permission never blocks the video.
        val audioEnabled = settings.audioEnabled &&
            settings.connectionMode == LiveConnectionMode.WIFI
        if (audioEnabled && !audioPermissionGranted) {
            mutableStatus.value = mutableStatus.value.copy(error = "Microphone permission is required for audio")
            return false
        }
        mutableStatus.value = LiveStreamStatus(
            isStarting = true,
            resolution = settings.resolution,
            fps = settings.fps,
            bitrateBps = settings.bitrateBps
        )
        return try {
            val manager: WebRtcSessionManager?
            // The companion H.264 streamer runs in both modes: over USB
            // (ADB) it is the only transport; over Wi-Fi it serves the
            // Camera Link desktop app on the integrated Live Wi-Fi
            // server (pairing-code protected) alongside WebRTC viewers.
            val streamer = createUsbStreamer(settings, outputWidth, outputHeight)
            usbStreamer = streamer
            streamer.start()
            onUsbEncoderSurfaceChanged?.invoke(streamer.inputSurface)
            if (settings.connectionMode != LiveConnectionMode.WIFI) {
                manager = null
            } else {
                val peerFactory = factory ?: throw IllegalStateException("Camera stream is not prepared")
                val cameraTrack = videoTrack ?: throw IllegalStateException("Camera video track is unavailable")
                if (audioEnabled) ensureAudioTrack()
                try { audioTrack?.setEnabled(audioEnabled) } catch (_: Exception) {}
                manager = WebRtcSessionManager(
                    factory = peerFactory,
                    videoTrack = cameraTrack,
                    audioTrack = audioTrack?.takeIf { audioEnabled },
                    settings = settings
                ) { count ->
                    mutableStatus.value = mutableStatus.value.copy(connectedViewers = count)
                }
            }
            // A fresh code every Live session, on both transports: USB
            // (ADB) loopback is reachable by any local app on the computer
            // while the forward is active, so Camera Link pairs with this
            // code once and then uses the trusted token it was issued.
            val sessionPairingCode = PairingCode()
            pairingCode = sessionPairingCode
            val localServer = LanStreamServer(
                port = settings.port,
                createAnswer = manager?.let { it::createAnswer },
                viewerCount = {
                    sessions?.connectedCount() ?: usbStreamer?.viewerCount() ?: 0
                },
                onFailure = { message ->
                    transmissionActive.set(false)
                    closeSessions()
                    stopUsbStreamer()
                    mutableStatus.value = mutableStatus.value.copy(
                        isRunning = false, isStarting = false, connectedViewers = 0, error = message
                    )
                },
                connectionMode = settings.connectionMode,
                usbStreamer = { usbStreamer },
                companionAuth = CompanionAuth(
                    sessionPairingCode,
                    PrefsTrustedDeviceStore(appContext)
                )
            )
            server = localServer
            sessions = manager
            val localEndpoint = localServer.start()
            // Deliberately no VideoSource.adaptOutputFormat(): the camera session is already
            // negotiated at the selected resolution/FPS (the same configuration Video mode
            // records with), and the adapter's extra scaling and frame-rate limiting could
            // drop a 60 FPS stream back towards 30. Sender limits still apply per viewer.
            endpoint = localEndpoint
            activeSettings = settings
            transmissionActive.set(true)
            mutableStatus.value = LiveStreamStatus(
                isRunning = true,
                address = localEndpoint?.address,
                url = localEndpoint?.url,
                port = localEndpoint?.port,
                resolution = settings.resolution,
                fps = settings.fps,
                bitrateBps = settings.bitrateBps,
                pairingCode = pairingCode?.code,
                microphoneActive = audioEnabled
            )
            if (settings.connectionMode == LiveConnectionMode.WIFI) {
                watchNetworkAddress(settings.connectionMode)
            }
            true
        } catch (error: Exception) {
            AppLog.e("LiveStream", "Could not start local streaming", error)
            transmissionActive.set(false)
            try { server?.stop() } catch (_: Exception) {}
            closeSessions()
            stopUsbStreamer()
            server = null
            sessions = null
            mutableStatus.value = LiveStreamStatus(
                resolution = settings.resolution,
                fps = settings.fps,
                bitrateBps = settings.bitrateBps,
                error = error.localizedMessage ?: "Could not start the local stream"
            )
            false
        }
    }

    /**
     * Phone rotated while a LIVE stream is running (USB/ADB or Wi-Fi: both
     * serve the companion from the same streamer): the encoder surface has
     * fixed dimensions, so recreate the encoder at the new output size on
     * the same streamer. The companion connection and audio stay up; it
     * receives a fresh Config + keyframe and adopts the new aspect ratio.
     * WebRTC viewers in Wi-Fi mode are unaffected: their frames already
     * carry the new dimensions.
     */
    @Synchronized
    fun onOutputDimensionsChanged(outputWidth: Int, outputHeight: Int) {
        val settings = activeSettings ?: return
        val streamer = usbStreamer ?: return
        if (!mutableStatus.value.isRunning) return
        if (!companionEncoderNeedsRestart(
                settings.connectionMode, streamer.width, streamer.height,
                outputWidth, outputHeight
            )
        ) return
        restartUsbEncoder(settings, outputWidth, outputHeight)
    }

    private fun createUsbStreamer(
        settings: LiveStreamSettings,
        width: Int,
        height: Int
    ): UsbH264Streamer {
        // Generation key unique across streamer recreations too, so a
        // command from a previous session's viewer is always stale.
        val session = nextCompanionSession.incrementAndGet()
        fun key(viewerGeneration: Long): Long = session * 1_000_000L + viewerGeneration
        return UsbH264Streamer(settings, width, height) { count, viewerGeneration ->
            mutableStatus.value = mutableStatus.value.copy(connectedViewers = count)
            if (count > 0) {
                companionAudioState.viewerConnected(key(viewerGeneration))
            } else if (companionAudioState.viewerDisconnected(key(viewerGeneration))) {
                // Companion gone: stop the microphone and forget the
                // enable; a reconnect must send SetAudioEnabled again.
                stopUsbAudioCapture()
            }
        }.also { streamer ->
            streamer.onSetAudioEnabled = { enabled, viewerGeneration ->
                setUsbAudioEnabled(enabled, key(viewerGeneration))
            }
        }
    }

    /**
     * Applies the desktop SetAudioEnabled control for USB (ADB) and
     * Wi-Fi companion. [generation] identifies the viewer that sent
     * the command; stale generations (disconnected/superseded viewer)
     * are ignored. A null generation is the in-app settings path
     * resuming an earlier desktop request. Starting capture emits
     * AudioConfig before the first AudioFrame; if the microphone
     * permission is missing or capture fails, video continues silent.
     */
    private fun setUsbAudioEnabled(enabled: Boolean, generation: Long? = null) {
        synchronized(usbAudioLock) {
            if (generation != null &&
                !companionAudioState.desktopRequest(enabled, generation)
            ) {
                AppLog.w(
                    "LiveStream",
                    "Ignoring stale companion audio command from a gone viewer"
                )
                return
            }
            if (!enabled) {
                stopUsbAudioCaptureLocked()
                return
            }
            // Privacy gate, both transports: the desktop command alone
            // never turns the microphone on. The in-app switch must be
            // on, RECORD_AUDIO granted and that same viewer connected.
            val permissionGranted = microphonePermissionGranted()
            if (!companionAudioState.canStart(
                    switchOn = activeSettings?.audioEnabled == true,
                    permissionGranted = permissionGranted
                ) || usbStreamer?.viewerCount()?.let { it > 0 } != true
            ) {
                AppLog.w(
                    "LiveStream",
                    "Desktop asked for companion audio but the in-app switch " +
                        "or microphone permission is off; staying silent"
                )
                return
            }
            val capture = usbAudioCapture ?: UsbAudioCapture(appContext) { packet ->
                usbStreamer?.enqueueAudioPacket(packet)
            }.also { usbAudioCapture = it }
            usbAudioEnabledByDesktop = capture.start()
            mutableStatus.value = mutableStatus.value.copy(
                microphoneActive = usbAudioEnabledByDesktop
            )
            if (!usbAudioEnabledByDesktop) {
                AppLog.w(
                    "LiveStream",
                    "Desktop enabled USB audio but capture could not start; video continues"
                )
            }
        }
    }

    private fun stopUsbAudioCapture() {
        synchronized(usbAudioLock) { stopUsbAudioCaptureLocked() }
    }

    /** Caller must hold [usbAudioLock]. Keeps the desktop request. */
    private fun stopUsbAudioCaptureLocked() {
        usbAudioEnabledByDesktop = false
        mutableStatus.value = mutableStatus.value.copy(microphoneActive = false)
        try { usbAudioCapture?.stop() } catch (_: Exception) {}
        usbAudioCapture = null
        usbStreamer?.clearAudio()
    }

    private fun restartUsbEncoder(settings: LiveStreamSettings, width: Int, height: Int) {
        // In-place encoder restart keeps the viewer socket and microphone
        // running across rotation/format changes; only fall back to a full
        // streamer recreation if the in-place restart fails.
        val existing = usbStreamer
        if (existing != null) {
            try {
                try { onUsbEncoderSurfaceChanged?.invoke(null) } catch (_: Exception) {}
                existing.restartEncoder(width, height, settings)
                onUsbEncoderSurfaceChanged?.invoke(existing.inputSurface)
                return
            } catch (error: Exception) {
                AppLog.e("LiveStream", "In-place USB encoder restart failed, recreating", error)
            }
        }
        stopUsbStreamer()
        try {
            val replacement = createUsbStreamer(settings, width, height)
            usbStreamer = replacement
            replacement.start()
            onUsbEncoderSurfaceChanged?.invoke(replacement.inputSurface)
            replacement.requestKeyFrame()
        } catch (error: Exception) {
            AppLog.e("LiveStream", "Could not restart the USB encoder", error)
            stopUsbStreamer()
            mutableStatus.value = mutableStatus.value.copy(
                error = error.localizedMessage ?: "Could not restart the USB encoder"
            )
        }
    }

    @Synchronized
    fun updateSettings(settings: LiveStreamSettings) {
        settingsStore.save(settings)
        if (mutableStatus.value.isRunning) activeSettings = settings
        if (!settings.audioEnabled) {
            // Keep the desktop request: switching back on resumes
            // companion capture without the desktop asking again.
            stopUsbAudioCapture()
        } else if (mutableStatus.value.isRunning &&
            companionAudioState.isDesktopRequested()
        ) {
            setUsbAudioEnabled(true)
        }
        // WebRTC (Wi-Fi) mic follows the switch live, including turning
        // it on after the stream started without a microphone: create
        // the track now, install it in the session manager (viewers
        // negotiated without audio are closed so they reconnect with
        // it), and only then report the microphone active. Disabling
        // the track silences already-connected viewers without
        // renegotiation. The indicator tracks the real capture state.
        val permissionGranted = microphonePermissionGranted()
        val webrtcMicOn = LiveAudioPolicy.webrtcMicActive(
            running = mutableStatus.value.isRunning,
            wifi = settings.connectionMode == LiveConnectionMode.WIFI,
            switchOn = settings.audioEnabled,
            permissionGranted = permissionGranted
        )
        var micActive = false
        if (webrtcMicOn) {
            // The foreground service may have started without the
            // microphone type (audio was off): upgrade it before
            // capture starts so background capture stays allowed.
            try { LiveStreamService.start(appContext, true) } catch (_: Exception) {}
            val track = ensureAudioTrack()
            if (track != null) {
                try { track.setEnabled(true) } catch (_: Exception) {}
                sessions?.setAudioTrack(track)
                micActive = true
            }
        } else {
            try { audioTrack?.setEnabled(false) } catch (_: Exception) {}
        }
        if (settings.connectionMode == LiveConnectionMode.WIFI &&
            mutableStatus.value.isRunning
        ) {
            mutableStatus.value = mutableStatus.value.copy(
                microphoneActive = micActive,
                error = if (settings.audioEnabled && !permissionGranted) {
                    "Microphone permission is required for audio"
                } else if (mutableStatus.value.error ==
                    "Microphone permission is required for audio"
                ) {
                    null
                } else {
                    mutableStatus.value.error
                }
            )
        }
        sessions?.updateSettings(settings)
        val streamer = usbStreamer
        if (streamer != null && mutableStatus.value.isRunning) {
            val formatChanged = settings.resolution != mutableStatus.value.resolution ||
                settings.fps != mutableStatus.value.fps
            if (formatChanged) {
                // The encoder surface has a fixed size/rate: recreate it, keeping the
                // orientation the stream started with. The HTTP server and its URL stay up.
                val portrait = streamer.height > streamer.width
                val width = if (portrait) settings.resolution.height else settings.resolution.width
                val height = if (portrait) settings.resolution.width else settings.resolution.height
                activeSettings = settings
                restartUsbEncoder(settings, width, height)
            } else {
                streamer.updateBitrate(settings.bitrateBps)
            }
        }
        mutableStatus.value = mutableStatus.value.copy(
            resolution = settings.resolution,
            fps = settings.fps,
            bitrateBps = settings.bitrateBps
        )
    }

    private fun stopUsbStreamer() {
        companionAudioState.disconnectCurrent()
        stopUsbAudioCapture()
        val streamer = usbStreamer ?: return
        streamer.onSetAudioEnabled = null
        usbStreamer = null
        // Detach the GL render target before the encoder surface is released.
        try { onUsbEncoderSurfaceChanged?.invoke(null) } catch (_: Exception) {}
        try { streamer.stop() } catch (_: Exception) {}
    }

    fun setCameraFormat(resolution: VideoRes, fps: Int) {
        val liveResolution = when (resolution) {
            VideoRes.HD_720 -> LiveStreamResolution.HD_720
            VideoRes.FHD_1080 -> LiveStreamResolution.FHD_1080
            VideoRes.UHD_4K -> LiveStreamResolution.UHD_4K
        }
        mutableStatus.value = mutableStatus.value.copy(resolution = liveResolution, fps = fps)
    }

    fun reportCameraError(message: String) {
        mutableStatus.value = mutableStatus.value.copy(isStarting = false, isRunning = false, error = message)
    }

    @Synchronized
    fun stop() {
        transmissionActive.set(false)
        networkJob?.cancel()
        networkJob = null
        try { server?.stop() } catch (error: Exception) {
            AppLog.w("LiveStream", "Could not close the local server", error)
        }
        server = null
        closeSessions()
        stopUsbStreamer()
        endpoint = null
        mutableStatus.value = mutableStatus.value.copy(
            isStarting = false,
            isRunning = false,
            address = null,
            url = null,
            port = null,
            connectedViewers = 0,
            error = null,
            pairingCode = null,
            microphoneActive = false
        )
        pairingCode = null
    }

    /**
     * Closes WebRTC viewers. When teardown was requested from the
     * WebRTC close thread itself it cannot complete synchronously;
     * the manager is retained so releaseCapture defers disposing the
     * factory/tracks/EGL until every PeerConnection is really gone.
     */
    private fun closeSessions() {
        val manager = sessions ?: return
        sessions = null
        val completed = try {
            manager.closeAll()
        } catch (error: Exception) {
            AppLog.w("LiveStream", "Could not close WebRTC viewers", error)
            false
        }
        if (!completed) sessionsAwaitingTeardown = manager
    }

    @Synchronized
    fun releaseCapture() {
        stop()
        val awaiting = sessionsAwaitingTeardown
        sessionsAwaitingTeardown = null
        // Capture the exact objects to release; fields are cleared now
        // so a later prepareCapture builds fresh ones, but it joins the
        // deferred release first (see prepareCapture).
        val audioTrackRef = audioTrack
        val audioSourceRef = audioSource
        val videoTrackRef = videoTrack
        val videoSourceRef = videoSource
        val factoryRef = factory
        val audioModuleRef = audioDeviceModule
        val eglRef = eglBase
        audioTrack = null
        audioSource = null
        videoTrack = null
        videoSource = null
        factory = null
        audioDeviceModule = null
        eglBase = null
        val dispose = {
            videoSourceRef?.capturerObserver?.onCapturerStopped()
            try { audioTrackRef?.dispose() } catch (_: Exception) {}
            try { audioSourceRef?.dispose() } catch (_: Exception) {}
            try { videoTrackRef?.dispose() } catch (_: Exception) {}
            try { videoSourceRef?.dispose() } catch (_: Exception) {}
            try { factoryRef?.dispose() } catch (_: Exception) {}
            try { audioModuleRef?.release() } catch (_: Exception) {}
            try { eglRef?.release() } catch (_: Exception) {}
        }
        if (awaiting == null) {
            dispose()
        } else {
            AppLog.w(
                "LiveStream",
                "WebRTC teardown deferred; holding factory/tracks/EGL until it completes"
            )
            deferredCaptureRelease = Thread({
                awaiting.awaitClosed()
                dispose()
            }, "WebRtcCaptureRelease").apply { isDaemon = true; start() }
        }
    }

    fun destroy() {
        releaseCapture()
        scope.coroutineContext[Job]?.cancel()
    }

    private fun watchNetworkAddress(connectionMode: LiveConnectionMode) {
        networkJob?.cancel()
        networkJob = scope.launch {
            while (transmissionActive.get()) {
                delay(3_000)
                val address = LanAddressProvider.localIpv4(connectionMode)
                if (address == null) {
                    mutableStatus.value = mutableStatus.value.copy(address = null, url = null)
                    continue
                }
                if (address != mutableStatus.value.address) {
                    val current = endpoint ?: return@launch
                    val changed = current.copy(address = address)
                    endpoint = changed
                    mutableStatus.value = mutableStatus.value.copy(address = address, url = changed.url)
                }
            }
        }
    }
}
