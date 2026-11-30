# Friction log

Notes on what slowed the work down, newest section last. Add a section per track.

## Lanner Direct, input latency (D4, Nov 28, 2026)

- **No .NET tooling on the desktop.** There is no `dotnet`, `ilspycmd` or `monodis`; installing the SDK with
  Microsoft's install script was refused by the permission system. The game's code was read with a 250-line
  ECMA-335 reader written for the purpose (calls and string constants per method). That answers "who calls
  what, from which callback" and not "under which condition". A decompiler in a shared tools folder would help
  every squad that reads the game.
- **No Xvfb.** `tools/native-engine/devloop/run.sh` assumes `xvfb-run`. A headless sway with Xwayland
  (`--unsupported-gpu`, `WLR_RENDERER=pixman`) and lavapipe stood in; its IPC socket needs a short
  `XDG_RUNTIME_DIR`.
- **Shared scratch source moved under me.** Another squad's `output/direct/engine/godot-src` was renamed while
  this track used it as a clone source and as `DROIDDECK_GODOT_SRC`; each squad should clone its own copy.
- **The latency rows cannot split the chain.** `toChangedFrame` is one number from the pad ring to the
  compositor: Steam Input, the game's read and Godot's buffer are inside it. The engine now has a counter for
  the buffer's part; Steam Input's part still needs the `key:` arm on the phone.
- **Godot's own frame counter is unusable for timing the patch**, because the patch advances it while it
  delivers events; the test scene's analysis orders lines by time against the process steps instead.
- **Machine load.** Three squads building Godot at once put the load average at 15 on 16 threads; a 6-job
  template build took 25 minutes.
- **Cut off by a usage limit while waiting on CI (2026-11-28), resumed 2026-11-29.** The lost background job was
  the watch on `native-engine-build.yml` run 46160141210 and Build APK run 46160150662; both had finished green,
  but nothing recorded that, so the resumed run had to rediscover it from `gh run list`. A long CI wait should
  leave a note (run ids and what they prove) in the lab request before it starts waiting. `gh run view --log` on
  a 30-job run fails ("too many API requests"); use `--job <id>`.
