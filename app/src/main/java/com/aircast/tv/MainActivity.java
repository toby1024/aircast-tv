package com.aircast.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

public final class MainActivity extends Activity implements
        SurfaceHolder.Callback,
        AirCastNative.Listener,
        CastV2Server.CastListener,
        WebCastServer.WebCastListener {

    private static final int MODE_AUTO = 0;
    private static final int MODE_FIT = 1;
    private static final int MODE_STRETCH = 2;

    private static final int VIDEO_SOURCE_NONE = 0;
    private static final int VIDEO_SOURCE_AIRPLAY = 1;
    private static final int VIDEO_SOURCE_CAST = 2;
    private static final int VIDEO_SOURCE_WEB = 3;

    private static final String CERT_PASS = "aircasttv";

    private FrameLayout rootContainer;
    private SurfaceView mirrorSurface;
    private SurfaceView videoSurface;
    private View standbyOverlay;
    private TextView tvReceiverName;
    private TextView tvStatus;
    private TextView tvNetworkInfo;
    private TextView tvGuide;

    private NetworkHelper networkHelper;
    private AudioPlayer audioPlayer;
    private AirCastNative airCast;
    private CastV2Server castV2Server;
    private WebCastServer webCastServer;

    private volatile boolean isMirroring = false;
    private volatile boolean isWebMirroring = false;
    private int displayMode = MODE_AUTO;
    private int videoWidth = 1920;
    private int videoHeight = 1080;

    private final Object playerLock = new Object();
    private MediaPlayer mediaPlayer;
    private boolean isVideoPlaying = false;
    private int activeVideoSource = VIDEO_SOURCE_NONE;
    private boolean videoPrepared = false;
    private boolean videoSurfaceReady = false;
    private String pendingVideoUrl;
    private float pendingVideoStartSec = 0f;
    private int castVideoWidth = 1920;
    private int castVideoHeight = 1080;

    private final Paint webDrawPaint = new Paint(Paint.FILTER_BITMAP_FLAG);

    private int boundPort = -1;
    private int castPort = -1;
    private int webHttpPort = -1;
    private int webHttpsPort = -1;
    private String currentIp = "0.0.0.0";
    private String currentName = "AirCast TV";
    private volatile int startGeneration = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        rootContainer = findViewById(R.id.root_container);
        mirrorSurface = findViewById(R.id.mirror_surface);
        videoSurface = findViewById(R.id.video_surface);
        standbyOverlay = findViewById(R.id.standby_overlay);
        tvReceiverName = findViewById(R.id.tv_receiver_name);
        tvStatus = findViewById(R.id.tv_status);
        tvNetworkInfo = findViewById(R.id.tv_network_info);
        tvGuide = findViewById(R.id.tv_guide);

        mirrorSurface.getHolder().addCallback(this);
        videoSurface.getHolder().addCallback(new VideoSurfaceCallback());

        rootContainer.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if ((r - l) != (or - ol) || (b - t) != (ob - ot)) {
                rootContainer.post(() -> {
                    updateMirrorAspectRatio();
                    updateVideoSurfaceAspectRatio();
                });
            }
        });

        networkHelper = new NetworkHelper(this);
        audioPlayer = new AudioPlayer();
        airCast = new AirCastNative(this, audioPlayer);
        castV2Server = new CastV2Server(this, this);
        webCastServer = new WebCastServer(this);
    }

    @Override
    protected void onStart() {
        super.onStart();
        startAllServers();
    }

    @Override
    protected void onStop() {
        super.onStop();
        stopAllServers();
    }

    private void startAllServers() {
        final int gen = ++startGeneration;
        final String name = networkHelper.getReceiverName();
        final byte[] macBytes = networkHelper.getOrCreateMacBytes();
        final String macColon = NetworkHelper.formatMacColon(macBytes);
        final String macHex = formatMacHex(macBytes);
        final NetworkHelper.Ipv4Info ipInfo = NetworkHelper.getActiveLanIpv4();
        currentName = name;
        currentIp = ipInfo.dotted;

        tvReceiverName.setText(name);
        tvStatus.setText(R.string.status_starting);
        tvNetworkInfo.setText("IP: " + currentIp);
        updateStandbyGuide();

        networkHelper.acquireMulticastLock(this);

        String keyPath = new File(getFilesDir(), "airplay_key.pem").getAbsolutePath();
        int port = airCast.start(name, macBytes, macColon, keyPath,
                ipInfo.hostOrderInt, 1920, 1080, 60);
        boundPort = port;

        if (port > 0) {
            tvStatus.setText(R.string.status_ready);
            Surface surface = mirrorSurface.getHolder().getSurface();
            if (surface != null && surface.isValid()) {
                airCast.setSurface(surface);
            }
        } else {
            tvStatus.setText(getString(R.string.status_error, port));
        }
        updateStandbyNetworkInfo();

        // Start CastV2 + WebCast on a background thread so RSA cert gen never blocks UI
        Thread t = new Thread(() -> {
            File p12File = new File(getFilesDir(), "cast_cert.p12");
            File derFile = new File(getFilesDir(), "cast_cert.der");
            File ipStamp = new File(getFilesDir(), "cast_cert_ip.txt");

            boolean needGen = !p12File.exists() || !derFile.exists() || !ipMatches(ipStamp, currentIp);
            if (needGen) {
                boolean ok = AirCastNative.ensureCastCert(
                        p12File.getAbsolutePath(),
                        derFile.getAbsolutePath(),
                        name,
                        currentIp,
                        CERT_PASS);
                if (ok) {
                    writeTextFile(ipStamp, currentIp);
                }
            }
            if (gen != startGeneration) {
                return;
            }
            int cPort = (p12File.exists() && derFile.exists())
                    ? castV2Server.start(name, macHex, p12File, derFile, CERT_PASS)
                    : -1;
            webCastServer.start(name, currentIp, p12File.exists() ? p12File : null, CERT_PASS);
            if (gen != startGeneration) {
                castV2Server.stop();
                webCastServer.stop();
                return;
            }
            castPort = cPort;
            webHttpPort = webCastServer.getHttpPort();
            webHttpsPort = webCastServer.getHttpsPort();

            runOnUiThread(() -> {
                if (gen != startGeneration) {
                    return;
                }
                if (boundPort <= 0 && (castPort > 0 || webHttpPort > 0)) {
                    tvStatus.setText(R.string.status_ready);
                }
                updateStandbyNetworkInfo();
                updateStandbyGuide();
            });
        }, "CastWeb-Starter");
        t.setDaemon(true);
        t.start();
    }

    private void stopAllServers() {
        startGeneration++;
        releaseMediaPlayerLocked();
        castV2Server.stop();
        webCastServer.stop();
        airCast.setSurface(null);
        airCast.stop();
        networkHelper.releaseMulticastLock();
        setKeepScreenOn(false);
        isMirroring = false;
        isWebMirroring = false;
        castPort = -1;
        webHttpPort = -1;
        webHttpsPort = -1;
        mirrorSurface.setVisibility(View.INVISIBLE);
        videoSurface.setVisibility(View.GONE);
        standbyOverlay.setVisibility(View.VISIBLE);
    }

    private void updateStandbyNetworkInfo() {
        StringBuilder sb = new StringBuilder();
        sb.append("IP: ").append(currentIp);
        if (boundPort > 0) {
            sb.append("   |   AirPlay: ").append(boundPort);
        }
        if (castPort > 0) {
            sb.append("   |   CastV2: ").append(castPort);
        }
        if (webHttpPort > 0) {
            sb.append("   |   Web: ").append(webHttpPort);
        }
        tvNetworkInfo.setText(sb.toString());
    }

    private void updateStandbyGuide() {
        String httpsUrl = webHttpsPort > 0
                ? ("https://" + currentIp + ":" + webHttpsPort)
                : ("https://" + currentIp + ":8443");
        String httpUrl = webHttpPort > 0
                ? ("http://" + currentIp + ":" + webHttpPort)
                : ("http://" + currentIp + ":8088");
        tvGuide.setText(getString(R.string.guide_multi, currentName, httpsUrl, httpUrl));
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        if (!isWebMirroring) {
            airCast.setSurface(holder.getSurface());
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        airCast.setSurface(null);
    }

    // -------------------------------------------------------------------------
    // AirPlay callbacks
    // -------------------------------------------------------------------------

    @Override
    public void onClientConnected(final String clientName) {
        runOnUiThread(() -> {
            if (isWebMirroring) {
                webCastServer.disconnectMirrorClients();
                isWebMirroring = false;
            }
            releaseMediaPlayerLocked();
            videoSurface.setVisibility(View.GONE);
            isMirroring = true;
            Surface s = mirrorSurface.getHolder().getSurface();
            if (s != null && s.isValid()) {
                airCast.setSurface(s);
            }
            setKeepScreenOn(true);
            standbyOverlay.setVisibility(View.GONE);
            mirrorSurface.setVisibility(View.VISIBLE);
            tvStatus.setText(getString(R.string.status_connected, clientName));
            updateMirrorAspectRatio();
        });
    }

    @Override
    public void onClientDisconnected() {
        runOnUiThread(() -> {
            isMirroring = false;
            if (!isWebMirroring) {
                mirrorSurface.setVisibility(View.INVISIBLE);
            }
            if (!isVideoActive() && !isWebMirroring) {
                setKeepScreenOn(false);
                standbyOverlay.setVisibility(View.VISIBLE);
                if (boundPort > 0 || castPort > 0) {
                    tvStatus.setText(R.string.status_ready);
                }
            }
        });
    }

    @Override
    public void onVideoSizeChanged(final int width, final int height) {
        runOnUiThread(() -> {
            if (width > 0 && height > 0) {
                videoWidth = width;
                videoHeight = height;
                updateMirrorAspectRatio();
            }
        });
    }

    @Override
    public void onVideoPlay(final String url, final float startPositionSec) {
        startUnifiedVideo(url, startPositionSec, VIDEO_SOURCE_AIRPLAY);
    }

    @Override
    public void onVideoScrub(final float positionSec) {
        seekUnifiedVideo(positionSec);
    }

    @Override
    public void onVideoRate(final float rate) {
        if (rate <= 0.01f) {
            pauseUnifiedVideo();
        } else {
            resumeUnifiedVideo();
        }
    }

    @Override
    public void onVideoStop() {
        runOnUiThread(() -> stopVideoPlayback(false));
    }

    @Override
    public void onQueryPlaybackInfo(double[] outInfo) {
        queryUnifiedVideoStatus(outInfo);
    }

    // -------------------------------------------------------------------------
    // CastV2 callbacks
    // -------------------------------------------------------------------------

    @Override
    public void onCastMediaLoad(String url, float startPosSec, String title) {
        startUnifiedVideo(url, startPosSec, VIDEO_SOURCE_CAST);
    }

    @Override
    public void onCastMediaPlay() {
        resumeUnifiedVideo();
    }

    @Override
    public void onCastMediaPause() {
        pauseUnifiedVideo();
    }

    @Override
    public void onCastMediaSeek(float posSec) {
        seekUnifiedVideo(posSec);
    }

    @Override
    public void onCastMediaStop() {
        runOnUiThread(() -> stopVideoPlayback(false));
    }

    @Override
    public void onCastQueryStatus(double[] outInfo) {
        queryUnifiedVideoStatus(outInfo);
    }

    // -------------------------------------------------------------------------
    // WebCast callbacks
    // -------------------------------------------------------------------------

    @Override
    public void onWebMediaLoad(String url, float startSec) {
        startUnifiedVideo(url, startSec, VIDEO_SOURCE_WEB);
    }

    @Override
    public void onWebMediaPlay() {
        resumeUnifiedVideo();
    }

    @Override
    public void onWebMediaPause() {
        pauseUnifiedVideo();
    }

    @Override
    public void onWebMediaSeek(float posSec) {
        seekUnifiedVideo(posSec);
    }

    @Override
    public void onWebMediaStop() {
        runOnUiThread(() -> stopVideoPlayback(false));
    }

    @Override
    public void onWebQueryStatus(double[] outInfo) {
        queryUnifiedVideoStatus(outInfo);
    }

    @Override
    public void onWebMirrorConnected(final String clientName) {
        runOnUiThread(() -> {
            if (isMirroring) {
                airCast.disconnectClient();
                isMirroring = false;
            }
            // Detach MediaCodec native window before Canvas draws on mirrorSurface
            airCast.setSurface(null);
            releaseMediaPlayerLocked();
            videoSurface.setVisibility(View.GONE);
            isWebMirroring = true;
            setKeepScreenOn(true);
            standbyOverlay.setVisibility(View.GONE);
            mirrorSurface.setVisibility(View.VISIBLE);
            tvStatus.setText(getString(R.string.status_connected, clientName));
            updateMirrorAspectRatio();
        });
    }

    @Override
    public void onWebMirrorFrame(byte[] jpegBytes) {
        if (!isWebMirroring || jpegBytes == null || jpegBytes.length == 0) {
            return;
        }
        Bitmap bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.length);
        if (bmp == null) {
            return;
        }
        try {
            final int bw = bmp.getWidth();
            final int bh = bmp.getHeight();
            if (bw > 0 && bh > 0 && (bw != videoWidth || bh != videoHeight)) {
                videoWidth = bw;
                videoHeight = bh;
                runOnUiThread(this::updateMirrorAspectRatio);
            }
            SurfaceHolder holder = mirrorSurface.getHolder();
            if (holder == null) {
                return;
            }
            Canvas canvas = holder.lockCanvas();
            if (canvas != null) {
                try {
                    canvas.drawColor(Color.BLACK);
                    Rect dst = new Rect(0, 0, canvas.getWidth(), canvas.getHeight());
                    canvas.drawBitmap(bmp, null, dst, webDrawPaint);
                } finally {
                    holder.unlockCanvasAndPost(canvas);
                }
            }
        } catch (Exception ignored) {
        } finally {
            bmp.recycle();
        }
    }

    @Override
    public void onWebMirrorDisconnected() {
        runOnUiThread(() -> {
            isWebMirroring = false;
            Surface s = mirrorSurface.getHolder().getSurface();
            if (s != null && s.isValid()) {
                airCast.setSurface(s);
            }
            if (!isMirroring) {
                mirrorSurface.setVisibility(View.INVISIBLE);
            }
            if (!isVideoActive() && !isMirroring) {
                setKeepScreenOn(false);
                standbyOverlay.setVisibility(View.VISIBLE);
                if (boundPort > 0 || castPort > 0) {
                    tvStatus.setText(R.string.status_ready);
                }
            }
        });
    }

    // -------------------------------------------------------------------------
    // Unified Video Playback (AirPlay / CastV2 / WebCast)
    // -------------------------------------------------------------------------

    private void startUnifiedVideo(final String url, final float startPositionSec, final int source) {
        runOnUiThread(() -> {
            if (isWebMirroring) {
                webCastServer.disconnectMirrorClients();
                isWebMirroring = false;
            }
            synchronized (playerLock) {
                releaseMediaPlayerLocked();
                isVideoPlaying = true;
                activeVideoSource = source;
                videoPrepared = false;
                pendingVideoUrl = url;
                pendingVideoStartSec = startPositionSec;
                castVideoWidth = 1920;
                castVideoHeight = 1080;
            }
            standbyOverlay.setVisibility(View.GONE);
            mirrorSurface.setVisibility(View.INVISIBLE);
            videoSurface.setVisibility(View.VISIBLE);
            setKeepScreenOn(true);
            updateVideoSurfaceAspectRatio();

            if (videoSurfaceReady) {
                startMediaPlayer(url, startPositionSec);
            }
        });
    }

    private void seekUnifiedVideo(final float positionSec) {
        runOnUiThread(() -> {
            synchronized (playerLock) {
                if (mediaPlayer != null && videoPrepared) {
                    try {
                        mediaPlayer.seekTo(Math.max(0, Math.round(positionSec * 1000f)));
                    } catch (IllegalStateException ignored) {
                    }
                }
            }
        });
    }

    private void pauseUnifiedVideo() {
        runOnUiThread(() -> {
            synchronized (playerLock) {
                if (mediaPlayer != null && videoPrepared) {
                    try {
                        if (mediaPlayer.isPlaying()) {
                            mediaPlayer.pause();
                        }
                    } catch (IllegalStateException ignored) {
                    }
                }
            }
        });
    }

    private void resumeUnifiedVideo() {
        runOnUiThread(() -> {
            synchronized (playerLock) {
                if (mediaPlayer != null && videoPrepared) {
                    try {
                        if (!mediaPlayer.isPlaying()) {
                            mediaPlayer.start();
                        }
                    } catch (IllegalStateException ignored) {
                    }
                }
            }
        });
    }

    private void queryUnifiedVideoStatus(double[] outInfo) {
        if (outInfo == null || outInfo.length < 3) {
            return;
        }
        synchronized (playerLock) {
            if (!isVideoPlaying) {
                outInfo[0] = -1.0;
                outInfo[1] = -1.0;
                outInfo[2] = 0.0;
                return;
            }
            if (!videoPrepared || mediaPlayer == null) {
                outInfo[0] = 0.0;
                outInfo[1] = 0.0;
                outInfo[2] = 0.0;
                return;
            }
            try {
                int durMs = mediaPlayer.getDuration();
                int posMs = mediaPlayer.getCurrentPosition();
                outInfo[0] = durMs > 0 ? durMs / 1000.0 : 0.0;
                outInfo[1] = posMs >= 0 ? posMs / 1000.0 : 0.0;
                outInfo[2] = mediaPlayer.isPlaying() ? 1.0 : 0.0;
            } catch (IllegalStateException e) {
                outInfo[0] = 0.0;
                outInfo[1] = 0.0;
                outInfo[2] = 0.0;
            }
        }
    }

    private boolean isVideoActive() {
        synchronized (playerLock) {
            return isVideoPlaying;
        }
    }

    private void startMediaPlayer(String url, float startPosSec) {
        if (url == null || url.isEmpty()) {
            return;
        }
        Surface surface = videoSurface.getHolder().getSurface();
        if (surface == null || !surface.isValid()) {
            return;
        }

        boolean startFailed = false;
        synchronized (playerLock) {
            if (mediaPlayer != null) {
                mediaPlayer.release();
                mediaPlayer = null;
            }
            MediaPlayer mp = new MediaPlayer();
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build());
            mp.setSurface(surface);
            mp.setOnPreparedListener(player -> {
                synchronized (playerLock) {
                    if (mediaPlayer != player) {
                        return;
                    }
                    videoPrepared = true;
                }
                if (startPosSec > 0.5f) {
                    try {
                        player.seekTo(Math.round(startPosSec * 1000f));
                    } catch (IllegalStateException ignored) {
                    }
                }
                try {
                    player.start();
                } catch (IllegalStateException ignored) {
                }
            });
            mp.setOnVideoSizeChangedListener((player, width, height) -> {
                if (width > 0 && height > 0) {
                    castVideoWidth = width;
                    castVideoHeight = height;
                    updateVideoSurfaceAspectRatio();
                }
            });
            mp.setOnCompletionListener(player -> stopVideoPlayback(true));
            mp.setOnErrorListener((player, what, extra) -> {
                stopVideoPlayback(true);
                return true;
            });

            try {
                mp.setDataSource(url);
                mp.prepareAsync();
                mediaPlayer = mp;
            } catch (Exception e) {
                mp.release();
                startFailed = true;
            }
        }
        if (startFailed) {
            stopVideoPlayback(true);
        }
    }

    private void stopVideoPlayback(boolean notifyEos) {
        int prevSource;
        synchronized (playerLock) {
            prevSource = activeVideoSource;
        }
        releaseMediaPlayerLocked();
        videoSurface.setVisibility(View.GONE);
        if (isMirroring || isWebMirroring) {
            mirrorSurface.setVisibility(View.VISIBLE);
            setKeepScreenOn(true);
        } else {
            mirrorSurface.setVisibility(View.INVISIBLE);
            standbyOverlay.setVisibility(View.VISIBLE);
            setKeepScreenOn(false);
            if (boundPort > 0 || castPort > 0) {
                tvStatus.setText(R.string.status_ready);
            }
        }
        if (notifyEos && prevSource == VIDEO_SOURCE_AIRPLAY) {
            airCast.handleVideoEos();
        } else if (prevSource == VIDEO_SOURCE_CAST) {
            castV2Server.notifyMediaStoppedFromTv();
        }
    }

    private void releaseMediaPlayerLocked() {
        synchronized (playerLock) {
            isVideoPlaying = false;
            activeVideoSource = VIDEO_SOURCE_NONE;
            videoPrepared = false;
            pendingVideoUrl = null;
            if (mediaPlayer != null) {
                try {
                    mediaPlayer.stop();
                } catch (IllegalStateException ignored) {
                }
                mediaPlayer.release();
                mediaPlayer = null;
            }
        }
    }

    private void setKeepScreenOn(boolean on) {
        if (on) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    private void updateMirrorAspectRatio() {
        int containerW = rootContainer.getWidth();
        int containerH = rootContainer.getHeight();
        if (containerW <= 0 || containerH <= 0 || videoWidth <= 0 || videoHeight <= 0) {
            return;
        }
        float videoAspect = (float) videoWidth / (float) videoHeight;
        float containerAspect = (float) containerW / (float) containerH;
        int targetW;
        int targetH;
        if (displayMode == MODE_STRETCH) {
            targetW = containerW;
            targetH = containerH;
        } else if (displayMode == MODE_AUTO
                && videoWidth > videoHeight
                && videoAspect > containerAspect + 0.15f) {
            targetH = containerH;
            targetW = Math.round(containerH * videoAspect);
        } else if (videoAspect > containerAspect) {
            targetW = containerW;
            targetH = Math.round(containerW / videoAspect);
        } else {
            targetH = containerH;
            targetW = Math.round(containerH * videoAspect);
        }
        applyCenteredLayout(mirrorSurface, targetW, targetH);
    }

    private void updateVideoSurfaceAspectRatio() {
        int containerW = rootContainer.getWidth();
        int containerH = rootContainer.getHeight();
        if (containerW <= 0 || containerH <= 0 || castVideoWidth <= 0 || castVideoHeight <= 0) {
            return;
        }
        float videoAspect = (float) castVideoWidth / (float) castVideoHeight;
        float containerAspect = (float) containerW / (float) containerH;
        int targetW;
        int targetH;
        if (videoAspect > containerAspect) {
            targetW = containerW;
            targetH = Math.round(containerW / videoAspect);
        } else {
            targetH = containerH;
            targetW = Math.round(containerH * videoAspect);
        }
        applyCenteredLayout(videoSurface, targetW, targetH);
    }

    private static void applyCenteredLayout(SurfaceView view, int targetW, int targetH) {
        FrameLayout.LayoutParams existing = (FrameLayout.LayoutParams) view.getLayoutParams();
        if (existing != null && existing.width == targetW && existing.height == targetH) {
            return;
        }
        view.setLayoutParams(new FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER));
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
            if ((isMirroring || isWebMirroring) && !isVideoActive()) {
                displayMode = (displayMode + 1) % 3;
                updateMirrorAspectRatio();
                int labelRes = displayMode == MODE_AUTO ? R.string.mode_auto
                        : (displayMode == MODE_FIT ? R.string.mode_fit : R.string.mode_stretch);
                Toast.makeText(this, labelRes, Toast.LENGTH_SHORT).show();
                return true;
            }
            if (!isMirroring && !isWebMirroring && !isVideoActive()) {
                showRenameDialog();
                return true;
            }
        } else if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (isVideoActive()) {
                stopVideoPlayback(true);
                return true;
            }
            if (isWebMirroring) {
                webCastServer.disconnectMirrorClients();
                return true;
            }
            if (isMirroring) {
                airCast.disconnectClient();
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    private void showRenameDialog() {
        final EditText input = new EditText(this);
        input.setText(networkHelper.getReceiverName());
        input.setSingleLine(true);

        new AlertDialog.Builder(this)
                .setTitle(R.string.rename_title)
                .setView(input)
                .setPositiveButton(R.string.rename_ok, (dialog, which) -> {
                    String newName = input.getText().toString().trim();
                    if (!newName.isEmpty()) {
                        networkHelper.setReceiverName(newName);
                        stopAllServers();
                        startAllServers();
                    }
                })
                .setNegativeButton(R.string.rename_cancel, null)
                .show();
    }

    private static String formatMacHex(byte[] mac) {
        StringBuilder sb = new StringBuilder(12);
        for (byte b : mac) {
            sb.append(String.format(Locale.ROOT, "%02X", b & 0xFF));
        }
        return sb.toString();
    }

    private static boolean ipMatches(File stampFile, String expectedIp) {
        if (!stampFile.exists()) {
            return false;
        }
        try (java.io.FileInputStream fis = new java.io.FileInputStream(stampFile)) {
            byte[] buf = new byte[64];
            int n = fis.read(buf);
            if (n <= 0) return false;
            return expectedIp.equals(new String(buf, 0, n, StandardCharsets.UTF_8).trim());
        } catch (Exception e) {
            return false;
        }
    }

    private static void writeTextFile(File file, String text) {
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    private final class VideoSurfaceCallback implements SurfaceHolder.Callback {
        @Override
        public void surfaceCreated(SurfaceHolder holder) {
            videoSurfaceReady = true;
            String url;
            float startSec;
            synchronized (playerLock) {
                url = pendingVideoUrl;
                startSec = pendingVideoStartSec;
            }
            if (isVideoActive() && url != null && mediaPlayer == null) {
                startMediaPlayer(url, startSec);
            }
        }

        @Override
        public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        }

        @Override
        public void surfaceDestroyed(SurfaceHolder holder) {
            videoSurfaceReady = false;
            synchronized (playerLock) {
                if (mediaPlayer != null) {
                    mediaPlayer.setSurface(null);
                }
            }
        }
    }
}
