package com.stuart.walkietalkie;

import android.service.voice.VoiceInteractionService;

/**
 * Makes the agent Walkie-Talkie eligible as the device's default digital
 * assistant (v1.9). Stuart selects it in Settings -> Default apps ->
 * Digital assistant app; invocation goes to AssistantSessionService.
 */
public class AssistantService extends VoiceInteractionService {
}
