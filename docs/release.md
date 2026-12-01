# Releasing agy-pocket

A release is one GitHub Release per version tag. It holds the Mac disk image
`agy-pocket-X.Y.Z.dmg`, the Android app `agy-pocket-X.Y.Z.apk` and
`SHA256SUMS.txt`. Pushing a `vX.Y.Z` tag starts
[`.github/workflows/release.yml`](../.github/workflows/release.yml), which
builds, signs and publishes everything. Nothing is signed on a developer's
Mac.

## Versions

The project has one version: `version` under `[workspace.package]` in
[`mac/Cargo.toml`](../mac/Cargo.toml). Everything else reads it:

- the Mac binary, which puts it in the update check's `User-Agent` and
  messages, and `agy-pocket.app`, which carries it in
  `CFBundleShortVersionString`;
- the Android `versionName`, and `versionCode` = MAJOR × 10000 + MINOR × 100 +
  PATCH (0.1.0 is 100), so MINOR and PATCH stay below 100;
- [`scripts/version.sh`](../scripts/version.sh), which prints it.

The release workflow fails unless the tag is `v` plus that version
([`scripts/check-tag.sh`](../scripts/check-tag.sh)), and unless
[`CHANGELOG.md`](../CHANGELOG.md) has a section for it. A tag with a suffix,
such as `v0.2.0-rc.1` or `v0.2.0-beta.2`, is published as a prerelease; the
committed version must carry the same suffix. A prerelease has the same
`versionCode` as its release, so the release installs over it.

## Secrets

Set these as repository secrets (Settings > Secrets and variables > Actions).
The workflow's first job checks that every required one is set and lists the
missing names. It never prints a value.

| Secret | Required | What it holds |
| --- | --- | --- |
| `MACOS_CERT_P12_B64` | yes | The Developer ID Application certificate with its private key, exported as `.p12`, base64-encoded |
| `MACOS_CERT_PASSWORD` | yes | The password of that `.p12` |
| `MACOS_KEYCHAIN_PASSWORD` | no | Password for the temporary keychain on the runner. Without it, a random one is made for each run |
| `MACOS_SIGN_IDENTITY` | no | The identity to sign with (its full name or SHA-1). Without it, the first valid "Developer ID Application" identity in the `.p12` is used |
| `NOTARY_KEY_P8_B64` | yes | The App Store Connect API key `AuthKey_<KEY ID>.p8`, base64-encoded |
| `NOTARY_KEY_ID` | yes | That key's Key ID |
| `NOTARY_ISSUER_ID` | yes | The Issuer ID of your team's API keys |
| `ANDROID_KEYSTORE_B64` | yes | The Android release keystore file, base64-encoded |
| `ANDROID_KEYSTORE_PASSWORD` | yes | The keystore's password |
| `ANDROID_KEY_ALIAS` | yes | The alias of the signing key in it |
| `ANDROID_KEY_PASSWORD` | yes | The key's password (the same as the keystore's for a PKCS12 keystore) |

The publish job uses the workflow's own `GITHUB_TOKEN`, with
`contents: write` for that job only; there is nothing to set for it.

### Developer ID Application certificate (`.p12`)

Only the Account Holder of the Apple Developer account can create a
Developer ID certificate.

1. In Xcode: Settings > Accounts, select the team, then Manage Certificates
   > + > Developer ID Application. Or, on
   <https://developer.apple.com/account/resources/certificates/list>, create a
   "Developer ID Application" certificate from a certificate signing request
   made with Keychain Access (Certificate Assistant > Request a Certificate
   From a Certificate Authority), then download it and open it so it lands
   in your login keychain.
2. In Keychain Access, under login > My Certificates, find
   "Developer ID Application: Imdad Ismail (F5T725V9YP)", the identity this
   project signs with (team ID `F5T725V9YP`). Expand it to check the private
   key is under it.
3. Select the certificate (not only the key), File > Export Items, format
   Personal Information Exchange (`.p12`), and give it a strong password. That
   password is `MACOS_CERT_PASSWORD`.

### App Store Connect API key (`.p8`)

1. In App Store Connect, open Users and Access > Integrations > App Store
   Connect API, Team Keys. The Account Holder may have to request access the
   first time.
2. Generate API Key, with a name such as "agy-pocket notarization" and the
   Developer role.
3. Download `AuthKey_<KEY ID>.p8`. Apple lets you download it only once.
4. The Key ID is in the key's row; the Issuer ID is shown above the table.

