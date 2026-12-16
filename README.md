![Relay on desktop and Android](assets/relay-banner.jpg)

# Relay

A modern, private SMS & MMS app for Android — built with Kotlin, Jetpack Compose and Material 3.
No ads, no trackers, no analytics, no Google services. Internet is used only for GIF search and download (Klipy), link previews (can be turned off), and downloading a sticker pack you choose to add. Major Relay announcements are built into the app itself (the "Relay Official" conversation) — nothing is downloaded and nothing about you is sent. Desktop linking runs over your local network only — no cloud, no account. The SMS Tech engine is Apache-2.0; Relay's own code and brand are reserved — see License & Copyright.

> **Fork note:** Relay is based on [SMS Tech](https://github.com/gitubpatrice/SMS-TECH) by Patrice Haltaya (Files Tech). It keeps the SMS Tech engine; Relay's UI and new features are © 2026 Relay Messaging.

Source: [github.com/relay-sms/relay-android](https://github.com/relay-sms/relay-android) ·
Releases: [GitHub Releases](https://github.com/relay-sms/relay-android/releases/latest)

## ✨ Features

- Default SMS / MMS app for Android 8.0 and later, with a one-time import
  of your existing messages.
- Single-Activity Compose UI, Material 3 with dynamic colors, AMOLED true-black and
  System / Light / Dark themes.
- **End-to-end encryption between Relay users**: texts, reactions, photos, videos, voice messages
  and files in 1:1 chats, and texts, reactions, photos, videos, voice messages and files in groups where
  every member uses Relay — automatic, with no central server and no account (vodozemac). Encrypted texts, captions, reactions, presence, typing indicators, read receipts, and names travel by SMS and need no Wi-Fi, mobile data, or internet. Photos, videos, GIFs and stickers travel by MMS; HD photos and videos require MMS/carrier data and do not fall back to data SMS. Avatar updates use MMS as the fast path with SMS fallback. Encrypted conversations carry a lock, and safety
  numbers let you verify a contact.
- **Link your desktop, tablet, or a second phone** over your local network: read and send from any
  linked device, with calls through the phone. The phone stays the messaging device; pairing is a
  QR scan and the device link is end-to-end encrypted.
- **Client mode**: a second phone can link to your main phone as a client instead of acting as its
  own messaging device.
- Encrypted Room database (SQLCipher), master key wrapped by the AndroidKeyStore.
- App lock: PIN with PBKDF2-HMAC-SHA512 and exponential backoff after failed attempts; optional
  biometric unlock with a mandatory fallback PIN.
- **Vault** for sensitive conversations: hidden from the main list and opened with its own PIN,
  passphrase or biometrics. It lives in the same SQLCipher-encrypted database, not in a separately
  keyed envelope — see [SECURITY.md](SECURITY.md) for the threat model and its limits.
- Optional **decoy PIN**: entering it opens the app in a session where the vault, emergency mode and
  Safety call are invisible and unreachable.
- **Notes**: private local-only threads for notes to yourself — text, photos, files and voice —
  synced to your linked devices, never sent as SMS.
- **Emergency mode**: hold a button for three seconds to text your chosen contacts, with your location
  if you allow it (precise, or approximate and marked as such), and call tiles for the emergency
  numbers of the country your phone is registered in. **Safety call** texts the same contacts if you
  do not open the app within a delay you set. These features help; they do not replace emergency
  services — see the [terms of use](TERMS.md).
- **Voice messages** recorded on the device and sent as audio MMS.
- Named groups and group MMS, contextual replies with quotes, inline reply from notifications.
- **Pinned messages**: pin a message in a thread and jump back to it from the banner.
- **Emoji reactions** on message bubbles, sent as tapbacks.
- **Presence, typing indicators and read receipts** between Relay users, each with its own toggle.
- **HD photos, videos and stickers** between Relay users: media too large for one MMS is split
  across several MMS and reassembled on the other phone (large photos compress to HD at
  1920 px, about 500 KB; photo/GIF limit about 7 MB, sticker about 3.5 MB, video about
  14 MB). HD video stays watchable instead of being squeezed down by ordinary carrier MMS.
  Requires MMS/carrier data.
- **Carrier-aware MMS sizing** (free): when Android reports the sending carrier's MMS size
  limit, Relay sizes everyday photos and stickers to use that room, within a conservative
  600 KiB cap, so media to people without Relay can stay crisper and medium sends may need
  fewer pieces. Relay never guesses a carrier limit: Android's built-in default, missing
  config, or an implausible value falls back to a conservative 280 KiB budget. The
  recipient's carrier can still resize MMS, so final quality is not guaranteed.
- **Sticker packs**: add packs from a link or a file, tap a sticker to send it.
- **Categories and Vault**: organize conversations into categories; move sensitive ones into the
  Vault. Scheduled messages send later automatically.
- **Group Leave and Invite**: leave an encrypted group (the remaining members keep the group name
  and their history) or a plain group (the thread is deleted and the group blocked; unblock to
  return), and invite a plain group to Relay with a message you can edit before sending.
- **Smart actions**: one-tap actions on what a message contains — OTP / login codes (copy), phone
  numbers (call), email addresses (send email), physical addresses (get directions in your maps app),
  dates and times (add to calendar), and tracking numbers (track the
  package — UPS, USPS, FedEx). In the bubble and in the notification; detection is on-device.
- Offline **scam detection** (shortened links, urgency wording, premium numbers, spoofed domains), on
  rules: it can be wrong both ways.
- Blocking synchronized with the Phone / Samsung Messages blocklist; optional blocking of unknown
  numbers.
- Full-text search (FTS4) across conversations and **inside a thread**, **PDF export** of a conversation, scheduled sending (WorkManager).
- Manual backup &amp; restore in `.smsbk` (AES-256-GCM + PBKDF2). Attachments are not part of the
  backup.
- **Invite friends**: share Relay from the conversation list or Settings.
- Five languages: English, French, German, Italian and Spanish — including every SMS the app sends
  on your behalf. Pick one per app on Android 13 and later, or follow the system.
- F-Droid friendly: no Google libraries, no proprietary blobs, reproducible build.

## 🔐 Privacy

We collect **nothing**. No analytics, no crash reporting, no remote logging.

**End-to-end encryption.** Messages between people who both use Relay are end-to-end encrypted with
[vodozemac](https://github.com/matrix-org/vodozemac), the open-source encryption library from Matrix,
independently audited by Least Authority in 2022. The encryption runs over SMS and MMS directly —
there is no central Relay messaging server and no account involved. Encrypted texts, captions, reactions, presence, typing indicators, read receipts, and names travel by SMS and need no Wi-Fi, mobile data, or internet. Photos, videos, GIFs and stickers travel by MMS; HD photos and videos require MMS/carrier data and do not fall back to data SMS. Avatar updates use MMS as the fast path with SMS fallback. Your encryption keys are
created on your phone and never leave it.

In a 1:1 conversation, texts, reactions, photos, videos, voice messages and files are all encrypted
once the session is established. In a group, texts, reactions, photos, videos, voice messages and files are
encrypted when every member uses Relay. A text caption typed on an encrypted photo or video is encrypted too: it rides inside the encrypted
media-key message, in 1:1 chats, encrypted groups, and chunked HD sends alike. A caption too long
to encrypt that way is refused rather than sent plain. (Captions sent by older Relay versions,
before this was added, were plain.) A lock marks encrypted conversations and messages. The first
message to a new contact may go out plain while the key exchange runs in the background; from then
on, everything encrypts automatically. Messages sent before the other person had Relay stay plain —
they can't be retroactively encrypted.

Verification is optional: each encrypted contact has a safety number you can compare in person or
over another channel, and mark them verified. Messaging works encrypted whether or not you verify.

Messages to people without Relay are sent as plain SMS/MMS over the carrier — that's a limit of SMS
itself, not something Relay can change. And if the other person stops using Relay, the conversation
goes back to plain, with a notice in the thread.

**Linked devices.** The link between your phone and your desktop, tablet, or second phone is
end-to-end encrypted too. Your encryption keys stay on your phone; linked devices receive decrypted
content over the encrypted link.

**On this device.** Messages are stored in an encrypted database (SQLCipher), with the master key
wrapped by the AndroidKeyStore.

Relay holds the `INTERNET` permission for these uses only:

- **GIF search and download** via Klipy — the words you type are sent to Klipy (`api.klipy.com`),
  thumbnails load from there, and the GIF you tap is downloaded from there.
- **Link previews** — when a message contains a link, Relay contacts that site once to fetch its
  title and image for a preview card. The site can see that a preview was requested. This can be
  turned off in Settings; links still open when you tap them.
- **Sticker packs you choose to add** — adding a pack from a link downloads it from that pack's
  host (for example `cdn.signal.org` for packs shared from there). Nothing is downloaded until
  you tap Add.
- **Linked devices on your local network** — the phone listens on your Wi-Fi network so your
  desktop, tablet, or second phone can connect. That traffic stays on your local network; there
  is no Relay cloud server and no account.
- **Relay Official** — major announcements (a major new feature, an important improvement or a
  significant announcement) are built into the app itself and appear as a local "Relay Official"
  conversation when you update: nothing is downloaded, no identifier is sent, and nothing is
  sent back. You can mute, categorise, block or delete it like any other conversation, and
  deleted announcements never reappear. Never routine fixes, never advertising.

Nothing else in the app uses the network: no analytics, no crash reporting, no update check
(the About screen's links simply open in your browser when you tap them). The app still works if
the permission is blocked — GIF search returns nothing, links show no preview, sticker packs
cannot download, and no device can link. MMS are carried by Android's own MMS service, which
talks to your carrier's MMSC.

See the [privacy policy](PRIVACY.md), the [terms of use](TERMS.md) and
[PERMISSIONS.md](PERMISSIONS.md). Security model: [SECURITY.md](SECURITY.md)
([français](SECURITY.fr.md)). The privacy policy and the terms exist in English, French, German,
Italian and Spanish; English and French are authoritative.

## 📦 Build

```bash
./gradlew assembleDebug          # → app/build/outputs/apk/debug/*.apk
./gradlew test detekt ktlintCheck lintDebug
```

Requires JDK 17. Min SDK 26 (Android 8.0), compile SDK 37, target SDK 35.

## License & Copyright

### Original Project

This project is a modified and extended derivative of **SMS Tech**, originally developed by Patrice
Haltaya (Files Tech). The original SMS Tech application, including its underlying source code and
original contributions, remains attributable to its respective copyright holder and is distributed
under the Apache License, Version 2.0. All applicable original copyright notices, attribution
requirements, and license obligations are retained — see [NOTICE](NOTICE) and [LICENSE](LICENSE).

### Relay Original Contributions

Since forking SMS Tech, this project has undergone substantial independent development, including a
redesigned user interface, revised user experience, end-to-end encryption, device linking, and new
features.

Copyright © 2026 Relay Messaging. All rights reserved for original contributions made to this
project, including, where independently authored:

- Original UI and UX implementations.
- Original visual design systems, layouts, and styling.
- Original graphics, icons, and artwork.
- Device linking and synchronization code.
- End-to-end encryption code.
- Independently developed features and functionality.
- Original documentation and other creative works.

Files carrying the Relay proprietary header are the exclusive property of Relay Messaging and are
not licensed under the Apache License 2.0 — see [LICENSE-RELAY](LICENSE-RELAY) for the terms.
Files modified from the original carry a modification notice: the original SMS Tech code in
them remains under the Apache License, Version 2.0, while Relay's modifications to those files
are proprietary to Relay Messaging — see [LICENSE-RELAY](LICENSE-RELAY) for the terms. The
underlying SMS Tech code and all other third-party components remain subject to their
respective licenses.

### Trademark

"Relay", the Relay logo, and all Relay brand assets are trademarks of Relay Messaging and are not
licensed under the Apache License 2.0 or any other open-source license. Forks and derivatives must
not use the Relay name, logo, or branding.

See [LICENSE](LICENSE). Third-party libraries and their licences:
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
© 2026 Relay Messaging. Based on SMS Tech by Patrice Haltaya.
