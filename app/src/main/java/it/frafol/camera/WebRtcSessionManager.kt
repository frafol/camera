package it.frafol.camera

import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class WebRtcSessionManager(
    private val factory: PeerConnectionFactory,
    private val videoTrack: VideoTrack,
    audioTrack: MediaStreamTrack?,
    settings: LiveStreamSettings,
    private val onConnectedViewersChanged: (Int) -> Unit
) {
    /**
     * Audio track offered to new viewers. Mutable so audio can be turned
     * on after the stream started without it: existing PeerConnections
     * cannot gain a track without renegotiation (there is no signaling
     * channel back to the browser), so [setAudioTrack] closes them and
     * the viewer page reconnects with a fresh offer that includes audio.
     */
    @Volatile private var audioTrack: MediaStreamTrack? = audioTrack
    private data class Client(
        val connection: PeerConnection,
        val connected: AtomicBoolean = AtomicBoolean(false),
        val closed: AtomicBoolean = AtomicBoolean(false)
    )

    private val clients = ConcurrentHashMap<String, Client>()

    /**
     * Makes "remove client + enqueue its close" atomic against
     * "collect clients + start teardown shutdown" in [closeAll]: an
     * ICE callback either enqueues its close before shutdown begins
     * (the teardown barrier then includes it) or finds the client
     * already collected by teardown. Without this, a callback that
     * removed its client just before closeAll collected the rest
     * could enqueue after the barrier, run on an unregistered
     * fallback thread, and dispose its PeerConnection after the
     * factory/tracks/EGL were already released.
     */
    private val clientsLock = Any()
    // PeerConnection.close()/dispose() must not run on the ICE callback
    // (signaling) thread: closing from inside its own callback can
    // deadlock the native signaling thread. All closes go through this
    // single-thread executor instead.
    private val closeCoordinator = OrderedCloseCoordinator("WebRtcClose")
    private val nextId = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var settings = settings

    @Synchronized
    fun createAnswer(offerSdp: String): String {
        check(!closeCoordinator.isClosed) { "WebRTC session manager is closed" }
        require(offerSdp.length in 1..1_000_000) { "Invalid WebRTC offer" }
        check(clients.size < MAX_VIEWERS) { "The maximum number of viewers is already connected" }

        val id = nextId.incrementAndGet().toString()
        lateinit var client: Client
        val observer = object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                when (state) {
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> {
                        if (client.connected.compareAndSet(false, true)) onConnectedViewersChanged(connectedCount())
                    }
                    PeerConnection.IceConnectionState.FAILED,
                    PeerConnection.IceConnectionState.CLOSED -> closeClient(id)
                    else -> Unit
                }
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit
            override fun onIceCandidate(candidate: org.webrtc.IceCandidate) = Unit
            override fun onIceCandidatesRemoved(candidates: Array<out org.webrtc.IceCandidate>) = Unit
            override fun onAddStream(stream: org.webrtc.MediaStream) = Unit
            override fun onRemoveStream(stream: org.webrtc.MediaStream) = Unit
            override fun onDataChannel(channel: org.webrtc.DataChannel) = Unit
            override fun onRenegotiationNeeded() = Unit
        }

        val configuration = PeerConnection.RTCConfiguration(emptyList()).apply {
            iceTransportsType = PeerConnection.IceTransportsType.ALL
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            iceCandidatePoolSize = 0
        }
        val connection = factory.createPeerConnection(configuration, observer)
            ?: throw IllegalStateException("Could not create a WebRTC peer connection")
        client = Client(connection)
        clients[id] = client
        try {
            val offer = SessionDescription(SessionDescription.Type.OFFER, offerSdp)
            setDescription(connection, remote = true, offer)

            val sender = connection.addTrack(videoTrack, listOf("live-camera"))
                ?: throw IllegalStateException("Could not attach the camera video track")
            configureSender(sender)
            audioTrack?.let { connection.addTrack(it, listOf("live-camera")) }
            connection.transceivers
                .filter { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO }
                .forEach { transceiver ->
                    val h264 = factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)
                        .codecs.filter { it.mimeType.equals("video/H264", ignoreCase = true) }
                    if (h264.isNotEmpty()) transceiver.setCodecPreferences(h264)
                }

            val answer = createDescription(connection)
            setDescription(connection, remote = false, answer)
            if (!awaitIceGathering(connection, 8, TimeUnit.SECONDS)) {
                throw IllegalStateException("Timed out gathering local WebRTC candidates")
            }
            return connection.localDescription?.description
                ?: throw IllegalStateException("The WebRTC answer is unavailable")
        } catch (error: Exception) {
            closeClient(id)
            throw error
        }
    }

    fun updateSettings(updated: LiveStreamSettings) {
        settings = updated
        clients.values.forEach { client ->
            client.connection.senders
                .filter { it.track()?.kind() == MediaStreamTrack.VIDEO_TRACK_KIND }
                .forEach { sender ->
                    val params = sender.parameters
                    // Never let the encoder silently scale the picture down to hold the
                    // frame rate: a scaled 4K/1080p stream looked worse than native 720p.
                    params.degradationPreference = if (updated.lowLatency) {
                        RtpParameters.DegradationPreference.BALANCED
                    } else {
                        RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
                    }
                    params.encodings.forEach { encoding ->
                        encoding.maxBitrateBps = updated.bitrateBps
                        encoding.minBitrateBps = updated.bitrateBps * 3 / 4
                        encoding.maxFramerate = updated.fps
                    }
                    sender.setParameters(params)
                }
        }
    }

    fun connectedCount(): Int = clients.values.count { it.connected.get() && !it.closed.get() }

    fun hasAudioTrack(): Boolean = audioTrack != null

    /**
     * Installs (or removes) the audio track for future viewers. When the
     * track identity changes while viewers are connected, those
     * PeerConnections are closed synchronously: they were negotiated
     * without this track and cannot gain it without renegotiation, so
     * the viewer reconnects and its new offer is answered with audio.
     * Returns true when existing viewers were closed for reconnect.
     */
    @Synchronized
    fun setAudioTrack(track: MediaStreamTrack?): Boolean {
        if (audioTrack === track) return false
        audioTrack = track
        val tasks = synchronized(clientsLock) { closeTasksForClients() }
        if (tasks.isEmpty()) return false
        closeCoordinator.runAndAwait(tasks)
        return true
    }

    /**
     * Synchronous teardown: returns true only after every
     * PeerConnection has been closed AND disposed on the close thread
     * and that executor has terminated; only then may callers release
     * the factory, tracks, audio module and EGL context. Called from
     * the close thread itself it cannot wait without deadlocking, so
     * it queues the closes, shuts down and returns false: the caller
     * must defer releasing shared resources until [awaitClosed]
     * succeeds on another thread. The manager cannot be reused.
     */
    @Synchronized
    fun closeAll(): Boolean {
        // Collect + shutdown initiation under clientsLock, atomic
        // against closeClient's remove + enqueue (see clientsLock).
        // Waiting happens outside the lock so ICE callbacks are not
        // blocked behind the barrier; they find their client already
        // collected and return.
        synchronized(clientsLock) {
            closeCoordinator.beginShutdown(closeTasksForClients())
        }
        if (closeCoordinator.isCloseThread()) return false
        return closeCoordinator.awaitClosed()
    }

    /** Blocks until teardown really finished; false on the close thread. */
    fun awaitClosed(): Boolean = closeCoordinator.awaitClosed()

    private fun closeTask(client: Client): () -> Unit = {
        try { client.connection.close() } catch (_: Exception) {}
        try { client.connection.dispose() } catch (_: Exception) {}
        onConnectedViewersChanged(connectedCount())
    }

    /** Removes every current client and returns its close task. */
    private fun closeTasksForClients(): List<() -> Unit> =
        clients.keys.toList().mapNotNull { id ->
            val client = clients.remove(id) ?: return@mapNotNull null
            if (!client.closed.compareAndSet(false, true)) null
            else closeTask(client)
        }

    private fun configureSender(sender: org.webrtc.RtpSender) {
        val parameters = sender.parameters
        parameters.degradationPreference = if (settings.lowLatency) {
            RtpParameters.DegradationPreference.BALANCED
        } else {
            RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
        }
        parameters.encodings.forEach { encoding ->
            encoding.maxBitrateBps = settings.bitrateBps
            encoding.minBitrateBps = settings.bitrateBps * 3 / 4
            encoding.maxFramerate = settings.fps
        }
        sender.setParameters(parameters)
    }

    private fun closeClient(id: String) {
        // Remove + enqueue atomically against closeAll's collect +
        // shutdown (see clientsLock). Off the callback thread: ICE
        // FAILED/CLOSED arrives on the signaling thread, where
        // close/dispose can hang. If shutdown somehow already started
        // without collecting this client, the close runs on a
        // fallback thread registered with the coordinator, so
        // teardown still waits for it before shared resources go.
        synchronized(clientsLock) {
            val client = clients.remove(id) ?: return
            if (!client.closed.compareAndSet(false, true)) return
            closeCoordinator.enqueueOrFallback(closeTask(client), "WebRtcCloseFallback")
        }
    }

    private fun createDescription(connection: PeerConnection): SessionDescription {
        val result = CompletableFuture<SessionDescription>()
        connection.createAnswer(object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) { result.complete(description) }
            override fun onSetSuccess() = Unit
            override fun onCreateFailure(error: String) { result.completeExceptionally(IllegalStateException(error)) }
            override fun onSetFailure(error: String) { result.completeExceptionally(IllegalStateException(error)) }
        }, org.webrtc.MediaConstraints())
        return result.get(10, TimeUnit.SECONDS)
    }

    private fun setDescription(
        connection: PeerConnection,
        remote: Boolean,
        description: SessionDescription
    ) {
        val result = CompletableFuture<Unit>()
        val observer = object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) = Unit
            override fun onSetSuccess() { result.complete(Unit) }
            override fun onCreateFailure(error: String) = Unit
            override fun onSetFailure(error: String) { result.completeExceptionally(IllegalStateException(error)) }
        }
        if (remote) connection.setRemoteDescription(observer, description)
        else connection.setLocalDescription(observer, description)
        result.get(10, TimeUnit.SECONDS)
    }

    private fun awaitIceGathering(connection: PeerConnection, timeout: Long, unit: TimeUnit): Boolean {
        if (connection.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE) return true
        val deadline = System.nanoTime() + unit.toNanos(timeout)
        while (connection.iceGatheringState() != PeerConnection.IceGatheringState.COMPLETE &&
            System.nanoTime() < deadline) {
            Thread.sleep(25)
        }
        return connection.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE
    }

    companion object {
        const val MAX_VIEWERS = 2
    }
}
