# Security

Please report security problems **privately** through GitHub: open the repository's **Security** tab and choose **Report a vulnerability**. Don't open a public issue for them.

Useful details: what an attacker could do, how to reproduce it, and the Go Memos and Memos versions involved.

What Go Memos protects:
- Your server's access token and the phone server's sign-ins are stored encrypted with the Android Keystore and excluded from Android backups.
- Plain http is only used for home-network, Tailscale and on-phone addresses, so tokens never cross the internet unencrypted.
- Downloaded Memos builds are verified against the checksums published with each official Memos release.
- The phone's Memos server listens only inside the phone, with sign-ups disabled and random passwords.

Known and accepted: other apps on the same phone can reach the phone's Memos server and read what Memos shows anonymous visitors (memos marked Public).
