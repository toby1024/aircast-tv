package com.aircast.tv;

import android.app.Activity;
import android.app.AlertDialog;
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

public final class MainActivity extends Activity implements
        SurfaceHolder.Callback, AirCastNative.Listener {

    private static final int MODE_AUTO = 0;
    private static final int MODE_FIT = 1;
    private static final int MODE_STRETCH = 2;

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

    private boolean isMirroring = false;
    private int displayMode = MODE_AUTO;
    private int videoWidth = 1920;
    private int videoHeight = 1080;

    private final Object playerLock = new Object();
    private MediaPlayer mediaPlayer;
    private boolean isVideoPlaying = false;
    private boolean videoPrepared = false;
    private boolean videoSurfaceReady = false;
    private String pendingVideoUrl;
    private float pendingVideoStartSec = 0f;
    private int castVideoWidth = 1920;
    private int castVideoHeight = 1080;

    private int boundPort = -1;
    private String currentIp = "0.0.0.0";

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
    }

    @Override
    protected void onStart() {
        super.onStart();
        startAirPlayServer();
    }

    @Override
    protected void onStop() {
        super.onStop();
        stopAirPlayServer();
    }

    private void startAirPlayServer() {
        String name = networkHelper.getReceiverName();
        byte[] macBytes = networkHelper.getOrCreateMacBytes();
        String macColon = NetworkHelper.formatMacColon(macBytes);
        NetworkHelper.Ipv4Info ipInfo = NetworkHelper.getActiveLanIpv4();
        currentIp = ipInfo.dotted;

        tvReceiverName.setText(name);
        tvStatus.setText(R.string.status_starting);
        tvNetworkInfo.setText("IP: " + currentIp);
        tvGuide.setText(getString(R.string.guide_apple, name));

        networkHelper.acquireMulticastLock(this);

        String keyPath = new File(getFilesDir(), "airplay_key.pem").getAbsolutePath();
        int port = airCast.start(name, macBytes, macColon, keyPath,
                ipInfo.hostOrderInt, 1920, 1080, 60);
        boundPort = port;

        if (port > 0) {
            tvStatus.setText(R.string.status_ready);
            tvNetworkInfo.setText("IP: " + currentIp + "   |   Port: " + port);
            Surface surface = mirrorSurface.getHolder().getSurface();
            if (surface != null && surface.isValid()) {
                airCast.setSurface(surface);
            }
        } else {
            tvStatus.setText(getString(R.string.status_error, port));
        }
    }

    private void stopAirPlayServer() {
        releaseMediaPlayerLocked();
        airCast.setSurface(null);
        airCast.stop();
        networkHelper.releaseMulticastLock();
        setKeepScreenOn(false);
        isMirroring = false;
        mirrorSurface.setVisibility(View.INVISIBLE);
        videoSurface.setVisibility(View.GONE);
        standbyOverlay.setVisibility(View.VISIBLE);
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        airCast.setSurface(holder.getSurface());
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        airCast.setSurface(null);
    }

    @Override
    public void onClientConnected(final String clientName) {
        runOnUiThread(() -> {
            releaseMediaPlayerLocked();
            videoSurface.setVisibility(View.GONE);
            isMirroring = true;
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
            mirrorSurface.setVisibility(View.INVISIBLE);
            if (!isVideoActive()) {
                setKeepScreenOn(false);
                standbyOverlay.setVisibility(View.VISIBLE);
                if (boundPort > 0) {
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
        runOnUiThread(() -> {
            synchronized (playerLock) {
                releaseMediaPlayerLocked();
                isVideoPlaying = true;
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

    @Override
    public void onVideoScrub(final float positionSec) {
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

    @Override
    public void onVideoRate(final float rate) {
        runOnUiThread(() -> {
            synchronized (playerLock) {
                if (mediaPlayer != null && videoPrepared) {
                    try {
                        if (rate <= 0.01f) {
                            if (mediaPlayer.isPlaying()) {
                                mediaPlayer.pause();
                            }
                        } else {
                            if (!mediaPlayer.isPlaying()) {
                                mediaPlayer.start();
                            }
                        }
                    } catch (IllegalStateException ignored) {
                    }
                }
            }
        });
    }

    @Override
    public void onVideoStop() {
        runOnUiThread(() -> stopVideoPlayback(false));
    }

    @Override
    public void onQueryPlaybackInfo(double[] outInfo) {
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
        releaseMediaPlayerLocked();
        videoSurface.setVisibility(View.GONE);
        if (isMirroring) {
            mirrorSurface.setVisibility(View.VISIBLE);
            setKeepScreenOn(true);
        } else {
            mirrorSurface.setVisibility(View.INVISIBLE);
            standbyOverlay.setVisibility(View.VISIBLE);
            setKeepScreenOn(false);
            if (boundPort > 0) {
                tvStatus.setText(R.string.status_ready);
            }
        }
        if (notifyEos) {
            airCast.handleVideoEos();
        }
    }

    private void releaseMediaPlayerLocked() {
        synchronized (playerLock) {
            isVideoPlaying = false;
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
            // Ultra-wide phone landscape (e.g. 19.5:9): scale proportionally to full height
            // so 16:9 content inside fills the 16:9 TV without 4-sided black bars or distortion.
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
            if (isMirroring && !isVideoActive()) {
                displayMode = (displayMode + 1) % 3;
                updateMirrorAspectRatio();
                int labelRes = displayMode == MODE_AUTO ? R.string.mode_auto
                        : (displayMode == MODE_FIT ? R.string.mode_fit : R.string.mode_stretch);
                Toast.makeText(this, labelRes, Toast.LENGTH_SHORT).show();
                return true;
            }
            if (!isMirroring && !isVideoActive()) {
                showRenameDialog();
                return true;
            }
        } else if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (isVideoActive()) {
                stopVideoPlayback(true);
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
                        stopAirPlayServer();
                        startAirPlayServer();
                    }
                })
                .setNegativeButton(R.string.rename_cancel, null)
                .show();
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
