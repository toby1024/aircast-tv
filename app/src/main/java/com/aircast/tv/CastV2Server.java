package com.aircast.tv;

import android.content.Context;
import android.media.AudioManager;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

/**
 * Lightweight pure-Java Google Cast (CastV2) receiver server.
 * Advertises _googlecast._tcp via Android NsdManager, speaks TLS + CastMessage protobuf,
 * and drives playback of Default Media Receiver (CC1AD845) URLs on MainActivity's MediaPlayer.
 */
public final class CastV2Server {
    private static final String TAG = "CastV2Server";
    private static final String SERVICE_TYPE = "_googlecast._tcp.";
    private static final String DEFAULT_APP_ID = "CC1AD845";

    private static final String NS_CONNECTION = "urn:x-cast:com.google.cast.tp.connection";
    private static final String NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat";
    private static final String NS_DEVICEAUTH = "urn:x-cast:com.google.cast.tp.deviceauth";
    private static final String NS_RECEIVER = "urn:x-cast:com.google.cast.receiver";
    private static final String NS_MEDIA = "urn:x-cast:com.google.cast.media";

    public interface CastListener {
        void onCastMediaLoad(String url, float startPosSec, String title);
        void onCastMediaPlay();
        void onCastMediaPause();
        void onCastMediaSeek(float posSec);
        void onCastMediaStop();
        void onCastQueryStatus(double[] outInfo);
    }

    private final Context appContext;
    private final CastListener listener;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Set<SSLSocket> activeClients = Collections.newSetFromMap(new ConcurrentHashMap<>());

    private SSLServerSocket serverSocket;
    private Thread acceptThread;
    private NsdManager nsdManager;
    private NsdManager.RegistrationListener nsdRegListener;

    private PrivateKey privateKey;
    private byte[] certDerBytes;
    private int boundPort = -1;
    private String receiverName = "AirCast TV";
    private String deviceUuid;

    // Virtual active Cast session state
    private final Object sessionLock = new Object();
    private String activeAppId = null;
    private String activeSessionId = null;
    private String activeTransportId = null;
    private String activeContentId = null;
    private String activeContentType = "video/mp4";
    private String activeTitle = "AirCast TV";
    private int mediaSessionId = 1;

    public CastV2Server(Context context, CastListener listener) {
        this.appContext = context.getApplicationContext();
        this.listener = listener;
    }

    public int getBoundPort() {
        return boundPort;
    }

    public int start(String name, String macHex, File p12File, File derFile, String password) {
        stop();
        this.receiverName = (name != null && !name.trim().isEmpty()) ? name.trim() : "AirCast TV";
        this.deviceUuid = buildDeviceUuid(macHex);

        try {
            SSLContext sslCtx = loadSslContext(p12File, derFile, password);
            SSLServerSocket ss = bindPort(sslCtx, 8009, 8019);
            if (ss == null) {
                Log.e(TAG, "Unable to bind any CastV2 port in 8009..8019");
                return -1;
            }
            this.serverSocket = ss;
            this.boundPort = ss.getLocalPort();
            this.running.set(true);

            registerMdns(this.receiverName, macHex, this.boundPort);

            acceptThread = new Thread(this::acceptLoop, "CastV2-Accept");
            acceptThread.setDaemon(true);
            acceptThread.start();
            Log.i(TAG, "CastV2 receiver started on TLS port " + this.boundPort);
            return this.boundPort;
        } catch (Exception e) {
            Log.e(TAG, "Failed to start CastV2 server", e);
            stop();
            return -1;
        }
    }

