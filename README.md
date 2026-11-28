# AndroidTV Pointer — a D-pad mouse for the Netflix app on Android TV

Some Android TVs ship the **phone/tablet** build of Netflix instead of the proper TV (leanback) one.
That build is built for a touchscreen, so a normal TV remote can barely drive it — focus gets stuck on
long episode lists, the **Resume** button, the search keyboard and the in‑player controls.

This is a tiny **accessibility service** that fixes it by turning the remote into a **mouse pointer**: a
white arrow you move with the D‑pad and click with **OK**. Because it clicks the exact spot on screen
(via `dispatchGesture`), it reaches everything the plain focus could not. No root, no internet permission,
nothing leaves the device.

> It is written against the Netflix package by default, but the pointer engine is app‑agnostic — see
> [Adapting it to another app](#adapting-it-to-another-app).

## Features

- **Mouse pointer** driven by the D‑pad; **OK** clicks exactly under the arrow.
- **Tap vs hold:** a tap moves one small precise step; holding an arrow **glides** and accelerates.
- **Edge scrolling:** hold an arrow at a screen edge and the page/row under the pointer keeps scrolling.
- **Auto‑hide:** the arrow fades after ~2.5 s of no movement (like a real mouse) and returns on the next move.
- **Snap to the bottom tab bar** so it is easy to land on; keep holding to scroll past it.
- **Typing:** point at the search box, press OK, then tap the on‑screen keyboard keys.
- **In the video player:** while watching, **Left/Right skip 10 s** and **OK brings up the controls / pauses**;
  **Up/Down** summon the pointer so you can hit the seek bar, Audio & Subtitles, speed, etc.
- A small **settings screen** (shows on the TV home) for pointer speed (1–5), edge scrolling and snap.

## How it works

It is an `AccessibilityService` with `canPerformGestures` and `flagRequestFilterKeyEvents`:

1. It filters the remote's key events (`onKeyEvent`) only while the target app is on screen.
2. A full‑screen, untouchable `TYPE_ACCESSIBILITY_OVERLAY` draws the arrow.
3. D‑pad keys move the arrow (a small handler loop gives smooth, accelerating motion and survives remotes
   that emit bursts of down/up while a key is held).
4. **OK** fires a one‑finger tap at the arrow with `dispatchGesture`; edge pushes fire a swipe to scroll.

Because the taps are real touches, the host app behaves exactly as it would under a finger.

## Build

You only need a JDK, `python3` (with Pillow, for the generated icons) and the Android SDK — **no Gradle**.

```bash
# 1. Point at your Android SDK (must have platform android-28 and build-tools)
export ANDROID_SDK_ROOT=$HOME/Android/Sdk

# 2. Build (first run generates a local debug signing key under keystore/)
./build.sh            # -> tv-remote.apk
```

## Install

```bash
adb connect <tv-ip>:5555
adb -s <tv-ip>:5555 install -r tv-remote.apk
```

Then enable it once on the TV: **Settings → Device Preferences → Accessibility → TV Remote for Netflix → On**
(or set `settings put secure enabled_accessibility_services` via adb). Open Netflix and use the remote.

## Controls

| Key | What it does |
|---|---|
| Arrows | Move the pointer. Tap = one small step; hold = glide (accelerates). |
| Arrow held at an edge | Scrolls the page / row. |
| OK | Click under the pointer (tile, Resume, a keyboard key, a player button). |
| ▶▶ / ◀◀ | Pointer speed up / down (1–5). |
| Hold OK ~1 s | Turn the whole helper off / on. |
| In player, while watching | Left/Right skip 10 s · OK = controls/pause · Up/Down = summon the pointer. |

## Adapting it to another app

The pointer engine is generic; only three small spots know about Netflix, all in
[`RemoteNav.java`](src/tv/home/remote/RemoteNav.java):

- `netflixActive()` — the package name it should act on.
- `keyboardVisible()` — detecting the on‑screen keyboard window.
- the in‑player seek pass‑through (relies on the host player's own Left/Right seek).

Change the package in `netflixActive()` to target a different touch app.

## Notes

- `keystore/`, `build/` and the generated icons are git‑ignored. The first build creates a throwaway debug
  key; use your own key for anything you distribute.
- This project does **not** contain, modify or redistribute the Netflix app, and it does not touch DRM. It
  only injects touch events the way a finger would.

## License

MIT — see [LICENSE](LICENSE).
