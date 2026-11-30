# Friction log

Confusion, tool friction and places where the work fought the architecture, as they happened. Newest last.

## 2026-11-28/29, squad D1 (Lanner Direct engine), `direct/engine`

- The first run was cut off by a usage limit with the host activity written but uncommitted and no docs; the
  resumed run had to rebuild the picture from `git diff`, the build logs in `output/direct/engine/logs/` and the
  two milestone notes. Committing in smaller steps (host code as soon as it compiled) would have lost less.
- Gradle from the shell picked JDK 25 (`Unsupported class file major version 69`) and then had no SDK location.
  This worktree needs `JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 ANDROID_HOME=$HOME/Android/Sdk` on every
  call; there is no `local.properties` in a fresh worktree.
- A full local APK (`assembleDebug`) stops at `verifyRuntimeInputs` ("run tools/build_local.sh"), which needs
  Docker and the preload toolchain. For the Direct host, `:app:checkDebugDuplicateClasses :app:mergeDebugNativeLibs
  :app:mergeExtDexDebug :app:directKitZip` was enough to prove the aar merges; the real APK comes from CI.
- Godot's Android library declares `androidx.core.content.FileProvider` with its own authority; Lanner declares
  the same class, and the manifest merger refuses both. Fixed by a patch on Godot's library manifest
  (`android_lib_manifest.py`) rather than `tools:node="remove"` in Lanner's manifest, so normal builds stay as
  they were.
- The aar carries its own `libc++_shared.so` (NDK 28) and Lanner's CMake build ships another (NDK 27 by default):
  one APK, one file of that name. The aar's copy is removed and a Direct APK must be built with NDK 28.
- The game cannot be booted past its Steam dialog without a real Steam client, by design; there is no honest way
  to show the main menu off-phone. The proof has to stop at the dialog and say so.
- Microsoft stopped publishing Mono runtime packs for linux-x64 after 9.0.0-preview.7, so the desktop proof cannot
  run the exact Mono build the phone will run; it ran CoreCLR 9.0.23 and Mono preview 7 instead.
- The Lanner app is `abiFilters 'arm64-v8a'` only and its APK needs the container runtime inputs, so an x86_64
  emulator run of the real app is not cheap; see engine-1.md "Emulator result".
- Another squad was building Godot at `-j6` at the same time on this 8-core desktop; builds took about twice as
  long as the first run's.
- zsh: `>` refuses to overwrite (noclobber); use `>|` for log files that are written again.
- The Android 37 x86_64 emulator image is unusable headless on this desktop: `-gpu host` is refused and
  system_server loops; `-gpu swiftshader_indirect` makes SurfaceFlinger abort every ~10 s in the gralloc mapper
  (`hasReadColorBufferDma` assertion). `-read-only=false` is not an emulator option (cost one boot). About 30
  minutes spent for no emulator proof.
- `adb push -L` does not exist; compose's output is plain files/hard links, so a plain push works.
- CI: `yes | sdkmanager ...` under `set -o pipefail` fails the step when sdkmanager stops reading ("yes: Broken
  pipe"); the first Direct engine run (46352287985) died there after 34 s. Wrapped in a subshell without pipefail.
- CI: a step's `env: GITHUB_ACTIONS: 'false'` does not override the runner's `GITHUB_ACTIONS=true`, so
  app/build.gradle still asked for the add-on packs; the error was hidden by `| tail -15` cutting Gradle's first
  error. `export GITHUB_ACTIONS=false` inside the script works. Two CI rounds (about 40 minutes) for this.
