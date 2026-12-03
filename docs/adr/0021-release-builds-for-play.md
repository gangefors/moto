# ADR-0021: Release builds for Play — a version tag on main, an upload key in a protected environment, versions from git

**Status:** Accepted · **Date:** 2026-12-03 · **Deciders:** the owner · **Repo path:** `docs/adr/0021-release-builds-for-play.md`

## Context

Every build so far is a debug APK, signed with a shared debug key and published as a rolling pre-release (`debug-latest`, `debug-branch`). The rider now wants a release build he can upload by hand to Google Play's internal testing track. Today the release build type has R8 off, no signing config, and a hard-coded `versionCode = 1` / `versionName = "0.1.0"`.

Forces:

- **Security first** (CLAUDE.md). The signing key and its password never enter the repository, a log or an artifact, and only a deliberate release can use them. A build without them (local, forks, ordinary pushes) must still work, and must never produce something signed with the debug key that looks shippable.
- **Play App Signing.** Google holds the app signing key; ours is only an upload key. A lost or leaked upload key can be reset through Play support, so it is serious but recoverable.
- **The benchmark rule.** A release is never made from a commit whose benchmark hasn't passed (CLAUDE.md, Testing and performance).
- **Play's requirements of the build:** an AAB, a `versionCode` that only ever grows, 64-bit native code that supports 16 KB memory pages, a current target SDK (37 today), no debuggable build.
- **R8 and the core.** UniFFI's Kotlin bindings call the Rust library through JNA, which finds classes, fields and methods by name at run time. R8 must not rename or remove them.
- **Cache poisoning.** A build that is signed for release must not restore caches written by other runs.
- **Main only moves forward** (fast-forward or rebase onto it, never rewritten), so the number of commits behind any main commit only grows.

## Decision

