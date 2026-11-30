# Direct: the local save-file time (lab 6 save rewrite, issue #14)

Branch `direct/save-time` (from `direct/lab6-fixes`). Marks: **VERIFIED** = read in a log, in source or IL, or run here;
**INFERRED** = reasoned; **NOT RUN** = needs the phone. No game code or files are in this repository: the IL facts below are
call-level (type, method and framework API names), read with dnfile/dncil from the owner's v0.114.0 `sts2.dll` on this machine.

## Answer

**The cause is Godot's own Android workaround for GH-101007, compiled into `FileAccessUnix`.** In Godot 4.5.1,
`drivers/unix/file_access_unix.cpp`, `FileAccessUnix::_get_modified_time` has this block under `#ifdef ANDROID_ENABLED`:

    uint64_t created_time = st.st_ctime;
    if (modified_time < created_time) { modified_time = created_time; }

so on Android `FileAccess.get_modified_time` returns **max(st_mtime, st_ctime)**, and the inode change time (ctime) can only go
forward: any copy, restore (`cp -a`, tar), chmod, rename or rewrite sets it to "now" and nothing can set it back. Direct reads
`user://` through this class (stock Android: `FileAccess::make_default<FileAccessUnix>(ACCESS_USERDATA)`, `os_android.cpp` line 102;
`android_direct_files.py` also sends absolute paths there). The container path runs the desktop Linux build of the engine, where
the block is not compiled, so it reads the real modification time. That is the whole difference between the two paths.
(VERIFIED in the 4.5.1 source at the pinned commit `f62fdbde`; the patched engine has not been run on the phone: NOT RUN.)

So the lab runner's INFERRED guess (ctime) was right. The other candidates are ruled out:

| Candidate | Result |
|---|---|
| inode change time | **yes**: the only code path that can produce it is the block above; every history file logged the same time, `11/28/2026 05:11:54`, one second for 100 files = one bulk operation that rewrote the whole tree (INFERRED to be an earlier lab restore with `cp -a`/tar on the evening of 11-27 PST; its ctime stuck, its mtime was preserved) |
| launch folder composed / linked / copied | **no** (VERIFIED, code): `DirectCompose` writes only `<files>/direct/launch/<appid>/dotnet`; the save folder is never composed, linked or copied. `DirectEngine.environment` passes `DROIDDECK_DIRECT_USER_DIR=<files>/linuxfs/root/.local/share/SlayTheSpire2`, the container's own folder, directly |
| symlink time (lstat vs stat) | **no**: there are no links in the save tree, and Godot uses `stat` (follows links), so a link made on 11-28 would not matter (a test below shows it) |
| Java-backed (`FileAccessFilesystemJAndroid`) path | **no**: Direct sets `DROIDDECK_DIRECT=1`, absolute paths are `FileAccessUnix`, and `user://` is `FileAccessUnix` on stock Android already. (The Java path calls `File.lastModified()`, the true mtime, so it would not show the bug.) |
| Mono's `File.GetLastWriteTime` | **no**: the game does not read the time that way (IL below); and Mono/.NET on Linux use `stat`'s mtime only, never ctime (known runtime behaviour; not re-run here, no Mono on this box) |
| time zone (UTC vs local) | **no**: the log prints `+00:00` offsets on both sides; a zone mix-up would shift by hours (the logged difference is 14 days). Noted only: the game converts Unix seconds with `DateTimeOffset.FromUnixTimeSeconds`, no zone is involved |

### How the game asks (VERIFIED, IL, call level)

- `CloudSaveStore.SyncCloudToLocalInternal` (the state machine behind the log line `Syncing cloud save files to the local save
  directory`), per file: `CloudStore.FileExists`, `LocalStore.FileExists`, `CloudStore.GetLastModifiedTime`,
  `LocalStore.GetLastModifiedTime`, `GetFileSize` on both, then **`DateTimeOffset.op_Inequality(cloudTime, localTime)`**; unequal (or equal
  time with an empty local file) = `Copying <file> from cloud to local ... Cloud vs local time: <cloud> - <local>`, then
  `LocalStore.WriteFileAsync` and `CloudSaveStore.SyncLocalTimestamp`. Equal = `Skipping sync for <file>, last modified time matches`.
  It is "differs", not "cloud is newer": any difference copies cloud over local.
