# Go Memos: user guide

Go Memos puts a full copy of your self-hosted [Memos](https://usememos.com) on your Android phone. You use the normal Memos interface, and it works the same with or without a connection. In the background, the app keeps the phone's copy and your server in sync.

## What you need

| | Requirement |
|---|---|
| Phone | Android 8 or newer with a 64-bit processor (practically every phone from the last several years). About 100 MB of free space plus your memos and attachments. |
| Memos server | Your own Memos server running an **official release, version 0.31 or newer** (0.30 works, without Spaces). It can run anywhere: a home server, a Raspberry Pi, a cloud server, an old phone. Custom builds can't be copied to the phone. |
| Connection | The phone must reach the server at least sometimes: over **https://** from anywhere, or over **http://** only on your home network, Tailscale (`100.x.y.z` or `*.ts.net`) or the phone itself. Plain http over the open internet is refused, so your password and memos are never sent unencrypted. |
| Account | Your Memos username and password. |
| First start | Internet access once, to download Memos (about 20 MB). |

## Install

1. Copy the APK (`go-memos-<version>.apk` from the [Releases page](https://github.com/carterfalls/go-memos/releases)) to the phone and open it.
2. Allow installing from that source when Android asks.
3. Android may say the app was **built for an older version of Android**. Tap **Install anyway**. This is deliberate: Android only lets an app run a program it downloaded (here, the official Memos) when the app uses the older Android 9 rules. Termux works the same way. It's also why the app isn't on the Play Store.

Updates install the same way, over the existing app. Your memos are kept.

## Set up

1. Open the app and enter your **server address**, for example `https://memos.example.com` or `http://100.101.102.103:5230` over Tailscale.
2. Optionally enter a **second address** for the same server, such as its home Wi-Fi address. The app uses whichever one answers.
3. Enter your **Memos username and password**, then tap **Connect**. If you sign in to Memos through single sign-on (no Memos password), tap **Sign in with an access token instead** and paste a token you created in Memos under **Settings → Access tokens**, with no expiry.

Your password is used once to create a sign-in for this phone, then forgotten. The sign-in appears in Memos under **Settings → Access tokens** as "Go Memos (Android)", and you can revoke it there at any time.

The first copy of your memos then runs. With thousands of memos it takes a minute or so.

## Using it on your phone only

You don't need a server to start. On the first screen, tap **No server? Use Go Memos on this phone only**, enter the name to show on your memos, and tap **Start on this phone**. The app needs the internet once, to download Memos.

Your memos then live only on the phone. They aren't backed up anywhere else: uninstalling the app or losing the phone loses them. The status line says **On this phone only**.

### Connecting a server later

1. Tap the status line, then **Connect a server…**.
2. Enter the server's address and sign in, as described in **Set up** above.
3. Choose what happens to the memos on the phone:
   - **Keep them and upload to the server:** they're added to your server next to its memos, with their dates, pins, archived state, images and files. Nothing on the server is changed or removed.
   - **Start fresh from the server:** every memo on the phone is **permanently deleted**, and your server's memos are copied to the phone. You're asked to confirm a second time.

The phone is set up on the same Memos version as your server, and from then on everything syncs as described below. If anything goes wrong while connecting, the phone stays exactly as it was.

## Everyday use

- You always use the **Memos on your phone**. It looks and works exactly like Memos on your server.
- The **status line** at the top shows the sync state. Tap it for details, **Sync now**, your addresses, and **Open your server directly**. Use that for things that only make sense on the real server, such as share links.
- Changes sync automatically:
  - phone changes within seconds while the server is reachable;
  - server changes are fetched when the app is open, and about every 30 minutes in the background.
- Offline, keep working as normal. Changes wait on the phone and go to the server once it's reachable. The status line shows how many are waiting.

## How sync handles changes

- **Edited in one place:** the change is copied to the other.
- **Edited in both places before a sync:** different fields are merged (for example, a pin on one side and an archive on the other). If both changed the **text**, nothing is overwritten: your phone's version is kept as a separate memo tagged `#conflict`, so you can merge them by hand.
- **Deleted on one side and edited on the other:** the edit wins, and the memo is kept.
- **Deleted on one side only:** it's deleted on the other side too.
- **Images and files** are copied both ways, up to 50 MB per file.
- **Spaces** you belong to are copied from the server to the phone, including other members' memos. You can edit other members' memos only if your server allows it (Memos lets only a memo's author or a server admin change it).

## When your server updates Memos

You don't need a new app. When the server runs a newer Memos, the app:

1. Downloads the same official version and checks its published checksum.
2. Tries it on a copy of the phone's memos and runs a self-test.
3. Backs up the phone's data and switches over. If anything fails, it restores the backup.

While this runs, and whenever versions can't be matched, the app shows your **server's own Memos** when you're online and pauses syncing. Phone changes are kept and sync once the versions match. If a new version fails the self-test, the app tries again daily.

## When your server goes back to an older Memos

A Memos copy can't be moved to an older version directly. Instead, the app offers to **rebuild** the phone's copy on your server's version:

1. The app downloads and checks that version on its own, without touching your memos. The status line then says your server runs an older Memos.
2. Tap the status line, then **Rebuild on Memos X…**. The confirmation shows what will happen before anything changes.
3. Your memos are copied one by one into a fresh copy on that version and checked. This takes about as long as the first sync.
4. The phone switches to the new copy, and syncing resumes. Changes you made on the phone in the meantime go to your server.

The previous copy is kept untouched as a backup. If anything goes wrong, or the phone is switched off half-way, the phone stays on (or returns to) its previous copy.

Versions before 0.31 have no Spaces. Rebuilding on one of those turns your own Space memos into private memos on the phone and leaves other members' Space memos out. The confirmation tells you how many.

## Limits

- Comments, reactions and links between memos aren't synced yet.
- Spaces are copied one way, from the server to the phone. Create and manage Spaces on the server.
- Deleting a memo is permanent on both sides, as in Memos itself. Archive memos if you might want them back.
- One account per phone. To switch accounts, use **Stop syncing (sign out)** in the status menu, then clear the app's storage.
- Saving attachments to the Downloads folder may not work on newer Android versions. Viewing them works.

## Troubleshooting

| You see | What to do |
|---|---|
| "No Memos server answered" | Check the address and port. Make sure the phone can open the address in a browser and that Tailscale or your VPN is on if you use one. |
| "use https://, or a Wi-Fi / Tailscale address for http://" | Use the server's https address, or connect over your home network or Tailscale. |
| "Your server runs a custom Memos build" | The phone can only run official Memos releases. Use an official release on your server. |
| "On this phone only" | No server is connected; your memos are only on the phone. Tap the status line to connect one. |
| "Your server runs an older Memos" | Tap the status line and choose **Rebuild on Memos X…** (see above), or update your server again. Until then the app shows your server directly and keeps phone changes. |
| "Memos could not start on this phone" | The app shows your server directly in the meantime. Make sure you have free storage, then reopen the app. If it persists, send the full message, which you can copy from the status menu. |
| "N memo(s) could not be copied" | Tap the status line: the menu lists each memo and the server's reason. The rest of your memos keep syncing, and these are retried every sync. |
| A memo tagged `#conflict` | It was edited in two places. Compare it with the original, keep what you want, and delete the other. |

## Privacy

- The app talks only to your own server and, to download Memos, to the official Memos releases on GitHub.
- Memos on the phone listens only inside the phone (`127.0.0.1`), so other devices can't reach it.
- Sign-ins are stored encrypted with the phone's Android Keystore, and the app's data is excluded from Android backups.