- **Trigger: a `vMAJOR.MINOR.PATCH` tag on a commit that is on main.** `android.yml` also runs on such tags (and on a manual run against a tag). Its core, bench and build jobs run on the tagged commit as on any push. A new `release` job runs only for tags and only after all three passed. So the golden routes, the tests and the benchmark (against the last main build's binary, as always) have passed on the exact commit that is signed. The job first checks the tag's form and that its commit is an ancestor of `origin/main`.
- **The upload key lives in a GitHub environment, `release-signing`.** It holds two secrets: the PKCS12 keystore in base64 (alias fixed as `upload`; PKCS12 uses one password for store and key) and its password. The environment is limited to tags matching `v*` and needs the owner's approval for each run, so neither a branch, a pull request nor an unattended tag can reach the key. Only the `release` job names the environment. Its token is read-only.
- **Gradle signs only when told to, and fails loudly when half-told.** The release build reads the keystore path and password from two environment variables. Both set: the build is signed with the upload key. Neither set: the AAB is unsigned (Play refuses it) and Gradle prints a warning; nothing ever falls back to the debug key. One set without the other: the build fails. A signed build also needs a clean working tree and full git history, so it is reproducible and its `versionCode` is real. In CI the keystore is written with owner-only permissions to the runner's temp folder, passed by path, and deleted in an always-run step; the job then checks that the AAB is signed and that its signer is not a debug certificate, and writes the upload certificate's public SHA-256 to the job summary.
- **Versions come from git, in CI and locally alike.** `versionName` is `git describe` against the newest `v*` tag without its `v`: `0.2.0` on the tag, `0.2.0-3-g1a2b3c4` three commits later, `0.0.0-g1a2b3c4` with no tag in reach, `-dirty` for local changes. The release `versionCode` is the number of commits behind HEAD (`git rev-list --count`). Because main is append-only, a later main commit always has a higher code. The `release` job checks that the computed name equals the tag. A shallow clone builds an unsigned release with `versionCode` 1. Debug builds keep `versionCode` 1, so `debug-latest` and `debug-branch` still install over each other in any order.
- **R8 in full mode with resource shrinking** for release, from the optimised default rules plus `proguard-rules.pro`. That file keeps JNA (all of `com.sun.jna`, and every class that extends or implements one of its types) and the whole generated bindings package, with all members. Other libraries (MapLibre, coroutines, Compose) bring their own consumer rules. A `-dontwarn` is added only for a class R8 reports missing, each with a comment saying why it is safe. Debug builds stay unminified.
- **Crash symbols ship with the bundle and as artifacts.** Release builds set the native debug symbol level to the symbol table (the Rust library keeps its symbol table; its debug info is already stripped). Play reads the R8 mapping and the symbols from the AAB itself. The `release` job also keeps the AAB, `mapping.txt` and `native-debug-symbols.zip` as workflow artifacts for 90 days.
- **No caches in the release job.** It sets up Java, the Android SDK, Rust and cargo-ndk itself and runs Gradle with caching off. The jobs that cache publish nothing on a tag.
- **Every push builds the unsigned release bundle.** The ordinary build job builds it and checks that it carries no signature, and a CI script fails if any native library in it has a loadable segment aligned to less than 16 KB. The `release` job runs the same 16 KB check on the signed bundle. So R8, resource shrinking, 16 KB support and the no-debug-key rule are tested long before a tag.
- **Upload to Play stays manual.** The rider downloads the AAB from the run and uploads it to internal testing. Automating the upload (Play Developer API with a service account in the same environment) is a later decision.

## Options Considered

### Trigger

#### A. A tag job inside `android.yml`, after core, bench and build of the same run (chosen)

| Dimension | Assessment |
| --- | --- |
| Benchmark rule | Met on the signed commit itself, in the same run |
| Versions of tools | One `env` block; no second copy to drift |
| Permissions | `contents: read`; no API calls to other runs |
| Cost | A tag repeats the CI run (about 15 minutes more) |

**Pros:** the gate is structural (`needs:`), not a script. **Cons:** `android.yml` grows; a tag on a commit whose code CI never built (docs only) still builds, as it should.

#### B. A separate `release.yml` that asks the API whether main's run of that commit passed

| Dimension | Assessment |
| --- | --- |
| Benchmark rule | Met only if a script reads other runs correctly; a docs-only commit has no run to find |
| Versions of tools | A second copy of the pinned SDK, NDK and Rust versions |
| Permissions | Needs `actions: read` |

**Pros:** no repeated CI. **Cons:** more moving parts, version drift, a gate that a script bug can open.

#### C. Manual dispatch with a version input

**Pros:** no tags. **Cons:** the version lives only in a form field, not in git; same gate problem as B.

### Version code

| Option | Assessment |
| --- | --- |
| **Commits behind HEAD (chosen)** | Grows by itself on an append-only main; same answer on any full clone; needs full history |
| Derived from the tag (`major·10000 + minor·100 + patch`) | Readable, but a patch above 99 breaks it and a mistyped tag can go backwards |
| CI run number | Not reproducible locally; resets if the workflow is renamed |

### Where the key lives

| Option | Assessment |
| --- | --- |
| **Environment secrets, tag-only, with approval (chosen)** | Only an approved tag run can read them |
| Repository secrets | Every job of every branch run could read them |
| Signing only on the rider's machine | No secret on GitHub, but builds are no longer reproducible in CI and the key sits on a laptop with the working copy |

## Trade-off Analysis

Putting the release job behind the normal CI jobs costs one extra CI run per release, which is rare, and buys a benchmark and golden-route gate that can't be skipped or misread. Commit counting ties `versionCode` to git, so the rider never chooses one and can't go backwards; the price is full history for signed builds, which CI gets with one checkout option. A tag-scoped environment with approval asks one click per release of the rider, in return for keeping the key from every other run.

## Consequences

- **Easier:** a release is "tag main, approve, download the AAB". Every push already proves the release build compiles under R8, is 16 KB ready and isn't debug-signed.
- **Harder:** R8 can break code that works in debug, chiefly through the FFI; the first release needs a full phone test (Play internal testing) before it is trusted. Each push spends a little more CI time on the unsigned release bundle.
- **Security:** two new secrets, readable only by an approved tag run; no new token permission. The keystore never touches the repository (keystore file patterns are ignored by git).
- **The phone:** a Play build (Google's app signing key) and a debug build (the debug key) can't be installed over each other while they share the application id. Whether debug builds get an id of their own is the rider's choice in the spec.
- **Revisit if:** uploads to Play are automated; main is ever rewritten (the version code would then need another source); another native library arrives.

## Action Items

- [x] Release build type: R8, resource shrinking, `proguard-rules.pro`, symbol-table native symbols, the environment-driven signing config with its three cases, git-derived versions. Done in 3da6ffc, 80d4231, f5a992a.
- [x] `android.yml` build job: build the unsigned release bundle, check it carries no signature, check 16 KB alignment; `verify.sh` runs the same Gradle tasks. Done in 121dacc, 85e34b2.
- [x] A 16 KB alignment check script under `.github/scripts/` with unit tests. Done in 824189c, 7612023.
- [x] `android.yml`: tag trigger and the `release` job (tag and ancestry checks, no caches, keystore handling, signer check, artifacts). Done in 7442d9e, fba1147.
- [x] Ignore keystore files in git; document the one-time key setup and cutting a release in `docs/release.md`; link it from the repo map and the `ci-and-merge` skill. Done in 2d35bf2, 4a362fb.
- [ ] The rider: create the upload key and the `release-signing` environment with its two secrets.