- `LocalStore` is `GodotFileIo`: `GetLastModifiedTime` = `Godot.FileAccess.GetModifiedTime(path)` (the static, so the engine's
  `FileAccess::get_modified_time`) then `SaveTimestamps.FromUnixTimeSecondsOrEpoch`. Not `System.IO`.
- The cloud side is `SteamRemoteSaveStore.GetLastModifiedTime` = `SteamRemoteStorage.GetFileTimestamp`.
- After a copy, `SyncLocalTimestamp` calls `LocalStore.SetLastModifiedTime(path, cloudTime)`, which is `System.IO.File.SetLastWriteTimeUtc(
  ProjectSettings.GlobalizePath(path), ...)`: it sets the **mtime** to the cloud time (a `utimensat`, which also bumps ctime to now).
  (`SteamRemoteSaveStore.SetLastModifiedTime` has no body.)

Consequence (INFERRED from the two facts above, then reproduced in the test): on stock Android **the game's own fix-up can never
converge**. After every copy the mtime equals the cloud time and the ctime is now; the engine reports the ctime; the next start
sees a difference again. So every Direct start copies every cloud file, and so does every file the game itself saves
(write, then the cloud time is set as mtime, ctime is later). The 10a's `profile.save` line (`09:59:12` cloud, `09:59:13` local)
is the one file whose ctime was recent anyway (the container path had just rewritten it).

A second, smaller effect: `CloudSaveStore.GetLastModifiedTime` (= the local time) orders files in the "forget the oldest files from
Steam cloud sync because we are past the quota" step (`ForgetFilesInDirectoryBeforeWritingIfNecessary`). With every history file at
the same ctime the "oldest" choice would be arbitrary. `FileForget` stops syncing a file; it does not delete the file locally. INFERRED:
only matters over quota (not seen in lab 6).

## Reproduction (off-phone, VERIFIED, runs in CI)

