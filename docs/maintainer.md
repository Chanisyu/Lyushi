# 项目维护与发布

[文档导航](README.md) · [贡献指南](../CONTRIBUTING.md) · [部署与运维](deployment.md)

## 版本约定

项目采用 [Semantic Versioning](https://semver.org/) 的 `主版本.次版本.修订版本` 格式。公开兼容约定包括受支持平台、同步接口和协议能力、JSON 导入导出格式，以及已文档化的部署和升级行为。内部实现可独立演进。

| 版本变化 | 适用情形 |
| --- | --- |
| 主版本 | 破坏公开兼容约定的变化，例如移除受支持平台、拒绝原兼容备份或要求旧端停用的协议升级。附迁移和回退步骤 |
| 次版本 | 向后兼容的功能及扩展。说明新功能的服务端或客户端要求 |
| 修订版本 | 向后兼容的问题修复、安全修复与发行整理 |

正式发行使用 `vX.Y.Z` annotated tag。预发行可用 `vX.Y.Z-beta.N` 或 `vX.Y.Z-rc.N`，在 GitHub 标记为 Pre-release。公开预发行前需验证包内版本及升级路径。现有桌面、服务端打包入口读取三段数字版本，不能仅凭 Git 标签后缀推断预发行包的内部版本。Android 每次向同一升级通道交付都递增 `versionCode`，沿用发布证书。已发行标签和附件作为历史记录保留。

## 三种记录的职责

| 记录 | 内容 |
| --- | --- |
| Git 提交 | 一项可审查的变更，写清原因、影响范围与验证结果 |
| [`CHANGELOG.md`](../CHANGELOG.md) | 面向用户的版本间变化。先记录于「未发布」，发行时归入带日期的版本段落 |
| [发行说明](releases/2.1.0.md) | 发布页上的选择与升级依据，含安装包、校验、兼容性、用户影响与必要迁移步骤 |

按新增、改进、修复、安全或不兼容变更组织实际条目，省略空分类。涉及安全修复时，在协调披露后引用公开公告。发布说明以发布范围为准，重要兼容变化放在下载附近。使用实际发布日期，GitHub 发布页标题统一为「柳时 X.Y.Z」。

## 发行清单

1. 确认干净的源码提交、计划发布的 Git 标签、[当前兼容矩阵](deployment.md#兼容性)和升级方式。桌面版本来自 [`CMakeLists.txt`](../apps/desktop/CMakeLists.txt)，Android `versionName` 与 `versionCode` 来自 [Gradle 配置](../apps/android/app/build.gradle.kts)，服务端版本由打包脚本在链接时写入。
2. 从同一提交构建下表发行物。记录提交 SHA、构建环境和验证结果。Android 使用独立私有发布密钥，保留证书 SHA-256 指纹并核验与上一正式版一致。Go 可用 `go version -m <二进制>` 查看模块、构建参数与提交记录，用 `lyushi-server --version` 验证发行版本。构建命令见[开发与验证](development.md#从源码构建)。
3. 将打包结果安装或解包到隔离环境。Windows 使用仅包含系统路径和随包运行库的环境，Ubuntu 验证 DEB 依赖及运行，Android 验证签名、安装和正常启动，服务端验证新部署和从支持版本升级。涉及数据的变更验证上传、离线重连与恢复，使用测试数据。记录实际覆盖的系统和场景。
4. 对照发行二进制核对[第三方许可](../THIRD_PARTY_NOTICES.md)。Windows 若随附 MSYS2 Qt 等库，同时提供对应版本源码、补丁、构建配方以及 DLL 映射。Linux 服务端保留链接模块与 Go 运行时许可。排查未提交文件、密钥、私有地址和真实数据库进入归档的可能。
5. 完成附件后生成 `SHA256SUMS.txt`，使用两列格式 `哈希  文件名`，不包含清单自身。在草稿中核对标题、版本、提交、下载与迁移指引，并比较上传附件的大小、SHA-256 和本地清单。正式发布后，以匿名方式核对发布页并下载实际附件验证。发现需改动已发布二进制的问题时，用新版本交付修复并在旧版本说明中注明影响。

| 交付物 | 正式版文件名 |
| --- | --- |
| Android | `lyushi-android-X.Y.Z.apk` |
| Windows x64 | `lyushi-windows-X.Y.Z-x64.zip` |
| Ubuntu amd64 | `lyushi_X.Y.Z_amd64.deb` |
| Linux amd64 服务端 | `lyushi-server-X.Y.Z-linux-amd64.zip` |
| Windows 对应源码 | `lyushi-windows-third-party-source-X.Y.Z.tar`（随附第三方库时） |
| 完整性与许可 | `SHA256SUMS.txt`、项目许可与适用的第三方许可 |

SHA-256 用于核对附件字节，Android APK 签名用于校验应用签名身份。当前仍由维护者构建、签名并确认草稿。模块许可清单和源码映射不等同于全平台 SBOM。可在托管构建稳定、工具链锁定且私钥保管流程明确后，再引入 SBOM、构建来源证明或平台签名。发行说明只陈述当次实际提供的材料。

## GitHub 设置

以下设置用于仓库管理。源码中的 README、Issue 表单、PR 模板与工作流随默认分支更新生效。

| 位置 | 推荐配置 |
| --- | --- |
| Code → About → Description | 受柳比歇夫时间统计法启发的个人时间记录工具，支持 Android、Windows、Ubuntu 与自托管同步。 |
| Code → About → Website | [GitHub 最新正式发行](https://github.com/Chanisyu/Lyushi/releases/latest) |
| Code → About → Topics | `time-tracking`、`offline-first`、`self-hosted`、`android`、`qt`、`sqlite` |
| Settings → Advanced Security | 已启用 Private vulnerability reporting。确认 Security 页面可见私下报告入口。按可用性启用 Dependabot alerts 和 Secret protection |
| Settings → Rules | 确认首轮 Actions 运行结果后，再决定将哪项检查设为合并条件。维护团队规模较小时可使用单一默认分支与短期 PR |
| Settings → General → Social preview | 预览图可沿用 GitHub 默认卡片。采用自定义图时，使用当前应用图标或脱敏实机截图，建议 1280×640 并检查移动端裁剪 |

当前公开 1.0.0 的迁移说明可对照[仓库版修订](releases/1.0.0.md)。同步完成的用户可重新连接同一账户恢复数据，按需备份单机或未上传内容。维护者可在 GitHub 对应 Release 中编辑正文以同步这段说明。正式版、标签、附件及校验清单保持可追溯。

## 维护节奏

优先维护最新正式版与默认分支，发布前明确最低兼容客户端和已验证平台。第三方包升级时检查模块、许可证和运行环境，并运行受影响的测试。公开发生遗漏或回归时，在版本说明给出受影响版本、处置路径及修复版本。跟踪依赖和漏洞时可使用 GitHub 提醒，发布凭证与签名密钥保留在受控环境。
