**Language / Язык:** [English](README.md) | [Русский](README_ru.md)

---

# irbit

<img src="docs/screenshots/irbit.png" width="96" alt="irbit app icon">

**irbit** is a minimalist launcher for Android 9 and later. Its home screen can show a clock, weather, calendar events, a Markdown note with interactive tasks, and up to 24 pinned apps.

<img src="docs/screenshots/home.png" width="240" alt="irbit home screen with weather and a note"> <img src="docs/screenshots/settings.png" width="240" alt="irbit settings categories">

[User guide](docs/en/guide.md) · [Settings](docs/en/menu.md)

**Privacy.** irbit sends no usage statistics or crash reports. Internet access is used only for weather and city search. [Privacy details](docs/en/privacy.md)

## Installation and controls

Install a signed APK from [GitHub Releases](https://github.com/aroum/irbit/releases). On first launch, irbit offers to become the default Home app. You can also open that prompt from Home screen settings.

- Swipe up to open the searchable app drawer and its groups. Long-press an app to pin, hide, rename, move it to a group, or open Android's uninstall prompt.
- Swipe right to open the note editor. Changes are saved automatically.
- Long-press an empty area on Home to open Settings. Gestures can be reassigned. Opening the notification shade requires enabling the accessibility service.
- Weather settings accept a city name or coordinates (latitude first), for example `55.7558, 37.6173`. You can also choose a provider and refresh interval. Calendar events require read permission and a calendar selection.
- Import a Nerd Font as TTF or OTF and select it in Appearance. Paste glyphs from that font into app names or notes to use them as text icons.
- Appearance supports [JSON themes](docs/en/themes.md), automatic light and dark themes, and TTF/OTF fonts. [Backups](docs/en/backup.md) include your settings, note, themes, and fonts.

## Builds and licenses

Clone with `git clone --recurse-submodules https://github.com/aroum/irbit.git`. In an existing checkout, run `git submodule update --init --recursive` before building.

Build Release runs on every branch push and uploads a release-signed `irbit.apk` in the `irbit` artifact. Release tags trigger tests and publish the same signed build. See [verification and signing](docs/en/verification.md).

The original irbit code is licensed under [MIT](LICENSE). Third-party notices are in [NOTICE](NOTICE) and the `third-party-licenses.zip` archive published with the APK. See [weather attribution and service terms](docs/en/weather-sources.md).
