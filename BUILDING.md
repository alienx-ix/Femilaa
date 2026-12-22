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

The Gradle wrapper scripts and properties are committed (`gradlew`,
`gradlew.bat`, `gradle/wrapper/gradle-wrapper.properties`). The
wrapper JAR is a binary file, so in this repository it is stored
base64-encoded as `gradle/wrapper/gradle-wrapper.jar.b64` (the same
approach as the icon/splash binaries); restore it once after
cloning:

```sh
base64 -d gradle/wrapper/gradle-wrapper.jar.b64 \
  > gradle/wrapper/gradle-wrapper.jar
```

No local Gradle installation is then needed. The wrapper downloads
Gradle 8.13 and
verifies it against `distributionSha256Sum` in
`gradle-wrapper.properties`
(`20f1b1176237254a6fc204d8434196fa11a4cfb387567519c61556e8710aed78`,
the official `gradle-8.13-bin.zip` checksum). The wrapper JAR's
SHA-256 is
`81a82aaea5abcc8ff68b3dfcb58b3c3c429378efd98e7433460610fecd7ae45f`,
matching the official `gradle-8.13-wrapper.jar.sha256`.

```sh
./gradlew :app:assembleRelease   # APK
./gradlew :app:bundleRelease     # AAB for Play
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
