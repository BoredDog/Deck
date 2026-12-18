# Deck for Android

A small companion to Deck on the Mac. Four tabs, Today, Mac, Sound and Scan, in an iOS-style layout that follows the system light or dark setting:

- **Quick add.** Type "meeting with prof tomorrow at 3 for an hour" and it goes into your Outlook calendar with a reminder 15 minutes before.
- **Today.** What's on today and tomorrow.
- **Deadlines.** Your Moodle deadlines, with alerts a day and 2 hours before.
- **Your Mac.** Link it once and the phone shows your Mac's focus timer, tasks, deadlines and Inbox note, and sends back what you change. See [docs/sync.md](../docs/sync.md).

- **Sound.** An equalizer and volume boost for music apps, with presets and a profile per headphone. It replaces the separate Tuner app.
- **Scan.** Scan documents to PDF with Google Play services' scanner (edges, crop, cleanup), and read their text on the phone. Copy the text, share or save the PDF, send it to your Mac or back it up to your home server (`Scans/<date>/`). Deck keeps the last 50.

Nothing goes anywhere except your own calendar, your own Moodle link and your own Mac (through a mailbox on your home server, encrypted on the device so the server can't read it). There are no accounts or analytics. Scan uses Google Play services' document scanner and text recognition, which run on the phone; your scans stay on it. Deck's build leaves out the part of Google's libraries that uploads anonymous usage stats (`transport-backend-cct`); Play services itself may still send its own.

## Link your Mac

On the Mac, open Deck → Settings → Phone, set up the mailbox once (paste the server link from your home server's setup), then click **Link a phone** and scan the code with the phone's camera (or paste the link into Deck). While linked, the Mac fetches Moodle, so the phone's own Moodle connect is hidden. While linked, a silent "Connected to your Mac" notification keeps the connection open.

## One Outlook setting

In the Outlook app, go to Settings → your account → **Sync calendars**. That lets Deck add to your Outlook calendar, and Outlook syncs it to the web and to your Mac.

Deadlines go into a separate "Deck deadlines" calendar kept only on the phone, so your Outlook calendar stays clean.

## Sound

Turn it on at the top of the Sound tab. Below it are the 10-band EQ (drag a dot; double-tap to reset a band), presets (including My FineTune and Beats Studio Buds, plus your own), preamp and boost. Each output device keeps its own EQ and boost. Add **Deck EQ** to Quick Settings to turn it on and off from anywhere.

**Which apps work.** Android only lets an equalizer reach apps that announce their audio: Spotify, YouTube Music, Poweramp and most music players. YouTube, Chrome, games, most video apps, TikTok/Instagram and calls usually don't, and can't be processed without root. If music was already playing when the equalizer started, pause and play again. **Apps** shows what's attached.

**After a restart, open Deck once.** Android 15 doesn't let the equalizer start by itself after a reboot.

**OxygenOS.** It stops background apps aggressively. In Sound → Keep running:

1. Allow notifications (optional; they add Pause and Quit).
2. Allow background use (the battery dialog).
3. App info → Battery usage → turn on **Allow background activity**, and choose Unrestricted if offered.
4. Lock Deck in Recents: open Recents, tap the ⋮ menu on Deck's card (or long-press it) → **Lock**.

If nothing is ever processed, Sound → Diagnostics → **Run self-test** checks that this phone delivers the audio announcements. If it fails, try **Global output mix** there.

## Build and install

Needs JDK 17 and the Android SDK.

```
cd android
./gradlew test
./gradlew installDebug   # with the phone plugged in and USB debugging on
```

Requires Android 14 or later.
