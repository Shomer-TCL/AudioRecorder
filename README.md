# Shomer Recorder

A voice recorder for keypad flip phones (made for the TCL Flip 2, 240x320 screen), driven only by the D-pad, OK and the two soft keys.

It is built on **Audio Recorder by Dmytro Ponomarenko (Dimowner)**, https://github.com/Dimowner/AudioRecorder. The recording and playback engine, storage and settings are his; this fork adds a new key-driven screen (`app/src/main/java/com/dimowner/audiorecorder/shomer/`). Licensed under the Apache License 2.0, as the original (see `LICENCE`).

## Keys

Record tab
- OK: start recording; OK again: stop and save (named by date and time).
- Right soft key: pause / continue.
- Left soft key: menu (quality, format, sample rate, bitrate, channels, mic source, file names, theme, trash, about).
- Left/right: switch to the Play tab (does nothing while recording).
- Back while recording: the app goes to the background and keeps recording.
- When Android reports a call, the recorder pauses; it does not automatically resume afterward.

Play tab
- Up/down: move through the list (playback keeps going).
- OK: play / pause / continue. Long OK: select for multi-select.
- Left: back to the start; within the first 3 seconds: previous recording. Right: next recording.
- Hold left/right: seek; the longer it is held, the bigger the jumps.
- Right soft key: delete (to Trash, with Undo for 5 seconds). Back: stop playback.
- Left soft key: menu (rename, share, info, select, speed, sort, trash, settings, about).

Package: `com.shomer.recorder`.

## ROM prerequisites

Shomer Recorder (`com.shomer.recorder`) is a regular app on Android 8.0 or later.
It does not need a platform certificate, `privapp-permissions` XML, device-owner
role, or ROM service. The launcher is
`com.dimowner.audiorecorder.shomer.ShomerActivity`. Allow the normal microphone
permission for recording and notifications where Android requires them. Keep the
standard Android microphone/audio and foreground-service support available;
a compatible document picker is needed only for selecting another save folder.
System audio capture requires Android's separate screen/audio capture consent
and compatible source apps. Check the phone's stock call behavior separately.

## Building Shomer Recorder

Use JDK 17 with the checked-in Gradle 9.8.0 wrapper, Android Gradle Plugin
9.4.0 and Android SDK 37.

```sh
./gradlew :app:assembleReleaseConfigRelease
```

Use the **`releaseConfigRelease`** variant for a Shomer distribution build.
The APK is under `app/build/outputs/apk/releaseConfig/release/`. For local
development, use `./gradlew :app:assembleDebugConfigDebug`. These are build
targets, not a recommendation to use a development signing key for public
distribution. The release configuration currently uses the repository's
development signing configuration; do not switch the signer of an installed
build without planning how users will keep their recordings. The original
Dimowner package on F-Droid or Google Play is a separate app, not this Shomer
build.

## Recording storage and recovery

Recordings default to app storage. To use another location, select **Save
folder** in the recorder menu when the Android folder picker is available.
If the selected location cannot be opened at recording time, the app can
fall back to app storage and show a warning. Keep an independent copy of
important files before uninstalling or replacing the app.

If recording is paused by a call, press the right soft key to continue
when ready, or OK to stop and save. Recording stops before known free space
runs out when the storage provider exposes that information. Starting too
close to the reserve returns a storage warning. Recovery can salvage supported
unfinished recordings, but cannot guarantee that all recorded audio survives a
full disk, force-stop, or device failure.

Moving a recording to **Trash** is reversible. The right soft key offers Undo
for five seconds after a successful move; later you can restore it from Trash.
Permanent deletion and **Empty trash** are different actions and cannot be
undone.

## Tests

[Recorder emulator E2E](https://github.com/Shomer-TCL/AudioRecorder/actions/workflows/android-e2e.yml)
runs manually or when its workflow file changes on master. It checks host test
results even if Gradle ignores a failing test, installs the debug and test APKs,
runs Room and selected AAC timeline/recovery tests, and exercises keypad
record/save/play. The emulator passes silence instead of host microphone input
([Android Emulator documentation](https://developer.android.com/studio/releases/emulator)).
No personal audio, production key, release build, or publication is involved.
Bitrate measurements and physical microphone, telephony, and codec compatibility
still need appropriate separate testing.

Run focused host-side and legacy engine tests locally:

```sh
./gradlew :app:testDebugConfigDebugUnitTest --tests '*ShomerRecorderRegressionTest'
./gradlew :app:jacocoTestReport
```

The existing Gradle test configuration can continue after a failing test.
Check the JUnit XML/HTML results, not only Gradle's exit code. JaCoCo writes
unit coverage to `app/build/reports/jacoco/`. The existing
`jacocoFullReport` and `jacocoTestCoverageVerification` tasks also require
a connected device or emulator.

The focused tests cover the recording-call state gate, consistent units
for the disk reserve, and Trash/Undo outcomes (partial successes and
failures). They do not simulate the real telephony/audio stack or filesystem
provider on a TCL Flip 2. On hardware, verify an incoming call while
recording and starting, resume and playback after the call, a controlled
low-space test in a disposable folder, and undoing single and multiple moves.

## License

Based on [Audio Recorder](https://github.com/Dimowner/AudioRecorder) by
Dmytro Ponomarenko. Licensed under the [Apache License 2.0](LICENCE).
