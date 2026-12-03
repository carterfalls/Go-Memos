# How Go Memos works

Developer documentation. For using the app, see the [user guide](../GUIDE.md).

## The idea

Go Memos is **local-first**. It runs the **official Memos server**, unmodified, on the phone, listening only on `127.0.0.1:15230`, and shows that server's **official web interface** full-screen in a WebView. The interface is identical online and offline. A background sync keeps the phone's Memos identical to the user's own server whenever that server is reachable. The user's server stays the main copy for browsers and other clients.

A thin status line above the interface shows the sync state. Tapping it opens sync details, Sync now, the server addresses, "open your server directly" (for things that only make sense there, such as share links), About and sign-out.

## Layout

| Path | Contents |
|---|---|
| `sync-core/` | Platform-neutral Kotlin (no Android): Memos REST client (`HttpMemosApi`), two-server sync (`MirrorSync`), Space copying (`SpaceMirror`), phone accounts (`PhoneAccounts`), release download and verification, self-test (`Engine.kt`), rebuild on another version (`Rebuild.kt`). Unit and contract tests. |
| `app/` | The Android app: runs and upgrades the downloaded Memos (`LocalServer`, `Engines`), schedules sync (`Mirror`), WebView screens (`MainActivity`), encrypted storage (`Storage`). |
| `scripts/` | `test-servers.sh` starts throwaway official Memos servers and a local release mirror for the contract tests. |
| `art/` | Icon source and generator. |

## The app does not contain Memos

The APK holds the sync, the safety checks and the screens. It downloads the **official Memos release build matching the server's version** (`memos_<version>_linux_arm64.tar.gz` from the Memos GitHub releases) and verifies it against the release's `checksums.txt` before use.

- Android 10+ lets an app run a program it downloaded only if the app targets API 28 behaviour (as Termux does), so `targetSdk` is 28. That also rules out the Play Store.
- Official builds have no time-zone database built in, so the app supplies Go's `zoneinfo.zip` via `ZONEINFO`.
- Start options are read from each version's `--help`. For example, `--rate-limit` exists only from 0.31.

## Memos versions

On every sync the app compares the server's version (public `/api/v1/instance/profile`) with the phone's.

