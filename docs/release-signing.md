# Release signing

Lanner has two kinds of build, told apart by the key that signs them.

| Build | Made by | Signed with | Takes the self-updater's release? |
| --- | --- | --- | --- |
| Release | Build APK on `main`, `perf/switchboard` or `perf/lanner-id`, then Release APK | the release key, once one is pinned (see below) | yes |
| Lab | any other branch, a pull request, or a local build | the AOSP test key (`keystore/testkey.p12`) | no: a lab build never installs the release |

`app/build.gradle` sets `BuildConfig.LAB_BUILD` for every build that is not a CI push build of a release branch. The list
of release branches is `releaseBranches` there and `RELEASE_BRANCHES` in `.github/workflows/release-apk.yml`; keep them equal.

## What is enforced

- **The app** (`update/SignerPolicy.kt`, used by `SelfUpdate.verify`): a downloaded APK is dropped before it is staged or
  handed to any installer unless its signer passes the policy. A release install never takes an APK that carries the test
  key. When a release key is pinned (`keystore/lanner-release-signer.sha256`, compiled in as
  `BuildConfig.LANNER_RELEASE_SIGNER`), only that key may sign an update, either as the same signer or as a hand-over whose
  lineage names the installed certificate. A lab build keeps its own key and never takes the hand-over.
- **The workflow** (`release-apk.yml`): the run must be a green push build of a release branch, and
  `tools/release/check-release-signer.sh` reads the APK's certificate and fails the publish to `latest` when it is the test
  key, or when a pin exists and the signer is not the pinned key. `test-builds-release.yml` cannot write the `latest` tag.
- **The repository** (`build.yml`): a tracked key file other than the test key fails the build.

## Switching to a release key (not applied)

1. Make the key where the owner chooses. For a key kept by the owner only:
   `REPO=familiar-of-cedar/lanner SIGNER_FILE=keystore/lanner-release-signer.sha256 KEY_ONLY=1 tools/release/make-release-key.sh`
   (writes the key and password under `$DROIDDECK_KEY_DIR`, outside the repository, and the public digest into the repository).
   To keep the key as `signing-main` environment secrets instead, leave `KEY_ONLY` unset (needs `gh` and the environment).
2. Commit `keystore/lanner-release-signer.sha256` (the digest only).
3. Set the repository variable `LANNER_RELEASE_KEY` to `on`. From then on Release APK signs with the release key, handing
   over from the test key (APK Signature Scheme v3 lineage, test key rollback off) so installed apps update in place, and
   checks the result before publishing.
4. Until step 3, Release APK refuses to publish a test-key build. The repository variable `LANNER_ALLOW_TESTKEY_RELEASE=true`
   lifts that refusal, only while no key is pinned; remove it as soon as the key exists.

Signing by hand with a key that never leaves the owner's machine is the same call:
`tools/release/sign-apk.sh <in.apk> standard <out.apk>` with `RELEASE_KEYSTORE`, `RELEASE_STORE_PASSWORD`,
`RELEASE_KEY_ALIAS` and `BUILD_TOOLS` set, then `tools/release/check-release-signer.sh <out.apk>`.
