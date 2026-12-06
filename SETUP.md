# Walkie TalkAI — setup and features

The detailed guide. The short version is in the README. Written for v2.29 on main; the public release is v1.0.5.

## Before you start

- An Android phone.
- Your own Muse account, signed in and working.
- A second Android phone or tablet, for the first setup only (see below).
- The APK, from Releases.

## Setup, step by step

Open the app and the wizard walks through it, one screen per step:

0. **Make it yours** — pick a colour theme. The public build shows the disclosure from the README here, before anything else.
1. **Connect to your Muse** — enter your token and sign in. The token comes from your own Muse account.
2. **Microphone** — the permission. The app only listens while you hold to talk.
3. **Volume keys** — turn on the "Alli Walkie-Talkie keys" accessibility service (see below).
4. **Permissions** — battery set to Unrestricted, and notifications on.
5. **Home-screen widget** — add it if you want it.
6. **Speech engine** — pick your text-to-speech engine. Marmalade with the Kokoro pack is the recommended setup (see Voices).
7. **Hear replies on the speaker?** — default is no: replies speak into headphones or a car, never out loud in a room. Turn this on if you're mostly home alone.
8. **Hear replies in headphones?** — on by default. The car counts as a speaking route either way.
9. **Test the volume keys** — press Volume Up to hear the last reply repeated; hold Volume Down, speak, let go to send.
10. **You're set up** — hold anywhere on the main screen, or hold Volume Down anywhere, and talk.

The checklist lives under Settings → SETUP & SYSTEM, if you ever need to redo a step.

**Pairing is not a wizard step.** After the wizard, pair in Settings → PROVISIONING → "Re-pair gadget". The phone advertises itself for 3 minutes; the Muse app on the second device discovers it and runs the pairing. If nothing pairs in 3 minutes, the window closes and you tap it again.

**Battery is the step that decides whether it still works tomorrow.** Android puts apps to sleep, and a slept walkie misses replies. Do all three: battery Unrestricted (Settings → Apps → Walkie TalkAI → Battery), add it to the never-sleeping list (Samsung: Settings → Battery → Background usage limits), and pin it in Recents with "Keep open". This is the single most common cause of "it just stopped".

## The second device, plainly

Pairing happens once, over Bluetooth, from the Muse app on a second Android signed in as you. The pairing credentials don't exist until Meta's server mints them inside that Bluetooth ceremony — there is nothing to type in or paste. After that first setup, the second device isn't needed day to day.

One phone can't pair with itself. A laptop can't do it either — there's no Muse app on a laptop to run the ceremony. The working routes are a second device signed in as you, or someone else's phone temporarily signed in as you (the pairing record lands on your phone and your account).

## Talking: start, stop, and "over"

The Talk button has two gestures:

- **Tap** to start, **tap again** to send.
- **Hold** to talk, **let go** to send.

The volume keys mirror the button: Volume Down is talk (same tap/hold), Volume Up repeats the last reply. The widget works the same way: tap to start, tap again to send.

Three details:

- Recordings stop and send by themselves at **55 seconds**.
- Under half a second isn't a note, it's a blip — nothing is sent.
- If you start talking while your Muse is speaking, she stops first, so the start of what you say isn't lost.

**"Over"** is a spoken radio-style end of a turn. When a walkie turn ends and it actually spoke, your Muse says "over" after her last words. It's Firehose only, spoken only — there's no "over" shown on screen, and it never becomes the repeatable last reply. If a turn never spoke (wrong mode, or it errored), there's no "over".

## Modes

Three modes. One button cycles Firehose → Phrases → Shut up → Firehose. The button shows the mode's name. Default is Phrases.

