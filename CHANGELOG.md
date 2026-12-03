# Changelog

## 1.0.0-beta.1

First public release.

- Runs the official Memos program privately on your phone, at your server's version, and shows the normal Memos interface, online or offline.
- Two-way sync with your Memos server: memos, pins, archived memos, visibility, images and files. Conflicting text is never overwritten; the phone's version is kept as a memo tagged `#conflict`.
- Spaces (Memos 0.31+): your Spaces, their members and everyone's memos in them, from the server to the phone.
- Follows your server's Memos version without app updates: newer versions are downloaded, checked and rehearsed on a copy before switching, and an older server version can be matched by rebuilding the phone's copy.
- Use it on your phone only, with no server, and connect a server later: keep your phone memos (uploaded to the server) or start fresh from the server (phone memos deleted, after a double confirmation).
- Sign in with username and password, or with an access token (for single sign-on).
- Plain-language error messages, an About screen, and a hint when Android's battery optimisation may delay background sync.
