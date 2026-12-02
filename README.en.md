# Lyushi · 柳时

<img src="assets/branding/res/drawable-nodpi/lyushi_icon.png" width="88" height="88" alt="Lyushi's pink-and-white Ly app icon">

[简体中文](README.md) · [Download the stable release](https://github.com/Chanisyu/Lyushi/releases/latest) · [Documentation](docs/README.md#english) · [Changelog](CHANGELOG.md)

Lyushi is a personal time tracker inspired by Alexander Lyubishchev's time-logging method. Use separate ledgers to see where your time goes, record interruptions, and resume the original task. The Android, Windows and Ubuntu clients work offline on their own and can synchronize time ledgers and water tracking through a server you host.

## Download and install

The current stable release is **2.1.0**. Choose the package for your device under **Assets** on the release page.

| Platform | Package | Installation |
| --- | --- | --- |
| Android 8.0 or later | [Android APK](https://github.com/Chanisyu/Lyushi/releases/download/v2.1.0/lyushi-android-2.1.0.apk) | Open the APK to install it |
| Windows 11 x64 | [Windows ZIP](https://github.com/Chanisyu/Lyushi/releases/download/v2.1.0/lyushi-windows-2.1.0-x64.zip) | Extract the entire ZIP and run `Lyushi-2.1.0/lyushi.exe` |
| Ubuntu 26.04 LTS amd64 | [Ubuntu DEB](https://github.com/Chanisyu/Lyushi/releases/download/v2.1.0/lyushi_2.1.0_amd64.deb) | Run `sudo apt install ./lyushi_2.1.0_amd64.deb` |
| Linux amd64 server | [Server ZIP](https://github.com/Chanisyu/Lyushi/releases/download/v2.1.0/lyushi-server-2.1.0-linux-amd64.zip) | Follow the [deployment guide](docs/guide.en.md#deployment) to enable device sync |

Android 8.0 is the installation minimum. The 2.1.0 release was tested on Android 17. Verify downloads with [SHA256SUMS.txt](https://github.com/Chanisyu/Lyushi/releases/download/v2.1.0/SHA256SUMS.txt). Follow the [migration steps](docs/guide.en.md#migrate-from-an-android-preview) before replacing a debug-signed Android preview.

For sync, upgrade the server and all clients together when moving from 1.0.0. Existing server data, accounts and device keys are retained. [Upgrade guide](docs/guide.en.md#upgrades-and-backups)

## Start tracking

1. Create or select a ledger, enter an activity, and optionally select a primary tag or a subtag.
2. Select **开始记录** (Start recording). If you close and reopen the app, elapsed time is calculated from the saved start time.
3. Select **分心一下** (Record an interruption) when interrupted. When it ends, return to the original task. Only focus intervals count toward its effective time.
4. Select **结束记录** (Stop recording), then open the ledger to review, add or correct entries. Dates and times are displayed in Beijing time (UTC+8).

The Simplified Chinese interface also includes [water tracking](docs/guide.en.md#water-tracking), with bottle capacity, water-level changes and daily totals. Time ledgers and water tracking have separate JSON merge and recovery tools and CSV exports.

The desktop clients support sign-in startup and a system tray. Android shows timer notifications in the notification shade and on the lock screen, and supports scheduled background sync. [Setup and usage](docs/guide.en.md#startup-system-tray-and-timer-notifications)

## Self-hosted sync

The clients work standalone. To enable sync, deploy the Go and SQLite service, create an account and device in the web console, then enter the server address and device key in the client. Accounts have separate data stores. The administrator and server operators can read records stored on the server. [Set up the server](docs/guide.en.md#deployment) · [Sync and backup compatibility](docs/guide.en.md#compatibility)

## Documentation and contributions

- **Users** — [Tracking, migration and troubleshooting](docs/guide.en.md).
- **Server operators** — [Deployment, upgrades and backups](docs/guide.en.md#deployment).
- **Contributors** — [Build and test](docs/guide.en.md#building-from-source) · [Contribution guidelines](CONTRIBUTING.md#english).
- **Maintainers** — [Release runbook](docs/maintainer.md) and [2.1.0 release notes](docs/releases/2.1.0.md) in Chinese.

File regular bug reports in [GitHub Issues](https://github.com/Chanisyu/Lyushi/issues). For security reports, follow the [security policy](SECURITY.md#english). Lyushi uses [Apache License 2.0](LICENSE). [Third-party components](THIRD_PARTY_NOTICES.md) retain their own licenses.
