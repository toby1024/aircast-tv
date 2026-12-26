package com.aircast.tv;

import android.util.Base64;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

/**
 * Ultra-lightweight pure-Java HTTP/HTTPS + RFC 6455 WebSocket server for Chrome/Edge/Android
 * zero-app screen mirroring and video URL casting over LAN.
 */
public final class WebCastServer {
    private static final String TAG = "WebCastServer";
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int MAX_WS_FRAME_BYTES = 4 * 1024 * 1024;

    public interface WebCastListener {
        void onWebMediaLoad(String url, float startSec);
        void onWebMediaPlay();
        void onWebMediaPause();
        void onWebMediaSeek(float posSec);
        void onWebMediaStop();
        void onWebQueryStatus(double[] outInfo);
        void onWebMirrorConnected(String clientName);
        void onWebMirrorFrame(byte[] jpegBytes);
        void onWebMirrorDisconnected();
    }

    private final WebCastListener listener;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Set<Socket> activeSockets = Collections.newSetFromMap(new ConcurrentHashMap<>());

    private ServerSocket httpServer;
    private SSLServerSocket httpsServer;
    private Thread httpThread;
    private Thread httpsThread;

    private int httpPort = -1;
    private int httpsPort = -1;
    private String receiverName = "AirCast TV";
    private String lanIp = "0.0.0.0";

    public WebCastServer(WebCastListener listener) {
        this.listener = listener;
    }

    public int getHttpPort() {
        return httpPort;
    }

    public int getHttpsPort() {
        return httpsPort;
    }

    public boolean start(String name, String ip, File p12File, String password) {
        stop();
        this.receiverName = (name != null && !name.trim().isEmpty()) ? name.trim() : "AirCast TV";
        this.lanIp = (ip != null && !ip.isEmpty()) ? ip : "0.0.0.0";

        httpServer = bindHttpPort(8088, 8095);
        if (httpServer != null) {
            httpPort = httpServer.getLocalPort();
        }

        if (p12File != null && p12File.exists()) {
            try {
                SSLContext sslCtx = loadSslContext(p12File, password);
                httpsServer = bindHttpsPort(sslCtx, 8443, 8450);
                if (httpsServer != null) {
                    httpsPort = httpsServer.getLocalPort();
                }
            } catch (Exception e) {
                Log.w(TAG, "HTTPS WebCast init failed, HTTP-only mode", e);
            }
        }

        if (httpServer == null && httpsServer == null) {
            return false;
        }

        running.set(true);
        if (httpServer != null) {
            httpThread = new Thread(() -> acceptLoop(httpServer, false), "WebCast-HTTP");
            httpThread.setDaemon(true);
            httpThread.start();
        }
        if (httpsServer != null) {
            httpsThread = new Thread(() -> acceptLoop(httpsServer, true), "WebCast-HTTPS");
            httpsThread.setDaemon(true);
            httpsThread.start();
        }
        Log.i(TAG, "WebCast started: HTTP=" + httpPort + " HTTPS=" + httpsPort);
        return true;
    }

    public void stop() {
        running.set(false);
        closeQuietly(httpServer);
        httpServer = null;
        closeQuietly(httpsServer);
        httpsServer = null;
        for (Socket s : activeSockets) {
            closeQuietly(s);
        }
        activeSockets.clear();
        if (httpThread != null) {
            httpThread.interrupt();
            httpThread = null;
        }
        if (httpsThread != null) {
            httpsThread.interrupt();
            httpsThread = null;
        }
        httpPort = -1;
        httpsPort = -1;
    }

    public void disconnectMirrorClients() {
        for (Socket s : activeSockets) {
            closeQuietly(s);
        }
        activeSockets.clear();
    }

