package com.stuart.walkietalkie;

import android.content.Intent;
import android.speech.RecognitionService;

/** Placeholder: Android requires an assistant to name a recognition service; the walkie records itself. */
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
