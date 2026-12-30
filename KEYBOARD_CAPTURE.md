# External keyboard shortcut capture

Developed and device-tested on tag v10 (f93f996), then ported to the upstream master branch for this pull request.

## Usage

On Android 36.1 and newer, use the single **Disable phone system keyboard
shortcuts** switch in Vento settings. No accessibility service is required.
Native capture applies to the focused session window and ends when leaving it.
Android reserves some keys and shortcuts. Native capture can display a system
hint about holding Escape to exit; this is system UI, not a Vento toast.
The public API is detected at runtime to retain the v10 Android build toolchain.

For older systems, the optional accessibility fallback is available:

1. Install app-debug.apk from the App job in the ci Actions workflow. It can coexist with the official release.
2. Open Vento settings > Capture system keyboard shortcuts.
3. Enable the Vento service in Android Accessibility settings and return to the remote session.
4. Disable the service in Accessibility settings to stop capture.

### Esc exit hint during native capture

If the system displays a long-press Esc exit hint during remote use, enable the
same optional Vento accessibility service. While native capture is enabled, the
service forwards only external-keyboard Esc directly to the focused remote
desktop and consumes that event before normal dispatch. Other shortcuts retain
the native capture path. This is intended to avoid the system Esc hint/timer;
effectiveness on manufacturer ROMs needs device validation.

With this service enabled, use phone Back/Home, app navigation, or the native
capture setting to leave remote input; long-press Esc is sent to the remote
desktop. Without the service, Android's native Esc behavior remains unchanged.

Only a focused remote desktop or its external-display input controller receives external keyboard events. Other apps, dialogs, the soft keyboard, lock screen and picture-in-picture are excluded. Phone Back, Home, Recents, volume and power controls remain available. Screen contents are not requested or read. Keys are not logged. No root or global setting changes are required.

Android may require Allow restricted settings in the app information menu before enabling a sideloaded accessibility service. Another key-filtering accessibility service may conflict. Manufacturer shortcuts intercepted before accessibility filtering cannot be guaranteed to work, including some MIUI/HyperOS shortcuts.

## Device validation

- Compare Alt+Tab, Win+E, Win+D, Ctrl+Esc and ordinary typing before and after enabling capture.
- Test held keys, repeat and modifier release; confirm events reach Windows once.
- Hold Ctrl/Alt/Win while changing apps, opening a dialog, locking or disconnecting. Confirm no stuck remote modifiers and normal local typing.
- Test external-display sessions and the phone input controller.
- Confirm navigation, volume and the soft keyboard work. Disable the service and verify system shortcuts return.
- Record phone model, OS version and combinations still consumed by the ROM.

## Build

The existing ci workflow builds the app with the Android toolchain on a GitHub Linux runner. It builds a debug APK with the repository fixed debug key. No local SDK/NDK installation is needed. The APK cannot replace an official release signed by the original author.