    public void stop() {
        running.set(false);
        unregisterMdns();

        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            serverSocket = null;
        }
        for (SSLSocket s : activeClients) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
        activeClients.clear();
        if (acceptThread != null) {
            acceptThread.interrupt();
            acceptThread = null;
        }
        synchronized (sessionLock) {
            activeAppId = null;
            activeSessionId = null;
            activeTransportId = null;
            activeContentId = null;
        }
        boundPort = -1;
    }

    public void notifyMediaStoppedFromTv() {
        synchronized (sessionLock) {
            activeContentId = null;
            activeAppId = null;
            activeSessionId = null;
            activeTransportId = null;
        }
    }

    private SSLContext loadSslContext(File p12File, File derFile, String password) throws Exception {
        char[] passChars = password.toCharArray();
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream fis = new FileInputStream(p12File)) {
            ks.load(fis, passChars);
        }
        Enumeration<String> aliases = ks.aliases();
        if (aliases.hasMoreElements()) {
            String alias = aliases.nextElement();
            this.privateKey = (PrivateKey) ks.getKey(alias, passChars);
        }
        this.certDerBytes = readAllBytes(derFile);

        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, passChars);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        return ctx;
    }

    private static SSLServerSocket bindPort(SSLContext ctx, int minPort, int maxPort) {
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

    private void registerMdns(String friendlyName, String macHex, int port) {
        try {
            nsdManager = (NsdManager) appContext.getSystemService(Context.NSD_SERVICE);
            if (nsdManager == null) {
                return;
            }
            NsdServiceInfo info = new NsdServiceInfo();
            String safeInstance = friendlyName.replaceAll("[^A-Za-z0-9 _-]", "").trim();
            if (safeInstance.isEmpty()) {
                safeInstance = "AirCast-TV";
            }
            info.setServiceName(safeInstance + "-" + deviceUuid.substring(0, 6));
            info.setServiceType(SERVICE_TYPE);
            info.setPort(port);
            info.setAttribute("id", deviceUuid);
            info.setAttribute("cd", deviceUuid.substring(0, 16));
            info.setAttribute("rm", "");
            info.setAttribute("ve", "05");
            info.setAttribute("md", "AirCast TV");
            info.setAttribute("ic", "/setup/icon.png");
            info.setAttribute("fn", friendlyName);
            info.setAttribute("ca", "5");
            info.setAttribute("st", "0");
            info.setAttribute("bs", macHex != null ? macHex : "FA8FCA000001");
            info.setAttribute("nf", "1");
            info.setAttribute("rs", "");

            nsdRegListener = new NsdManager.RegistrationListener() {
                @Override
                public void onServiceRegistered(NsdServiceInfo serviceInfo) {
                    Log.i(TAG, "mDNS registered: " + serviceInfo.getServiceName() + " on port " + port);
                }

                @Override
                public void onRegistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
                    Log.w(TAG, "mDNS registration failed: " + errorCode);
                }

                @Override
                public void onServiceUnregistered(NsdServiceInfo serviceInfo) {
                }

                @Override
                public void onUnregistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
                }
            };
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, nsdRegListener);
        } catch (Exception e) {
            Log.w(TAG, "mDNS register error", e);
        }
    }

    private void unregisterMdns() {
        if (nsdManager != null && nsdRegListener != null) {
            try {
                nsdManager.unregisterService(nsdRegListener);
            } catch (Exception ignored) {
            }
            nsdRegListener = null;
        }
    }

    private void acceptLoop() {
        while (running.get() && serverSocket != null && !serverSocket.isClosed()) {
            try {
                final SSLSocket client = (SSLSocket) serverSocket.accept();
                client.setTcpNoDelay(true);
                client.setSoTimeout(30000);
                activeClients.add(client);
                Thread t = new Thread(() -> handleClient(client), "CastV2-Client");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (running.get()) {
                    Log.w(TAG, "Accept error: " + e.getMessage());
                }
            }
        }
    }

    private void handleClient(SSLSocket socket) {
        try {
            socket.startHandshake();
            DataInputStream in = new DataInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();

            while (running.get() && !socket.isClosed()) {
                int len;
                try {
                    len = in.readInt();
                } catch (IOException e) {
                    break;
                }
                if (len <= 0 || len > 1024 * 1024) {
                    break;
                }
                byte[] buf = new byte[len];
                in.readFully(buf);

                CastMessage msg = CastMessage.parse(buf);
                if (msg == null || msg.namespace == null) {
                    continue;
                }
                processMessage(msg, out);
            }
        } catch (Exception e) {
            if (running.get()) {
                Log.d(TAG, "CastV2 client closed: " + e.getMessage());
            }
        } finally {
            activeClients.remove(socket);
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void processMessage(CastMessage msg, OutputStream out) throws Exception {
        String ns = msg.namespace;
        if (NS_DEVICEAUTH.equals(ns)) {
            byte[] challengeNonce = extractSenderNonce(msg.payloadBinary);
            byte[] authResp = buildDeviceAuthResponse(challengeNonce);
            sendBinary(out, msg.destinationId, msg.sourceId, NS_DEVICEAUTH, authResp);
            return;
        }

        if (msg.payloadUtf8 == null || msg.payloadUtf8.isEmpty()) {
            return;
        }
        JSONObject json = new JSONObject(msg.payloadUtf8);
        String type = json.optString("type", "");
        int reqId = json.optInt("requestId", 0);

        if (NS_CONNECTION.equals(ns)) {
            if ("CLOSE".equals(type)) {
                throw new IOException("Client requested close");
            }
            return;
        }

        if (NS_HEARTBEAT.equals(ns)) {
            if ("PING".equals(type)) {
                sendJson(out, msg.destinationId, msg.sourceId, NS_HEARTBEAT,
                        new JSONObject().put("type", "PONG"));
            }
            return;
        }

        if (NS_RECEIVER.equals(ns)) {
            handleReceiverNamespace(type, reqId, json, msg, out);
            return;
        }

        if (NS_MEDIA.equals(ns)) {
            handleMediaNamespace(type, reqId, json, msg, out);
        }
    }

    private void handleReceiverNamespace(String type, int reqId, JSONObject json,
                                         CastMessage msg, OutputStream out) throws Exception {
        if ("GET_STATUS".equals(type)) {
            sendJson(out, "receiver-0", msg.sourceId, NS_RECEIVER, buildReceiverStatus(reqId));
        } else if ("LAUNCH".equals(type)) {
            String appId = json.optString("appId", DEFAULT_APP_ID);
            synchronized (sessionLock) {
                activeAppId = appId;
                activeSessionId = UUID.randomUUID().toString();
                activeTransportId = "transport-" + activeSessionId.substring(0, 8);
            }
            sendJson(out, "receiver-0", msg.sourceId, NS_RECEIVER, buildReceiverStatus(reqId));
        } else if ("STOP".equals(type)) {
            synchronized (sessionLock) {
                activeAppId = null;
                activeSessionId = null;
                activeTransportId = null;
                activeContentId = null;
            }
            if (listener != null) {
                listener.onCastMediaStop();
            }
            sendJson(out, "receiver-0", msg.sourceId, NS_RECEIVER, buildReceiverStatus(reqId));
        } else if ("SET_VOLUME".equals(type)) {
            JSONObject vol = json.optJSONObject("volume");
            if (vol != null) {
                applySystemVolume(vol);
            }
            sendJson(out, "receiver-0", msg.sourceId, NS_RECEIVER, buildReceiverStatus(reqId));
        }
    }

    private void handleMediaNamespace(String type, int reqId, JSONObject json,
                                      CastMessage msg, OutputStream out) throws Exception {
        String srcId;
        synchronized (sessionLock) {
            srcId = activeTransportId != null ? activeTransportId : msg.destinationId;
        }
        if ("LOAD".equals(type)) {
            JSONObject media = json.optJSONObject("media");
            String url = media != null ? media.optString("contentId", "") : "";
            String ctype = media != null ? media.optString("contentType", "video/mp4") : "video/mp4";
            String title = receiverName;
            if (media != null) {
                JSONObject meta = media.optJSONObject("metadata");
                if (meta != null && meta.has("title")) {
                    title = meta.optString("title", receiverName);
                }
            }
            float startSec = (float) json.optDouble("currentTime", 0.0);
            synchronized (sessionLock) {
                activeContentId = url;
                activeContentType = ctype;
                activeTitle = title;
                mediaSessionId++;
            }
            if (listener != null && !url.isEmpty()) {
                listener.onCastMediaLoad(url, startSec, title);
            }
            sendJson(out, srcId, msg.sourceId, NS_MEDIA, buildMediaStatus(reqId, "PLAYING"));
        } else if ("PLAY".equals(type)) {
            if (listener != null) {
                listener.onCastMediaPlay();
            }
            sendJson(out, srcId, msg.sourceId, NS_MEDIA, buildMediaStatus(reqId, "PLAYING"));
        } else if ("PAUSE".equals(type)) {
            if (listener != null) {
                listener.onCastMediaPause();
            }
            sendJson(out, srcId, msg.sourceId, NS_MEDIA, buildMediaStatus(reqId, "PAUSED"));
        } else if ("SEEK".equals(type)) {
            float posSec = (float) json.optDouble("currentTime", 0.0);
            if (listener != null) {
                listener.onCastMediaSeek(posSec);
            }
            sendJson(out, srcId, msg.sourceId, NS_MEDIA, buildMediaStatus(reqId, null));
        } else if ("STOP".equals(type)) {
            synchronized (sessionLock) {
                activeContentId = null;
            }
            if (listener != null) {
                listener.onCastMediaStop();
            }
            sendJson(out, srcId, msg.sourceId, NS_MEDIA, buildMediaStatus(reqId, "IDLE"));
        } else if ("GET_STATUS".equals(type)) {
            sendJson(out, srcId, msg.sourceId, NS_MEDIA, buildMediaStatus(reqId, null));
        }
    }

    private JSONObject buildReceiverStatus(int reqId) throws Exception {
        JSONObject status = new JSONObject();
        status.put("isActiveInput", true);
        status.put("isStandBy", false);

        AudioManager am = (AudioManager) appContext.getSystemService(Context.AUDIO_SERVICE);
        double level = 0.8;
        boolean muted = false;
        if (am != null) {
            int max = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            level = (double) cur / (double) max;
            muted = cur == 0;
        }
        JSONObject vol = new JSONObject();
        vol.put("controlType", "attenuation");
        vol.put("level", level);
        vol.put("muted", muted);
        vol.put("stepInterval", 0.05);
        status.put("volume", vol);

        synchronized (sessionLock) {
            if (activeAppId != null && activeSessionId != null) {
                JSONObject app = new JSONObject();
                app.put("appId", activeAppId);
                app.put("displayName", "AirCast Media Receiver");
                app.put("isIdleScreen", false);
                app.put("sessionId", activeSessionId);
                app.put("statusText", activeTitle);
                app.put("transportId", activeTransportId);
                JSONArray namespaces = new JSONArray();
                namespaces.put(new JSONObject().put("name", NS_MEDIA));
                app.put("namespaces", namespaces);

                JSONArray apps = new JSONArray();
                apps.put(app);
                status.put("applications", apps);
            }
        }

        JSONObject resp = new JSONObject();
        resp.put("type", "RECEIVER_STATUS");
        resp.put("requestId", reqId);
        resp.put("status", status);
        return resp;
    }

    private JSONObject buildMediaStatus(int reqId, String overrideState) throws Exception {
        double[] info = new double[]{-1.0, -1.0, 0.0};
        if (listener != null) {
            listener.onCastQueryStatus(info);
        }
        JSONArray statusArr = new JSONArray();
        String contentId;
        String contentType;
        int msid;
        synchronized (sessionLock) {
            contentId = activeContentId;
            contentType = activeContentType;
            msid = mediaSessionId;
        }
        if (contentId != null && !contentId.isEmpty()) {
            String state = overrideState;
            if (state == null) {
                if (info[0] < 0) {
                    state = "IDLE";
                } else {
                    state = info[2] > 0.5 ? "PLAYING" : "PAUSED";
                }
            }
            JSONObject item = new JSONObject();
            item.put("mediaSessionId", msid);
            item.put("playbackRate", "PLAYING".equals(state) ? 1 : 0);
            item.put("playerState", state);
            item.put("currentTime", Math.max(0.0, info[1]));
            item.put("supportedMediaCommands", 15);
            JSONObject media = new JSONObject();
            media.put("contentId", contentId);
            media.put("streamType", "BUFFERED");
            media.put("contentType", contentType);
            if (info[0] > 0) {
                media.put("duration", info[0]);
            }
            item.put("media", media);
            statusArr.put(item);
        }
        JSONObject resp = new JSONObject();
        resp.put("type", "MEDIA_STATUS");
        resp.put("requestId", reqId);
        resp.put("status", statusArr);
        return resp;
    }

    private void applySystemVolume(JSONObject vol) {
        AudioManager am = (AudioManager) appContext.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) {
            return;
        }
        try {
            if (vol.has("level")) {
                double level = Math.max(0.0, Math.min(1.0, vol.optDouble("level", 0.5)));
                int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                int target = (int) Math.round(level * max);
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0);
            }
            if (vol.has("muted")) {
                boolean muted = vol.optBoolean("muted", false);
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                        muted ? AudioManager.ADJUST_MUTE : AudioManager.ADJUST_UNMUTE, 0);
            }
        } catch (Exception ignored) {
        }
    }

    private byte[] buildDeviceAuthResponse(byte[] senderNonce) throws Exception {
        byte[] nonce = senderNonce != null ? senderNonce : new byte[0];
        ByteArrayOutputStream toSign = new ByteArrayOutputStream();
        toSign.write(nonce);
        toSign.write(certDerBytes);

        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(privateKey);
        sig.update(toSign.toByteArray());
        byte[] sigBytes = sig.sign();

        // AuthResponse protobuf:
        // field 1: signature (bytes)
        // field 2: client_auth_certificate (bytes)
        // field 4: signature_algorithm = 1 (RSASSA_PKCS1v15)
        // field 5: sender_nonce (bytes)
        // field 6: hash_algorithm = 2 (SHA256)
        ByteArrayOutputStream ar = new ByteArrayOutputStream();
        writeBytesField(ar, 1, sigBytes);
        writeBytesField(ar, 2, certDerBytes);
        writeVarintField(ar, 4, 1);
        if (nonce.length > 0) {
            writeBytesField(ar, 5, nonce);
        }
        writeVarintField(ar, 6, 2);

        // DeviceAuthMessage: field 2 = response
        ByteArrayOutputStream dam = new ByteArrayOutputStream();
        writeBytesField(dam, 2, ar.toByteArray());
        return dam.toByteArray();
    }

    private static byte[] extractSenderNonce(byte[] deviceAuthBytes) {
        if (deviceAuthBytes == null || deviceAuthBytes.length == 0) {
            return null;
        }
        // DeviceAuthMessage field 1 = challenge (AuthChallenge)
        byte[] challenge = readBytesField(deviceAuthBytes, 1);
        if (challenge == null) {
            return null;
        }
        // AuthChallenge field 2 = sender_nonce
        return readBytesField(challenge, 2);
    }

    private static synchronized void sendJson(OutputStream out, String src, String dst,
                                              String ns, JSONObject payload) throws IOException {
        byte[] encoded = CastMessage.encodeUtf8(src, dst, ns, payload.toString());
        writeFramed(out, encoded);
    }

    private static synchronized void sendBinary(OutputStream out, String src, String dst,
                                                String ns, byte[] payload) throws IOException {
        byte[] encoded = CastMessage.encodeBinary(src, dst, ns, payload);
        writeFramed(out, encoded);
    }

    private static void writeFramed(OutputStream out, byte[] payload) throws IOException {
        int len = payload.length;
        byte[] header = new byte[]{
                (byte) ((len >>> 24) & 0xFF),
                (byte) ((len >>> 16) & 0xFF),
                (byte) ((len >>> 8) & 0xFF),
                (byte) (len & 0xFF)
        };
        synchronized (out) {
            out.write(header);
            out.write(payload);
            out.flush();
        }
    }

    private static String buildDeviceUuid(String macHex) {
        String seed = (macHex != null && !macHex.isEmpty()) ? macHex : "AIRCASTTV001";
        return UUID.nameUUIDFromBytes(("aircast-castv2-" + seed).getBytes(StandardCharsets.UTF_8))
                .toString().replace("-", "");
    }

    private static byte[] readAllBytes(File file) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (InputStream is = new FileInputStream(file)) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
        }
        return bos.toByteArray();
    }

    // -------------------------------------------------------------------------
    // Minimal Protobuf wire codec for CastMessage & DeviceAuthMessage
    // -------------------------------------------------------------------------

    private static void writeVarint(ByteArrayOutputStream out, long value) {
        long v = value;
        while ((v & ~0x7FL) != 0) {
            out.write((int) ((v & 0x7F) | 0x80));
            v >>>= 7;
        }
        out.write((int) (v & 0x7F));
    }

    private static void writeVarintField(ByteArrayOutputStream out, int fieldNum, long value) {
        writeVarint(out, (fieldNum << 3));
        writeVarint(out, value);
    }

    private static void writeBytesField(ByteArrayOutputStream out, int fieldNum, byte[] data) throws IOException {
        writeVarint(out, (fieldNum << 3) | 2);
        writeVarint(out, data.length);
        out.write(data);
    }

    private static void writeStringField(ByteArrayOutputStream out, int fieldNum, String s) throws IOException {
        writeBytesField(out, fieldNum, s.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] readBytesField(byte[] buf, int targetField) {
        int pos = 0;
        while (pos < buf.length) {
            long tag = readVarint(buf, pos);
            pos = nextVarintPos(buf, pos);
            int field = (int) (tag >>> 3);
            int wire = (int) (tag & 0x7);
            if (wire == 0) {
                pos = nextVarintPos(buf, pos);
            } else if (wire == 2) {
                int len = (int) readVarint(buf, pos);
                pos = nextVarintPos(buf, pos);
                if (len < 0 || pos + len > buf.length) {
                    return null;
                }
                if (field == targetField) {
                    byte[] res = new byte[len];
                    System.arraycopy(buf, pos, res, 0, len);
                    return res;
                }
                pos += len;
            } else if (wire == 5) {
                pos += 4;
            } else if (wire == 1) {
                pos += 8;
            } else {
                return null;
            }
        }
        return null;
    }

    private static long readVarint(byte[] buf, int pos) {
        long result = 0;
        int shift = 0;
        while (pos < buf.length && shift < 64) {
            int b = buf[pos++] & 0xFF;
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                break;
            }
            shift += 7;
        }
        return result;
    }

    private static int nextVarintPos(byte[] buf, int pos) {
        while (pos < buf.length) {
            if ((buf[pos++] & 0x80) == 0) {
                break;
            }
        }
        return pos;
    }

    private static final class CastMessage {
        String sourceId;
        String destinationId;
        String namespace;
        int payloadType;
        String payloadUtf8;
        byte[] payloadBinary;

        static CastMessage parse(byte[] buf) {
            CastMessage m = new CastMessage();
            int pos = 0;
            while (pos < buf.length) {
                long tag = readVarint(buf, pos);
                pos = nextVarintPos(buf, pos);
                int field = (int) (tag >>> 3);
                int wire = (int) (tag & 0x7);
                if (wire == 0) {
                    long val = readVarint(buf, pos);
                    pos = nextVarintPos(buf, pos);
                    if (field == 5) {
                        m.payloadType = (int) val;
                    }
                } else if (wire == 2) {
                    int len = (int) readVarint(buf, pos);
                    pos = nextVarintPos(buf, pos);
                    if (len < 0 || pos + len > buf.length) {
                        return null;
                    }
                    if (field == 2) {
                        m.sourceId = new String(buf, pos, len, StandardCharsets.UTF_8);
                    } else if (field == 3) {
                        m.destinationId = new String(buf, pos, len, StandardCharsets.UTF_8);
                    } else if (field == 4) {
                        m.namespace = new String(buf, pos, len, StandardCharsets.UTF_8);
                    } else if (field == 6) {
                        m.payloadUtf8 = new String(buf, pos, len, StandardCharsets.UTF_8);
                    } else if (field == 7) {
                        m.payloadBinary = new byte[len];
                        System.arraycopy(buf, pos, m.payloadBinary, 0, len);
                    }
                    pos += len;
                } else if (wire == 5) {
                    pos += 4;
                } else if (wire == 1) {
                    pos += 8;
                } else {
                    return null;
                }
            }
            return m;
        }

        static byte[] encodeUtf8(String src, String dst, String ns, String utf8) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            writeVarintField(out, 1, 0); // CASTV2_1_0
            writeStringField(out, 2, src != null ? src : "receiver-0");
            writeStringField(out, 3, dst != null ? dst : "*");
            writeStringField(out, 4, ns);
            writeVarintField(out, 5, 0); // STRING
            writeStringField(out, 6, utf8);
            return out.toByteArray();
        }

        static byte[] encodeBinary(String src, String dst, String ns, byte[] bin) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            writeVarintField(out, 1, 0); // CASTV2_1_0
            writeStringField(out, 2, src != null ? src : "receiver-0");
            writeStringField(out, 3, dst != null ? dst : "*");
            writeStringField(out, 4, ns);
            writeVarintField(out, 5, 1); // BINARY
            writeBytesField(out, 7, bin);
            return out.toByteArray();
        }
    }
}