    private SSLContext loadSslContext(File p12File, String password) throws Exception {
        char[] pass = password.toCharArray();
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream fis = new FileInputStream(p12File)) {
            ks.load(fis, pass);
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, pass);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        return ctx;
    }

    private static ServerSocket bindHttpPort(int minPort, int maxPort) {
        for (int port = minPort; port <= maxPort; port++) {
            try {
                ServerSocket ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(port));
                return ss;
            } catch (IOException ignored) {
            }
        }
        return null;
    }

    private static SSLServerSocket bindHttpsPort(SSLContext ctx, int minPort, int maxPort) {
        for (int port = minPort; port <= maxPort; port++) {
            try {
                SSLServerSocket ss = (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(port));
                ss.setNeedClientAuth(false);
                return ss;
            } catch (IOException ignored) {
            }
        }
        return null;
    }

    private void acceptLoop(ServerSocket server, boolean isTls) {
        while (running.get() && !server.isClosed()) {
            try {
                final Socket client = server.accept();
                client.setTcpNoDelay(true);
                client.setSoTimeout(15000);
                activeSockets.add(client);
                Thread t = new Thread(() -> handleConnection(client, isTls), "WebCast-Conn");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (running.get()) {
                    Log.d(TAG, "Accept ended: " + e.getMessage());
                }
            }
        }
    }

    private void handleConnection(Socket socket, boolean isTls) {
        try {
            if (isTls && socket instanceof SSLSocket) {
                ((SSLSocket) socket).startHandshake();
            }
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream(), 16384);
            OutputStream out = socket.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) {
                return;
            }
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                return;
            }
            String method = parts[0];
            String path = parts[1];
            int qIdx = path.indexOf('?');
            if (qIdx >= 0) {
                path = path.substring(0, qIdx);
            }

            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                            line.substring(colon + 1).trim());
                }
            }

            if ("/ws".equals(path) && "websocket".equalsIgnoreCase(headers.get("upgrade"))) {
                handleWebSocket(socket, in, out, headers);
                return;
            }

            int contentLength = 0;
            String cl = headers.get("content-length");
            if (cl != null) {
                try {
                    contentLength = Math.max(0, Math.min(256 * 1024, Integer.parseInt(cl)));
                } catch (NumberFormatException ignored) {
                }
            }
            byte[] body = new byte[contentLength];
            if (contentLength > 0) {
                new DataInputStream(in).readFully(body);
            }

            routeHttp(method, path, body, out);
        } catch (Exception ignored) {
        } finally {
            activeSockets.remove(socket);
            closeQuietly(socket);
        }
    }

    private void routeHttp(String method, String path, byte[] body, OutputStream out) throws Exception {
        if ("OPTIONS".equals(method)) {
            writeResponse(out, "204 No Content", "text/plain", new byte[0]);
            return;
        }
        if ("GET".equals(method) && ("/".equals(path) || "/index.html".equals(path))) {
            byte[] html = buildLandingHtml().getBytes(StandardCharsets.UTF_8);
            writeResponse(out, "200 OK", "text/html; charset=utf-8", html);
            return;
        }
        if ("GET".equals(method) && "/setup/eureka_info".equals(path)) {
            JSONObject info = new JSONObject();
            info.put("name", receiverName);
            info.put("ip_address", lanIp);
            info.put("cast_build_revision", "AirCastTV-1.0");
            info.put("connected", true);
            writeResponse(out, "200 OK", "application/json; charset=utf-8",
                    info.toString().getBytes(StandardCharsets.UTF_8));
            return;
        }
        if ("GET".equals(method) && "/api/cast/status".equals(path)) {
            double[] st = new double[]{-1.0, -1.0, 0.0};
            if (listener != null) {
                listener.onWebQueryStatus(st);
            }
            JSONObject j = new JSONObject();
            j.put("active", st[0] >= 0);
            j.put("duration", Math.max(0.0, st[0]));
            j.put("position", Math.max(0.0, st[1]));
            j.put("playing", st[2] > 0.5);
            writeResponse(out, "200 OK", "application/json; charset=utf-8",
                    j.toString().getBytes(StandardCharsets.UTF_8));
            return;
        }
        if ("POST".equals(method) && "/api/cast/play".equals(path)) {
            JSONObject req = new JSONObject(new String(body, StandardCharsets.UTF_8));
            String url = req.optString("url", "").trim();
            float startSec = (float) req.optDouble("startSec", 0.0);
            if (url.isEmpty()) {
                writeResponse(out, "400 Bad Request", "application/json",
                        "{\"ok\":false,\"error\":\"empty url\"}".getBytes(StandardCharsets.UTF_8));
                return;
            }
            if (listener != null) {
                listener.onWebMediaLoad(url, startSec);
            }
            writeResponse(out, "200 OK", "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
            return;
        }
        if ("POST".equals(method) && "/api/cast/pause".equals(path)) {
            if (listener != null) listener.onWebMediaPause();
            writeResponse(out, "200 OK", "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
            return;
        }
        if ("POST".equals(method) && "/api/cast/resume".equals(path)) {
            if (listener != null) listener.onWebMediaPlay();
            writeResponse(out, "200 OK", "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
            return;
        }
        if ("POST".equals(method) && "/api/cast/seek".equals(path)) {
            JSONObject req = new JSONObject(new String(body, StandardCharsets.UTF_8));
            float posSec = (float) req.optDouble("positionSec", 0.0);
            if (listener != null) listener.onWebMediaSeek(Math.max(0f, posSec));
            writeResponse(out, "200 OK", "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
            return;
        }
        if ("POST".equals(method) && "/api/cast/stop".equals(path)) {
            if (listener != null) listener.onWebMediaStop();
            writeResponse(out, "200 OK", "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
            return;
        }
        writeResponse(out, "404 Not Found", "text/plain", "Not Found".getBytes(StandardCharsets.UTF_8));
    }

    private void handleWebSocket(Socket socket, InputStream in, OutputStream out,
                                 Map<String, String> headers) throws Exception {
        String key = headers.get("sec-websocket-key");
        if (key == null || key.isEmpty()) {
            return;
        }
        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        byte[] digest = sha1.digest((key + WS_GUID).getBytes(StandardCharsets.US_ASCII));
        String accept = Base64.encodeToString(digest, Base64.NO_WRAP);

        String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.US_ASCII));
        out.flush();

        socket.setSoTimeout(30000);
        String clientIp = socket.getInetAddress() != null ? socket.getInetAddress().getHostAddress() : "Chrome";
        if (listener != null) {
            listener.onWebMirrorConnected("Browser (" + clientIp + ")");
        }

        DataInputStream dis = new DataInputStream(in);
        try {
            while (running.get() && !socket.isClosed()) {
                int b0 = dis.read();
                if (b0 < 0) break;
                int b1 = dis.read();
                if (b1 < 0) break;

                int opcode = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) {
                    len = dis.readUnsignedShort();
                } else if (len == 127) {
                    len = dis.readLong();
                }
                if (len < 0 || len > MAX_WS_FRAME_BYTES) {
                    break;
                }
                byte[] mask = new byte[4];
                if (masked) {
                    dis.readFully(mask);
                }
                byte[] payload = new byte[(int) len];
                if (len > 0) {
                    dis.readFully(payload);
                    if (masked) {
                        for (int i = 0; i < payload.length; i++) {
                            payload[i] ^= mask[i & 3];
                        }
                    }
                }
                if (opcode == 0x8) {
                    // Close
                    break;
                } else if (opcode == 0x9) {
                    // Ping -> Pong
                    out.write(0x8A);
                    out.write(0);
                    out.flush();
                } else if (opcode == 0x2 && payload.length > 0) {
                    if (listener != null) {
                        listener.onWebMirrorFrame(payload);
                    }
                }
            }
        } finally {
            if (listener != null) {
                listener.onWebMirrorDisconnected();
            }
        }
    }

    private static void writeResponse(OutputStream out, String status, String contentType, byte[] body)
            throws IOException {
        String header = "HTTP/1.1 " + status + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Access-Control-Allow-Headers: Content-Type\r\n"
                + "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.US_ASCII));
        if (body.length > 0) {
            out.write(body);
        }
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(128);
        int prev = -1;
        int cur;
        while ((cur = in.read()) != -1) {
            if (cur == '\n') {
                byte[] bytes = bos.toByteArray();
                int len = bytes.length;
                if (len > 0 && prev == '\r') {
                    len--;
                }
                return new String(bytes, 0, len, StandardCharsets.US_ASCII);
            }
            bos.write(cur);
            prev = cur;
            if (bos.size() > 8192) {
                throw new IOException("Header line too long");
            }
        }
        return bos.size() > 0 ? bos.toString("US-ASCII") : null;
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
            }
        }
    }

    private String buildLandingHtml() {
        String httpsUrl = httpsPort > 0 ? ("https://" + lanIp + ":" + httpsPort) : "";
        String safeName = receiverName.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        return "<!doctype html><html lang='zh-CN'><head><meta charset='utf-8'>"
                + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                + "<title>" + safeName + " - WebCast</title>"
                + "<style>"
                + "body{margin:0;background:#0d1117;color:#e6edf3;font-family:-apple-system,BlinkMacSystemFont,sans-serif;padding:20px;}"
                + ".wrap{max-width:680px;margin:0 auto;}"
                + "h1{font-size:24px;margin:0 0 6px;} .sub{color:#8b949e;font-size:14px;margin-bottom:20px;}"
                + ".card{background:#161b22;border:1px solid #30363d;border-radius:14px;padding:18px;margin-bottom:16px;}"
                + ".card h2{font-size:17px;margin:0 0 10px;color:#58a6ff;}"
                + "input{width:100%;box-sizing:border-box;background:#0d1117;border:1px solid #30363d;color:#fff;padding:12px;border-radius:10px;font-size:15px;margin-bottom:12px;}"
                + ".row{display:flex;gap:10px;flex-wrap:wrap;}"
                + "button,a.btn{background:#238636;color:#fff;border:none;border-radius:10px;padding:11px 16px;font-size:15px;font-weight:600;cursor:pointer;text-decoration:none;display:inline-block;}"
                + "button.sec{background:#21262d;border:1px solid #30363d;} button.red{background:#da3633;}"
                + ".warn{background:#2d200a;border:1px solid #9e6a03;color:#f2cc60;padding:12px;border-radius:10px;font-size:13px;margin-bottom:12px;line-height:1.5;}"
                + "#st{color:#8b949e;font-size:13px;margin-top:10px;}"
                + "</style></head><body><div class='wrap'>"
                + "<h1>" + safeName + "</h1>"
                + "<div class='sub'>AirCast TV 局域网网页投屏 · 支持 Chrome / Edge / Android 免装 App</div>"
                + "<div class='card'><h2>1. 电脑浏览器屏幕镜像（Chrome / Edge）</h2>"
                + "<div id='secWarn' class='warn' style='display:none'>浏览器安全策略要求 HTTPS 才能捕获屏幕。请点击下方按钮切换到 HTTPS（首次提示证书风险时点“高级 → 继续访问”即可）：<br><br>"
                + "<a class='btn' href='" + httpsUrl + "'>切换到 HTTPS 安全模式 (" + httpsUrl + ")</a></div>"
                + "<div class='row'>"
                + "<button id='btnMirror' onclick='startMirror()'>开始屏幕镜像</button>"
                + "<button class='red' onclick='stopMirror()'>断开镜像</button>"
                + "</div><div id='mirrorSt' style='color:#8b949e;font-size:13px;margin-top:10px;'>待机中</div></div>"
                + "<div class='card'><h2>2. 在线视频链接投屏（HLS .m3u8 / MP4）</h2>"
                + "<input id='vurl' placeholder='粘贴视频直链 (https://.../video.mp4 或 .m3u8)'>"
                + "<div class='row'>"
                + "<button onclick='castPlay()'>投屏播放</button>"
                + "<button class='sec' onclick='api(\"/api/cast/pause\")'>暂停</button>"
                + "<button class='sec' onclick='api(\"/api/cast/resume\")'>继续</button>"
                + "<button class='sec' onclick='seekBy(-15)'>-15s</button>"
                + "<button class='sec' onclick='seekBy(15)'>+15s</button>"
                + "<button class='red' onclick='api(\"/api/cast/stop\")'>停止</button>"
                + "</div><div id='st'>当前状态：空闲</div></div>"
                + "</div><script>"
                + "let curPos=0, ws=null, stream=null, timer=null;"
                + "if(!window.isSecureContext && '" + httpsUrl + "'){document.getElementById('secWarn').style.display='block';}"
                + "async function api(p,b){await fetch(p,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(b||{})});poll();}"
                + "function castPlay(){const u=document.getElementById('vurl').value.trim();if(u)api('/api/cast/play',{url:u,startSec:0});}"
                + "function seekBy(d){api('/api/cast/seek',{positionSec:Math.max(0,curPos+d)});}"
                + "async function poll(){try{const r=await fetch('/api/cast/status');const j=await r.json();curPos=j.position||0;"
                + "document.getElementById('st').textContent=j.active?((j.playing?'播放中 ':'已暂停 ')+Math.floor(curPos)+'s / '+Math.floor(j.duration||0)+'s'):'当前状态：空闲';}catch(e){}}"
                + "setInterval(poll,2000);poll();"
                + "async function startMirror(){"
                + "if(!navigator.mediaDevices||!navigator.mediaDevices.getDisplayMedia){document.getElementById('mirrorSt').textContent='当前环境不支持屏幕捕获，请切换到 HTTPS 并在桌面 Chrome/Edge 中打开';return;}"
                + "try{stream=await navigator.mediaDevices.getDisplayMedia({video:{width:{ideal:1280},height:{ideal:720},frameRate:{ideal:20}},audio:false});"
                + "const v=document.createElement('video');v.srcObject=stream;v.muted=true;await v.play();"
                + "const c=document.createElement('canvas');const ctx=c.getContext('2d');"
                + "const proto=location.protocol==='https:'?'wss://':'ws://';"
                + "ws=new WebSocket(proto+location.host+'/ws');ws.binaryType='arraybuffer';"
                + "ws.onopen=()=>{document.getElementById('mirrorSt').textContent='镜像推流中...';let busy=false;"
                + "timer=setInterval(()=>{if(!ws||ws.readyState!==1||busy||ws.bufferedAmount>450000||!v.videoWidth)return;"
                + "const scale=Math.min(1,1280/v.videoWidth);c.width=Math.round(v.videoWidth*scale);c.height=Math.round(v.videoHeight*scale);"
                + "ctx.drawImage(v,0,0,c.width,c.height);busy=true;"
                + "c.toBlob(b=>{if(b&&ws&&ws.readyState===1){b.arrayBuffer().then(ab=>{if(ws&&ws.readyState===1)ws.send(ab);busy=false;}).catch(()=>{busy=false;});}else{busy=false;}},'image/jpeg',0.72);},50);};"
                + "ws.onclose=()=>stopMirror();stream.getVideoTracks()[0].onended=()=>stopMirror();"
                + "}catch(e){document.getElementById('mirrorSt').textContent='已取消或失败: '+e.message;}}"
                + "function stopMirror(){if(timer){clearInterval(timer);timer=null;}if(ws){try{ws.close();}catch(e){}ws=null;}if(stream){stream.getTracks().forEach(t=>t.stop());stream=null;}document.getElementById('mirrorSt').textContent='已断开';}"
                + "</script></body></html>";
    }
}
