# 开发与验证

[项目首页](../README.md) · [文档导航](README.md) · [贡献指南](../CONTRIBUTING.md)

## 设计与数据流

原生客户端提交修改时，先在同一事务保存本机状态和待同步操作。联机后用设备密钥核对账户与服务器身份，再分别提交账本和饮水变更。服务器按账户处理，同一个数据库中的两类协议使用各自的游标。客户端收到完整确认后，将变更、游标及队列清理一起提交。失败时保留本机记录与待发操作。

```mermaid
flowchart LR
    UI[Android、Windows、Ubuntu] --> L[本机 SQLite 与待发队列]
    L <-->|HTTPS 设备密钥| S[Go 同步服务]
    W[网页后台] <-->|HTTPS 会话| S
    S --> C[账户目录 SQLite]
    S --> D[每账户独立业务库]
```

应用运行中的计时从已保存时间戳计算。账本同时修改时保留并发版本，饮水状态基于水壶版本，过期操作进入待核对。网页管理变更进入相应账户的业务存储。具体消息、限额和事务约定见[同步协议](sync-protocol.md)。

## 模块职责

| 模块 | 功能与代码位置 |
| --- | --- |
| 客户端界面与计时 | 原生 Android 与 Qt 桌面页面，记录状态、分心及明细 |
| 账户与本地数据 | `Profiles.kt`、`profiles.cpp`，验证密钥归属、选择独立数据库及系统密钥存储 |
| 本地存储与同步 | `Store`、`SyncStore`、`SyncClient`，事务、待同步队列、身份绑定、分页及冲突 |
| 账户目录 | `server/accounts.go`，用户、设备、密码、状态及每用户 SQLite 归属 |
| 网页认证 | `server/accounts_http.go`，会话、同源与 CSRF 校验、登录限制、权限检查 |
| 饮水记录 | 三端水壶控件、离线存储与独立同步，`server/water.go` 提供按账户事务与网页历史接口 |
| 业务管理与备份 | `console_data.go`、`console_backup.go`、`catalog_backup.go`，网页操作、用户导入导出及完整备份 |
| 同步版本与分段 | `server/main.go`、`focus.go`，不可变版本、增量同步及时间线校验 |
| 网页资源 | `server/web/`，简体中文轻量界面、分页、表单及响应式布局 |

`scripts/` 提供构建、隔离测试与恢复入口，`deploy/` 保存 systemd、Caddy 和升级示例，本机产物归入 `build/` 或 `dist/`。中文源码注释使用 UTF-8，第三方依赖保留原许可证。

## 从源码构建

### 构建环境

| 组件 | 要求或已验证版本 |
| --- | --- |
| 桌面 | C++17、CMake 3.22+、Qt 6 Widgets / Sql / Network、匹配的 C++ 编译器 |
| Qt | Windows 已验证 6.10.1，Ubuntu 已验证 6.10.2 |
| Android | JDK 17、Android SDK API 37、Gradle 9.6.0、Android Gradle Plugin 9.4.0 |
| Go 服务 | `server/go.mod` 声明 Go 1.26.0，1.0.0 发行构建使用 Go 1.27.3。模块版本及校验值见 `go.mod` 和 `go.sum` |

### Windows 桌面端

安装 Qt 6、Ninja、CMake 及匹配的 MinGW 工具链。在 PowerShell 中执行，示例路径须替换为实际安装位置：

```powershell
./scripts/package-windows.ps1 -QtDirectory 'C:/Qt/6.10.1/mingw_64' -ToolchainDirectory 'C:/Qt/Tools/mingw1310_64'
```

脚本依赖 MinGW 的 `objdump.exe` 递归检查 DLL，并使用 `windeployqt.exe` 收集运行库。Qt 与编译器必须使用兼容的发行版本。也可通过 `LYUSHI_QT_DIR`、`LYUSHI_TOOLCHAIN_DIR` 环境变量指定目录。此脚本针对 MinGW 发行版；使用 MSVC 时应自行采用相应 Qt 包的构建与部署工具。

