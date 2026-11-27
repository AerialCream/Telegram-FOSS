package org.telegram.messenger.voip;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Singleton that captures the system audio playback (USAGE_MEDIA / USAGE_GAME)
 * through the Android AudioPlaybackCapture API (Android 10+) and exposes the
 * PCM stream to the WebRTC audio engine so it can be mixed into the microphone
 * signal during a one-to-one call.
 *
 * The captured PCM is pushed into a small, thread-safe ring buffer by a
 * background thread so that the real-time WebRTC audio thread never blocks.
 */
public class InternalAudioCaptureManager {

    private static final InternalAudioCaptureManager INSTANCE = new InternalAudioCaptureManager();

    public static final int SAMPLE_RATE = 48000;
    public static final int CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO;
    public static final int AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT;

    /** ~19200 bytes ring buffer (200 ms of 48 kHz mono 16-bit audio). */
    private static final int RING_BUFFER_SIZE = 19200;

    private final Object lock = new Object();
    private final AtomicBoolean capturing = new AtomicBoolean(false);
    private final AtomicBoolean muteMicEnabled = new AtomicBoolean(false);

    private MediaProjection mediaProjection;
    private AudioRecord audioRecord;
    private Thread captureThread;
    private RingBuffer ringBuffer;

    private InternalAudioCaptureManager() {
    }

    public static InternalAudioCaptureManager getInstance() {
        return INSTANCE;
    }

    public boolean isCapturing() {
        return capturing.get();
    }

    public boolean isMuteMicEnabled() {
        return muteMicEnabled.get();
    }

    public void setMuteMicEnabled(boolean enabled) {
        muteMicEnabled.set(enabled);
    }

    /**
     * Starts capturing the system audio playback.
     *
     * @param resultCode the result code returned by
     *                   {@code MediaProjectionManager.createScreenCaptureIntent()}
     * @param data       the data Intent returned by {@code onActivityResult}
     */
    @SuppressLint("MissingPermission")
    public void startCapture(int resultCode, Intent data) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.e("InternalAudioCapture: AudioPlaybackCapture requires Android 10+");
            }
            return;
        }
        if (capturing.get()) {
            return;
        }
        if (data == null) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.e("InternalAudioCapture: null capture intent data");
            }
            return;
        }

        try {
            MediaProjectionManager projectionManager =
                    (MediaProjectionManager) ApplicationLoader.applicationContext
                            .getSystemService(android.content.Context.MEDIA_PROJECTION_SERVICE);
            if (projectionManager == null) {
                return;
            }
            mediaProjection = projectionManager.getMediaProjection(resultCode, data);
            if (mediaProjection == null) {
                return;
            }

            AudioPlaybackCaptureConfiguration config = new AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .build();

            int minBufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT);
            int bufferSize = Math.max(minBufferSize, SAMPLE_RATE / 2); // at least 0.5 s
            if (bufferSize <= 0) {
                bufferSize = SAMPLE_RATE;
            }

            audioRecord = new AudioRecord.Builder()
                    .setAudioPlaybackCaptureConfig(config)
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AUDIO_FORMAT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(CHANNEL_CONFIG)
                            .build())
                    .setBufferSizeInBytes(bufferSize)
                    .build();

            if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.e("InternalAudioCapture: AudioRecord not initialized, state=" + audioRecord.getState());
                }
                releaseInternal();
                return;
            }

            ringBuffer = new RingBuffer(RING_BUFFER_SIZE);
            capturing.set(true);
            audioRecord.startRecording();

            captureThread = new Thread(this::captureLoop, "InternalAudioCapture");
            captureThread.setDaemon(true);
            captureThread.start();

            if (BuildVars.LOGS_ENABLED) {
                FileLog.d("InternalAudioCapture: capture started");
            }
        } catch (Exception e) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.e("InternalAudioCapture: failed to start: " + e);
            }
            releaseInternal();
        }
    }

    private void captureLoop() {
        byte[] buffer = new byte[4096];
        while (capturing.get()) {
            try {
                int read = audioRecord.read(buffer, 0, buffer.length);
                if (read > 0) {
                    ringBuffer.write(buffer, read);
                } else if (read < 0) {
                    if (BuildVars.LOGS_ENABLED) {
                        FileLog.e("InternalAudioCapture: read error " + read);
                    }
                    break;
                }
            } catch (Exception e) {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.e("InternalAudioCapture: capture loop error: " + e);
                }
                break;
            }
        }
        capturing.set(false);
    }

    /**
     * Reads up to {@code length} bytes of captured PCM into {@code target}.
     *
     * @return the number of bytes actually written into {@code target}
     */
    public int readCapturedAudio(byte[] target, int length) {
        if (target == null || length <= 0 || ringBuffer == null) {
            return 0;
        }
        return ringBuffer.read(target, Math.min(length, target.length));
    }

    /** Stops capturing and releases all resources. */
    public void stopCapture() {
        capturing.set(false);
        releaseInternal();
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("InternalAudioCapture: capture stopped");
        }
    }

    private void releaseInternal() {
        Thread t = captureThread;
        captureThread = null;
        if (t != null) {
            try {
                t.join(500);
            } catch (InterruptedException ignored) {
            }
        }
        if (audioRecord != null) {
            try {
                audioRecord.stop();
            } catch (Exception ignored) {
            }
            audioRecord.release();
            audioRecord = null;
        }
        if (mediaProjection != null) {
            try {
                mediaProjection.stop();
            } catch (Exception ignored) {
            }
            mediaProjection = null;
        }
        ringBuffer = null;
    }

    /**
     * Simple thread-safe byte ring buffer.
     */
    private static class RingBuffer {
        private final byte[] buffer;
        private final int capacity;
        private int readPos;
        private int writePos;
        private int size;

        RingBuffer(int capacity) {
            this.capacity = capacity;
            this.buffer = new byte[capacity];
        }

        public synchronized void write(byte[] data, int length) {
            for (int i = 0; i < length; i++) {
                buffer[writePos] = data[i];
                writePos = (writePos + 1) % capacity;
                if (size < capacity) {
                    size++;
                } else {
                    // Buffer full: overwrite oldest byte.
                    readPos = (readPos + 1) % capacity;
                }
            }
        }

        public synchronized int read(byte[] target, int length) {
            int available = Math.min(length, size);
            for (int i = 0; i < available; i++) {
                target[i] = buffer[readPos];
                readPos = (readPos + 1) % capacity;
            }
            size -= available;
            return available;
        }
    }
}