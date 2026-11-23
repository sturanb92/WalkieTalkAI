package com.stuart.walkietalkie;

/**
 * Flavour flag for the two walkie lines (the Pebble project's
 * PERSONAL pattern, adopted for the tester-build delta spec,
 * 2026-11-20).
 *
 * PERSONAL = true  — Stuart's own build: his integrations live
 *                    (Habitica sound bindings, the Pebble /
 *                    Remote Bridge rows, the watch status emit,
 *                    the Skill XP announce provider, his Muse's
 *                    name as the main-chat speaker default).
 * PERSONAL = false — the public "Walkie TalkAI" line: those
 *                    integrations are gated off or absent, the
 *                    presentation name is the public one, and
 *                    the wizard carries the pre-pairing
 *                    disclosure. Behaviour otherwise identical:
 *                    speech modes, markers, route rules.
 *
 * This branch (public) carries PERSONAL = false. The personal
 * line carries true. The transcript identity key is NOT flavour
 * surface — it is a storage key and is identical in both lines
 * (delta spec Addendum 5, item 1).
 */
public final class BuildFlag {
    public static final boolean PERSONAL = false;

    /** The app's presentation name in this flavour. */
    public static final String APP_NAME =
            PERSONAL ? "Alli Walkie-Talkie" : "Walkie TalkAI";

    private BuildFlag() {}
}
