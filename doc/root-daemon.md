# Root server (headless, no MediaProjection / Accessibility consent)

droidvnc-ng normally needs two Google/Android consent flows before it can serve a screen:

* **MediaProjection** - a per-capture consent dialog for screen content, plus a foreground
  service of type `mediaProjection`,
* **Accessibility** (or the app's own input method) - for injecting remote input.

On a rooted device both capabilities already exist for the `system` user (uid 1000), which holds
`INJECT_EVENTS` and is the only uid DisplayManagerService accepts a mirroring `VirtualDisplay`
for. The root server therefore runs the app's own server code as uid 1000 and skips both flows:

| Part    | Normal app                            | Root server                                    |
|---------|---------------------------------------|------------------------------------------------|
| server  | `MainService` (Service, app process)   | `MainService`'s JNI methods via `app_process`  |
| capture | `MediaProjection` + `ImageReader`      | `VirtualDisplay` + `ImageReader` (`RootCapture`)|
| input   | `AccessibilityService` / input method  | `Instrumentation` injection (`RootInput`)      |
| start   | user presses Start / autostart         | same two triggers, via `su` (`RootLauncher`)   |

Nothing is patched at the binary level: the APK is built from this repository, the server is a
normal class of the app (`net.christianbeier.droidvnc_ng.root.RootDaemon`) and is started by
`app_process` instead of by an Activity.

## Platform constraints (measured on a Huawei V10, EMUI 10 / Android 10)

1. **The virtual display requires uid 1000.** `DisplayManager.createVirtualDisplay()` with
   `VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR` returns `null` for any other uid, and
   `DisplayManagerService` logs `Permission denial: ... requires CAPTURE_VIDEO_OUTPUT`. Calling it
   as root does not help either; the caller has to be uid 1000 ("android" package).
2. **AF_INET sockets require AID_INET (3003) on EMUI.** `socket(AF_INET, ...)` fails with
   `EACCES` for uid 0 (magisk domain), uid 1000, 2000 and 10000 alike unless the process is in
   group 3003. `setenforce 0` is refused (`Invalid argument`) and `magiskpolicy --live` fails
   (`failed to load policy`), so the process has to *have* the group instead. The launcher
   therefore uses `su -g 1000 -G 3003 -G 3004 1000 -c ...` and needs no SELinux change at all.
   (`Process.setgroups()` cannot be used instead: Android's `libcore.io.BlockGuardOs` has no
   `setgroups` wrapper.)
3. **`/data/adb` is not traversable for uid 1000** (0700), hence the runtime directory is
   `/data/local/tmp/droidvnc-root`.
4. **`app_process` only sees `classes.dex` of an APK.** The app is multidexed and D8 does not
   promise which dex file a class ends up in, so the launcher unpacks all `classes*.dex` of the
   installed APK into the runtime directory and puts each of them into `CLASSPATH`. Pointing
   `CLASSPATH` at the APK alone ends in
   `No pending exception expected: java.lang.ClassNotFoundException` as soon as the class moves
   to a secondary dex file.
5. **`/data/app/*/lib` is not traversable for uid 1000** and an `app_process` process has no
   `AssetManager` for this package, so the native lib and the noVNC assets are extracted out of
   the installed APK by a short root-only `prepare` run before the server starts.

## Build

```sh
./gradlew :app:assembleDebug        # or assembleRelease, then sign
```

## Install / start

1. Install the APK (`adb install -r app/build/outputs/apk/debug/app-debug.apk`).
2. Open the app, scroll to the top of the settings and enable **Use Root**. The Magisk/SuperSU
   prompt appears right away - grant it permanently. If the grant is denied the switch flips back
   and a toast explains why.
3. Optional: set port and password as usual, and keep **Start on boot** enabled.
4. Press **Start**. The server comes up without any consent dialog; while it runs, the permission
   dashboard is hidden and the Use Root switch is locked (stop the server to change it).

Starting on boot uses the normal `OnBootReceiver` path: in root mode it launches the server
through `su` instead of waiting for `InputService`. Note that Android keeps broadcast receivers
disabled after a *force stop* of the app until it is launched again, so a force-stopped app will
not come back on its own.

## Verify

```sh
adb logcat -s RootVncLauncher                                   # start/stop, su hand-off
adb logcat -s RootVnc                                           # daemon, until the buffer rotates
adb shell su -c 'ss -ltn | grep -E ":5900|:5800"'
adb shell su -c 'cat /data/local/tmp/droidvnc-root/boot.log'     # script phases, rc codes
```

Expected daemon log lines: `socket preflight ok`, `vncStartServer(5900) -> true`,
`input: Instrumentation ready`, `virtual display created: <id>`, `ready: rfb on port 5900`.

Clients: any VNC viewer on `:5900` (password from the app settings), or the bundled noVNC web
client

    http://<device>:5800/vnc.html?port=5900

The page is served on `port - 100` (LibVNCServer derives that when `httpPort` is 0, so a port of
100 or less means no web client), but the WebSocket has to go to the **RFB port**: LibVNCServer
performs the upgrade inside `rfbNewClient()`, the file server in `httpd.c` only ever serves files.
Without `?port=5900` the page therefore tries `ws://<device>:5800/websockify` and fails with
"Failed to connect to server".

## Security

* VNC authentication is a single DES-based password challenge with no transport encryption. The
  server binds `0.0.0.0`; only run it on a trusted network, or tunnel it (SSH port forward).
* The server runs as uid 1000 and therefore sees everything the screen shows, including
  passwords typed into other apps.
* Set a password in the app settings; the upstream default is public knowledge.

## Limitations

* Rotation: the framebuffer geometry is fixed at startup. After a rotation the stream stays at
  the old size with the content scaled; restart the server to pick up the new geometry.
* The screen is kept on with a `SCREEN_BRIGHT_WAKE_LOCK`; there is no "screen off" mode yet.
* `RootInput` maps the common X11 keysyms (ASCII, modifiers, F1-F12, arrows, keypad, a few named
  keys) and passes printable ASCII through `KeyCharacterMap`. Non-ASCII keysyms, IME composition
  and hardware-specific keys are not handled.
* One client at a time is fine; the server shares one framebuffer for all clients.
* Only the `arm64-v8a` ABI is prepared.

## Uninstall

```sh
adb shell su -c 'rm -rf /data/local/tmp/droidvnc-root'
adb uninstall net.christianbeier.droidvnc_ng
```