`notarytool` uses the key to submit builds; the Developer role is enough.

### Android release keystore

```sh
keytool -genkeypair -v -keystore agy-pocket-release.jks -storetype PKCS12 \
  -alias agy-pocket -keyalg RSA -keysize 4096 -validity 10000 \
  -dname "CN=agy-pocket"
```

`keytool` asks for the keystore password. For a PKCS12 keystore the key has
the same password, so `ANDROID_KEYSTORE_PASSWORD` and `ANDROID_KEY_PASSWORD`
are the same value. `ANDROID_KEY_ALIAS` is `agy-pocket`. Every later release
must be signed with this key: Android only installs an update signed with the
same key as the installed app.

The README's "Verify your download" section publishes the SHA-256 fingerprint
of this key's certificate, so that people can check the APK. It must match
the keystore. Print the keystore's fingerprint with

```sh
keytool -list -v -keystore agy-pocket-release.jks -alias agy-pocket
```

and compare the `SHA256:` line under "Certificate fingerprints" with the
README.

### Setting the secrets with `gh`

`gh secret set NAME` reads the value from standard input. Feed it from a file
or a pipe, or let it prompt you, so that no secret ends up on a command line
or in your shell history (never use `--body` for a secret):

```sh
base64 -i DeveloperID.p12          | gh secret set MACOS_CERT_P12_B64
base64 -i AuthKey_ABCDE12345.p8    | gh secret set NOTARY_KEY_P8_B64
base64 -i agy-pocket-release.jks   | gh secret set ANDROID_KEYSTORE_B64

gh secret set MACOS_CERT_PASSWORD < p12-password.txt
gh secret set NOTARY_KEY_ID < notary-key-id.txt
gh secret set NOTARY_ISSUER_ID < notary-issuer-id.txt
gh secret set ANDROID_KEYSTORE_PASSWORD < keystore-password.txt
gh secret set ANDROID_KEY_PASSWORD < keystore-password.txt
gh secret set ANDROID_KEY_ALIAS < key-alias.txt

gh secret list
```

Run `gh secret set NAME` without input to type a value at a hidden prompt
instead. Delete any plain-text password files when you are done.

### Offline backup

Keep one encrypted copy of these offline, for example in an encrypted disk
image on a USB drive stored away from your Mac, and a second copy in another
place:

- the `.p12` and its password;
- the `.p8` (Apple will not let you download it again), its Key ID and the
  Issuer ID;
- the Android keystore, its alias and its password.

Losing the Android keystore is the costly one: you could no longer publish
updates that install over the existing app, and every user would have to
uninstall and install again. A lost or leaked Developer ID certificate or API
key can be revoked and replaced on Apple's side. None of these files belong
in the repository; `.gitignore` excludes `*.p12`, `*.p8`, `*.jks`,
`*.keystore` and local signing env files.

## Cutting a release

1. Bump `version` in `mac/Cargo.toml` (`[workspace.package]`), then run
   `cargo check` in `mac/` so `Cargo.lock` picks up the new version (CI builds
   with `--locked`).
2. Add a `## X.Y.Z` section at the top of `CHANGELOG.md`. It becomes the
   release notes.
3. Commit both, push to `main`, and wait for CI to pass.
4. Tag and push the tag:

   ```sh
   git tag -a vX.Y.Z -m "agy-pocket X.Y.Z"
   git push origin vX.Y.Z
   ```

5. Watch the Release workflow under Actions. Notarization usually takes a few
   minutes. When it finishes, the release has the DMG, the APK and
   `SHA256SUMS.txt`.

If a run fails after the tag is pushed, fix the problem, delete the tag
locally and on GitHub (`git push origin :refs/tags/vX.Y.Z`), and tag again.

## Verifying the artifacts

Download the three files into one folder, then:

```sh
shasum -a 256 -c SHA256SUMS.txt

# The disk image: Developer ID signature, notarized, ticket stapled.
spctl -a -t open --context context:primary-signature -vv agy-pocket-X.Y.Z.dmg
xcrun stapler validate agy-pocket-X.Y.Z.dmg

# The app inside it.
hdiutil attach -nobrowse -readonly agy-pocket-X.Y.Z.dmg
spctl -a -vv /Volumes/agy-pocket/agy-pocket.app
xcrun stapler validate /Volumes/agy-pocket/agy-pocket.app
codesign --verify --deep --strict --verbose=2 /Volumes/agy-pocket/agy-pocket.app
codesign -dv --verbose=2 /Volumes/agy-pocket/agy-pocket.app
hdiutil detach /Volumes/agy-pocket

# The APK (apksigner is in the Android SDK's build-tools).
apksigner verify --verbose --print-certs agy-pocket-X.Y.Z.apk
```

