package app.ldaclock;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.SystemClock;

import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Plays a short, barely audible low-level white noise burst over the media audio stream
 * (USAGE_MEDIA) so Bluetooth headphones that only expose LDAC after audio playback starts
 * update their selectable codec capabilities.
 */
final class NoiseProbe {
    private static final int SAMPLE_RATE = 48000;
    private static final int CHANNELS = 2;
    /** Peak PCM amplitude out of 32767 (~ -63 dBFS): non-zero for AudioFlinger/A2DP, barely audible. */
    private static final int PEAK_AMPLITUDE = 24;
    /** 20ms linear fade-in/out to prevent clicks or pops. */
    private static final int FADE_FRAMES = SAMPLE_RATE * 20 / 1000;
    private static final int CHUNK_FRAMES = 2400; // 50ms per write chunk

    private NoiseProbe() {
    }

    /**
     * Synchronously plays low-volume stereo white noise for {@code durationMs} milliseconds.
     * Must be called from a background thread.
     *
     * @return true if playback ran cleanly, false if cancelled or AudioTrack failed to initialize.
     */
    static boolean playWhiteNoise(long durationMs, AtomicBoolean cancelled) {
        int totalFrames = (int) Math.max(1, SAMPLE_RATE * durationMs / 1000L);
        int minBufBytes = AudioTrack.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        if (minBufBytes <= 0) {
            return false;
        }
        int bufBytes = Math.max(minBufBytes, CHUNK_FRAMES * CHANNELS * 2);

        AudioTrack track = null;
        try {
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build())
                    .setBufferSizeInBytes(bufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();

            if (track.getState() != AudioTrack.STATE_INITIALIZED) {
                return false;
            }

            Random rng = new Random();
            short[] chunk = new short[CHUNK_FRAMES * CHANNELS];
            track.play();
            long startAt = SystemClock.elapsedRealtime();

            int writtenFrames = 0;
            while (writtenFrames < totalFrames) {
                if (cancelled.get()) {
                    return false;
                }
                int frames = Math.min(CHUNK_FRAMES, totalFrames - writtenFrames);
                for (int i = 0; i < frames; i++) {
                    int frameIdx = writtenFrames + i;
                    float env = 1.0f;
                    if (frameIdx < FADE_FRAMES) {
                        env = (float) frameIdx / FADE_FRAMES;
                    } else if (frameIdx >= totalFrames - FADE_FRAMES) {
                        env = (float) (totalFrames - 1 - frameIdx) / FADE_FRAMES;
                    }
                    int amp = Math.max(1, Math.round(PEAK_AMPLITUDE * env));
                    short left = (short) (rng.nextInt(amp * 2 + 1) - amp);
                    short right = (short) (rng.nextInt(amp * 2 + 1) - amp);
                    chunk[i * 2] = left;
                    chunk[i * 2 + 1] = right;
                }
                int res = track.write(chunk, 0, frames * CHANNELS);
                if (res < 0) {
                    return false;
                }
                writtenFrames += frames;
            }

            // Wait until the buffered frames have actually played out (bounded by duration + 350ms).
            long deadline = startAt + durationMs + 350L;
            while (!cancelled.get() && SystemClock.elapsedRealtime() < deadline) {
                if (track.getPlaybackHeadPosition() >= totalFrames) {
                    break;
                }
                SystemClock.sleep(25);
            }
            return !cancelled.get();
        } catch (RuntimeException e) {
            return false;
        } finally {
            if (track != null) {
                try {
                    track.pause();
                    track.flush();
                    track.stop();
                } catch (IllegalStateException ignored) {
                    // Track was not playing.
                }
                track.release();
            }
        }
    }
}
