<!-- SPDX-License-Identifier: AGPL-3.0-only
     Copyright (C) 2026 Stefan Gangefors -->

# Release builds for Play

How a signed build for Play internal testing is made ([ADR-0021](adr/0021-release-builds-for-play.md)).
A `vMAJOR.MINOR.PATCH` tag on a commit on `main` starts it: CI runs the
core, benchmark and app jobs on that commit, then the `release` job in
`.github/workflows/android.yml` waits for your approval, builds the bundle
signed with your upload key, checks it and keeps it as an artifact. Uploading
it to Play stays manual.

## One-time setup

### 1. The upload key

Make the upload key outside the repository. keytool asks for a password:
use a long random one and keep it, and a copy of the file, in your
password manager.

```bash
mkdir -p ~/moto-keys && cd ~/moto-keys
keytool -genkeypair -v -storetype PKCS12 -keystore moto-upload.p12 \
  -alias upload -keyalg RSA -keysize 4096 -validity 10000 \
  -dname "CN=moto upload key"
# The public fingerprint, to compare with Play Console later:
keytool -list -v -keystore moto-upload.p12 -alias upload | grep SHA256
```

### 2. The environment

Make the environment (tags `v*` only, your approval needed); the commands
below work from any folder:

```bash
uid=$(gh api user --jq .id)
gh api -X PUT repos/gangefors/moto/environments/release-signing --input - <<EOF
{"reviewers":[{"type":"User","id":$uid}],"deployment_branch_policy":{"protected_branches":false,"custom_branch_policies":true}}
EOF
gh api -X POST repos/gangefors/moto/environments/release-signing/deployment-branch-policies -f name='v*' -f type=tag
```

Or on GitHub: Settings → Environments → New environment
`release-signing` → Required reviewers: yourself → Deployment branches
and tags: Selected → Add rule, type Tag, `v*`.

### 3. The secrets

Add the two secrets. gh reads them from the pipe or a hidden prompt, so
nothing lands in shell history or on disk:

```bash
base64 < ~/moto-keys/moto-upload.p12 | tr -d '\n' | gh secret set UPLOAD_KEYSTORE_BASE64 --repo gangefors/moto --env release-signing
gh secret set UPLOAD_KEYSTORE_PASSWORD --repo gangefors/moto --env release-signing
```

The base64 must be one line (the `tr`), so GitHub can mask it in logs.

### 4. Play Console

In Play Console, keep the default Play App Signing (Google makes the app
signing key). The first AAB you upload to internal testing registers
your upload key; check its SHA-256 under App integrity against step 1.
A lost upload key is reset through Play Console (App integrity → request
upload key reset), not lost for good.

## Cutting a release

```bash
git fetch origin
git tag -a v0.1.0 origin/main -m "moto 0.1.0"
git push origin v0.1.0
```

Approve the `release-signing` deployment on the CI run, wait for it, and
download the `moto-0.1.0` artifact from the run page. It holds the AAB
(`moto-0.1.0-<versionCode>.aab`), `mapping.txt` and
`native-debug-symbols.zip`, kept for 90 days; the run's summary shows the
upload certificate's SHA-256.

The job fails, and keeps nothing, unless the tag has the form `v0.1.0`, its
commit is on `main`, both secrets are set, core, benchmark and app jobs
passed, the bundle is signed by the upload key (never a debug key), the
version is the tag's and the version code is the commit count.

A signed build on your own machine, from a clean, full clone, in
`android/`:

```bash
( read -rsp 'Upload key password: ' MOTO_UPLOAD_KEYSTORE_PASSWORD; echo; export MOTO_UPLOAD_KEYSTORE_PASSWORD; MOTO_UPLOAD_KEYSTORE=~/moto-keys/moto-upload.p12 ./gradlew --no-daemon bundleRelease )
```
