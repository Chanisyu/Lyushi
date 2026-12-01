# 安全策略

## 适用版本

安全问题以 [GitHub 最新正式版](https://github.com/Chanisyu/Lyushi/releases/latest)和默认分支 `master` 为核查基线。请提供实际受影响的客户端、服务端及协议版本。历史预览版用于版本存档，项目尚未建立固定支持周期或长期维护分支。

## 私下报告

优先使用 GitHub 仓库的 [Report a vulnerability](https://github.com/Chanisyu/Lyushi/security/advisories/new) 私下联系维护者。如果仓库尚未开放此入口，可提交一条[仅请求私下联系方式的 Issue](https://github.com/Chanisyu/Lyushi/issues/new)。公开 Issue 中请省略漏洞细节。

私下报告请说明受影响版本、影响范围、配置前提和可供核查的最小信息。使用自有测试环境与脱敏数据。请勿上传有效设备密钥、密码、完整数据库或可识别的用户资料。维护者会在收到后核实影响，并与报告者协调修复与披露。

## 部署与数据边界

客户端使用 HTTPS 与自托管服务通信。服务器管理员可读取服务端业务数据，项目无端到端加密。保持 HTTPS 证书与系统组件更新，按账户和设备管理权限。确认密钥意外公开后，从网页撤销或轮换设备密钥，并检查相关账户的活动。备份和恢复的保护范围见[部署指南](docs/deployment.md#同步备份与恢复)。

## English

Check the [latest stable release](https://github.com/Chanisyu/Lyushi/releases/latest) and `master` when assessing affected versions. Report vulnerabilities privately through [Report a vulnerability](https://github.com/Chanisyu/Lyushi/security/advisories/new). If that form is unavailable, open an issue requesting a private contact method and omit all vulnerability details. Include affected versions, impact and sanitized evidence in the private report. Never include live credentials or production databases.

Lyushi uses HTTPS for transport. The server operator can read data stored on the server. See [deployment and backup guidance](docs/guide.en.md#deployment).
