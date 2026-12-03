# Contributing

Thanks for helping! Issues and pull requests are welcome.

## Reporting a problem

Open an issue and include:
- the Go Memos version (status menu → **About Go Memos**), your Memos server version and Android version;
- the text from the status menu: tap the status line, then select and copy the problem text;
- what you expected and what happened.

**A new Memos release isn't supported?** Go Memos self-tests every new Memos version before using it and pauses syncing safely if a test fails. Use the "New Memos version" issue template with the Memos version and the message shown.

Please never post access tokens, passwords or private memo content.

## Building and testing

See [docs/HOW_IT_WORKS.md](docs/HOW_IT_WORKS.md) for the design. In short:

```sh
./gradlew :sync-core:test                      # unit tests
scripts/test-servers.sh start && source .test-servers/env
./gradlew :sync-core:test --rerun              # contract tests against official Memos servers
./gradlew :app:testReleaseUnitTest --rerun     # the app's download/upgrade/rebuild code (Robolectric)
scripts/test-servers.sh stop
```

Requirements: JDK 17+ (21 recommended), Android SDK platform and build-tools 35, `python3`, `curl`. The test servers are official Memos release builds for your computer (Linux x86-64 or ARM64), downloaded and checksum-verified by the script.

## Guidelines

- Keep `sync-core` free of Android dependencies, so it stays testable on the JVM.
- Never overwrite conflicting content silently, and never report a server write as done before the server confirmed it.
- Sync changes need tests: a unit test with the fake servers in `TestSupport.kt` and, where the real Memos API is involved, a contract test.
- Keep the app a thin layer around the **official, unmodified** Memos program and interface; don't add custom memo screens.
- User-facing text: plain language, no internal terms.