| Situation | What happens |
|---|---|
| Same version | Normal two-way sync. |
| Server is newer | Automatic, no new APK. 1) Download and verify the new build. 2) **Rehearsal:** a copy of the phone's data is opened with the new version (Memos upgrades the copy's database), and the **self-test** (`EngineSelfTest`) checks every operation the sync relies on. 3) Back up the phone's data. 4) The new version opens the real data. 5) On any failure, restore the backup and the previous version. Meanwhile the screen shows the server itself. |
| New version fails its self-test | The phone stays on its version, **syncing pauses** (nothing is written across unverified versions), the server is shown directly while reachable, and phone changes are kept. Retried daily. |
| Server is older | Memos only migrates databases forward, so the app offers to **rebuild** the phone's copy on the server's version. See [Rebuild](#rebuild-on-an-older-version). Until the user confirms, the server is shown directly and syncing pauses. |
| Server runs a custom (non-release) build | Server shown directly while online, syncing paused. |
| Memos cannot run on the phone | Server shown directly while reachable. |

### Rebuild on an older version

`PhoneRebuild` never converts a database:

1. The older build is downloaded, verified and self-tested on an **empty scratch server** first (`LocalServer.tryVersion`).
2. After the user confirms, that version starts on a **new, empty data folder** next to the running copy.
3. Every memo is copied through each version's **own API**: same IDs, creation times, text, pins, archive state, placement, files, Spaces and members. The source is never written to.
4. The result is checked memo by memo (`MirrorSync.differences`).
5. The switch changes version and data folder in **one** preferences write. The previous copy is never modified and stays as the backup.
6. New phone sign-ins are staged and become current in one write once the new copy runs. On the next start, an interrupted rebuild is finished (if the switch was saved) or discarded.

On a target without Spaces (before 0.31), the user's own Space memos become private memos and other members' Space memos are left out. The confirmation says how many. `PhoneRebuild.adoptBaseline` updates the sync history, so left-out memos are not treated as deleted and the change to private isn't pushed to the server later.

**Data folders are never renamed or moved.** Memos stores each attachment's absolute file path in its database, so moving a folder would break every image.

## The sync

Every memo has **the same ID on both servers**. A local baseline records the last version both agreed on, so each sync can tell which side changed:

| Situation | Result |
|---|---|
| Changed on one side only | Copied to the other (text, pin, archive, visibility, Space, files). |
| Pin/archive changed on one side, text on the other | Merged. |
| **Text changed on both sides** | The server's text stays. The phone's text becomes a **separate memo tagged `#conflict`** on both servers, with an ID derived from its content so a retried sync can't duplicate it. |
| Same ID on both, no history | Both texts kept, as above. |
| Deleted on one side, unchanged on the other | Deleted on the other. |
| Deleted on one side, edited on the other | The edit wins; the memo is restored. |
| Created on either side | Copied with the same ID, creation time and files. |

Safety rules:
- Before any write, the target memo is re-read. If it changed during the sync, it is skipped and handled next time.
- A memo missing from a listing counts as deleted only after a direct read confirms it, because Memos pages by offset and can skip memos mid-listing.
- One memo a server refuses is recorded and skipped; it never blocks the rest.
- Only the user's own memos and memos in their Spaces are mirrored.
- Memos ignores `pinned` on create, so copies are pinned in a second step.

**Spaces** (Memos 0.31+) are copied from the server to the phone, one way: title, description, icon, members and roles. Every member's memos in them are mirrored under their own authors, and other members exist on the phone as stand-in accounts with the same usernames. The phone account gets the same server-wide role as on the server; a hidden `phone-admin` does housekeeping when the user is an ordinary user. Memos lets only a memo's author or a server admin change a memo, so the phone allows exactly the edits the server allows.

**When it syncs:**
- when the app opens and when the connection returns;
- 2 seconds after an edit on the phone, as a fast push that lists only the phone;
- when the server signals a change, as a full sync throttled to every 2 minutes, ignoring echoes of the app's own writes;
- about every 30 minutes in the background (WorkManager).

## Phone only, and connecting a server later

**Phone only:** with no server, the app installs `Engines.STANDALONE_VERSION`, the newest Memos version the app is tested with. It creates the phone's first account under the name the user chose. The account record has no server, sync is idle and the status line says "On this phone only".

**Connecting later** (`Mirror.connectServer`) reuses the rebuild machinery, so nothing changes unless every step succeeds:

1. Sign in to the server and read its Memos version. That version is downloaded and verified.
2. A **fresh phone copy** starts on the server's version, in a new data folder, with its first account named after the **server account's username**. The phone copy and the server must use the same username.
3. **Keep:** `PhoneRebuild.copyOwnMemos` copies every memo of the phone-only copy into it through the API: same IDs, creation times, text, pins, archive state, visibility and files, owned by the new username. It then verifies the copy memo by memo. **Start fresh:** nothing is copied.
4. The switch, the new phone sign-in and the server account are saved together. A crash in between is finished or discarded on the next start, as for a rebuild.
5. Any leftover sync history for that server account is deleted first. A stale history would make the first sync treat memos missing from the fresh copy as deleted on the phone.
6. The first sync has no history. Phone memos are uploaded and server memos are copied down. Memo IDs are random UUIDs, so the two sides don't clash, and no `#conflict` copies arise. A genuine same-ID clash would still be kept as a `#conflict` copy.
7. **Keep** leaves the phone-only copy as the backup folder. **Start fresh** deletes it, as the user confirmed twice.

## Accounts and secrets

- **Sign-in:** the user signs in once with username and password, or pastes an access token. With a password, the app creates a revocable access token ("Go Memos (Android)") and forgets the password.
- **The phone's server:** its first account has the **same username** as on the server and a random password, and sign-ups are turned off.
- **The interface:** it is signed in by placing a token where the official frontend keeps its login (`localStorage`) before the page runs.
- **Storage:** all secrets are encrypted with the Android Keystore, and the app is excluded from Android backups.
- **Addresses:** http is allowed only for LAN, Tailscale (`100.64.0.0/10`, `*.ts.net`) and localhost addresses. A server fingerprint, the admin's name and creation time from the public profile, is checked before a token is sent.

## Known limits

- Comments, reactions and memo relations are not mirrored.
- Files over 50 MB are reported, not copied. A `#conflict` copy does not carry the original's files.
- The phone's server accepts memos up to 1 MB (a new Memos server allows only 8 KB).
- Memos has no conditional writes, so a one-round-trip window remains between re-read and write.
- Other apps on the phone can reach the local port. They see only what Memos shows anonymous visitors (public memos).
- Android may stop the phone's server in the background. It restarts when the app opens or a background sync runs.

## Build and test

JDK 17+ (21 recommended), Android SDK platform and build-tools 35.

```sh
./gradlew :sync-core:test                      # unit tests (contract tests skip without servers)
scripts/test-servers.sh start                  # throwaway official Memos servers + release mirror
source .test-servers/env
./gradlew :sync-core:test --rerun              # now including the contract tests
./gradlew :app:testReleaseUnitTest --rerun     # the app's own download/upgrade/rebuild code
scripts/test-servers.sh stop
GOMEMOS_SIGNING=/private/path/signing.properties ./gradlew :app:assembleRelease
```

`--rerun` matters, because Gradle doesn't treat changed environment variables as a reason to rerun tests. Never point the contract tests at a real server: they create and delete memos, users and Spaces. The release keystore lives outside Git, and every update must be signed with the same key.
