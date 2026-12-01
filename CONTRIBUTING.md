# 贡献指南

可使用简体中文或英文。请围绕可复现行为、需求和设计交流，尊重参与者，反馈聚焦具体改动。安全事项按[安全策略](SECURITY.md)私下报告。

## 报告问题与提出需求

- 缺陷请注明客户端版本、系统版本、单机或同步模式。涉及同步时也注明服务端版本，并提供复现步骤、实际与预期结果及脱敏信息。
- 需求请描述使用场景、现有操作的困难，以及期望结果。影响同步、备份格式或发行兼容性时，宜先通过 Issue 确认方案。

## 提交变更

1. 以默认分支 `master` 为基线建立短生命周期分支，如 `fix/android-import` 或 `docs/deployment`。
2. 使每次变更便于独立审查。应用代码、同步协议和打包流程有相应的[本地验证入口](docs/development.md#运行测试)。同步或存储修改需使用隔离数据核对正常路径、失败回滚及兼容性。
3. 提交标题采用 Conventional Commits 的 `类型(范围): 摘要` 或 `类型: 摘要` 形式，例如 `fix(android): 保留同步期间的设置草稿`。常用类型为 `feat`、`fix`、`docs`、`test`、`build`、`ci`、`refactor` 与 `chore`。发布提交沿用 `release: 发布柳时 x.y.z`。
4. 正文说明变更原因、影响范围及验证结果。涉及不兼容变化时，使用 `BREAKING CHANGE:` 页脚并写明影响和迁移方式。Git 历史中的现有提交保留原样。
5. PR 标题使用同一形式，正文说明前后行为、测试与遗漏的验证。同步与数据改动需写清兼容性和恢复路径。面向用户的修改同步更新中英文的入口文档，并在 [CHANGELOG](CHANGELOG.md) 的「未发布」下记录可见变化。

文本和中文注释使用 UTF-8。测试遵守项目已有格式。Go 使用 `gofmt`。提交中应排除凭证、业务数据、含隐私的截图、构建目录和发行二进制。项目接收按 [Apache License 2.0](LICENSE) 提交的贡献。

## English

Contributions in English and Simplified Chinese are welcome. Provide versions, the platform, standalone or sync mode, minimal reproduction steps and redacted evidence in bug reports. Discuss changes to synchronization, backup formats or platform compatibility before starting substantial work.

Branch from `master` and use a short-lived branch. Use commit and PR subjects such as `fix(android): preserve settings drafts`. Describe the change, why it is needed, verification and any migration impact. Add user-facing changes to the Unreleased section of the [changelog](CHANGELOG.md). Use test data and keep credentials and personal records out of GitHub. See the [build and test guide](docs/guide.en.md#building-from-source) and [security reporting instructions](SECURITY.md#english).
