# Toolchain (macOS arm64)

Installed in Phase 0 on 2026-11-29. Nothing was symlinked into `/Library`
and no `sudo` was used.

| Tool | Version | Location | How it was installed |
| --- | --- | --- | --- |
| rustup | 1.29.3 | `/opt/homebrew/opt/rustup/bin` (keg-only) | `brew install rustup` |
| Rust stable | rustc / cargo 1.100.1 | `~/.rustup/toolchains/stable-aarch64-apple-darwin` | `rustup toolchain install stable --profile default` |
| JDK | OpenJDK 17.0.21 (Homebrew) | `/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home` | already installed as `openjdk@17`, not linked |
| Android SDK root | | `/opt/homebrew/share/android-commandlinetools` | brew `android-commandlinetools` (`sdkmanager`) |
| SDK platform | `platforms;android-35` rev 2 (`android-34` was already there) | `$ANDROID_HOME/platforms/android-35` | `sdkmanager` |
| Build tools | `build-tools;35.0.0` (`34.0.0` was already there) | `$ANDROID_HOME/build-tools/35.0.0` | `sdkmanager` |
| adb | 37.0.1 | `/opt/homebrew/bin/adb` (brew cask), also `$ANDROID_HOME/platform-tools` | already installed |
| Gradle | 8.14.3 via the wrapper | `android/gradlew`, distribution cached in `~/.gradle/wrapper/dists` | see below |

The Homebrew `rustup` formula no longer ships `rustup-init`. Its proxies
(`rustc`, `cargo`, `rustup`) live in the keg's `bin`, so that directory has to
be on `PATH`.

Gradle: a temporary `brew install gradle` (9.9.3) generated the wrapper with
`gradle wrapper --gradle-version 8.14.3 --distribution-type bin`, and then
`brew uninstall gradle` removed it again. The install had pulled in
`openjdk` 27.0.1.1, which the uninstall's autoremove took out again. The same
autoremove also removed `libngtcp2` 1.25.0 and `gradle-completion` 9.8.0.
Their versions suggest they were already on the machine as orphaned
dependencies, not part of this install. `brew install gradle-completion`
restores the latter if it is wanted. The wrapper
files are in `android/` (`gradlew`, `gradlew.bat`, `gradle/wrapper/`), and
`./gradlew --version` reports Gradle 8.14.3 on JVM 17.0.21.

## Environment

```sh
export PATH="/opt/homebrew/opt/rustup/bin:$HOME/.cargo/bin:$PATH"
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
export ANDROID_HOME=/opt/homebrew/share/android-commandlinetools
```

`adb` is already on `PATH` through `/opt/homebrew/bin`. Add
`$ANDROID_HOME/platform-tools` only if you want the SDK copy instead.

## Check

```sh
rustc --version && cargo --version && "$JAVA_HOME/bin/java" -version && sdkmanager --list_installed
```

Output on 2026-11-29 (sdkmanager's deprecation banner trimmed):

```
rustc 1.100.1 (20ddd0171 2026-11-25)
cargo 1.100.1 (3acc79c0c 2026-11-05)
openjdk version "17.0.21" 2026-10-20
OpenJDK Runtime Environment Homebrew (build 17.0.21+0)
OpenJDK 64-Bit Server VM Homebrew (build 17.0.21+0, mixed mode, sharing)
Installed packages:
  build-tools;34.0.0   | 34.0.0  | Android SDK Build-Tools 34 | build-tools/34.0.0
  build-tools;35.0.0   | 35.0.0  | Android SDK Build-Tools 35 | build-tools/35.0.0
  platform-tools       | 37.0.1  | Android SDK Platform-Tools | platform-tools
  platforms;android-34 | 3       | Android SDK Platform 34    | platforms/android-34
  platforms;android-35 | 2       | Android SDK Platform 35    | platforms/android-35
```

`sdkmanager` prints a warning that it is deprecated in favour of the new
`android` CLI. It still works.
