package com.aircast.tv;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;

import java.nio.ByteBuffer;

public final class AudioPlayer {
    private static final int SAMPLE_RATE = 44100;
    private static final int CHANNEL_CONFIG = AudioFormat.CHANNEL_OUT_STEREO;
    private static final int ENCODING = AudioFormat.ENCODING_PCM_16BIT;

    private AudioTrack audioTrack;
    private float currentGain = 1.0f;

    public synchronized void play(ByteBuffer pcmDirectBuffer, int length) {
        if (pcmDirectBuffer == null || length <= 0) {
            return;
        }
        if (audioTrack == null) {
            int minBuf = AudioTrack.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, ENCODING);
            int bufSize = Math.max(minBuf * 2, 16384);
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build();
            AudioFormat fmt = new AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(CHANNEL_CONFIG)
                    .setEncoding(ENCODING)
                    .build();
            audioTrack = new AudioTrack(attrs, fmt, bufSize, AudioTrack.MODE_STREAM, 0);
            audioTrack.setVolume(currentGain);
            audioTrack.play();
        }
        pcmDirectBuffer.position(0);
        pcmDirectBuffer.limit(length);
        audioTrack.write(pcmDirectBuffer, length, AudioTrack.WRITE_BLOCKING);
    }

    public synchronized void setVolumeDb(float db) {
        if (db <= -144.0f) {
            currentGain = 0.0f;
        } else if (db >= 0.0f) {
            currentGain = 1.0f;
        } else {
            currentGain = (float) Math.pow(10.0, db / 20.0);
        }
        if (audioTrack != null) {
            audioTrack.setVolume(currentGain);
        }
    }

    public synchronized void close() {
        if (audioTrack != null) {
            try {
                audioTrack.pause();
                audioTrack.flush();
                audioTrack.stop();
            } catch (IllegalStateException ignored) {
            } finally {
                audioTrack.release();
                audioTrack = null;
            }
        }
    }
}
