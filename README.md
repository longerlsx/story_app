# Story App

Android TXT novel reader with book search, whole-book downloads, local import,
and bundled offline Chinese listening. The latest local APK and device test
results are listed in [docs/current-state.md](docs/current-state.md).

## Local Setup

Add these environment variables to your shell startup file:

```bash
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
export ANDROID_HOME="$HOME/Library/Android/sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"
```

The existing local AVD is:

- `Pixel 8`
- `Android 14 / API 34`

Record the device actually used for each run; current evidence and temporary
emulator configurations are linked from [docs/current-state.md](docs/current-state.md).

## Agent Context

For project context, requirements, code, or documentation work, select the relevant
route from the documentation entry point:

- [docs/README.md](docs/README.md)
- [Current features, interactions, and requirements](docs/current-state.md)

Current state and operating guidance come first. Historical plans and matching
bug records are read when relevant, not as a mandatory sequence for every task.

## Build Notes

- Prepare the pinned offline voice runtime and model once before building:
  `scripts/prepare-offline-voice.sh`. The script can reuse an existing download
  directory; see [voice dependencies](docs/knowledge/offline-voice-dependencies.md).
  `.local-tts/` stays outside Git, and Gradle packages its assets into the APK.
  Listening on the phone does not require a network connection or another TTS app.
- The project is pinned to tool versions that are likely to hit the machine's existing Gradle and Android dependency caches first.
- The app currently uses `compileSdk = 36` and `targetSdk = 34`. This keeps AndroidX/Compose dependencies happy without changing runtime-target behavior yet.
- Instrumentation tests currently rely on a dependency-only fallback repo at `.local-maven/` for UTP artifacts on this machine. It is intentionally excluded from `pluginManagement` so Android Gradle Plugin resolution still comes from official repositories.
- During sandboxed command execution, Gradle may need a writable `GRADLE_USER_HOME`, but normal Android Studio and local terminal use should prefer the standard wrapper flow.

To prepare the HTML parser for an offline build, run these commands once from
the repository root with network access. The JAR and POM are stored in the
existing local Maven repository.

```sh
(
  set -e
  dir=.local-maven/org/jsoup/jsoup/1.17.2
  mkdir -p "$dir"
  cd "$dir"
  base=https://repo.maven.apache.org/maven2/org/jsoup/jsoup/1.17.2
  for ext in jar pom; do
    curl -fsSLo "jsoup-1.17.2.$ext" "$base/jsoup-1.17.2.$ext"
  done
  shasum -a 256 -c <<'CHECKSUMS'
f60b33b38e9d7ac93eaaa68a6c70f706bb99036494b2e2add2bfee11d09ac6f5  jsoup-1.17.2.jar
7a349d217790c3730be308ced1ea9ee32c4e74f72058e83c2b60e5a28954dd0d  jsoup-1.17.2.pom
CHECKSUMS
)
```