- **Firehose** — everything your Muse writes is read aloud (as long as there's somewhere for it to go — headphones, car, or the speaker override).
- **Phrases** — nothing is read aloud except the parts your Muse marks (see the phrase system). Good for a quiet house.
- **Shut up** — nothing speaks, except a summons knock (see below). Switching to Shut up stops whatever is speaking; switching to Firehose clears the silence.

The tray cell's fill tells you at a glance: Shut up is dark, Phrases is amber, Firehose is white.

A thread can override the global mode — a quiet side chat can stay in Phrases while the main chat runs Firehose. Tap the thread's mode label to cycle it.

## Voices — Marmalade and Heart

The app speaks through whatever text-to-speech engine the phone offers. The recommended setup is **Marmalade**, a free on-device TTS app, with the **Kokoro** voice pack inside it. Kokoro handles the spoken forms — amounts, dates, names — the most cleanly of the engines tested.

**Heart** is the recommended voice to start with. To set it up: install Marmalade and open it once, add the Kokoro voice pack, then in the walkie pick Marmalade as the speech engine (wizard step 6, or Settings) and choose Heart as the voice. Then test and listen.

One thing to know: a fresh install silently starts on **Sarah**, not Heart — that's the seeded default. If you want Heart, pick it in the voice setting. Any Kokoro voice works; Heart is just the recommended start. Under Marmalade, the pitch and rate steppers step aside — the voice is the casting.

Everything runs on the phone itself. No voice audio is sent anywhere by the engine.

## Lanes — one voice per chat

A "lane" is a chat: the main chat and each side chat. The walkie talks straight into any of them — switch thread in the app and the talk button, the volume keys, and the widget all address that chat. Each thread keeps its own transcript on the phone.

Each chat can have its own setup:

- **Its own voice.** Pick it in that chat's Voice row; empty means "Main voice". That's how you tell your chats apart by ear.
- **Its own mode.** See above — a thread can follow the global mode or override it.
- **Its own on/off.** The Speak row turns voice on or off for that chat.
- **Its own pitch and rate** (hidden under Marmalade, like the main ones).

On screen, the speaking line names the lane: "Alli is speaking…" for the main chat, "<lane> is speaking…" for a side chat.

**The lane intro.** When the speaker changes, or after five quiet minutes, your Muse introduces herself at the start of a read-out — "Alli here", "Echo here". The same chat continuing back-to-back stays silent. There's no setting for the intro; it follows the speaker's name.

## Phrases

The phrase bank is canned phrases your Muse can trigger, so the things you make her say often come out the same way every time. They're stored as data, not code — new ones are added from the Console's Phrase Bank card, no rebuild needed.

Your Muse triggers a phrase by writing a marker in her reply:

- `[[walkie:phrase=<trigger>]]` — speaks that phrase.
- `[[walkie:phrase=<trigger>|<subject>]]` — speaks it with a subject slotted in. "I'm done." + "with the Linktree" becomes "I'm done with the Linktree."
- `[[walkie:say=<text>]]` — speaks any text, no bank entry needed.
- `[[walkie:bank_add=<trigger>|<text>]]` — adds or replaces an entry.
- `[[walkie:bank_remove=<trigger>]]` — removes one.

A reply carrying a phrase marker is a control message: the app speaks the phrase and doesn't read the reply out. In Phrases mode, that's the whole point — only the marked parts speak.

Phrases that ship with the app: summons ("Hey — are you there?"), ready ("Ready."), im_done ("I'm done."), need_you ("Need you."), need_go ("Need your go."), done ("Done!"), level_up ("Level up!"), new_lead ("New lead."), on_it ("On it."), all_set ("All set."), your_turn ("Your turn."), its_here ("It's here.").

**The summons pierces.** It's the one phrase that speaks in Shut up mode and through the silence latch — a knock, not a conversation. Everything else stays silent when it's meant to be silent.

**Sound effects.** Two ship in the bank, both tied to Habitica: a soft chime on a score, a flourish on a level-up. They're synthesized tones, no audio files. A phrase can carry one of those sounds instead of words.

## Volume keys and the accessibility button

The hands-free part runs on an accessibility service called **"Alli Walkie-Talkie keys"**. Turn it on in Settings → Accessibility → Installed apps. Android shows a strong warning — that's standard for any service that reads hardware keys. This one only watches the volume keys.

Once it's on, everywhere on the phone — any app, screen off included:

- **Volume Down** talks: tap to start, tap again to stop and send. Holding works as push-to-talk.
- **Volume Up** repeats the last spoken reply.

While the service is on, the keys are swallowed: they run the walkie instead of changing the volume. With the service off, the keys control volume normally.

Two chips in the app's header row:

- **The keys chip** reads "WALKIE KEYS" when the service is on, "VOLUME KEYS" when it's off. Tap it and it opens Accessibility settings, where the service is switched on or off.
- **The VOL chip** shows the music-stream volume as "VOL n/max". Tap it for a volume slider. It sets volume; it doesn't switch the keys.

If the volume keys stop doing anything, check the service first — Android sometimes turns it off after a restart or an app update. Re-enable it in Accessibility settings.

## When it doesn't work

In order:

1. **It won't reconnect.** First suspect: a filtering Private DNS or ad-blocker on the phone. Turn Private DNS off or set it to automatic and test again.
2. **It worked, then replies stopped — especially after the phone sat idle or overnight.** The battery manager killed it. Re-check the battery steps: Unrestricted, never-sleeping list, pinned in Recents.
3. **A note goes out and nothing comes back.** Check the mode isn't Shut up. Check the reply had written text — a reply that's only an audio attachment is never read out. Check the widget's state line shows Ready; if not, re-open the app and let it reconnect.
4. **Volume keys do nothing.** The accessibility service is off. Re-enable "Alli Walkie-Talkie keys".
5. **Repeat says there's nothing to repeat.** No reply has been spoken yet in this run of the app. Have a normal exchange first.
6. **Replies are spoken twice.** Note the time it happened — the app's log lines are time-stamped, and the time is what turns it into a fixable report.

The app keeps a plain-text log on the phone. It leaves the phone only if you choose to share it.
