package com.aircast.tv;

import android.view.Surface;

import java.nio.ByteBuffer;

public final class AirCastNative {
    static {
        System.loadLibrary("aircast");
    }

    public interface Listener {
        void onClientConnected(String clientName);
        void onClientDisconnected();
        void onVideoSizeChanged(int width, int height);
        void onVideoPlay(String url, float startPositionSec);
        void onVideoScrub(float positionSec);
        void onVideoRate(float rate);
        void onVideoStop();
        void onQueryPlaybackInfo(double[] outInfo);
    }

    private final Listener listener;
    private final AudioPlayer audioPlayer;

    public AirCastNative(Listener listener, AudioPlayer audioPlayer) {
        this.listener = listener;
        this.audioPlayer = audioPlayer;
    }

    public int start(String receiverName, byte[] macBytes, String macStr,
                     String keyFilePath, int ipv4HostOrder,
                     int width, int height, int maxFps) {
        return nativeStart(this, receiverName, macBytes, macStr,
                keyFilePath, ipv4HostOrder, width, height, maxFps);
    }

    public void stop() {
        nativeStop();
        audioPlayer.close();
    }

    public void setSurface(Surface surface) {
        nativeSetSurface(surface);
    }

    public void disconnectClient() {
        nativeDisconnectClient();
    }

    public void handleVideoEos() {
        nativeHandleVideoEos();
    }

    public static boolean ensureCastCert(String p12Path, String derPath,
                                         String commonName, String ipAddr, String password) {
        return nativeEnsureCastCert(p12Path, derPath, commonName, ipAddr, password);
    }

    // Invoked from JNI
    public void onClientConnected(String clientName) {
        if (listener != null) {
            listener.onClientConnected(clientName);
        }
    }

    public void onClientDisconnected() {
        audioPlayer.close();
        if (listener != null) {
            listener.onClientDisconnected();
        }
    }

    public void onVideoSizeChanged(int width, int height) {
        if (listener != null) {
            listener.onVideoSizeChanged(width, height);
        }
    }

    public void onAudioPcm(ByteBuffer pcmDirectBuffer, int length) {
        audioPlayer.play(pcmDirectBuffer, length);
    }

    public void onAudioVolume(float db) {
        audioPlayer.setVolumeDb(db);
    }

    public void onAudioFlush() {
        audioPlayer.close();
    }

    public void onVideoPlay(String url, float startPositionSec) {
        if (listener != null) {
            listener.onVideoPlay(url, startPositionSec);
        }
    }

    public void onVideoScrub(float positionSec) {
        if (listener != null) {
            listener.onVideoScrub(positionSec);
        }
    }

    public void onVideoRate(float rate) {
        if (listener != null) {
            listener.onVideoRate(rate);
        }
    }

    public void onVideoStop() {
        if (listener != null) {
            listener.onVideoStop();
        }
    }

    public void onVideoQueryPlaybackInfo(double[] outInfo) {
        if (listener != null) {
            listener.onQueryPlaybackInfo(outInfo);
        }
    }

    private static native int nativeStart(
            Object callbackObj,
            String receiverName,
            byte[] macBytes,
            String macStr,
            String keyFilePath,
            int ipv4HostOrder,
            int width,
            int height,
            int maxFps);

    private static native void nativeStop();

    private static native void nativeSetSurface(Surface surface);

    private static native void nativeDisconnectClient();

    private static native void nativeHandleVideoEos();

    private static native boolean nativeEnsureCastCert(
            String p12Path,
            String derPath,
            String commonName,
            String ipAddr,
            String password);
}