`tools/direct/engine/tests/test_save_time.py` extracts `FileAccessUnix::_get_modified_time` from the pristine Godot 4.5.1 source and from
the source after `patches/android_direct_mtime.py`, compiles each for the host with `-DANDROID_ENABLED` (the flag that selects the
block; the function body is Godot's, only `String` is a four-line stand-in), and runs both on real files that were given an old mtime
(`os.utime`: `2026-11-14 17:46:23`, the first history file's time) and a fresh ctime (`chmod`). It then plays the game's rule
(copy when the times differ) over 100 such files. 9 tests, all pass:

| Test | Stock Android code | Direct (patched) |
|---|---|---|
| file with old mtime, fresh ctime | returns the ctime (now) | returns `1794678383` (the mtime) |
| game's fix-up (`utime` to the cloud time after a copy) | still the ctime: never equal | equals the cloud time |
| 100 untouched history files vs their cloud times | **100 copies** | **0 copies** |
| symlink made now to an old file | target's ctime | target's mtime (link time irrelevant) |
| copy that does not keep times | fresh mtime | fresh mtime (a real change is still seen) |
| `DROIDDECK_DIRECT_CTIME_FLOOR=1` on the patched code | n/a | stock behaviour back; `=0` mtime |
| patch twice | n/a | refuses ("already applied"); anchor must occur exactly once |

Not done: running the whole desktop engine with the game on a tree with old mtimes. The desktop build does not define
`ANDROID_ENABLED`, so it would never show the bug; the function-level test runs the exact code the Android build compiles. The
end-to-end check is the phone run below.

## The fix

`tools/direct/engine/patches/android_direct_mtime.py` (picked up by `apply_patches.sh`'s loop over the Direct-only patches): the
ctime floor is only applied when `DROIDDECK_DIRECT_CTIME_FLOOR=1` (a diagnosis switch); by default the engine reports
`st_mtime`, as on the desktop. The engine build (`direct-engine-build.yml`) checks the patch is in the built tree. The container engine is a
different build and is untouched. Nothing about files on disk changes: no existing save is rewritten by this fix, and (important for the
next run) **a restore with `cp -a` or tar gives the files a new ctime, which no longer matters**.

## The guard (independent of the fix)

`DirectSaveGuard` (`app/src/main/java/.../direct/DirectSaveGuard.kt`, unit tests `DirectSaveGuardTest`, 14 tests on a JVM including real files
and a real chmod) is started by `DirectEngineActivity` before the engine library initialises, in the `:direct` process:

1. **Snapshot** of the user folder (`DROIDDECK_DIRECT_USER_DIR`, `logs/` skipped): relative path, size, mtime, **ctime** (from
   `android.system.Os.lstat`). About 450 files: a few milliseconds. Also the active profile(s): every `"last_profile_id"` in a `profile.save`.
2. **Poll** every 100 ms for the first two minutes (the sync happens in the first seconds), every 2 s after, and once more at exit (`onGodotForceQuit`, `onDestroy`).
3. **What counts**: a file under a `profileN` folder, N not active (re-read at each check, so changing profile in-game is no alarm),
   that was created, deleted or changed in size, mtime or ctime. The ctime is deliberate: the game's cloud copy rewrites the same bytes
   and sets the old mtime back, which size+mtime cannot see. Files outside profile folders and the active profile's own never count.
4. **Alarm** when more than the limit (default 3, `DROIDDECK_DIRECT_SAVE_GUARD_MAX`) count: `Log.e` with tag **`DirectSaveGuard`**
   (`ALARM: 102 files in profiles other than the active one (profile3): 102 created, ...` plus the first 40 paths), the same text in
   `<files>/direct/logs/save-guard.txt`, and a long toast. It is announced once, and again if 25 more files change.
5. **Lab switch** `DROIDDECK_DIRECT_SAVE_GUARD=abort` (`--es direct_env "DROIDDECK_DIRECT_SAVE_GUARD=abort"`) kills the `:direct` process (the engine) on the
   first alarm. `warn` is the default, `off` disables (logged as a warning). A typo is refused by `DirectLaunchActivity` before anything starts.
6. Log lines for the lab: at start `DirectSaveGuard: mode warn, baseline: 444 files, N bytes under <dir>; active profile 3; limit 3`;
   at a clean exit `DirectSaveGuard: OK at exit: 0 files in profiles other than the active one ...`.

Limits, stated plainly: it **detects, it does not prevent**. The first writes are on disk before a 100 ms poll sees them; with `abort`, a few
files (the lab-6 sync ran about 108 copies in well under a second) may already have a `.backup`. The abort kill is also not a clean game exit. A kill
leaves no exit line. The guard cannot see changes made by the container or Steam while Direct runs (they should not be running at once). The
activity part compiles only in engine builds (CI "host" job); the logic is the unit-tested JVM class.

### Stronger option, recommendation only: first sessions on a COPY of the save tree

Point `DROIDDECK_DIRECT_USER_DIR` at a copy (`cp -a` of the user folder to `<files>/direct/usercopy/<appid>/`) until a lab run has shown the sync is quiet
(guard line OK, "Cloud vs local" lines all `Skipping sync`). What it would do: the game's local writes (sync copies, `.backup` files, its own saves) land
in the copy, so the owner's real tree is bit-identical afterwards whatever the game does. Cloud sync itself is unaffected, because cloud sync is Steam's remote
storage (read through the proxy from the real Steam client), not the folder; but the copy and the cloud then *both* hold what the session did, so a session that
saved a run would be in the cloud (online) and not in the real local tree, and the container's next start would see a cloud-newer file and copy it over the local one
(the normal, correct case). Offline, a run played on the copy is simply absent from the real tree.
**I recommend it for the first phone run after this fix, as a lab switch, not a default**, because: (a) it removes the whole class of risk at the cost of one `cp -a` of about 1 MB,
(b) the lab already restores from a backup, so the copy is cheaper than the restore, (c) it also makes the ctime question moot for the copy (it is born fresh, which is the
worst case for the bug, so it is a good *test*: with the fix the sync must still be quiet on a copy whose ctimes are all now, which is exactly what `cp -a` gives).
Not for the default: the user's real saves would never advance on Direct. Not implemented (asked for as a recommendation); `DROIDDECK_DIRECT_USER_DIR` already accepts any folder, so the lab can do it today by hand with
`--es direct_env "DROIDDECK_DIRECT_USER_DIR=<copy>"` (the guard then watches the copy; point the lab's own manifest at the real tree).

## Does the wrong time also make the game upload? (write direction)

**No, not through this sync. VERIFIED from IL, call level.**
- The sync is one-way: `SyncCloudToLocalInternal` writes with `LocalStore.WriteFileAsync` (the local store, never the cloud store) or deletes
  local files that are not on remote (`Deleting <file> because it does not exist on remote`, no time involved). The lab's proxy census agrees: no `FileWrite`/`FileDelete`.
- The upload path is `SaveManager.OverwriteCloudWithLocal` (`CloudSaveStore.OverwriteCloudWithLocalDirectory`, which uploads each local file and
  deletes cloud files that are not local). It is called by the start-up task only when `ShouldOverwriteCloudWithLocal` is true: the store is a cloud store and
  **(cloud sync is disabled by the user, or (local `profile.save` exists and Steam reports no cloud files))**. No timestamp enters that decision (local times only *order* the upload
  inside it, `DateTimeOffset.CompareTo`). The lab account has cloud enabled and 108 remote files, so it is false. One edge to know: the first clause returns true when
  `IsCloudEnabledForAccount/App` is false, i.e. a start with cloud sync switched off for the app would take the upload branch if a cloud store is in use
  (INFERRED from the IL branch order; I did not trace what the store does when Steam says disabled, which the game's log line `Steam is enabled, we will write saves to steam storage` suggests it avoids).
- Normal saves write to cloud and local together (`CloudSaveStore.WriteFile*`), independent of times.
- So the wrong time can only cause **cloud-over-local** copies (local data replaced by cloud content, with a `.backup`), never local-over-cloud. The damage case to remember: any local file that is
  genuinely newer than its cloud copy (an offline session; a cloud write that failed: `Cloud write failed ..., local file preserved`) is overwritten by the older cloud bytes on every start when times differ,
  **right or wrong**. That is the game's design on both paths, and the `.backup` is the safety net.

**What the lab must verify before Direct is ever run online** (the lab ran offline; the census shows reads only):
1. A Direct run on the fixed engine, offline, shows `Skipping sync for` for every file and **zero** `Copying ... from cloud to local` lines, guard line OK.
2. The same run with the guard in `abort` mode on a copy of the tree (above) before the real tree.
3. Census of the first online run on a copy with an account that can lose nothing: no `FileWrite`/`FileDelete`/`FileForget` from the sync phase; only the game's own save calls after a real action; `ShouldOverwriteCloudWithLocal`'s condition holds false (Steam reports cloud files, cloud enabled), so no `OverwriteCloudWithLocal` upload: look for a burst of `FileWrite` at start.
4. Steam's own `cloud_log.txt` for the app shows no uploads at start-up. A fresh Steam backup of `remote/` first.

## What the next phone run must check

1. `godot.log`: lines `Syncing cloud save files to the local save directory`, then **no** `Copying ... from cloud to local` lines for untouched files; every file `Skipping sync for ..., last modified time matches` (Debug level lines may not print at default log level: if no `Skipping` lines appear, count the `Copying` lines, which are `Info`).
   For a file the container touched, the cloud and local times in a `Copying` line must be the file's real mtime (`stat -c %Y`) now, not a recent time. The expected count is the container path's own (3 at lab 6).
2. The save manifest after the run: no new `.backup` files outside the active profile; sha256 of every file unchanged.
3. `logcat -s DirectSaveGuard`: `mode warn, baseline: N files ...` and at exit `OK at exit: 0 files ...` (or the ALARM block and `logs/save-guard.txt`).
4. First session on a copy of the user folder (see above) and the guard in `abort`.

## Uncertain until the phone run

- That nothing else feeds the game a ctime: VERIFIED in the 4.5.1 source that `st_ctime` is used once in `drivers/unix` and `platform/android` (the block above), and the logged numbers fit the formula; what the *phone's* build does is NOT RUN until the lab reads the log line.
- The origin of the `11/28 05:11:54` ctime (a lab restore: INFERRED) does not matter to the fix.
- The Android `Os.lstat` Stat and the toast/kill paths in `DirectEngineActivity` are compiled in CI but not run on a device.
- Whether the Mono `File.SetLastWriteTimeUtc` on the phone's file system stores second precision exactly (Godot compares whole seconds; the 10a's `profile.save` line shows a 1 s difference between cloud and local for the file the container wrote, which is the container's normal skew, not Direct's).
