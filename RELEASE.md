# Release procedure (Play Store)

No Play release has been made yet. This is the exact procedure for
the first and every later release, so a distributed binary always
maps to an identifiable source state.

## Tag naming

- One Git tag per distributed release: `v<versionName>`
  (for example `v0.1.365`).
- The tag points at the exact commit the release AAB was built from.
- Test/debug builds are **not** tagged as releases.

## Steps

1. Bump `versionCode` / `versionName` in `app/build.gradle`; commit.
2. Restore binary resources (see `BUILDING.md`), build the signed
   release AAB with the final upload key (Play App Signing enrolled).
   The upload keystore and its password are never committed.
3. Derive a universal APK from the exact AAB and test it on a real
   device (install, launch, PDF/Video/Image/Scanner/WhatsApp smoke
   test) before uploading anything.
4. Record the release row in `CORRESPONDING_SOURCE.md`: version,
   versionCode, source commit, tag, AAB SHA-256, date. Commit that
   row; the tag is created on the build commit from step 1, and the
   row commit references it.
5. Create the Git tag `v<versionName>` on the build commit and push
   it. A GitHub Release for the tag links the source archive of that
   commit, which is the corresponding source for the distributed
   build together with `CORRESPONDING_SOURCE.md`.
6. Upload the AAB to Play Console (closed test first: 12 testers,
   14 days, for a new personal developer account), complete Data
   Safety, permission and foreground-service declarations, and the
   store listing for the same version.
7. Verify the published listing shows the same versionName; keep the
   written source offer (see `CORRESPONDING_SOURCE.md`) valid for at
   least three years from distribution.

## Current state (2026-12-22)

- Latest test build: v0.1.364, source commit
  `e9eb628cb88d3b4652273679404e2152ef453d8a`, debug-signed, not a
  release, no tag.
- Licence documentation is complete: `LICENSE` (GPL-3.0-only),
  `CORRESPONDING_SOURCE.md`, `THIRD_PARTY_NOTICES.md`,
  `BUILDING.md`, and the Gradle wrapper (`gradlew`, `gradlew.bat`,
  wrapper properties with distribution checksum, wrapper JAR stored
  base64 with a restore step in `BUILDING.md`).
- Pending before first release: final upload key + backup decision,
  Play App Signing, signed AAB build and device test of the
  AAB-derived APK, release tag + AAB SHA-256 row in
  `CORRESPONDING_SOURCE.md`, Play Console app creation, listing,
  declarations, closed test.
