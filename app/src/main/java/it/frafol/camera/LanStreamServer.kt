package it.frafol.camera

import android.util.Base64
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class LanStreamEndpoint(val address: String, val port: Int, val token: String) {
    val url: String get() = LanAddressProvider.streamUrl(address, port, token)
}

class LanStreamServer(
    private val port: Int,
    private val createAnswer: ((String) -> String)? = null,
    private val viewerCount: () -> Int,
    private val onFailure: (String) -> Unit,
    private val connectionMode: LiveConnectionMode = LiveConnectionMode.WIFI,
    private val usbStreamer: (() -> UsbH264Streamer?)? = null,
    private val companionAuth: CompanionAuth? = null
) {
    private val running = AtomicBoolean(false)
    private val clients: ExecutorService = Executors.newFixedThreadPool(4)
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val token = ByteArray(24).also { SecureRandom().nextBytes(it) }
        .let { Base64.encodeToString(it, Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING) }
    @Volatile private var shareToken: String? = null
    @Volatile private var shareTokenExpiresAtElapsedMs: Long = 0L
    @Volatile private var socket: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null

    @Synchronized
    fun start(): LanStreamEndpoint {
        check(!running.get()) { "LAN server is already running" }
        val address = LanAddressProvider.localIpv4(connectionMode)
            ?: throw IllegalStateException("No local IPv4 network is available")
        // USB (ADB) binds loopback only: the computer reaches it through `adb forward`,
        // so nothing is exposed to the LAN and no tethering interface is involved.
        val bindAddress = if (connectionMode == LiveConnectionMode.USB_ADB) {
            InetAddress.getByName(LanAddressProvider.LOOPBACK_ADDRESS)
        } else {
            InetAddress.getByName("0.0.0.0")
        }
        val server = ServerSocket(port, 16, bindAddress)
        socket = server
        running.set(true)
        acceptThread = Thread({ acceptLoop(server) }, "LiveLanHttp").apply {
            isDaemon = true
            start()
        }
        return LanStreamEndpoint(address, port, token)
    }

    /**
     * Issues a short-lived viewer token for NFC/QR sharing. Issuing a new
     * one revokes the previous share link; the main session token used by
     * the on-screen URL is unaffected. An already-connected viewer is not
     * disconnected at expiry, but new page/WebSocket requests are refused.
     */
    @Synchronized
    fun issueShareToken(nowElapsedMs: Long, ttlMs: Long = SHARE_TOKEN_TTL_MS): Pair<String, Long> {
        val bytes = ByteArray(18).also { SecureRandom().nextBytes(it) }
        val issued = Base64.encodeToString(
            bytes,
            Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING
        )
        val expiresAt = nowElapsedMs + ttlMs
        shareToken = issued
        shareTokenExpiresAtElapsedMs = expiresAt
        return issued to expiresAt
    }

    @Synchronized
    fun revokeShareToken() {
        shareToken = null
        shareTokenExpiresAtElapsedMs = 0L
    }

    internal fun isAuthorizedToken(candidate: String?, nowElapsedMs: Long): Boolean {
        if (candidate.isNullOrEmpty()) return false
        if (constantTimeEquals(candidate, token)) return true
        return shareTokenValid(
            candidate,
            shareToken,
            shareTokenExpiresAtElapsedMs,
            nowElapsedMs
        )
    }

    @Synchronized
    fun stop() {
        revokeShareToken()
        if (!running.getAndSet(false)) return
        val accept = acceptThread
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        activeSockets.toList().forEach { client ->
            try { client.close() } catch (_: Exception) {}
        }
        clients.shutdownNow()
        acceptThread = null
        if (accept != null && accept !== Thread.currentThread()) {
            try { accept.join(500) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
    }

    private fun acceptLoop(server: ServerSocket) {
        while (running.get()) {
            try {
                val client = server.accept()
                client.soTimeout = 20_000
                activeSockets.add(client)
                try {
                    clients.execute { handle(client) }
                } catch (error: Exception) {
                    activeSockets.remove(client)
                    try { client.close() } catch (_: Exception) {}
                    throw error
                }
            } catch (error: Exception) {
                if (running.get()) {
                    AppLog.e("LanStreamServer", "Accept failed", error)
                    onFailure(error.localizedMessage ?: "The local server stopped")
                    stop()
                }
            }
        }
    }

    private fun handle(client: Socket) {
        var handedOffToViewer = false
        try {
            client.let { socket ->
                try {
                val input = BufferedInputStream(socket.getInputStream())
                // Header budget + deadline: the pool has only 4 threads,
                // so unbounded/slow headers (slowloris) must not pin them.
                // At most MAX_HEADERS lines and MAX_HEADER_BYTES total
                // (request line included), all within HEADER_TIMEOUT_MS.
                val headerDeadlineNs = System.nanoTime() +
                    HEADER_TIMEOUT_MS * 1_000_000L
                fun armHeaderTimeout(): Boolean {
                    val remainingMs = (headerDeadlineNs - System.nanoTime()) / 1_000_000L
                    if (remainingMs <= 0) return false
                    socket.soTimeout = remainingMs.coerceIn(1L, HEADER_TIMEOUT_MS).toInt()
                    return true
                }
                if (!armHeaderTimeout()) return
                val requestLine = input.readHeaderLine() ?: return
                var headerBytes = requestLine.length + 2
                if (headerBytes > MAX_HEADER_BYTES) {
                    socket.respond(431, "Request Header Fields Too Large", "text/plain", "Headers too large")
                    return
                }
                val parts = requestLine.split(' ', limit = 3)
                if (parts.size < 2) {
                    socket.respond(400, "Bad Request", "text/plain", "Invalid request")
                    return
                }
                val method = parts[0]
                val rawTarget = parts[1]
                val headers = mutableMapOf<String, String>()
                var headerCount = 0
                while (true) {
                    if (!armHeaderTimeout()) return
                    val line = input.readHeaderLine() ?: break
                    if (line.isEmpty()) break
                    headerCount++
                    headerBytes += line.length + 2
                    if (!headersWithinLimits(headerCount, headerBytes)) {
                        socket.respond(
                            431, "Request Header Fields Too Large",
                            "text/plain", "Headers too large"
                        )
                        return
                    }
                    val split = line.indexOf(':')
                    if (split > 0) headers[line.substring(0, split).trim().lowercase()] =
                        line.substring(split + 1).trim()
                }
                // Headers done. The body gets one overall deadline, not a
                // fresh per-read timeout: a trickling SDP body must not
                // pin one of the 4 pool threads indefinitely.
                val bodyDeadlineNs = System.nanoTime() +
                    BODY_TIMEOUT_MS * 1_000_000L
                socket.soTimeout = BODY_TIMEOUT_MS.toInt()
                val target = rawTarget.substringBefore('?')
                val query = rawTarget.substringAfter('?', "")
                    .split('&')
                    .filter { it.isNotBlank() }
                    .mapNotNull { item ->
                        val pair = item.split('=', limit = 2)
                        if (pair.size == 2) URLDecoder.decode(pair[0], "UTF-8") to URLDecoder.decode(pair[1], "UTF-8")
                        else null
                    }.toMap()
                // Companion (Camera Link desktop), both transports: the
                // handshake must carry the per-session 6-digit code
                // (X-Camera-Link-Code, legacy Wi-Fi X-Pairing-Code) or a
                // trusted token issued after an earlier code pairing
                // (X-Camera-Link-Token), plus the stable device id. This
                // applies over USB (ADB) too: loopback through adb forward
                // is reachable by any local app on the computer, so it is
                // not trusted by itself. Browsers always send Origin on
                // WebSocket handshakes and Camera Link never does, so any
                // Origin is a web page trying to reach the stream through
                // adb forward / LAN and is rejected with 403. Missing or
                // wrong credentials get 401 (429 while locked out) with a
                // plain pairing_* reason, before any upgrade; codes and
                // tokens are never logged. The stream-token query does not
                // authorize /companion. (The token-protected browser
                // viewer on /usb-stream is unaffected.)
                var companionDecision: CompanionAuthDecision? = null
                if (method == "GET" && target == "/companion") {
                    val decision = companionAuth?.evaluate(headers)
                    if (decision == null || !decision.allowed) {
                        val status = decision?.httpStatus ?: 401
                        val reason = decision?.reason ?: CompanionPairing.REASON_REQUIRED
                        socket.respond(
                            status,
                            when (status) {
                                403 -> "Forbidden"
                                429 -> "Too Many Requests"
                                else -> "Unauthorized"
                            },
                            "text/plain",
                            reason
                        )
                        return
                    }
                    companionDecision = decision
                } else if (!isAuthorizedToken(
                        query["token"],
                        android.os.SystemClock.elapsedRealtime()
                    )
                ) {
                    socket.respond(403, "Forbidden", "text/plain", "Invalid stream token")
                    return
                }
                when {
                    method == "GET" && target == "/" ->
                        socket.respond(
                            200, "OK", "text/html; charset=utf-8",
                            if (connectionMode == LiveConnectionMode.USB_ADB) usbViewerPage() else viewerPage()
                        )
                    method == "GET" && ((target == "/usb-stream" &&
                        connectionMode == LiveConnectionMode.USB_ADB) ||
                        target == "/companion") -> {
                        val streamer = usbStreamer?.invoke()
                        val clientKey = headers["sec-websocket-key"]
                        if (streamer == null || clientKey.isNullOrBlank() ||
                            headers["upgrade"]?.contains("websocket", ignoreCase = true) != true
                        ) {
                            socket.respond(400, "Bad Request", "text/plain", "WebSocket upgrade required")
                            return
                        }
                        if (streamer.viewerCount() > 0) {
                            socket.respond(429, "Too Many Requests", "text/plain", "Viewer limit reached")
                            return
                        }
                        val handshake = "HTTP/1.1 101 Switching Protocols\r\n" +
                            "Upgrade: websocket\r\n" +
                            "Connection: Upgrade\r\n" +
                            "Sec-WebSocket-Accept: ${webSocketAcceptKey(clientKey)}\r\n\r\n"
                        socket.getOutputStream().apply {
                            write(handshake.toByteArray(StandardCharsets.US_ASCII))
                            flush()
                        }
                        // Code pairing: issue the trusted token now (only
                        // its hash is stored) and send it as the first
                        // packet, type 22, ahead of Config. Token auth and
                        // legacy clients without a device id get no packet.
                        val initialPacket = companionDecision
                            ?.let { companionAuth?.issueTrustedToken(it) }
                            ?.let { CompanionPairing.trustedTokenPacket(it) }
                        if (streamer.attachViewer(socket, input, initialPacket)) {
                            handedOffToViewer = true
                        }
                        return
                    }
                    method == "GET" && target == "/status" ->
                        socket.respond(
                            200, "OK", "application/json; charset=utf-8",
                            JSONObject().put("connected", viewerCount()).toString()
                        )
                    method == "POST" && target == "/offer" -> {
                        val contentLength = headers["content-length"]?.toIntOrNull()
                        val body = when {
                            contentLength != null && contentLength in 1..1_000_000 ->
                                input.readBody(contentLength, socket, bodyDeadlineNs)
                            headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true ->
                                input.readChunkedBody(1_000_000, socket, bodyDeadlineNs)
                            else -> {
                                socket.respond(400, "Bad Request", "text/plain", "Missing or invalid SDP body")
                                return
                            }
                        }
                        if (body.isEmpty() || body.size > 1_000_000) {
                            socket.respond(413, "Payload Too Large", "text/plain", "Invalid SDP size")
                            return
                        }
                        val offer = body.toString(StandardCharsets.UTF_8)
                        val answer = try {
                            (createAnswer ?: throw IllegalStateException("WebRTC is not available in USB mode"))(offer)
                        } catch (error: IllegalStateException) {
                            if (error.message?.contains("maximum number of viewers") == true) {
                                socket.respond(429, "Too Many Requests", "text/plain", "Viewer limit reached")
                                return
                            }
                            throw error
                        }
                        socket.respond(200, "OK", "application/sdp", answer)
                    }
                    method == "GET" && target == "/favicon.ico" ->
                        socket.respond(204, "No Content", "image/x-icon", "")
                    else -> socket.respond(404, "Not Found", "text/plain", "Not found")
                }
            } catch (error: Exception) {
                if (running.get()) AppLog.w("LanStreamServer", "Request failed", error)
                val message = error.localizedMessage ?: "Stream negotiation failed"
                if (!handedOffToViewer) {
                    try { socket.respond(500, "Internal Server Error", "text/plain", message) } catch (_: Exception) {}
                }
                }
            }
        } finally {
            activeSockets.remove(client)
            if (!handedOffToViewer) {
                try { client.close() } catch (_: Exception) {}
            }
        }
    }

    companion object {
        internal const val MAX_HEADERS = 64
        internal const val MAX_HEADER_BYTES = 32 * 1024
        internal const val HEADER_TIMEOUT_MS = 10_000L
        /** Overall budget for reading one request body. */
        internal const val BODY_TIMEOUT_MS = 20_000L

        /** Milliseconds left until [deadlineNs], or 0 when expired. */
        internal fun remainingMs(deadlineNs: Long, nowNs: Long): Long =
            ((deadlineNs - nowNs) / 1_000_000L).coerceAtLeast(0L)

        /** True when a header block stays inside count/size budgets. */
        internal fun headersWithinLimits(count: Int, totalBytes: Int): Boolean =
            count <= MAX_HEADERS && totalBytes <= MAX_HEADER_BYTES

        const val SHARE_TOKEN_TTL_MS = 5L * 60L * 1_000L

        internal fun constantTimeEquals(candidate: String, expected: String): Boolean =
            MessageDigest.isEqual(
                candidate.toByteArray(StandardCharsets.UTF_8),
                expected.toByteArray(StandardCharsets.UTF_8)
            )

        internal fun shareTokenValid(
            candidate: String?,
            shareToken: String?,
            expiresAtElapsedMs: Long,
            nowElapsedMs: Long
        ): Boolean =
            !candidate.isNullOrEmpty() &&
                shareToken != null &&
                nowElapsedMs < expiresAtElapsedMs &&
                constantTimeEquals(candidate, shareToken)

        /** Camera Link sends no Origin; browsers always do. */
        internal fun companionOriginAllowed(origin: String?): Boolean =
            origin.isNullOrBlank()
    }

    private fun usbViewerPage(): String = """
        <!doctype html>
        <html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
        <title>Live camera (USB)</title><style>
        *{box-sizing:border-box}html,body{width:100%;height:100%;margin:0;background:#000;overflow:hidden}
        canvas{display:block;width:100%;height:100%;object-fit:contain;background:#000}
        #state{position:fixed;inset:auto 0 0;padding:10px;text-align:center;color:#bbb;font:14px system-ui;background:linear-gradient(transparent,#0008)}
        #stats{position:fixed;top:0;right:0;padding:8px 10px;color:#9e9;font:12px ui-monospace,monospace;background:#0008}
        </style></head><body><canvas id="v"></canvas><div id="stats"></div><div id="state">Connecting…</div><script>
        (()=>{const canvas=document.getElementById('v'),ctx=canvas.getContext('2d'),
        state=document.getElementById('state'),stats=document.getElementById('stats');
        const token=new URLSearchParams(location.search).get('token');
        let ws=null,decoder=null,configured='',awaitingKey=true,baseTs=null,retry=0,retryTimer=0;
        let decoded=0,statsAt=performance.now();
        const show=m=>{state.style.display='block';state.textContent=m};
        if(!('VideoDecoder' in window)){show('This browser has no WebCodecs decoder. Open this page in Chrome or Edge on the computer.');return}
        function codecFromConfig(data){
          for(let i=0;i+4<data.length;i++){
            if(data[i]===0&&data[i+1]===0&&data[i+2]===0&&data[i+3]===1&&(data[i+4]&31)===7){
              const hex=b=>b.toString(16).padStart(2,'0');
              return 'avc1.'+hex(data[i+5])+hex(data[i+6])+hex(data[i+7]);
            }
            if(data[i]===0&&data[i+1]===0&&data[i+2]===1&&(data[i+3]&31)===7){
              const hex=b=>b.toString(16).padStart(2,'0');
              return 'avc1.'+hex(data[i+4])+hex(data[i+5])+hex(data[i+6]);
            }
          }
          return 'avc1.640028';
        }
        function configure(packet){
          const view=new DataView(packet);
          const width=view.getUint16(1),height=view.getUint16(3);
          const config=new Uint8Array(packet,6);
          const codec=codecFromConfig(config);
          const signature=codec+'/'+width+'x'+height;
          if(decoder&&configured===signature)return;
          if(decoder){try{decoder.close()}catch(e){}}
          configured=signature;awaitingKey=true;baseTs=null;
          decoder=new VideoDecoder({
            output:frame=>{
              if(canvas.width!==frame.displayWidth||canvas.height!==frame.displayHeight){
                canvas.width=frame.displayWidth;canvas.height=frame.displayHeight;
              }
              ctx.drawImage(frame,0,0);frame.close();decoded++;retry=0;
              state.style.display='none';
              const now=performance.now();
              if(now-statsAt>=1000){
                stats.textContent=canvas.width+'x'+canvas.height+' · '+
                  Math.round(decoded*1000/(now-statsAt))+' fps';
                decoded=0;statsAt=now;
              }
            },
            error:e=>{show('Decoder error: '+e.message);scheduleRetry()}
          });
          decoder.configure({codec:codec,codedWidth:width,codedHeight:height,
            avc:{format:'annexb'},optimizeForLatency:true,hardwareAcceleration:'prefer-hardware'});
        }
        function scheduleRetry(){
          if(retryTimer)return;
          retryTimer=setTimeout(()=>{retryTimer=0;connect()},Math.min(5000,500*(++retry)));
        }
        function connect(){
          if(ws){try{ws.close()}catch(e){}ws=null}
          if(decoder){try{decoder.close()}catch(e){}decoder=null}
          configured='';awaitingKey=true;baseTs=null;
          if(!token){show('Missing stream token');return}
          show('Connecting over USB…');
          const scheme=location.protocol==='https:'?'wss:':'ws:';
          const socket=new WebSocket(scheme+'//'+location.host+'/usb-stream?token='+encodeURIComponent(token));
          ws=socket;socket.binaryType='arraybuffer';
          socket.onmessage=event=>{
            const packet=event.data,view=new DataView(packet),type=view.getUint8(0);
            try{
              if(type===1){configure(packet);return}
              if(!decoder)return;
              const key=type===2;
              if(awaitingKey&&!key)return;
              if(key)awaitingKey=false;
              let ts=Number(view.getBigInt64(1));
              if(baseTs===null)baseTs=ts;
              ts=Math.max(0,ts-baseTs);
              if(decoder.decodeQueueSize>4&&!key){awaitingKey=true;return}
              decoder.decode(new EncodedVideoChunk({
                type:key?'key':'delta',timestamp:ts,data:new Uint8Array(packet,9)
              }));
            }catch(e){show('Stream error: '+e.message);scheduleRetry()}
          };
          socket.onclose=()=>{if(ws===socket){show('USB stream disconnected; reconnecting…');scheduleRetry()}};
          socket.onerror=()=>{try{socket.close()}catch(e){}};
        }
        connect()})();
        </script></body></html>
    """.trimIndent()

    private fun viewerPage(): String = """
        <!doctype html>
        <html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
        <title>Live camera</title><style>
        *{box-sizing:border-box}html,body{width:100%;height:100%;margin:0;background:#000;overflow:hidden}
        video{display:block;width:100%;height:100%;object-fit:contain;background:#000}
        #state{position:fixed;inset:auto 0 0;padding:10px;text-align:center;color:#bbb;font:14px system-ui;background:linear-gradient(transparent,#0008)}
        </style></head><body><video id="v" autoplay playsinline></video><div id="state">Connecting…</div>
        <audio id="a" autoplay></audio><script>
        (()=>{const video=document.getElementById('v'),audio=document.getElementById('a'),state=document.getElementById('state');
        video.muted=true;const token=new URLSearchParams(location.search).get('token');let pc=null,retry=0,retryTimer=0;
        const playAudio=()=>audio.play().then(()=>{if(video.readyState>=2)state.style.display='none'});
        document.addEventListener('pointerdown',()=>{if(audio.srcObject)playAudio().catch(()=>{})});
        video.onloadeddata=()=>{state.style.display='none';retry=0};
        video.onwaiting=()=>show('Waiting for live frames…');
        video.onerror=()=>show('The browser could not decode the video');
        const waitIce=peer=>new Promise((resolve,reject)=>{if(peer.iceGatheringState==='complete')return resolve();
        const timeout=setTimeout(()=>{peer.removeEventListener('icegatheringstatechange',changed);reject(Error('ICE candidate gathering timed out'))},10000);
        const changed=()=>{if(peer.iceGatheringState==='complete'){clearTimeout(timeout);peer.removeEventListener('icegatheringstatechange',changed);resolve()}};
        peer.addEventListener('icegatheringstatechange',changed)});
        const show=message=>{state.style.display='block';state.textContent=message};
        const scheduleRetry=message=>{show(message);if(retryTimer)return;
        retryTimer=setTimeout(()=>{retryTimer=0;connect()},Math.min(5000,500*(++retry)))};
        async function connect(){let current=null;try{if(!token)throw Error('Missing stream token');
        show('Connecting…');video.srcObject=null;        audio.srcObject=null;if(pc){pc.close();pc=null}current=new RTCPeerConnection({iceServers:[]});pc=current;
        current.addTransceiver('video',{direction:'recvonly'});current.addTransceiver('audio',{direction:'recvonly'});
        current.ontrack=e=>{const stream=e.streams[0]||new MediaStream([e.track]);
        if(e.track.kind==='audio'){audio.srcObject=stream;playAudio().catch(()=>show('Tap the video once to enable microphone audio'))}
        else{video.srcObject=stream;show('Connected; waiting for video frames…');
        video.play().catch(error=>show('Video playback failed: '+(error.message||'autoplay is blocked')))}};
        current.onconnectionstatechange=()=>{if(current!==pc)return;
        if(current.connectionState==='connected'&&video.readyState<2)show('Connected; waiting for video frames…');
        if(current.connectionState==='failed'||current.connectionState==='disconnected'||current.connectionState==='closed')scheduleRetry('Connection lost; reconnecting…')};
        await current.setLocalDescription(await current.createOffer());await waitIce(current);
        const response=await fetch('/offer?token='+encodeURIComponent(token),{method:'POST',headers:{'Content-Type':'application/sdp'},body:current.localDescription.sdp});
        if(!response.ok)throw Error('Signaling HTTP '+response.status+': '+(await response.text()));
        await current.setRemoteDescription({type:'answer',sdp:await response.text()});
        }catch(e){if(current&&current===pc){current.close();pc=null}
        scheduleRetry('Stream unavailable: '+(e.message||'signaling failed'))}}
        connect()})();
        </script></body></html>
    """.trimIndent()

    /**
     * Arms [socket]'s read timeout from the overall [deadlineNs] before
     * every primitive read, so trickling bytes cannot extend the total
     * budget the way a fixed per-read timeout would.
     */
    private fun armBodyDeadline(socket: Socket, deadlineNs: Long) {
        val remaining = remainingMs(deadlineNs, System.nanoTime())
        if (remaining <= 0L) {
            throw java.net.SocketTimeoutException("HTTP body deadline exceeded")
        }
        socket.soTimeout = remaining.coerceIn(1L, BODY_TIMEOUT_MS).toInt()
    }

    private fun BufferedInputStream.readHeaderLine(
        socket: Socket? = null,
        deadlineNs: Long = 0L
    ): String? {
        val output = ByteArrayOutputStream()
        while (output.size() <= 8192) {
            if (socket != null) armBodyDeadline(socket, deadlineNs)
            val value = read()
            if (value < 0) return if (output.size() == 0) null else output.toString("UTF-8")
            if (value == '\n'.code) break
            if (value != '\r'.code) output.write(value)
        }
        require(output.size() <= 8192) { "HTTP header line is too large" }
        return output.toString("UTF-8")
    }

    private fun BufferedInputStream.readBody(
        length: Int,
        socket: Socket,
        deadlineNs: Long
    ): ByteArray {
        val body = ByteArray(length)
        var offset = 0
        while (offset < length) {
            armBodyDeadline(socket, deadlineNs)
            val count = read(body, offset, length - offset)
            if (count < 0) throw IllegalArgumentException("Incomplete HTTP body")
            offset += count
        }
        return body
    }

    private fun BufferedInputStream.readChunkedBody(
        maxBytes: Int,
        socket: Socket,
        deadlineNs: Long
    ): ByteArray {
        val output = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readHeaderLine(socket, deadlineNs)
                ?: throw IllegalArgumentException("Incomplete chunked SDP body")
            val size = sizeLine.substringBefore(';').trim().toIntOrNull(16)
                ?: throw IllegalArgumentException("Invalid chunk size")
            if (size == 0) {
                while (readHeaderLine(socket, deadlineNs)?.isNotEmpty() == true) Unit
                return output.toByteArray()
            }
            require(size in 1..(maxBytes - output.size())) { "SDP body is too large" }
            output.write(readBody(size, socket, deadlineNs))
            armBodyDeadline(socket, deadlineNs)
            val cr = read()
            armBodyDeadline(socket, deadlineNs)
            val lf = read()
            require(cr == '\r'.code && lf == '\n'.code) { "Invalid chunk delimiter" }
        }
    }

    private fun Socket.respond(code: Int, reason: String, contentType: String, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val headers = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        getOutputStream().apply {
            write(headers.toByteArray(StandardCharsets.US_ASCII))
            write(bytes)
            flush()
        }
    }
}
