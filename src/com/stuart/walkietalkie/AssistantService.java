package com.stuart.walkietalkie;

import android.service.voice.VoiceInteractionService;

/**
 * Makes Alli Walkie-Talkie eligible as the device's default digital
 * Assistant. Stuart selects it in Settings -> Default apps ->
 * Digital assistant app; invocation goes to AssistantSessionService.
 */
public class AssistantService extends VoiceInteractionService {
}
