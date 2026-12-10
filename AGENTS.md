# AGENTS.md

Android client for the key harness gateway. Conversation state and working
directories belong to the remote host, not the Android device.

## Build and verification

Trust upstream to test its documented behavior. Test what Key Android decides
at the dependency boundary, not whether a library keeps its promises.

Run commands from the repository root using the checked-in `./gradlew`.
Configure the Android SDK with `ANDROID_HOME` or untracked `local.properties`;
`app/build.gradle.kts` declares the required platform and build-tools versions.

- JVM unit suite: `./gradlew :app:testDebugUnitTest`.
- One test class: `./gradlew :app:testDebugUnitTest --tests 'works.resolve.key.net.KeyClientSseTest'`
  (substitute the affected class).
- Kotlin and Gradle Kotlin formatting: `./gradlew spotlessCheck`;
  apply formatting with `./gradlew spotlessApply`.
- Android lint: `./gradlew :app:lintDebug`.
- Debug APK: `./gradlew :app:assembleDebug`.

Use affected JVM tests for behavior changes, Spotless for Kotlin/build-script
edits, and lint/build checks for Android integration changes. The JVM suite
uses local MockWebServer sockets; it needs neither an emulator nor a live key
host. Report which checks actually ran and any blockers.

## Build gotchas

- AGP 9 supplies Kotlin support: do not add `org.jetbrains.kotlin.android`.
  When changing the toolchain, keep the Compose and serialization compiler
  plugin versions aligned with AGP's built-in Kotlin version; see
  `build.gradle.kts` and `gradle/libs.versions.toml`.
- Keep Gradle jobs serial. `gradle.properties` deliberately disables parallel
  execution and limits workers to one after resource-exhaustion failures.
  Do not bypass these limits with concurrent builds or worker overrides.
- The gateway supports plain HTTP on the LAN. Cleartext access in
  `app/src/main/res/xml/network_security_config.xml` is intentional; removing
  it breaks that transport.

## Release

For a release, increment `versionCode` and set `versionName` to `X.Y.Z` in
`app/build.gradle.kts` in a dedicated `Release vX.Y.Z` commit on `main`. Tag
that commit `vX.Y.Z`, push `main` and the tag, then publish a GitHub release
for the tag. The tag must point to the version-bump commit: publishing
triggers `.github/workflows/release.yml`, which builds and signs the APK
from the tag and uploads it to the release. An APK whose `versionCode` did
not increase will not install as an update.

Once GitHub confirms the release is published, report it as published and
include the release link. Do not wait for or poll GitHub Actions or the APK
upload unless explicitly asked. The signed APK may not be available yet.

Ship test builds the same way: increment `versionCode`, set `versionName`
to `X.Y.Z-beta.N`, commit as `Release vX.Y.Z-beta.N`, tag that commit
`vX.Y.Z-beta.N`, and publish it as a GitHub pre-release. The tag must match
`versionName` after the leading `v`, since Obtainium compares the tag against
the APK's version. To promote a beta, make a fresh version bump and publish
a stable `vX.Y.Z` release; don't unmark the beta as a pre-release.

## Protocol and state changes

Paths below are relative to `app/src/`.

- Before changing transport or wire models, read
  `main/kotlin/works/resolve/key/net/KeyClient.kt`, `KeyModels.kt` in the same
  directory, and the corresponding tests under `test/kotlin/works/resolve/key/net/`.
  Preserve wire spellings and `KeyJson`'s tolerance of unknown fields.
- The summaries SSE stream replaces the whole list. A transcript connection
  starts with a named `snapshot`; named `delta` events apply ordered Chord
  tuples to the raw JSON view and retain omitted metadata. Keep replica state
  per connection and replace it on each snapshot. Dropped streams reconnect;
  corrupt events fail. Conversation 404 means failure before the first frame
  and completion after one. POST failures are surfaced, not replayed by the app.
- Keep transcript rendering in `main/kotlin/works/resolve/key/ui/TranscriptProjection.kt`.
  The settled history loaded or retained by `TranscriptHistory` stays separate
  from the replica: delta paths index the host's current window. JVM tests replay
  host wire captures from `test/resources/transcript-v1/`.
- `KeyViewModel` owns stream lifetimes: switching hosts or conversations must
  cancel obsolete watches so stale results cannot overwrite the current view.
  For controller changes, consult `test/kotlin/works/resolve/key/ui/KeyViewModelTest.kt`,
  which exercises the real client against MockWebServer.
