# Volume Zoom

Lets you turn media quieter than Android's lowest volume step, or louder than its highest,
using only the hardware volume keys.

## Behaviour

**Quieter (fine):**

1. Turn media down to its lowest audible step (index 1) the usual way.
2. **Hold volume down** for 400 ms to zoom in. You land on fine step 0, which is plain
   index-1 volume (0 dB). The hold only switches modes and does not step any further.
3. In fine mode (10 steps below 0 dB, by default 3 dB each, down to −30 dB):
   - volume down: one step quieter, repeating while held. Holding stops at step 10.
     A fresh press on step 10 mutes and leaves fine mode.
   - volume up: one step louder, repeating while held, stopping at 0 dB. A fresh up
     press at 0 dB zooms out and raises the system volume as usual.

**Louder (boost):**

1. Turn media up to its highest step.
2. **Hold volume up** for 400 ms, with the press starting at the top step. You land on
   boost step 0 (0 dB). A hold that starts lower and reaches the top through key repeat
   does not boost.
3. In boost mode (10 steps above 0 dB, by default 1.2 dB each, up to +12 dB, or off):
   - volume up: one step louder, repeating while held. Step 10 is the limit.
   - volume down: one step quieter, repeating while held, stopping at 0 dB. A fresh down
     press at 0 dB zooms out and lowers the system volume as usual.

A limiter at −1 dBFS keeps boosted peaks from clipping. Boost makes quiet passages
louder, but it can't make already-loud, full-scale audio any louder. It also drives the
speaker harder; the phone's own speaker protection still applies.

**Both:** a quick press at either end behaves as usual. Any other change to the media
volume (system slider, switching to headphones or Bluetooth) leaves the zone.

This works with nothing playing too, because on Pixel/AOSP the idle volume keys adjust
media. On phones where idle keys change the ringer, turn off "Volume keys control media
when nothing is playing" in the app, and it will then only act while media plays.

A small indicator at the right edge shows the current step: blue for fine, orange for boost. You can turn it off.

## How it works

- `ZoomService` is an accessibility service that filters key events
  (`flagRequestFilterKeyEvents`). It takes keys only when the audio mode is normal and the
  keys target media (playing, or idle on Pixel/AOSP), or while a zone is active. It never
  handles calls or the ringer. While a screen saver (Dream) is active, it intercepts
  unconsumed volume keys and adjusts `STREAM_MUSIC` directly so the native volume slider
  appears without waking the dream. Around `adjustStreamVolume` calls, it briefly promotes
  itself to a `specialUse` foreground service (1 s debounce, no `POST_NOTIFICATIONS`
  permission) so Android 17's Background Audio Hardening permits mute, zoom-out, and dream
  volume adjustments.
- `ScreenOffKeys` activates a silent remote `MediaSession` (`VolumeProvider`) inside
  `ZoomService` only while a zone is active and the screen is off. Android routes screen-off
  volume presses to that session so fine and boost steps keep working without waking the
  screen and without a persistent foreground service, notification, or icon. When the screen
  wakes or the zone ends, the session is released immediately.
- `Gain` puts a `DynamicsProcessing` effect on the global output mix (session 0), sets its
  input gain (a flat dB scaler), and adds a limiter for boost. The effect exists only
  while a zone is active. Otherwise the audio path is left alone.
- `ZoomController` and `RemoteVolumeBridge` form the state machine. They have no Android
  dependencies and are unit tested.

## Limitations

- Entering fine or boost mode (the initial edge hold) requires the screen to be on, because
  Android bypasses accessibility key filters while the screen is off and the screen-off
  `MediaSession` stays inactive outside a zone. Once zoomed in, volume keys continue to step,
  mute, and zoom out with the screen off.
- Global (session 0) effects are deprecated. They work on Pixels, but some OEMs or
  offloaded or hardware-tunneled playback can bypass them.
- Another app holding a higher-priority global effect can take control. The indicator
  then shows `lost`.

## Install

Download `volume-zoom-vX.Y.Z.apk` from
[Releases](https://github.com/johnrichardrinehart/volume-zoom/releases) and check it
against the `.sha256` file. Every release is signed with the same key:

```
SHA-256 8A:DD:AC:26:87:05:59:60:6D:8E:F9:ED:D5:8D:86:89:DF:18:E1:AE:69:B3:48:BF:77:95:C3:5E:76:B2:2C:8C
```

Then, in **Settings → Accessibility → Volume Zoom**, turn on **Use Volume Zoom**. Leave
**Volume Zoom shortcut** off: it only adds a floating accessibility button, and the volume
keys work without it.

If you installed the APK from a file, Android 13+ answers with "App was denied access".
After that first refusal, **App info → ⋮ → Allow restricted settings** becomes available.
Allow it, then turn the service on again. Installs from an app store such as F-Droid are
not restricted.

## Build

The build uses Nix only: aapt2, kotlinc and d8 run directly, with no Gradle.

```sh
nix build            # result/volume-zoom-unsigned.apk
nix flake check      # APK, state-machine tests, formatting
nix run .#install    # sign with the release key, adb install, enable the service
```

`nix run .#sign -- IN.apk OUT.apk` signs with `VOLUME_ZOOM_KEYSTORE` and
`VOLUME_ZOOM_KEYSTORE_PASSWORD`, or with `~/.local/share/volume-zoom/release.{p12,pass}`
if those aren't set. The state machine (`core/`) is plain Kotlin with no Android
dependencies. Its tests run on the JVM.

## Releasing

Bump `version` and `versionCode` in `nix/packages/volume-zoom.nix`, then push a tag
`v<version>`. The release workflow runs the checks, checks the tag against the version,
signs the APK with the keystore from the `VOLUME_ZOOM_KEYSTORE_BASE64` and
`VOLUME_ZOOM_KEYSTORE_PASSWORD` secrets, and publishes the APK with its SHA-256.

## Testing on a device

`adb shell input keyevent` events skip accessibility key filters, so they can't exercise
the zoom. The filters also get no auto-repeat, only the down and up edges, so the
controller times holds and repeats itself. Use a virtual uinput keyboard, which goes through the same path as the
hardware keys:

```sh
python3 tools/uinput-keys.py down:600 | adb shell uinput -   # hold 600 ms
python3 tools/uinput-keys.py up | adb shell uinput -
adb logcat -s VolumeZoom
```

`tools/measure-tone.py` records the laptop's raw mic (not the rnnoise source) and
reports the level of a 1 kHz test tone, taking the median over 250 ms windows.

### Measured (Pixel 11 Pro XL, Android 17, speaker, media index 1/25)

1 kHz tone at −4 dBFS, phone 2–5 cm from the laptop mic. "Below floor" is
noise-corrected; steps 9–10 had only 3–8 dB SNR.

| fine step                                | expected | measured below floor |
| ---------------------------------------- | -------- | -------------------- |
| 0 (floor, idx 1 = −51.2 dBFS at the mic) | 0        | 0                    |
| 1                                        | −3       | −2.5                 |
| 2                                        | −6       | −5.3                 |
| 3                                        | −9       | −8.3                 |
| 4                                        | −12      | −11.2                |
| 5                                        | −15      | −14.6                |
| 6                                        | −18      | −17.9                |
| 7                                        | −21      | −20.5                |
| 8                                        | −24      | −23.8                |
| 9                                        | −27      | −25.9                |
| 10                                       | −30      | −30.5                |
| mute (down on step 10)                   | —        | at the noise floor   |

For comparison, index 2 is only 3.3 dB louder than index 1 on this phone.

## License

[0BSD](LICENSE)
