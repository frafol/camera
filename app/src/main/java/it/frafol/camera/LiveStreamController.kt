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
    val error: String? = null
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
    @Volatile private var endpoint: LanStreamEndpoint? = null
    @Volatile private var networkJob: Job? = null

    fun loadSettings(): LiveStreamSettings = settingsStore.load()

    fun saveSettings(settings: LiveStreamSettings) = settingsStore.save(settings)

    @Synchronized
    fun prepareCapture(): EglBase.Context {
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

    fun onCameraFrame(frame: VideoFrame) {
        if (transmissionActive.get()) videoSource?.capturerObserver?.onFrameCaptured(frame)
    }

    fun start(settings: LiveStreamSettings, audioPermissionGranted: Boolean): Boolean {
        if (mutableStatus.value.isRunning || mutableStatus.value.isStarting) return false
        if (settings.audioEnabled && !audioPermissionGranted) {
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
            val peerFactory = factory ?: throw IllegalStateException("Camera stream is not prepared")
            val cameraTrack = videoTrack ?: throw IllegalStateException("Camera video track is unavailable")
            if (settings.audioEnabled && audioTrack == null) {
                val source = peerFactory.createAudioSource(org.webrtc.MediaConstraints())
                audioSource = source
                audioTrack = peerFactory.createAudioTrack("live-camera-audio", source).apply {
                    setEnabled(true)
                }
            }
            val manager = WebRtcSessionManager(
                factory = peerFactory,
                videoTrack = cameraTrack,
                audioTrack = audioTrack?.takeIf { settings.audioEnabled },
                settings = settings
            ) { count ->
                mutableStatus.value = mutableStatus.value.copy(connectedViewers = count)
            }
            val localServer = LanStreamServer(
                port = settings.port,
                createAnswer = manager::createAnswer,
                viewerCount = manager::connectedCount,
                onFailure = { message ->
                    transmissionActive.set(false)
                    manager.closeAll()
                    mutableStatus.value = mutableStatus.value.copy(isRunning = false, isStarting = false, error = message)
                },
                connectionMode = settings.connectionMode
            )
            server = localServer
            sessions = manager
            val localEndpoint = localServer.start()
            videoSource?.adaptOutputFormat(
                settings.resolution.width,
                settings.resolution.height,
                settings.fps
            )
            endpoint = localEndpoint
            transmissionActive.set(true)
            mutableStatus.value = LiveStreamStatus(
                isRunning = true,
                address = localEndpoint.address,
                url = localEndpoint.url,
                port = localEndpoint.port,
                resolution = settings.resolution,
                fps = settings.fps,
                bitrateBps = settings.bitrateBps
            )
            watchNetworkAddress(settings.connectionMode)
            true
        } catch (error: Exception) {
            AppLog.e("LiveStream", "Could not start LAN WebRTC streaming", error)
            transmissionActive.set(false)
            try { server?.stop() } catch (_: Exception) {}
            try { sessions?.closeAll() } catch (_: Exception) {}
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

    fun updateSettings(settings: LiveStreamSettings) {
        settingsStore.save(settings)
        videoSource?.adaptOutputFormat(settings.resolution.width, settings.resolution.height, settings.fps)
        sessions?.updateSettings(settings)
        mutableStatus.value = mutableStatus.value.copy(
            resolution = settings.resolution,
            fps = settings.fps,
            bitrateBps = settings.bitrateBps
        )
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
        try { sessions?.closeAll() } catch (error: Exception) {
            AppLog.w("LiveStream", "Could not close WebRTC viewers", error)
        }
        sessions = null
        endpoint = null
        mutableStatus.value = mutableStatus.value.copy(
            isStarting = false,
            isRunning = false,
            address = null,
            url = null,
            port = null,
            connectedViewers = 0,
            error = null
        )
    }

    @Synchronized
    fun releaseCapture() {
        stop()
        videoSource?.capturerObserver?.onCapturerStopped()
        try { audioTrack?.dispose() } catch (_: Exception) {}
        try { audioSource?.dispose() } catch (_: Exception) {}
        try { videoTrack?.dispose() } catch (_: Exception) {}
        try { videoSource?.dispose() } catch (_: Exception) {}
        try { factory?.dispose() } catch (_: Exception) {}
        try { audioDeviceModule?.release() } catch (_: Exception) {}
        try { eglBase?.release() } catch (_: Exception) {}
        audioTrack = null
        audioSource = null
        videoTrack = null
        videoSource = null
        factory = null
        audioDeviceModule = null
        eglBase = null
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
