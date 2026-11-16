# Deck for Android

A small companion to Deck on the Mac. One screen, three things:

- **Quick add.** Type "meeting with prof tomorrow at 3 for an hour" and it goes into your Outlook calendar with a reminder 15 minutes before.
- **Today.** What's on today and tomorrow.
- **Deadlines.** Your Moodle deadlines, with alerts a day and 2 hours before.

Nothing goes anywhere except your own calendar and your own Moodle link. There are no accounts, analytics or third-party libraries.

## One Outlook setting

In the Outlook app, go to Settings → your account → **Sync calendars**. That lets Deck add to your Outlook calendar, and Outlook syncs it to the web and to your Mac.

Moodle deadlines go into a separate "Moodle" calendar kept only on the phone, so your Outlook calendar stays clean.

## Build and install

Needs JDK 17 and the Android SDK.

```
cd android
./gradlew test
./gradlew installDebug   # with the phone plugged in and USB debugging on
```

Requires Android 14 or later.