For the disk image and the app, `spctl` should say `accepted`,
`source=Notarized Developer ID` and
`origin=Developer ID Application: Imdad Ismail (F5T725V9YP)`. `codesign -dv`
should list `Authority=Developer ID Application: Imdad Ismail (F5T725V9YP)`
and `TeamIdentifier=F5T725V9YP`; a different team ID means the app is not
this project's build. In every release, the APK's "certificate SHA-256 digest"
must equal the fingerprint in the README, which writes it in upper case with
colons.

## Building a release locally

`mac/packaging/package.sh` builds the same DMG on a Mac. Without
`MACOS_SIGN_IDENTITY` it signs ad hoc; without `NOTARY_KEY_PATH`,
`NOTARY_KEY_ID` and `NOTARY_ISSUER_ID` (the `.p8` file's path and its IDs) it
skips notarization and says so. Either way it checks the result, including
`mac/packaging/smoke-test.sh`. An ad-hoc DMG works on the Mac that built it;
Gatekeeper blocks it elsewhere.

```sh
mac/packaging/package.sh            # mac/target/package/agy-pocket-X.Y.Z.dmg
```

For Android, `./gradlew assembleRelease` needs `ANDROID_KEYSTORE_PATH`,
`ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` and `ANDROID_KEY_PASSWORD`,
and fails with the list of missing names without them. To try a release build,
make a throwaway keystore with the `keytool` command above in a temporary
folder outside the repository and delete it afterwards. The APK is
`android/app/build/outputs/apk/release/agy-pocket-X.Y.Z.apk`. An APK signed
with a different key can't install over another one: uninstall the app first.

## How the builds are made

`mac/packaging/build-app.sh` builds `aarch64-apple-darwin` and
`x86_64-apple-darwin` and joins them into one universal binary with `lipo`.
`LSMinimumSystemVersion` is 10.13, the oldest macOS that tao and wry (the
window and web view crates) support, and the x86_64 slice is built for it.
Apple silicon needs macOS 11 anyway. Open at login uses
`SMAppService.mainApp`, which needs macOS 13; on older systems the menu item
is greyed out. agy-pocket is tested on current macOS only.

The app is signed with the hardened runtime, a secure timestamp and no
entitlements. The hardened runtime removes `DYLD_*` variables from
agy-pocket's environment, but the wrapper passes agy the environment the
shell gave it, so agy still sees them. `smoke-test.sh` checks this on the
signed app.

The app is zipped, notarized and stapled before it goes into the DMG. Then
the DMG is signed, notarized and stapled. With both stapled, Gatekeeper can
check the app offline once it is copied out of the DMG.

On Android, R8 minifies and shrinks the release build.
`./gradlew r8SerializationCheck` (part of `check`) runs the same R8 with the
same rules over the app's classes and checks that every kotlinx.serialization
path still works afterwards.

## What only a real release run can check

These need the real certificates and keys, so they are first tested by the
first tagged release:

- importing the `.p12` into the runner's keychain and finding the identity;
- signing with a Developer ID identity and a secure timestamp;
- notarization and stapling of the app and the DMG, and `spctl` accepting
  them as `Notarized Developer ID`;
- signing the APK with the real keystore;
- `gh release create` with the notes, the prerelease flag and the files.

Consider a release candidate first: set the version to `0.1.0-rc.1`, add a
`## 0.1.0-rc.1` section to the changelog, and tag `v0.1.0-rc.1`. It runs the
whole pipeline and publishes a prerelease, which `releases/latest` (and so the
update check of a full-release build) ignores. A build that is itself a
prerelease asks for the recent releases instead, so it is told about the new
one. Then change the version to `0.1.0` for the release.

## Before the repository goes public

- Turn on private vulnerability reporting (Settings > Code security), which
  [SECURITY.md](../SECURITY.md) points to.
- Set the secrets above.
- The update checks get `404` from `api.github.com` while the repository is
  private, and say nothing about it. They start working once it is public and
  has a release.
