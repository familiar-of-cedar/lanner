# Lanner Direct: the engine-mem build (`direct/engine-mem`)

| | |
|---|---|
| branch | `direct/engine-mem`, from `direct/lab7` efa8d5c72 |
| engine build | Direct engine build run **46458651744** (head 8c91968d4): Android arm64 engine, aar, kit, host compile and unit tests green; its desktop job failed on one timing assertion of the new stall test (a second dump on the slow runner), nothing else |
| the same, all green | run **46463639334** (head 6e3f461dd: only that assertion in `run_textest.sh` changed; engine sources identical) |
| APK | Build APK run **46463540815** (head 8c91968d4, `direct_engine_run=46458651744`), green on the first attempt; artifact `droiddeck-apk` |
| APK sha256 | `28bd34d709c34cec4e959f73ae599430c12418d781dc5fe45b65199c43b1950a` |
| files | `~/projects/droiddeck/output/direct/engine-mem/ci/` (`apk/app-release.apk`, `engine/libgodot_android.so`, `engine/godot.syms`, `SHA256SUMS`, `RUNS.txt`) |

Checked in the APK (VERIFIED): `package chat.comb.lanner versionCode 19 versionName 0.7.1`, signer SHA-256 `a40da80a...f5dc` (the phone's, so `adb install -r` keeps data);
`lib/arm64-v8a/libgodot_android.so` has ELF build id `b954b15945295c09`, the same as the engine run's library and as the first line of its `godot.syms`
(the file `symbolize_stall.py` needs), and contains `DROIDDECK_DIRECT_STALL_DUMP`, `DROIDDECK_DIRECT_OVERLAY_PACKS`, `DROIDDECK_DIRECT_LOAD_PUMP` and `mono_pmip_u`.

Shim, proxy and launcher: unchanged from lab 7 (`tools/direct/steam` is not touched on this branch); keep the lab 7 files on the phone.

Overlay for the owner's game version (local only, never published): `~/projects/droiddeck/output/direct/engine-mem/overlay/astc-3bade25e6e5f84ec.pck`,
1,047,186,180 bytes, sha256 `7dab0eb544684be219c02c54ee226b095ba45a78eabbf808c9475c367bacee33`, built from the desktop's v0.114.0 pack; usable only if the
phone's pack has the key `3bade25e6e5f84ec` (the launch log prints the phone's key).

What the lab does with it: `engine-mem-1.md`, "What the lab must do and capture".
