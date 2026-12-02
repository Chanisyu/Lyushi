# 柳时 · Lyushi

<img src="assets/branding/res/drawable-nodpi/lyushi_icon.png" width="88" height="88" alt="柳时的粉白 Ly 图标">

[English](README.en.md) · [下载正式版](https://github.com/Chanisyu/Lyushi/releases/latest) · [文档导航](docs/README.md) · [更新记录](CHANGELOG.md)

柳时是一款受柳比歇夫时间统计法启发的个人时间记录工具。用独立账本记录时间花在哪里，临时被打断时记录分心，结束后继续原任务。Android、Windows 和 Ubuntu 均可单机离线使用，也可连接自托管服务，在设备之间同步账本与饮水记录。

## 下载与安装

当前正式版为 **2.1.0**。从发布页的 **Assets** 下载与你的设备对应的文件。

| 平台 | 安装包 | 安装方式 |
| --- | --- | --- |
| Android 8.0 及以上 | [Android APK](https://github.com/Chanisyu/Lyushi/releases/download/v2.1.0/lyushi-android-2.1.0.apk) | 打开 APK 安装 |
| Windows 11 x64 | [Windows ZIP](https://github.com/Chanisyu/Lyushi/releases/download/v2.1.0/lyushi-windows-2.1.0-x64.zip) | 完整解压，运行 `Lyushi-2.1.0/lyushi.exe` |
| Ubuntu 26.04 LTS amd64 | [Ubuntu DEB](https://github.com/Chanisyu/Lyushi/releases/download/v2.1.0/lyushi_2.1.0_amd64.deb) | 执行 `sudo apt install ./lyushi_2.1.0_amd64.deb` |
| Linux amd64 服务端 | [服务端 ZIP](https://github.com/Chanisyu/Lyushi/releases/download/v2.1.0/lyushi-server-2.1.0-linux-amd64.zip) | 需要跨设备同步时按[部署指南](docs/deployment.md)安装 |

Android 8.0 是安装下限，2.1.0 的 Android 环境验证使用 Android 17。安装前可核对 [SHA256SUMS.txt](https://github.com/Chanisyu/Lyushi/releases/download/v2.1.0/SHA256SUMS.txt)。从调试签名的 Android 预览版升级前，请阅读[迁移步骤](docs/usage.md#从-android-预览版迁移)。

从 1.0.0 升级时，使用同步的设备和服务端需配套升级。原服务器数据、账户和设备密钥可沿用。[2.1.0 升级说明](docs/releases/2.1.0.md#升级与兼容性)

## 开始记录

1. 新建或选择账本，填写事项，按需选择一级或二级标签。
2. 点击「开始记录」。关闭应用会保留未结束状态，重新打开后会按已保存的开始时间显示时长。
3. 被打断时选择「分心一下」，结束分心后可继续原任务。有效时长按专注区间累计。
4. 点击「结束记录」，进入账本明细查看、补记或修正。日期和时间按北京时间（UTC+8）显示。

应用还提供[饮水记录](docs/water-tracking.md)，可设置水壶容量、记录水位变化和查看每日饮水量。时间账本与饮水分别提供 JSON 合并恢复与 CSV 导出。

桌面端支持登录自启与系统托盘。Android 可在通知栏和锁屏查看计时，并按系统安排在后台同步。[设置和使用说明](docs/usage.md#登录启动托盘与手机通知)

## 服务器部署

客户端可直接单机使用。需要同步时，可部署 Go + SQLite 服务，在网页后台建立账户和设备，再将服务地址与设备密钥填入客户端。账户数据独立保存，管理员和服务器运维人员可读取服务端业务数据。[部署与运维](docs/deployment.md) · [同步与备份兼容性](docs/deployment.md#兼容性)

## 文档与参与

- **使用者** — [客户端使用、迁移和故障排查](docs/usage.md)。
- **自托管维护者** — [部署、升级和完整恢复](docs/deployment.md)。
- **开发者** — [模块、构建与测试](docs/development.md) · [贡献指南](CONTRIBUTING.md)。
- **版本维护者** — [发布手册](docs/maintainer.md) · [2.1.0 发布说明](docs/releases/2.1.0.md)。

问题可提交到 [GitHub Issues](https://github.com/Chanisyu/Lyushi/issues)。安全问题请按[安全策略](SECURITY.md)私下报告。项目采用 [Apache License 2.0](LICENSE)，第三方依赖遵循[各自许可证](THIRD_PARTY_NOTICES.md)。
