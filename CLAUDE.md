# EchoMind (Kotlin app)

- **Check:** `./gradlew :app:testDebugUnitTest` (there is no `testReleaseUnitTest`). Run it after every code change.
- **Phone test:** real phone over USB only. `./gradlew :app:assembleRelease -Pdiag=true` gives a debuggable
  release for `adb shell run-as in.elecroom.echomind.kt`; put the normal `assembleRelease` back afterwards.
  APK: `app/build/outputs/apk/release/EchoMind-1.2.0-release.apk`.
- **Screenshots:** only when EchoMind is the app on screen and the phone is unlocked
  (`dumpsys activity activities | grep topResumedActivity`). Never capture other apps, the shade or the lock screen.
- **Pushing:** batched CI. Push to `dev` (`git push origin HEAD:dev`); `ship echomind` runs CI.
- **One-time data passes** live in `App.kt` (keyed in the `kv` table). Bump the key to re-run one;
  have the reviewer check any pass that rewrites or deletes data.
