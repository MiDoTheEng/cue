# Cue

Shortcuts that run by themselves on Android. First one: **Google Wallet → NFC**.

- Open Wallet (e.g. double-tap the power button) → Cue switches NFC on.
- Payment notification arrives, or you leave Wallet, or the time limit passes → Cue switches NFC off.

No root, no Shizuku. Cue uses an Accessibility service to tap the tile in your Quick Settings panel
(covering the screen for a moment so you don't see it), and Notification access to notice the payment.

Each tile a shortcut uses must be in the Quick Settings panel.

Download: Releases → `latest` → `Cue.apk`.
