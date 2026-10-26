package com.stuart.walkietalkie;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;

/**
 * v1.72: the ONLY two sound effects in the app, Habitica-bound by
 * design (Stuart, 2026-10-26 00:17 — exactly two, not to be reused
 * creatively elsewhere): a soft chime on a Habitica score and a
 * flourish on a Habitica level-up. Synthesized sine tones with a
 * decay envelope — no audio files, nothing else in the app calls
 * this class.
 */
final class PhraseSounds {
    private static final int RATE = 22050;

    static void play(Context ctx, final String sfx) {
        if (PhraseBank.SFX_CHIME.equals(sfx)) {
            playNotes(new double[][]{{1567.98, 0.18}, {2093.00, 0.34}});
        } else if (PhraseBank.SFX_FLOURISH.equals(sfx)) {
            playNotes(new double[][]{{523.25, 0.11}, {659.25, 0.11},
                    {783.99, 0.11}, {1046.50, 0.32}});
        }
    }

    private static void playNotes(final double[][] notes) {
        new Thread(new Runnable() {
            @Override public void run() {
                AudioTrack track = null;
                try {
                    int total = 0;
                    for (double[] n : notes) total += (int) (RATE * n[1]);
                    short[] pcm = new short[total];
                    int off = 0;
                    for (double[] n : notes) {
                        int len = (int) (RATE * n[1]);
                        for (int i = 0; i < len; i++) {
                            double t = (double) i / RATE;
                            // Fast attack, exponential decay — a
                            // struck tone, not a beep.
                            double env = Math.min(1.0, t / 0.008)
                                    * Math.exp(-3.0 * t / n[1]);
                            pcm[off + i] = (short) (Math.sin(
                                    2 * Math.PI * n[0] * t) * env * 0.32 * 32767);
                        }
                        off += len;
                    }
                    int minBuf = AudioTrack.getMinBufferSize(RATE,
                            AudioFormat.CHANNEL_OUT_MONO,
                            AudioFormat.ENCODING_PCM_16BIT);
                    int bufBytes = Math.max(minBuf, pcm.length * 2);
                    if (android.os.Build.VERSION.SDK_INT >= 26) {
                        track = new AudioTrack.Builder()
                                .setAudioAttributes(new AudioAttributes.Builder()
                                        .setUsage(AudioAttributes.USAGE_MEDIA)
                                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                        .build())
                                .setAudioFormat(new AudioFormat.Builder()
                                        .setSampleRate(RATE)
                                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                        .build())
                                .setBufferSizeInBytes(bufBytes)
                                .setTransferMode(AudioTrack.MODE_STATIC)
                                .build();
                    } else {
                        // minSdk is 24: the Builder path is API 26+.
                        @SuppressWarnings("deprecation")
                        AudioTrack legacy = new AudioTrack(
                                android.media.AudioManager.STREAM_MUSIC, RATE,
                                AudioFormat.CHANNEL_OUT_MONO,
                                AudioFormat.ENCODING_PCM_16BIT, bufBytes,
                                AudioTrack.MODE_STATIC);
                        track = legacy;
                    }
                    track.write(pcm, 0, pcm.length);
                    track.play();
                    Thread.sleep((long) (total * 1000.0 / RATE) + 120);
                } catch (Exception ignored) {
                } finally {
                    if (track != null) {
                        try { track.stop(); } catch (Exception ignored) {}
                        try { track.release(); } catch (Exception ignored) {}
                    }
                }
            }
        }, "phrase-sfx").start();
    }
}
