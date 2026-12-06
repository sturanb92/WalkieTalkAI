# Walkie TalkAI

Push-to-talk Android app for talking with your Muse by voice. Hold to talk, let go, and your Muse replies out loud.

**You need a second Android phone or tablet for the first setup.** Pairing only works from a second device running the Muse app, signed in as you. One phone can't pair with itself. After that first setup, the second device isn't needed day to day.

> Before you pair: this app is an independent project — it isn't made or endorsed by Meta. It connects to your own Muse with your own sign-in; no access token is built into the app, and nothing you say goes anywhere except to your Muse. It works through Muse's gadget pairing, which Meta controls and could change or withdraw — if that happened, the app would stop working. The setup guide walks through each step before you pair.

## Try it

Grab the APK from [Releases](../../releases) (v1.0.5). Install it, open it, and follow the setup steps. You'll need your Muse sign-in and a second Android device for pairing.

Your Muse can help you set it up — it can read the [setup guide](SETUP.md) and walk you through it.

## Build it

No Gradle. `bash build.sh` builds and signs the APK.

You need:
- A JDK (the script uses `~/jdk`)
- Android SDK with build-tools 37.0.0 and platform android-34 (the script uses `~/android-sdk`)
- Your own keystore. The repo has no keystore — bring your own `keystore.jks` and set the password before building: `export WALKIE_KS_PASS='...'`. The same password is used for the store and the key. Anyone can build it. Only the key holder can update the shipped app.

## What it does

- Hold-to-talk widget and in-app talk button
- Replies read aloud on the phone (on-device TTS), headphone-aware
- Pairs over Bluetooth through the Muse app's gadget pairing

Current: v2.29 on main. Public release: v1.0.5.
