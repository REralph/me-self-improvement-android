# ME (Self-Improvement) – Android

![Kotlin](https://img.shields.io/badge/Kotlin-2.4-7F52FF?logo=kotlin&logoColor=white)
![Jetpack Compose](https://img.shields.io/badge/Jetpack%20Compose-Material%203-4285F4?logo=jetpackcompose&logoColor=white)
![Android](https://img.shields.io/badge/Android-7.0%2B-3DDC84?logo=android&logoColor=white)
![Tests](https://img.shields.io/badge/tests-886%20passing-brightgreen)
![License: MIT](https://img.shields.io/badge/License-MIT-green.svg)

**ME** is a self-improvement app I designed and built. It puts a habit tracker, a skin-care scheduler, a vitamin
scheduler, a to-do list, a gym log and a dream recorder on one calendar, and turns each day into a score.

This is the **Android** app. It works on its own, or together with [ME for Windows](https://github.com/REralph/me-self-improvement-desktop)
over home Wi-Fi. There is also an [iPhone version](https://github.com/REralph/me-self-improvement-ios).

<table>
  <tr>
    <th width="25%">Calendar and to-do list</th>
    <th width="25%">Habits and skin care</th>
    <th width="25%">Vitamin scheduler</th>
    <th width="25%">Vitality score</th>
  </tr>
  <tr>
    <td width="25%"><img src="docs/screenshots/calendar.png" width="180" alt="The month with each day's habits, points and work shifts, and the to-do list"></td>
    <td width="25%"><img src="docs/screenshots/skin-care.png" width="180" alt="Today's habits with their points, and the skin-care plan for the coming evenings"></td>
    <td width="25%"><img src="docs/screenshots/vitamins.png" width="180" alt="What to take in the morning, at midday and in the evening, ticked off with a tap"></td>
    <td width="25%"><img src="docs/screenshots/vitality.png" width="180" alt="How long since each habit, and today's points so far"></td>
  </tr>
</table>

<table>
  <tr>
    <th width="25%">Gym log</th>
    <th width="25%">Dream recorder</th>
    <th width="25%">The year</th>
    <th width="25%">Life in months</th>
  </tr>
  <tr>
    <td width="25%"><img src="docs/screenshots/gym.png" width="180" alt="A workout with its sets, weights and rest timer"></td>
    <td width="25%"><img src="docs/screenshots/dreams.png" width="180" alt="A list of recorded dreams"></td>
    <td width="25%"><img src="docs/screenshots/year.png" width="180" alt="Every day of the year in its habits' colours"></td>
    <td width="25%"><img src="docs/screenshots/life.png" width="180" alt="A life as a grid of months"></td>
  </tr>
</table>

*The pictures are taken by an automatic test on an emulator, with invented sample data.*

## What it does

- **Habit tracker.** Tick habits off on a month calendar, with streaks, how long since the last time, breaks and notes.
  A year table and "life in months" show the long view.
- **Skin-care scheduler.** Plans every evening: exfoliating nights, serum nights and rest nights. It never puts two
  exfoliating nights in a row, and it looks at the UV forecast and your work times before picking one.
- **Vitamin and supplement scheduler.** What to take in the morning, at midday and in the evening, with each day's
  total checked against NHS and EFSA upper limits. You can add your own.
- **To-do list and repeating tasks.** Events, chores that come round every few days or weeks, and "smart days" that
  move a chore to your next day off, with reminders.
- **Dream recorder.** Write a dream down before it fades, keep drafts and search old ones.
- **Gym log.** Your own programmes, every set and weight, a rest timer and a suggestion for the next weight.
- **Vitality score.** Each day is worth 100 points from vitamins, skin care, chores and habits, with bonus points on
  top for training, stretching and meditating. The card shows where points were lost and what to change.
- **Days-off countdown.** Work shifts come from [Fourth Better](https://github.com/REralph/fourth-better-work-schedule),
  my rota app, and the 👾 counts down to the next day off.
- **Ask ME.** A voice assistant inside the app for quick questions and ticks: what is left today, when the next day off
  is, "I took my vitamins".

## Try it (Android 7.0 or newer)

1. On the phone, download `ME-android-1.2.apk` from the [latest release](https://github.com/REralph/me-self-improvement-android/releases/latest).
2. Open it, and allow your browser or files app to install apps when Android asks.

It isn't a Play Store release, so Android or Play Protect may warn before installing. ME starts with no data, and what
you write stays on the phone.

## How it works

- **Phone and PC sync with a secure protocol of its own.** The phone runs a small HTTP server on the home network.
  Requests are signed with **HMAC-SHA256** (with a timestamp and a one-time number, so they can't be replayed), and
  answers are encrypted with **AES-256-GCM**. The keys come from a pairing key shared by one **QR code** scan. Changes
  made on the PC arrive as commands, which the phone checks before saving them.
- **Room** database with tested migrations, **WorkManager** for reminders and work in the background, and a
  **Jetpack Compose** interface with a neon "glass" look of its own.
- **The planners are plain, tested rules.** Skin care, supplements, streaks and points are ordinary Kotlin with no screen
  or network code in them, and the Windows and iPhone apps use the same files.
- **886 automated tests**, run on every push by GitHub Actions, which also starts the app on an emulator and takes
  the pictures above.

**Built with:** Kotlin 2.4, Jetpack Compose, Material 3, Room, WorkManager, coroutines and Flow, kotlinx.serialization,
javax.crypto, Android speech recognition.

## Build

Needs the Android SDK (Android Studio) and JDK 17.

```bash
gradlew assembleDebug              # build the APK (app/build/outputs/apk/debug)
gradlew testDebugUnitTest          # run the unit tests
gradlew connectedDebugAndroidTest  # start it on an emulator and photograph every page
```

This public copy uses the application ID `io.github.reralph.mimi`. ME was called Mimi until December 2026, so a few names
in the code still say so.

## Licence

[MIT](LICENSE) © 2026 Ralph Estrocio
