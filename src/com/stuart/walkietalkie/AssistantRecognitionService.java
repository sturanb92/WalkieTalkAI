package com.stuart.walkietalkie;

import android.content.Intent;
import android.speech.RecognitionService;

/**
 * Placeholder recognition service: Android requires an assistant app
 * to name one. The walkie does its own recording and sends audio to
 * Muse, so these callbacks intentionally do nothing.
 */
public class AssistantRecognitionService extends RecognitionService {

    @Override
    protected void onStartListening(Intent recognizerIntent, Callback listener) {
        // Not used; see class comment.
    }

    @Override
    protected void onCancel(Callback listener) {
        // Not used; see class comment.
    }

    @Override
    protected void onStopListening(Callback listener) {
        // Not used; see class comment.
    }
}
