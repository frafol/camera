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
    private val createAnswer: (String) -> String,
    private val viewerCount: () -> Int,
    private val onFailure: (String) -> Unit,
    private val connectionMode: LiveConnectionMode = LiveConnectionMode.WIFI
) {
    private val running = AtomicBoolean(false)
    private val clients: ExecutorService = Executors.newFixedThreadPool(4)
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val token = ByteArray(24).also { SecureRandom().nextBytes(it) }
        .let { Base64.encodeToString(it, Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING) }
    @Volatile private var socket: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null

    @Synchronized
    fun start(): LanStreamEndpoint {
        check(!running.get()) { "LAN server is already running" }
        val address = LanAddressProvider.localIpv4(connectionMode)
            ?: throw IllegalStateException(
                if (connectionMode == LiveConnectionMode.USB_TETHERING) {
                    "USB tethering is not active. Connect the cable and enable USB tethering in Android settings."
                } else {
                    "No local IPv4 network is available"
                }
            )
        val server = ServerSocket(port, 16, InetAddress.getByName("0.0.0.0"))
        socket = server
        running.set(true)
        acceptThread = Thread({ acceptLoop(server) }, "LiveLanHttp").apply {
            isDaemon = true
            start()
        }
        return LanStreamEndpoint(address, port, token)
    }

    @Synchronized
    fun stop() {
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
        try {
            client.use { socket ->
                try {
                val input = BufferedInputStream(socket.getInputStream())
                val requestLine = input.readHeaderLine() ?: return
                val parts = requestLine.split(' ', limit = 3)
                if (parts.size < 2) {
                    socket.respond(400, "Bad Request", "text/plain", "Invalid request")
                    return
                }
                val method = parts[0]
                val rawTarget = parts[1]
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = input.readHeaderLine() ?: break
                    if (line.isEmpty()) break
                    val split = line.indexOf(':')
                    if (split > 0) headers[line.substring(0, split).trim().lowercase()] =
                        line.substring(split + 1).trim()
                }
                val target = rawTarget.substringBefore('?')
                val query = rawTarget.substringAfter('?', "")
                    .split('&')
                    .filter { it.isNotBlank() }
                    .mapNotNull { item ->
                        val pair = item.split('=', limit = 2)
                        if (pair.size == 2) URLDecoder.decode(pair[0], "UTF-8") to URLDecoder.decode(pair[1], "UTF-8")
                        else null
                    }.toMap()
                if (query["token"] != token) {
                    socket.respond(403, "Forbidden", "text/plain", "Invalid stream token")
                    return
                }
                when {
                    method == "GET" && target == "/" ->
                        socket.respond(200, "OK", "text/html; charset=utf-8", viewerPage())
                    method == "GET" && target == "/status" ->
                        socket.respond(
                            200, "OK", "application/json; charset=utf-8",
                            JSONObject().put("connected", viewerCount()).toString()
                        )
                    method == "POST" && target == "/offer" -> {
                        val contentLength = headers["content-length"]?.toIntOrNull()
                        val body = when {
                            contentLength != null && contentLength in 1..1_000_000 ->
                                input.readBody(contentLength)
                            headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true ->
                                input.readChunkedBody(1_000_000)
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
                            createAnswer(offer)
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
                try { socket.respond(500, "Internal Server Error", "text/plain", message) } catch (_: Exception) {}
                }
            }
        } finally {
            activeSockets.remove(client)
        }
    }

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
        if(current.connectionState==='failed'||current.connectionState==='disconnected')scheduleRetry('Connection lost; reconnecting…')};
        await current.setLocalDescription(await current.createOffer());await waitIce(current);
        const response=await fetch('/offer?token='+encodeURIComponent(token),{method:'POST',headers:{'Content-Type':'application/sdp'},body:current.localDescription.sdp});
        if(!response.ok)throw Error('Signaling HTTP '+response.status+': '+(await response.text()));
        await current.setRemoteDescription({type:'answer',sdp:await response.text()});
        }catch(e){if(current&&current===pc){current.close();pc=null}
        scheduleRetry('Stream unavailable: '+(e.message||'signaling failed'))}}
        connect()})();
        </script></body></html>
    """.trimIndent()

    private fun BufferedInputStream.readHeaderLine(): String? {
        val output = ByteArrayOutputStream()
        while (output.size() <= 8192) {
            val value = read()
            if (value < 0) return if (output.size() == 0) null else output.toString("UTF-8")
            if (value == '\n'.code) break
            if (value != '\r'.code) output.write(value)
        }
        require(output.size() <= 8192) { "HTTP header line is too large" }
        return output.toString("UTF-8")
    }

    private fun BufferedInputStream.readBody(length: Int): ByteArray {
        val body = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = read(body, offset, length - offset)
            if (count < 0) throw IllegalArgumentException("Incomplete HTTP body")
            offset += count
        }
        return body
    }

    private fun BufferedInputStream.readChunkedBody(maxBytes: Int): ByteArray {
        val output = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readHeaderLine() ?: throw IllegalArgumentException("Incomplete chunked SDP body")
            val size = sizeLine.substringBefore(';').trim().toIntOrNull(16)
                ?: throw IllegalArgumentException("Invalid chunk size")
            if (size == 0) {
                while (readHeaderLine()?.isNotEmpty() == true) Unit
                return output.toByteArray()
            }
            require(size in 1..(maxBytes - output.size())) { "SDP body is too large" }
            output.write(readBody(size))
            require(read() == '\r'.code && read() == '\n'.code) { "Invalid chunk delimiter" }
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
