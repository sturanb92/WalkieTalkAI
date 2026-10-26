package com.stuart.walkietalkie;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.service.voice.VoiceInteractionSession;
import android.service.voice.VoiceInteractionSessionService;

/**
 * Assistant invocation lands straight on the walkie's Talk screen:
 * when the system shows the assistant session, we open MainActivity
 * and dismiss the session overlay.
 */
public class AssistantSessionService extends VoiceInteractionSessionService {

    @Override
    public VoiceInteractionSession onNewSession(Bundle args) {
        return new AssistantSession(this);
    }

    static class AssistantSession extends VoiceInteractionSession {
        AssistantSession(Context context) {
            super(context);
        }

        @Override
        public void onShow(Bundle args, int showFlags) {
            super.onShow(args, showFlags);
            try {
                Intent i = new Intent(getContext(), MainActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                getContext().startActivity(i);
            } catch (Exception e) {
                // If the launch fails, the user can still open the app
                // normally; nothing else sensible to do here.
            }
            finish();
        }
    }
}
