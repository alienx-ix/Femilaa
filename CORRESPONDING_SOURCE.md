# Corresponding source — exact mapping

Femilaa is licensed under GPL-3.0-only (see `LICENSE`). This file maps
every distributed build to the exact source that corresponds to its
binaries. Update it for every release; never edit a past release row.

## Current development build

| Item | Exact value |
| --- | --- |
| App version | 0.1.364 (versionCode 364) |
| Package | `com.femilaa.app` |
| App source commit | `e9eb628cb88d3b4652273679404e2152ef453d8a` |
| App source | https://github.com/alienx-ix/Femilaa |
| Test APK SHA-256 | `b504e30092e2c9d91c0a97407516b505a595c6033920cf56502b5a23f6f6bff5` |
| Signing | Android Debug certificate — **not** a Play release build |
| ABI shipped | arm64-v8a only |

The commit above is the source state of the v0.1.364 test APK. The
licence documents added after it (this file, `LICENSE`,
`THIRD_PARTY_NOTICES.md`, `BUILDING.md`, `RELEASE.md`) do not change
any app binary.

## Video engine (the GPL component)

| Item | Exact value |
| --- | --- |
| Binary dependency | `dev.ffmpegkit-maintained:ffmpeg-kit-full-gpl:8.1.9` |
| AAR SHA-256 (as resolved from Maven Central) | `72094919ac812598ec3f77ba2631e5b2dbd50b1daa98dfa64e9fc565f2b52ede` |
| FFmpegKit fork release | https://github.com/ffmpegkit-maintained/ffmpeg/releases/tag/v8.1.9-lts-android |
| FFmpegKit fork source (build scripts, patches) | https://github.com/ffmpegkit-maintained/ffmpeg |
| FFmpeg version packaged | n8.1.3 |
| FFmpeg n8.1.3 source tarball | https://ffmpeg.org/releases/ffmpeg-8.1.3.tar.xz |
| FFmpeg source repository | https://git.ffmpeg.org/ffmpeg.git (tag `n8.1.3`) |
| Native toolchain | Android NDK r27c |
| ABIs in the AAR | arm64-v8a, x86_64 (Femilaa ships arm64-v8a only) |
| Licence | GPL-3.0 (full-GPL build: libx264, libx265, libxvidcore, vid.stab enabled) |

The exact FFmpegKit fork release above is the build that produced the
native libraries in the AAR; its repository contains the build scripts
and patches used. The FFmpeg tarball above is the exact upstream
release the fork packages (n8.1.3). External libraries enabled inside
FFmpeg (x264, x265, libass, libvpx, opus, lame, and the rest) are
listed with their licences in `THIRD_PARTY_NOTICES.md`; their licence
texts also ship inside the app (FFmpegKit `res/raw/license_*.txt`).

## Written offer

If any link above is unavailable, email **black.ix.dev@gmail.com**
and the corresponding source for the exact binaries in that build
will be provided. This offer is valid for at least three years from
distribution of the build. The primary method of providing source is
this public repository plus the exact upstream links above, which
accompany every distributed build.

## Release rows (add one per Play release)

| Version | versionCode | Source commit | Git tag | AAB SHA-256 | Date |
| --- | --- | --- | --- | --- | --- |
| _none yet — first Play release pending_ | | | | | |
