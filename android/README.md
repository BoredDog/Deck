# Deck for Android

A small companion to Deck on the Mac. One screen:

- **Quick add.** Type "meeting with prof tomorrow at 3 for an hour" and it goes into your Outlook calendar with a reminder 15 minutes before.
- **Today.** What's on today and tomorrow.
- **Deadlines.** Your Moodle deadlines, with alerts a day and 2 hours before.
- **Your Mac.** Link it once and the phone shows your Mac's focus timer, tasks, deadlines and Inbox note, and sends back what you change. See [docs/sync.md](../docs/sync.md).

Nothing goes anywhere except your own calendar, your own Moodle link and your own Mac (directly, over Tailscale). There are no accounts, analytics or third-party libraries.

## Link your Mac

Both need Tailscale on. On the Mac, open Deck → Settings → Phone → **Link a phone** and scan the code with the phone's camera (or paste the link into Deck). While linked, the Mac fetches Moodle, so the phone's own Moodle connect is hidden.

## One Outlook setting

In the Outlook app, go to Settings → your account → **Sync calendars**. That lets Deck add to your Outlook calendar, and Outlook syncs it to the web and to your Mac.

Deadlines go into a separate "Deck deadlines" calendar kept only on the phone, so your Outlook calendar stays clean.

## Build and install

Needs JDK 17 and the Android SDK.

```
cd android
./gradlew test
./gradlew installDebug   # with the phone plugged in and USB debugging on
```

Requires Android 14 or later.
