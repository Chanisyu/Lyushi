# User, deployment and development guide

[Project home](../README.en.md) · [Documentation index](README.md) · [中文使用指南](usage.md)

## Install and verify

Choose the package for your platform from the [latest stable release](https://github.com/Chanisyu/Lyushi/releases/latest). Open the official APK in your Android file manager, or extract the entire ZIP on Windows and keep the runtime files next to `lyushi.exe`. On Ubuntu, run `sudo apt install ./<filename>.deb` with the name of your downloaded file. The client interface is in Simplified Chinese and supports light, dark and system themes.

Compare the package hash with `SHA256SUMS.txt` from the same release. On Windows run `Get-FileHash -Algorithm SHA256 -LiteralPath 'filename'`. On Ubuntu run `sha256sum -- 'filename'`.

## Startup, system tray and timer notifications

- **Windows and Ubuntu.** Enable **登录桌面后打开柳时** (Open Lyushi at sign-in) in Settings and save. Close the main window to leave Lyushi and synchronization in the system tray. Reopen the app or choose **打开柳时** (Open Lyushi) in the tray. Choose **退出柳时** (Quit Lyushi) in the tray to exit. If a tray is unavailable, the window minimizes and offers the Quit button after restoring.
- **Android background sync.** Enable **开机后在后台同步** (Background sync after startup) in Settings. With a connected account, Android schedules sync after the first unlock and then at a 15-minute minimum interval when it permits background work. Xiaomi devices may require background autostart to be enabled in system settings.
- **Android timer notifications.** Allow notifications to see the activity name and elapsed time in the notification shade and on the lock screen. Long names end in `...`. The action finishes a normal task or ends a distraction and resumes the original task. Unlock the device to use the action. Dismissing the card leaves the timer running.

## Migrate from an Android preview

1. Finish the active task in the preview. Keep the app online in the foreground and confirm the latest entries in both the time ledger and water history in the web console. The two sync streams are independent.
2. If both streams are up to date on the same server and account, JSON exports are optional. Export the relevant JSON before uninstalling if your data is standalone, pending upload, or unverified. Keep the export somewhere the new app can access. A water JSON backup contains a bottle and history snapshot. Resolve pending water reviews or confirm that they have synchronized.
3. Uninstall the debug-signed preview, then install the release-signed APK. Uninstalling removes local application data and the device key stored on the phone.
4. Connect to the original server with a valid key for the same account. If the old key is unavailable, use the web console to add a device or rotate a key. Wait for both streams to sync and merge local backups into the intended account if needed.

## Tracking and distractions

Create a ledger, enter an activity, optionally select a tag, and start tracking. Stop the entry when finished. Closing the application does not end an active task. Ledger switching, account switching, details and file operations are unavailable while recording.

While tracking, select **修改** (Edit) next to the activity to change its name and existing tag, then select **保存** (Save). Tracking continues while the form is open. Focus edits apply to all focus intervals of the same task; distraction edits apply only to the current distraction. Record identity, ledger, timestamps and interval boundaries remain unchanged. Tag creation and deletion remain available only while idle.

If another device changes, stops or switches the task's phase, the editor retains its draft and disables stale saving. Android retains drafts across screen rotation, including the originally captured version. Cancelling or fully exiting discards unsaved input. See the [active-task editing specification](active-task-editing.md) in Chinese.

Select “分心一下” to record a temporary distraction. The original task continues until the form is confirmed; cancellation makes no change. A blank name defaults to “分心”, with no tag. “结束分心并继续” immediately restores the original task and tag. “结束全部” finishes the whole task after confirmation. Repeated distractions are supported, with one nesting level.

Effective duration includes focus intervals only: 20 minutes of focus, 5 minutes of distraction and another 15 minutes of focus yield 35 effective minutes. History retains one task summary with editable intervals. Focus metadata is shared; distraction metadata is independent. Timestamps may contain gaps but cannot overlap or run backwards. See [Distraction rules](distraction-and-resume.md).

Dates use Beijing Time (UTC+8); storage uses UTC milliseconds. Device clock changes can affect intervals and invalid backwards timestamps are rejected.

## Accounts and synchronization

1. Sign in to the web console and add a device under the intended account.
2. Enter the server address, such as `https://time.example.com/lyushi-api`, and the device key in the client settings.
3. Select “验证并连接账户”. The client verifies ownership before sending business data.
4. When connecting from standalone mode, explicitly choose whether to merge existing standalone data.
5. Use the saved-account selector to switch between isolated local databases. Switching requires an idle current account and works offline for previously saved accounts.

Changing a key within the same user preserves that user's local data. Different users or server identities use different databases, queues and credentials. Legacy single-user data is not uploaded automatically; export JSON in the old client and explicitly import it into the chosen account when needed.

Device keys use Windows DPAPI, Android Keystore or Linux Secret Service. Ubuntu requires `libsecret-tools` and an unlocked keyring. Appearance remains local.

Version 2.0.0 lets you start tracking immediately while the client downloads server changes. Pending actions upload automatically if there is no conflict. If there is a conflict, keep the actions and review them in the web console, or discard the unsent actions listed in the prompt. If synchronization fails, you can continue recording offline. The next connection checks pending actions before uploading them.

Select a primary tag or a subtag in the task picker. Open **管理标签** (Manage tags) while idle to change the order within a group. Long-press then drag on Android, or drag on the desktop. The order synchronizes across devices. Older tags remain primary tags.

## Web console

The console is served at `https://time.example.com/lyushi/`. Static HTML, CSS and JavaScript are embedded in the same Go executable; no additional frontend process or CDN is required.

| Operation | Administrator | Ordinary user |
| --- | --- | --- |
| Create, disable or delete ordinary accounts | All | No |
| Manage ledgers, tasks, tags and distraction intervals | Any selected user | Own account |
| Create, rotate and revoke device keys | Any selected user | Own devices |
| JSON import/export and CSV export | Per selected user | Own account |
| Resolve sync conflicts and view archives | Per selected user | Own account |
| View administrative audit logs | Yes | No |
| Change own password and display name | Yes | Yes |

A single administrator, `admin`, is initialized locally. Accounts are created by the administrator; public registration is unavailable. Usernames contain 3–32 letters, digits, dots, underscores or hyphens and are normalized to lowercase. Display names support Chinese.

Initial passwords must be changed at first login. Passwords require at least 12 characters and at most 256 bytes. Forgotten ordinary-user passwords are reset by the administrator; administrator passwords can be reset over SSH using the local command below.

Each account allows ten active devices. Device keys are displayed once, and rotation immediately invalidates the old key. Disabling an account preserves data while revoking devices and sessions; enabling it does not restore old keys. Permanent deletion requires username confirmation and removes the user's business databases, history and devices. Existing offline copies and backups are not remotely erased.

The web console manages completed entries and displays active tasks. Routine timer controls are in the native clients. The conflict review page can archive a competing active timer without changing its original snapshot. Import and export require no active tasks. The service rejects stale edits and retains concurrent versions for review.

Audit metadata is retained for 180 days without plaintext passwords or device keys. See [Account management guide](account-management.md), maintained in Chinese.

## Deployment

Use the Linux amd64 server package with systemd and Caddy. The Go process serves the web console and stores account data in SQLite. It listens on `127.0.0.1:8093` by default, with the public connection handled by HTTPS on the reverse proxy. The server operator and web administrator can read data in their respective scopes. The system does not provide end-to-end encryption.

### Compatibility

| Interface | 2.1.0 compatibility |
| --- | --- |
| Clients | Android 8.0 or later, Windows 11 x64 and Ubuntu 26.04 LTS amd64. Android 17 was used for release testing |
| Time ledger sync | Protocol 5. The server requires client 2.0.0. Version 1.0.0 uses protocol 4 |
| Water sync | Independent protocol 1. Clients connecting to the 2.0.0 server still need to pass the current account handshake |
| Time ledger backup | JSON format 4 on export, formats 1–4 on import. Native limit 32 MiB, web limit 8 MiB including the request wrapper |
| Water backup | Separate JSON import up to 32 MiB on native clients. Use the complete server ZIP for server recovery |

### Install the server

The service uses Go and SQLite, binds to `127.0.0.1:8093`, and is exposed through Caddy HTTPS. Docker and a separate database server are unnecessary. Business data is readable by the server; end-to-end encryption is not provided.

For a new deployment, extract the server ZIP and run the following commands from its root directory:

```bash
sudo useradd --system --home-dir /var/lib/lyushi --shell /usr/sbin/nologin lyushi
sudo install -d -m 0755 /opt/lyushi
sudo install -d -m 0700 -o lyushi -g lyushi /var/lib/lyushi
sudo install -m 0755 lyushi-server /opt/lyushi/lyushi-server
sudo -u lyushi /opt/lyushi/lyushi-server --db /var/lib/lyushi/sync.sqlite \
  --init-admin --password-file /var/lib/lyushi/admin-initial-password.txt
sudo install -m 0644 lyushi.service /etc/systemd/system/lyushi.service
sudo systemctl daemon-reload
sudo systemctl enable --now lyushi
curl --fail http://127.0.0.1:8093/health
```

The password file must not already exist and is created with mode 0600. Read it through a trusted terminal, change the password on first login, and remove the handoff file when appropriate. Never distribute credentials in source packages or issue reports.

Merge the included [Caddy example](../deploy/Caddyfile.example) into your site configuration and replace the example domain. With the default Caddy path, run `sudo caddy validate --config /etc/caddy/Caddyfile` and then `sudo systemctl reload caddy`. The browser uses `/lyushi/` and native clients use `/lyushi-api`. Local `/health` and public `/lyushi-api/health` should report `protocol=5`, `minimumClient=2.0.0` and `waterProtocol=1`.

Administrator password reset:

```bash
sudo -u lyushi /opt/lyushi/lyushi-server --db /var/lib/lyushi/sync.sqlite \
  --reset-admin-password --password-file /var/lib/lyushi/admin-reset-password.txt
```

## Upgrades and backups

When migrating from protocol 3, update the server and all clients together. `deploy/upgrade-multiuser.sh` performs a one-time **blank initialization** from protocol 3: it creates a rollback backup, clears legacy business data and devices, creates an empty administrator and configures the console. Export legacy JSON first if it must be retained, then explicitly import it into the intended new account. The script refuses to reset an initialized protocol 4 service.

For older protocol 1 or 2 deployments, export JSON in the old client and verify imports in the intended accounts on a new deployment. The existing migration script targets protocol 3.

For an existing protocol 4 deployment using the default paths, extract the server ZIP and run `sudo bash ./upgrade-server.sh "$PWD"` from the directory containing `lyushi-server`. Upgrade every client that uses sync to 2.0.0. Accounts, device keys and server addresses are retained. Allow downtime for the backup and replacement. The script verifies account ownership, devices and history after restart. Review the fixed paths before upgrading a custom deployment. Check the console, client sync and health endpoint after the upgrade.

User JSON backups use format 4 and accept formats 1 through 3 on import. Merge imports preserve conflicting content while leaving archived timers and deletions in history. Native import limits are 32 MiB and the web limit is 8 MiB. CSV contains one row per interval, including a shared task ID, interval index, type and subtag. Filter by “专注” for effective time.

Complete server backup:

```bash
sudo install -d -m 0700 -o lyushi -g lyushi /var/lib/lyushi/backups
sudo -u lyushi /opt/lyushi/lyushi-server --db /var/lib/lyushi/sync.sqlite \
  --backup /var/lib/lyushi/backups/server-backup.zip
```

The destination must not exist. This archive contains the catalog and every user database. Keep an external copy. `scripts/restore-server.py` validates and restores an archive to a new directory, rotates server identities, and invalidates old sessions and devices. Re-login, password changes and new device keys are required after recovery. See [Recovery instructions](account-management.md#完整服务器备份与恢复).

## Building from source

### Build requirements

| Component | Requirements or verified versions |
| --- | --- |
| Desktop | C++17, CMake 3.22+, Qt 6 Widgets / Sql / Network, and a compatible C++ compiler |
| Qt | 6.10.1 verified on Windows; 6.10.2 verified on Ubuntu |
| Android | JDK 17, Android SDK API 37, Gradle 9.6.0, Android Gradle Plugin 9.4.0 |
| Go service | Go 1.26+; Go 1.27.3 verified; dependencies pinned in `go.mod` and `go.sum` |

### Windows desktop

Install Qt 6, Ninja, CMake, and a compatible MinGW toolchain. Run in PowerShell, replacing the example paths with actual installation paths:

```powershell
./scripts/package-windows.ps1 -QtDirectory 'C:/Qt/6.10.1/mingw_64' -ToolchainDirectory 'C:/Qt/Tools/mingw1310_64'
```

The script uses MinGW's `objdump.exe` to inspect DLL dependencies recursively and `windeployqt.exe` to collect runtime libraries. Qt and the compiler must be compatible distributions. Paths can also be supplied through `LYUSHI_QT_DIR` and `LYUSHI_TOOLCHAIN_DIR`. This packaging script targets MinGW; MSVC builds require the matching Qt distribution and deployment tools.

### Ubuntu desktop

```bash
sudo apt update
sudo apt install build-essential cmake ninja-build qt6-base-dev \
  qt6-base-dev-tools libqt6sql6-sqlite qt6-qpa-plugins libsecret-tools
cmake -S apps/desktop -B build/desktop-linux -G Ninja -DCMAKE_BUILD_TYPE=Release
cmake --build build/desktop-linux --parallel 2
./build/desktop-linux/lyushi
```

To produce a DEB package, run `bash scripts/package-linux.sh` on Ubuntu. It builds and packages the application without installing or replacing system programs.

### Android

Install the JDK, Gradle, and Android SDK versions listed above, set `ANDROID_HOME`, and run from the project root:

```bash
gradle -p apps/android :app:assembleDebug --console=plain
```

The output is `apps/android/app/build/outputs/apk/debug/app-debug.apk`. Install the matching Gradle version or configure it through Android Studio. Use `:app:assembleRelease` for the release build and sign the APK with a private release key. Store signing keys and passwords outside the repository.

### Cross-compile the server

Build a Linux amd64 executable on Linux:

```bash
mkdir -p build
cd server
CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go build -trimpath -o ../build/lyushi-server-linux-amd64 .
```

On Windows, run `./scripts/package-server.ps1 -GoExecutable <path-to-go.exe> -Version 1.0.0` to cross-compile and package the Linux amd64 server. The ZIP includes deployment configuration, the upgrade script and licenses for the linked Go dependencies.

## Water tracking

Open **饮水记录** (Water tracking) from the main window during or between tasks. Set the bottle capacity, select refill, drink or pour, drag the blue waterline, and confirm. The preview shows the volume change and projected remaining volume. Drinking and manual additions count toward the daily total in Beijing time.

The native clients support calibration, undo, daily history, corrections, voids, JSON merge and CSV export. A stale offline water level enters review and may be recorded as historical intake after confirmation. The web console provides daily history and authorized account-level corrections. Version 0.8.0 introduces an independent water endpoint enabled by the corresponding server update. Time tracking continues to use protocol 4. See the [water tracking guide](water-tracking.md) in Chinese.

## Running tests

The project includes server unit tests, desktop storage and recovery self-tests, local synchronization tests with two clients, and Android storage-protocol checks. Run tests with isolated databases and dedicated test devices.

The [Checks workflow](../.github/workflows/checks.yml) covers Go module verification, vet and tests, web JavaScript syntax, and the Ubuntu 26.04 desktop build and self-tests. Windows and Android package testing, actual server installs and upgrade checks belong to release validation.

Use `scripts/test-active-editor-android.ps1 -Serial <device-serial> -AndroidSdk <SDK-path>` with a debug APK to verify the editor, actual screen rotation and process restart. The test uses separate preferences and databases without reading regular account credentials.

Server unit tests:

```bash
cd server
go mod verify
go vet ./...
go test ./...
```

Isolated desktop self-test on Linux:

```bash
QT_QPA_PLATFORM=offscreen ./build/desktop-linux/lyushi --self-test "$(mktemp -d)"
QT_QPA_PLATFORM=offscreen ./build/desktop-linux/lyushi --ui-lock-test "$(mktemp -d)"
QT_QPA_PLATFORM=offscreen ./build/desktop-linux/lyushi --active-editor-test "$(mktemp -d)"
QT_QPA_PLATFORM=offscreen ./build/desktop-linux/lyushi --water-self-test "$(mktemp -d)"
```

For local Windows integration testing, first build `build/desktop-windows/lyushi.exe` and `build/lyushi-server.exe`, then run:

```powershell
./scripts/test-sync-windows.ps1 -QtDirectory 'C:/Qt/6.10.1/mingw_64' -ToolchainDirectory 'C:/Qt/Tools/mingw1310_64'
```

The script uses a random loopback port, an isolated database, and a temporary test key. It does not access the production server. Android checks use the debug APK and can be run with `scripts/check-android.ps1 -Serial <adb-device-id> -AndroidSdk <sdk-path>` on an authorized test device.

## Troubleshooting

**Does tracking continue after closing the application?**

The unfinished state is retained. Elapsed time is calculated from the saved start timestamp; a background process does not need to run every second.

**Why are ledger switching and details unavailable?**

Finish active entries first. Concurrent offline activity can produce multiple unfinished versions that require individual review.

**The application reports an invalid or revoked device key (`设备密钥无效或已撤销`).**

Check the server address, confirm that the complete key was entered rather than the device ID, and verify that the device has not been revoked.

**The application reports that data is saved locally and awaiting reconnection (`本机已保存，等待重连`).**

Entries remain on the device. Check connectivity, DNS, HTTPS certificates, and server status, then synchronize again. Clients do not ignore certificate errors to establish a connection.

**Ubuntu cannot save the key.**

Check that `secret-tool` is available and the desktop Secret Service is running with an unlocked keyring. The application does not fall back to plaintext storage.

**Importing JSON creates retained versions (`保留的不同版本`).**

The backup and local data contain differing versions, so both are preserved. Viewing conflicts neither overwrites an entry nor starts a historical timer.

**Can data be recovered after uninstalling?**

Recovery requires a saved JSON backup or an available synchronization service. Android uninstallations may remove local application data. Synchronization does not replace an independent backup.
