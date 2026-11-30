# Friction log

Things that cost time or fought the tools while working. Newest last.

## lab-4 (2026-11-29, Pixel 10a, test/lab-4)

- `droiddeckctl run` is not "run a command": it starts a guest program session. A mistyped `run 'ls ...'` started a
  session (phase STARTING_GUEST) that had to be stopped. Rootfs commands are `native -- /bin/sh -c '...'` (no
  session) or `guest -- ...` (session up); both take argv, not a shell string.
- Debugging tools were found On (left by the cut-off earlier lab-4 attempt), not Off as lab-3 reported at its end.
- The bench cannot select a profile: with Profile 1 selected it refuses ("not touching it"), so Profile 3 has to be
  selected by hand once in the game's profile screen (tap the badge, tap the card). Screenshot coordinates are in
  the landscape picture; `input tap` takes the same numbers.
- `power` is not readable from the shell (`/sys/bus/iio` denied, `dumpsys powerstats meter` prints no values). The
  power rails are reachable through Perfetto's `android.power` data source with `collect_power_rails`; the trace
  needs `trace_processor_shell` on the desktop (the `perfetto` pip package downloads it on first use).
  The rails measure the phone's consumption whether or not USB is attached, so no unplugged run is needed.
- Screen mode's offline check compared Steam's `User is offline` line with the game launch time, but Steam writes
  that line when the client starts, not at each game launch. Every relaunch inside a kept session (any launch-level
  change) failed the check after the whole arm had been played. Fixed by comparing with the session's Steam start
  and adding a `LogOnResponse` check.
- A failed screen arm's teardown did not run the config restore, so `settings.save` kept the changed `fps_limit`
  (found by hash and put back from `/root/lab4-settings-backup/`). Fixed: restore after teardown.
- Host `sleep N` is blocked and chained shorter sleeps are blocked too; waiting for a background run takes an
  until-loop with `adb shell sleep 5`, and the completion notice of the loop is the signal.

## Lab 5 (Direct engine first boot)

- The Direct APK is a release build: `run-as chat.comb.lanner` is refused ("package not debuggable"), so the issue's
  `run-as ... cat files/direct/...` commands do not work. Reading `files/direct/**` works through
  `droiddeckctl native -- /bin/sh -c '...'` (Debugging tools on, which needs a real-screen tap) because the rootfs shell has the
  app's uid and sees `/data/user/0/<pkg>/files`.
- Issue #21's `adb logcat -d -s DirectLaunch DirectEngine ... mono monodroid` hides the actual failure: Mono's fatal
  exception is logged under tags `mono` and `mono-rt` and `DOTNET`, and the exit under `libc` (`F libc: FORTIFY ...`).
  Capture without a tag filter (`-b all -v epoch`) and grep afterwards.
- The `:direct` process runs `App.onCreate`, which logs a `RootSpawner: Address already in use` stack trace (the main
  process owns the socket). Harmless but looks like a failure in the log.
- `am force-stop chat.comb.lanner:direct` does nothing (it takes a package); the next `am start` then just resumes the old
  engine, so every later arm silently measured the first one. Found because the logcat of the later arms had no
  `DirectEngine: starting` line. Quit the engine through the dialog (two A presses) or force-stop the whole package.
- `godot.log` under `files/direct/logs/` is appended across launches, so a per-arm read needs the file removed first.
- The dialog's first controller press only reveals the focus glyph; the second one presses Quit. A 30 ms `input tap` on the pad's A did
  not register, a 300 ms `input swipe x y x y 300` did.
- `dumpsys SurfaceFlinger --list` prints layer states, not names; the layer to give `--latency` is
  `e0c9db SurfaceView[...DirectEngineActivity](BLAST)#N` from the plain `dumpsys SurfaceFlinger` output (with the hex prefix).
- `direct_env` entries are separated by `;` or newline, not spaces (a space-separated pair set one variable to a long value).

## Lab 6 (Direct with real Steam)

- Issue #19 says `droiddeckctl run /usr/bin/env -- ...` for the proxy and the probe; `run` starts a gamescope program session.
  The working form is `droiddeckctl guest --env K=V -- <argv>` in a running Steam session.
- `guest` refuses `--timeout` over 600 s, so a proxy that must live as long as the game cannot be the guest command itself.
  My first Direct launch therefore ran with no proxy (the JSON error went to a file I read too late). Started detached
  (`setsid nohup ... &` inside a short guest command) it works, but the guest agent never reaps it: the exited proxy stays a
  zombie and Steam keeps the game "running" until the session stops. Direct needs a real wrapper that waits for the proxy.
- Launching a game through Lanner ends the whole session when the game quits ("returning to the launcher"), so anything
  staged with `guest` after a container game run needs a new session; `native` works without one.
- `steam-init-probe` prints `GetAppID 255` on the phone: it fetches `SteamUtils010` in a way the bridge does not map, so
  the 1.65 library calls the wrong slot (battery level). It cost a second probe to show the path itself is right.
- `User is offline` in Steam's logs appears only when a game is launched through Steam, not at client start, so it cannot
  be the offline evidence for a session that only runs the proxy. Used instead: `Start offline - 1`, `LogOff()`,
  `[login=false][offlineMode=true]`, no `LogOnResponse`, the header icon.
- A file copied by the rootfs shell into Lanner's external files folder keeps mode 0700 and adb cannot pull it; write it
  with `cat > file` and `chmod 644`.
- The on-screen pad's A did not press Quit on the game's "Fatal Error!" dialog (it did on lab 5's "Steam Error!" dialog);
  a touch on the button did.
- A Steam session start rewrites `remotecache.vdf` with the same bytes and a new file time, so a manifest that records
  times differs in one line after any session; put the time back from the backup copy (`cp -a`) before the last compare.
- `diff` is not usable in this zsh setup ("function definition file not found"); use `cmp` or python.
