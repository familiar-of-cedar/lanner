# Friction log

Short notes on what slowed or confused the work, kept neutral. Newest last.

## sec/hardening (2026-11-30)

- A fresh worktree has no `external/MaliBridge`; `buildVkBridgeServer` fails until `git submodule update --init external/MaliBridge`.
- The settings screen was rebuilt around a registry (task 193) but the `ui` tool's list of protected controls still named the
  old row's test tag, so the two had drifted apart. The protected tags now come from `SettingsRegistry.PHONE_ONLY_IDS`.
- `release-apk.yml` read as "publish whatever run id you are given"; its branch rule lived only in the trigger filter, which a
  manual dispatch skips. The run is now checked in a first job.
- `sign.yml` and `sign-apk.sh` assume the upstream project's key file and alias; the fork's pin lives in its own file so the two
  cannot be mixed up.
- The self-updater compared `apkContentsSigners` only, which a key hand-over (rotation) changes; the policy now also reads the
  signing lineage.
- zsh `noclobber` made rewriting a workflow with `>` fail; use `>|`.
