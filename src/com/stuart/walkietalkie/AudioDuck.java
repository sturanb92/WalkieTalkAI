package com.stuart.walkietalkie;

/**
 * Ducks other apps' audio while the walkie is recording (v1.20,
 * change-list item 2): Stuart's music should dip while he records
 * a voice note and come back when he stops. Implemented as a
 * transient audio-focus request with MAY_DUCK, reference-counted
 * because two components (MainActivity, TalkService) can hold a
 * recording; the focus is abandoned only when the last one ends.
 */
public class AudioDuck {

    private static int holders = 0;
    private static boolean held = false;
    private static android.media.AudioFocusRequest request;
    private static final android.media.AudioManager.OnAudioFocusChangeListener LISTENER =
            new android.media.AudioManager.OnAudioFocusChangeListener() {
                @Override public void onAudioFocusChange(int focusChange) {
                    // We only request focus to duck others; nothing to do.
                }
            };

    public static synchronized void duck(android.content.Context ctx) {
        holders++;
        if (held) return;
        try {
            android.media.AudioManager am = (android.media.AudioManager)
                    ctx.getSystemService(android.content.Context.AUDIO_SERVICE);
            if (am == null) return;
            int result;
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                if (request == null) {
                    request = new android.media.AudioFocusRequest.Builder(
                            android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                            .setAudioAttributes(new android.media.AudioAttributes.Builder()
                                    .setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
                                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                                    .build())
                            .setOnAudioFocusChangeListener(LISTENER)
                            .build();
                }
                result = am.requestAudioFocus(request);
            } else {
                result = am.requestAudioFocus(LISTENER,
                        android.media.AudioManager.STREAM_MUSIC,
                        android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
            }
            held = result == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        } catch (Exception e) {
            // Best effort — recording still works without the duck.
        }
    }

    public static synchronized void release(android.content.Context ctx) {
        if (holders > 0) holders--;
        if (holders > 0 || !held) return;
        try {
            android.media.AudioManager am = (android.media.AudioManager)
                    ctx.getSystemService(android.content.Context.AUDIO_SERVICE);
            if (am == null) return;
            if (android.os.Build.VERSION.SDK_INT >= 26 && request != null) {
                am.abandonAudioFocusRequest(request);
            } else {
                am.abandonAudioFocus(LISTENER);
            }
        } catch (Exception e) {
            // ignore
        }
        held = false;
    }
}