### Ubuntu 桌面端

```bash
sudo apt update
sudo apt install build-essential cmake ninja-build qt6-base-dev \
  qt6-base-dev-tools libqt6sql6-sqlite qt6-qpa-plugins libsecret-tools
cmake -S apps/desktop -B build/desktop-linux -G Ninja -DCMAKE_BUILD_TYPE=Release
cmake --build build/desktop-linux --parallel 2
./build/desktop-linux/lyushi
```

生成 DEB 包时，在 Ubuntu 上运行 `bash scripts/package-linux.sh`。该脚本只整理文件和生成安装包，不安装或替换系统中的程序。

### Android

安装上表中的 JDK、Gradle 与 Android SDK，设置 `ANDROID_HOME` 后，从项目根目录执行：

```bash
gradle -p apps/android :app:assembleDebug --console=plain
```

输出为 `apps/android/app/build/outputs/apk/debug/app-debug.apk`。仓库当前未附 Gradle Wrapper，可安装匹配版本 Gradle，或通过 Android Studio 配置。发布构建使用 `:app:assembleRelease`，使用私有签名密钥签署 APK。签名密钥和密码应保存在仓库外。

### 服务端交叉构建

在 Linux 上构建 amd64 服务器：

```bash
mkdir -p build
cd server
CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go build -trimpath -o ../build/lyushi-server-linux-amd64 .
```

在 Windows 上执行 `./scripts/package-server.ps1 -GoExecutable <go.exe路径> -Version 1.0.0` 可交叉构建 Linux amd64 服务端。生成的 ZIP 同时包含部署配置、升级脚本及 Go 依赖许可证。

## 运行测试

项目提供服务端单元测试、桌面存储与恢复自检、本地双客户端同步测试及 Android 存储协议检查。测试应使用独立数据库和测试设备。

仓库的 [Checks 工作流](../.github/workflows/checks.yml)面向 PR 和 `master` 上的更新。Go 作业核对依赖摘要、运行 `go vet` 和测试，并用 Node 检查网页 JavaScript 语法。桌面作业在 Ubuntu 26.04 构建 Qt 客户端并执行四项隔离自检。Windows、Android、网页交互、实际安装包和服务器升级由[发布清单](maintainer.md#发行清单)验证。

服务器单元测试：

```bash
cd server
go mod verify
go vet ./...
go test ./...
```

桌面隔离自检示例（Linux）：

```bash
QT_QPA_PLATFORM=offscreen ./build/desktop-linux/lyushi --self-test "$(mktemp -d)"
QT_QPA_PLATFORM=offscreen ./build/desktop-linux/lyushi --ui-lock-test "$(mktemp -d)"
QT_QPA_PLATFORM=offscreen ./build/desktop-linux/lyushi --active-editor-test "$(mktemp -d)"
QT_QPA_PLATFORM=offscreen ./build/desktop-linux/lyushi --water-self-test "$(mktemp -d)"
```

Windows 本机双客户端联测使用打包脚本生成的 `build/desktop-windows/lyushi.exe`。在 Windows 从根目录运行 `go -C server build -o ../build/lyushi-server.exe .` 生成测试用服务端，再运行：

```powershell
./scripts/test-sync-windows.ps1 -QtDirectory 'C:/Qt/6.10.1/mingw_64' -ToolchainDirectory 'C:/Qt/Tools/mingw1310_64'
```

该脚本使用随机回环端口、独立测试数据库和临时测试密钥，不访问线上服务器。Android 检查使用调试 APK，可通过 `scripts/check-android.ps1 -Serial <adb设备编号> -AndroidSdk <SDK路径>` 执行；仅在已授权的测试设备上运行。

Android 编辑表单与旋转恢复使用 `scripts/test-active-editor-android.ps1 -Serial <adb设备编号> -AndroidSdk <SDK路径>` 验证，使用单独偏好及数据库，不读取日常账户密钥。
