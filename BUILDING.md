# Building Femilaa

## Toolchain (exact versions)

| Tool | Version |
| --- | --- |
| JDK | 17 |
| Android Gradle Plugin | 8.11.1 (root `build.gradle`) |
| Kotlin Android plugin | 2.0.21 (root `build.gradle`) |
| Gradle | 8.13 (`gradle/wrapper/gradle-wrapper.properties`) |
| compileSdk / targetSdk | 36 / 36 |
| minSdk | 24 |
| Java/Kotlin target | 17 |
| Repositories | google(), mavenCentral() (`settings.gradle`) |

All dependency versions are pinned exactly in `app/build.gradle`
(no `+` or `latest`). The video engine is
`dev.ffmpegkit-maintained:ffmpeg-kit-full-gpl:8.1.9` from Maven
Central; its corresponding source is mapped in
`CORRESPONDING_SOURCE.md`.

## Restore binary resources first

The 77 launcher-icon/splash binary files are stored as a
base64-encoded zip (see `BINARIES-README.md`):

```sh
base64 -d femilaa-icon-splash-binaries.zip.b64 > femilaa-icon-splash-binaries.zip
unzip -o femilaa-icon-splash-binaries.zip
```

## Build

Known gap, stated honestly: `gradlew`, `gradlew.bat` and
`gradle/wrapper/gradle-wrapper.jar` are **not yet committed** — only
`gradle-wrapper.properties` is. Until the wrapper is committed, build
with Android Studio (which supplies Gradle 8.13) or a local Gradle
8.13 installation:

```sh
gradle :app:assembleRelease   # APK
gradle :app:bundleRelease     # AAB for Play
```

Release builds run R8 minification with `app/proguard-rules.pro`
(`minifyEnabled = true`). No signing configuration or keystore is
committed to this repository; release signing is configured locally
by the maintainer and must never be committed.

Version is declared in `app/build.gradle`
(`versionCode` / `versionName`). The shipped ABI is arm64-v8a only.

## Maintainer's manual pipeline

Day-to-day test APKs are produced by a manual aapt2 + kotlinc + d8/R8
pipeline outside this repository (Gradle's daemon cannot run in the
maintainer's build environment). It compiles the same source and the
same pinned dependency versions declared in `app/build.gradle`, and
every test build's source commit is recorded in the repository
history. The canonical Play release build is the Gradle/AAB build
above; before the first Play upload, the exact release AAB must be
built, its derived APK tested on a real device, and the release row
recorded in `CORRESPONDING_SOURCE.md` (see `RELEASE.md`).
