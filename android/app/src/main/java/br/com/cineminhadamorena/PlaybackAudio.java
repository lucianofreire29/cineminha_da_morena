package br.com.cineminhadamorena;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.util.Log;

import java.nio.ByteBuffer;

final class PlaybackAudio {
    static final int SAMPLE_RATE = 48_000;
    private static final int CHANNELS = 2;
    private static final int BLOCK_BYTES = SAMPLE_RATE / 100 * CHANNELS * Short.BYTES;
    private final AudioRecord record;
    private boolean recording;
    private boolean closed;

    private PlaybackAudio(AudioRecord record) {
        this.record = record;
    }

    static PlaybackAudio open(MediaProjection projection) {
        AudioPlaybackCaptureConfiguration capture = new AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .build();
        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();
        int minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, format.getChannelMask(), format.getEncoding());
        if (minimum <= 0) return null;

        AudioRecord record = null;
        try {
            record = new AudioRecord.Builder()
                    .setAudioPlaybackCaptureConfig(capture)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(Math.max(minimum, 2 * BLOCK_BYTES))
                    .build();
            if (record.getState() == AudioRecord.STATE_INITIALIZED) {
                return new PlaybackAudio(record);
            }
        } catch (RuntimeException ignored) {
            // The screen can still be shared if playback capture cannot start.
        }
        if (record != null) record.release();
        return null;
    }

    synchronized void start() {
        if (closed || recording) return;
        try {
            record.startRecording();
            recording = record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING;
        } catch (IllegalStateException | SecurityException failure) {
            Log.w("Cineminha", "Could not start playback audio capture", failure);
        }
    }

    synchronized void fill(ByteBuffer buffer, int encoding, int channels, int rate) {
        int size = buffer.capacity();
        buffer.clear();
        int copied = 0;
        if (recording && encoding == AudioFormat.ENCODING_PCM_16BIT && channels == CHANNELS && rate == SAMPLE_RATE) {
            copied = Math.max(0, record.read(buffer, size, AudioRecord.READ_NON_BLOCKING));
        }
        for (int i = copied; i < size; i++) buffer.put(i, (byte) 0);
        buffer.rewind();
    }

    synchronized void stop() {
        if (!recording) return;
        recording = false;
        try {
            record.stop();
        } catch (IllegalStateException ignored) {
            // Android may already have stopped capture with the projection.
        }
    }

    synchronized void close() {
        if (closed) return;
        stop();
        closed = true;
        record.release();
    }
}
