# Third-party notices

Femilaa itself is GPL-3.0-only (see `LICENSE`). The components below
keep their own licences. Versions are the exact versions declared in
`app/build.gradle`; transitive AndroidX/Kotlin libraries come from
those declarations. Licence texts for the FFmpeg external libraries
also ship inside the app (FFmpegKit `res/raw/license_*.txt`), and the
in-app list is under Profile → Privacy & About → Open Source Licenses.

## Direct dependencies

| Component | Exact version | Licence | Project |
| --- | --- | --- | --- |
| FFmpegKit (maintained fork), full-GPL | `dev.ffmpegkit-maintained:ffmpeg-kit-full-gpl:8.1.9` | GPL-3.0 | https://github.com/ffmpegkit-maintained/ffmpeg |
| FFmpeg (packaged by FFmpegKit) | n8.1.3 | GPL-3.0 as built (GPL components enabled) | https://ffmpeg.org |
| AndroidX Core KTX | `androidx.core:core-ktx:1.17.0` | Apache-2.0 | https://developer.android.com/jetpack/androidx |
| AndroidX AppCompat | `androidx.appcompat:appcompat:1.7.1` | Apache-2.0 | https://developer.android.com/jetpack/androidx |
| Material Components | `com.google.android.material:material:1.13.0` | Apache-2.0 | https://github.com/material-components/material-components-android |
| AndroidX Activity KTX | `androidx.activity:activity-ktx:1.9.0` | Apache-2.0 | https://developer.android.com/jetpack/androidx |
| AndroidX Fragment KTX | `androidx.fragment:fragment-ktx:1.8.9` | Apache-2.0 | https://developer.android.com/jetpack/androidx |
| AndroidX Lifecycle Runtime KTX | `androidx.lifecycle:lifecycle-runtime-ktx:2.8.2` | Apache-2.0 | https://developer.android.com/jetpack/androidx |
| AndroidX RecyclerView | `androidx.recyclerview:recyclerview:1.3.2` | Apache-2.0 | https://developer.android.com/jetpack/androidx |
| AndroidX Media3 ExoPlayer / UI / Common | `androidx.media3:media3-*:1.10.1` | Apache-2.0 | https://developer.android.com/media/media3 |
| PDFBox Android | `com.tom-roush:pdfbox-android:2.0.27.0` | Apache-2.0 | https://pdfbox.apache.org |
| BouncyCastle (bcprov, bcpkix, bcutil) | `org.bouncycastle:*:1.87` | Bouncy Castle Licence (MIT-style) | https://www.bouncycastle.org/licence.html |
| AndroidX CameraX (core, camera2, lifecycle, view) | `androidx.camera:camera-*:1.5.3` | Apache-2.0 | https://developer.android.com/training/camerax |
| Kotlin Standard Library | 2.0.21 (Gradle plugin) | Apache-2.0 | https://kotlinlang.org |

Apache-2.0 licence text: https://www.apache.org/licenses/LICENSE-2.0

## FFmpeg external libraries (inside the FFmpegKit AAR)

These are statically linked into the FFmpeg native libraries. Each
keeps its own licence; the full licence text for every entry ships in
the app as `res/raw/license_<name>.txt` from the FFmpegKit AAR, and
the corresponding source is mapped in `CORRESPONDING_SOURCE.md`.

- GPL: x264, x265, xvidcore, vid.stab (libvidstab), rubberband,
  libiconv, lame (LGPL/GPL), shine, soxr, twolame, fribidi (LGPL)
- LGPL: libass, fontconfig, freetype, harfbuzz, libxml2, opencore-amr,
  vo-amrwbenc, libsndfile
- Permissive (MIT/BSD/ISC/zlib-style): cpu_features, dav1d, expat,
  kvazaar, libaom, libilbc, libogg, libpng, libsamplerate, libtheora,
  libuuid, libvorbis, libvpx, openh264, opus, SDL, snappy, speex, zimg

## Native libraries shipped in the APK (arm64-v8a)

From FFmpegKit: `libavcodec.so`, `libavdevice.so`, `libavfilter.so`,
`libavformat.so`, `libavutil.so`, `libswresample.so`, `libswscale.so`,
`libffmpegkit.so`, `libffmpegkit_abidetect.so`, `libc++_shared.so`
(LLVM libc++, Apache-2.0 WITH LLVM-exception).
From CameraX: `libimage_processing_util_jni.so`,
`libsurface_util_jni.so` (Apache-2.0).
