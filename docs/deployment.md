# 部署与运维

[项目首页](../README.md) · [文档导航](README.md) · [English guide](guide.en.md#deployment)

## 兼容性

| 层级 | 2.1.0 的接口与交付范围 |
| --- | --- |
| 三端客户端 | Windows 11 x64 ZIP、Ubuntu 26.04 LTS amd64 DEB、Android 8.0 及以上 APK。Android 17 用于发行验收 |
| 服务端 | Linux amd64 ZIP，默认部署示例使用 systemd 和 Caddy。Go 单进程内嵌网页，业务存储使用 SQLite |
| 时间账本同步 | 协议 5。2.0.0 与 2.1.0 客户端均可连接协议 5 服务。1.0.0 使用协议 4 |
| 饮水同步 | 独立协议 1。连接至 2.0.0 服务端仍需通过当前账户协议验证 |
| 时间账本导入 | 导出格式 4，可导入格式 1 至 4。客户端文件上限 32 MiB，网页请求正文上限 8 MiB |
| 饮水导入 | 独立饮水 JSON，客户端文件上限 32 MiB。服务器完整恢复使用 ZIP |

协议版本、应用版本和备份格式分别演进。切换到新服务器、从旧单用户服务迁移，以及从完整服务器备份恢复时，请先按相应流程确认数据归属和同步身份。

## 服务器部署

默认部署需要具备 systemd 的 Linux 主机、对外可访问的域名及 HTTPS。Go 服务默认监听 `127.0.0.1:8093`，由 Caddy 反向代理。服务器在 SQLite 中存储可读业务内容。HTTPS 保护传输，服务器运维人员和网页管理员可以访问其权限范围内的数据。项目不提供端到端加密。

### 安装与初始化

校验并解压[发行页中的服务端 ZIP](https://github.com/Chanisyu/Lyushi/releases/latest)，进入包含 `lyushi-server`、`lyushi.service` 与 `Caddyfile.example` 的目录。以下步骤适用于全新部署。已有数据的部署请先确认当前协议，再选择下文的升级流程。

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

临时密码仅写入指定的 0600 文件，文件必须尚不存在。通过可信终端读取并完成首次改密后，可删除该交接文件。密码和设备密钥不得提交源码、放入安装包或公开问题报告。

将 [Caddy 配置示例](../deploy/Caddyfile.example)合并至已有站点，替换为实际域名。网页使用 `/lyushi/`，客户端服务器地址使用 `/lyushi-api`。以默认配置路径为例，先运行 `sudo caddy validate --config /etc/caddy/Caddyfile`，验证通过后运行 `sudo systemctl reload caddy`。

本机 `/health` 和外部 `/lyushi-api/health` 应返回 `protocol=5`、`minimumClient=2.0.0` 与 `waterProtocol=1`。在网页以 `admin` 完成首次改密后，创建普通用户和对应设备。忘记管理员密码时，可通过服务器本地重置命令取得新临时密码。

```bash
sudo -u lyushi /opt/lyushi/lyushi-server --db /var/lib/lyushi/sync.sqlite \
  --reset-admin-password --password-file /var/lib/lyushi/admin-reset-password.txt
```

### 从旧单用户服务迁移

协议 4 引入多用户服务。迁移自协议 3 时应一并更新服务端和仍在使用的客户端。旧本地文件继续保留，需明确导入到目标账户。

`deploy/upgrade-multiuser.sh` 是从协议 3 单用户服务进行**空白初始化**的一次性脚本：先保留回退备份，随后清空旧业务数据和设备密钥，创建空白管理员并配置网页入口。需要保留历史记录时，应先从旧客户端导出 JSON，升级后按用户导入。脚本会拒绝对已初始化的协议 4 服务重复清空。

更早的协议 1、2 部署应先在原客户端导出 JSON，并在新部署的对应账户验证恢复。现有自动迁移脚本针对协议 3。

已运行多用户服务的常规更新使用 `deploy/upgrade-server.sh`，不会重新初始化账户。升级前生成包含全部用户数据库的完整 ZIP 备份，更新后核对身份、设备归属及历史，失败回退程序。

### 升级现有协议 4 服务

已有 1.0.0 多用户部署可沿用原账户、设备密钥和 HTTPS 配置。请同时准备 2.0.0 客户端。[协议 5 升级与保留数据](tag-and-startup-sync.md#升级与保留数据)

在默认部署路径下，进入新版服务端 ZIP 的解压目录并执行 `sudo bash ./upgrade-server.sh "$PWD"`。脚本会为备份和程序交换停服，备份数据库、程序和单元文件，启动后核对账户归属、设备及历史数据。升级失败时尝试恢复旧程序与单元文件。升级完成后再检查客户端同步、网页后台与最新备份是否可读。使用自定义端口或路径的部署应先核对脚本中的固定路径。

## 同步、备份与恢复

设备密钥只访问其所属用户。每次同步包含认证、完整批次确认、分页领取及本地事务提交，失败重试不会重复创建相同操作。前台通常每五秒轮询，失败后退避；Android 后台不保证即时同步。

离线并发保留双方版本，不按设备时间静默覆盖。网页修改同样产生正常同步版本；冲突档案只读，不会重新启动计时。服务器身份变化或游标不匹配时停止同步并保护本地数据。完整协议见[同步协议](sync-protocol.md)。

用户 JSON 只包含当前用户的业务数据。服务器完整备份同时保存账户目录和各用户数据库，含账本、饮水、同步历史及账户相关状态。备份文件应按敏感数据保存。

```bash
sudo install -d -m 0700 -o lyushi -g lyushi /var/lib/lyushi/backups
sudo -u lyushi /opt/lyushi/lyushi-server --db /var/lib/lyushi/sync.sqlite \
  --backup /var/lib/lyushi/backups/server-backup.zip
```

备份目标必须尚不存在，父目录须允许 `lyushi` 用户写入。备份应另存服务器外，不能仅依赖同步或同机副本。

`scripts/restore-server.py` 将完整 ZIP 恢复到**尚不存在的新目录**，校验文件白名单、用户归属和 SQLite 完整性，不覆盖原服务目录。恢复后更新服务器身份、撤销旧设备并使旧会话失效，需重新登录、改密和创建设备。完整恢复步骤见[账户与后台说明](account-management.md#完整服务器备份与恢复)。

## 运维核对

| 入口 | 用途 |
| --- | --- |
| `systemctl status lyushi` | 确认服务状态与当前单元文件 |
| `journalctl -u lyushi -n 100` | 核对启动失败或反复重启，在分享日志前脱敏 |
| `curl --fail http://127.0.0.1:8093/health` | 在宿主机查看同步能力 |
| `curl --fail https://time.example.com/lyushi-api/health` | 将域名替换为实际域名，验证外部 TLS 与路径前缀 |

网页入口默认为 `/lyushi/`，客户端服务地址使用 `/lyushi-api`，二者由 Caddy 去除前缀后转发。网页密码供浏览器登录，设备密钥供客户端同步。公网连接使用 HTTPS，Caddy 与 Go 服务之间使用本机回环连接。

## 网页管理后台

后台地址示例：`https://time.example.com/lyushi/`。网页与同步服务在同一个 Go 程序中运行，不需要另行启动 Node.js、数据库服务器或前端构建服务。页面资源内嵌，无外部 CDN 依赖。

| 操作 | 管理员 | 普通用户 |
| --- | --- | --- |
| 创建、停用、删除普通账户 | 允许 | 不允许 |
| 查看和修改账本、任务、标签及分心区间 | 所有账户 | 本人账户 |
| 添加设备、轮换密钥、撤销权限 | 所有账户 | 本人设备 |
| JSON 导入导出及 CSV 导出 | 按所选用户 | 本人账户 |
| 查看冲突档案 | 按所选用户 | 本人账户 |
| 查看后台操作日志 | 允许 | 不允许 |
| 修改本人密码与显示名称 | 允许 | 允许 |

初始管理员用户名为 `admin`，首期仅设一个管理员，不能停用或删除自身。普通账户由管理员创建，用户名为 3—32 位字母、数字、点、下划线或连字符，统一转为小写；显示名称支持中文。

新用户获得一次性临时密码，首次登录必须修改。密码至少 12 个字符且不超过 256 字节。后台不展示密码原文；普通用户忘记密码由管理员重置，管理员密码可通过服务器本地命令重置。

每个账户最多十台有效设备，已撤销设备不占额度。设备密钥仅在创建或轮换时完整显示一次；遗失后重新生成，旧密钥立即失效。停用账户会撤销全部设备并结束网页会话，重新启用不会复活旧密钥。

“停用”保留数据；“彻底删除”需输入用户名确认，清除该账户的业务数据库、版本历史和设备。离线设备上的副本和既有服务器备份不随该操作远程清除。

网页管理已结束任务，可随时查看进行中状态，但不承担开始、分心、恢复或结束计时。进行中的任务不可修改或删除，含活动任务的账本不能删除；导入导出须在该账户无活动任务时进行。网页保存检查版本，过期表单需刷新核对，不强制覆盖其他设备修改。

操作日志记录近 180 天的登录、账户、设备及业务变更元信息，不包含密码或明文设备密钥。详见[账户与后台说明](account-management.md)。
