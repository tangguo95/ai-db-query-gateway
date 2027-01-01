# AI DB Query Gateway

[![Java 21](https://img.shields.io/badge/Java-21-007396?logo=openjdk&logoColor=white)](https://openjdk.org/)
[![Vue 3](https://img.shields.io/badge/Vue-3-42b883?logo=vuedotjs&logoColor=white)](https://vuejs.org/)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

[中文说明](README_ZH.md)

AI DB Query Gateway 是一个本地优先、带审计能力的 AI 数据库查询、Linux 服务器管理与 Kubernetes 只读查询网关。
数据库侧支持 MySQL、DRDS 和 OceanBase 只读查询；服务器侧支持通过 SSH 执行受控命令。
网页管理连接与授权，本地 MCP STDIO 适配器提供八个数据库工具、两个服务器工具和四个 Kubernetes 工具。

项目面向单台 macOS 或 Windows 电脑，数据库凭据、SSH 密码和私钥由网关保管，避免每次
与 AI 对话时重复粘贴认证信息。

使用、修改或二次开发本项目前，请阅读[免责声明](#免责声明)。

## What it does

- 本机免登录：打开网页直接进入控制台，使用固定的本地管理员身份；MCP 仍使用独立的作用域令牌。
- Supports MySQL, legacy DRDS MySQL compatibility mode (Connector/J 5.1), OceanBase MySQL mode, and OceanBase Oracle mode through a connector SPI.
- Keeps database credentials and audit encryption keys in macOS Keychain or Windows current-user
  DPAPI-protected ciphertext files; SQLite stores metadata, scope information, and the audit chain
  rather than plaintext credentials.
- Lets an administrator manage data sources, approvals, scoped API tokens, and audit events
  from the web console.
- MCP 提供八个数据库工具、两个服务器工具和四个 Kubernetes 只读工具。
  服务器支持直连或单级 SSH 跳板机，密码或私钥认证；默认查询模式，管理员可开启完整权限。
  使用方法见 [Linux 服务器管理](README_ZH.md#linux-服务器管理)。
- MCP 不暴露保存的连接信息、认证材料、Keychain 引用或管理接口；远程命令输出由 SSH 账号的可访问范围决定。
- Applies an AST-based SQL policy before opening a business-database connection. Only one
  `SELECT`, `UNION`, or non-recursive CTE whose final statement is a query is accepted.
- 数据库查询拒绝写操作、DDL、事务和会话控制、多语句、锁查询、SELECT INTO/OUTFILE、数据库链接及递归 CTE；此限制不等同于服务器的完整权限模式。
- 查询中的所有内置函数、自定义函数及带 Schema 或包名的函数均不再按名称限制，无需配置函数白名单。
  函数能否执行及其行为由目标数据库和账号权限决定，网关不再按函数名判断副作用。安全设置中的函数列表仅供参考。
- 查询中的所有 `/*+ ... */` 优化器 Hint 均不再按名称或参数白名单限制，包括 USE_NL、LEADING、INDEX、MATERIALIZE、PARALLEL 及组合和嵌套参数，无需按数据库类型开启。
  提示内容原样传递，是否支持及如何生效由目标数据库决定；网关仍检查提示之外的 SQL 结构和绑定参数。
- 数据库查询限制行数、响应大小、字段大小、超时和并发，支持一次性审批、取消和回滚；服务器命令另有执行限制。
- Never writes query results to SQLite, audit records, ordinary logs, CSV files, or Excel files.
  For administrator review, the service keeps at most 20 recent results in process memory for
  up to 15 minutes; they disappear on restart or expiry.

## Linux 服务器管理

AI 可以通过 MCP 自行编写并执行 Linux 命令，无需预设运维操作。网关保管 SSH 认证材料，
支持直接连接或经过单级 SSH 跳板机；目标服务器和跳板机可分别使用密码或私钥认证，
支持加密私钥口令。当前不进行 SSH 主机指纹校验，也不要求手动填写指纹。

### 配置与使用

1. 在网页“Linux 服务器”中新增连接，填写显示名称、主机、端口、账号及密码或私钥；需要时配置跳板机。
2. 点击“测试连接”，通过后才能点击“确认保存”。修改连接信息后需重新测试；后端保存时也会再次校验，失败不会新增或覆盖原配置。
3. 保存成功后自动启用，默认查询模式。在“访问令牌”中选择允许访问的服务器，可以创建仅有服务器权限的令牌；已有数据库令牌不会自动获得服务器权限。
4. 点击服务器的“使用笔记”，记录工程名称、日志路径和常用查看方式；可独立保存，无需重新测试连接，也不改变服务器权限。
5. 在已连接网关的 MCP 客户端中，让 AI 调用 `list_servers` 获取服务器 ID 和 `notes` 笔记，再调用 `execute_server_command` 执行命令并填写用途。新会话读取笔记后，可直接按工程名称查找日志，无需重复提供目录。

每台服务器支持最多 8000 字的多行笔记，留空保存可清除。笔记随当前令牌获授权且已启用的服务器返回给 AI，
请勿填写密码、私钥或 Token；它仅提供路径和查看方式参考，命令仍受原有查询模式或完整权限限制。

例如，可以对 AI 说：“列出可访问的服务器，在测试服务器执行 `df -h`，查看磁盘使用情况。”
对应的命令工具参数为：

```json
{
  "serverId": "<服务器 ID>",
  "command": "ps aux | head -n 20",
  "purpose": "查看进程运行状态",
  "timeoutSeconds": 15
}
```

### 查询模式与完整权限

| 能力 | 查询模式（默认） | 完整权限 |
| --- | --- | --- |
| 查看状态、进程、端口和日志 | 允许常见查询命令的有限参数及管道 | 允许 |
| 修改文件、启停服务、执行脚本 | 拒绝 | 允许，受 SSH 账号权限约束 |
| `sudo`、重定向、复合 Shell 语句 | 拒绝 | 允许，受 SSH 账号权限约束 |

完整权限由网页管理员为每台服务器单独开启，影响所有获该服务器授权的令牌，不会自动
获得 root 权限。保存连接配置会恢复查询模式。查询模式属于应用层命令限制，不是 Linux
账号隔离，也不会自动隐藏文件和日志中的敏感信息。

列表中的“停用”会暂停访问；“删除”需确认，会清除连接配置、保存的凭据及令牌中的对应授权，
保留审计记录，不会删除远程服务器的文件或停止服务。

### 执行限制

- MCP 新增 `list_servers`、`execute_server_command`，与原有八个数据库工具共用同一适配器。
- 每次命令使用独立的非交互 SSH 会话，不保留 `cd` 或环境变量；首版不提供交互式终端、SFTP、多级跳板或动态验证码登录。
- 等待命令默认 15 秒、最大 30 秒；含两跳连接的总预算为 38 秒。输出合计最多 256 KiB，全局并发 4、单服务器并发 1。
- 命令以加密载荷写入审计，同时记录用途和状态，输出不持久化。接口不返回保存的密码或私钥，但远程文件、日志和命令输出仍可能包含敏感信息。
- 超时、输出截断或连接中断不代表远程进程已停止，也不会回滚；结果不明时先核对远程状态，不自动重试有副作用的命令。

升级后需重启网关并重新连接 MCP，以加载新增工具。详细参数与状态语义见 [MCP 文档](docs/mcp.md#linux-服务器命令)。

## Kubernetes 只读查询

网页“Kubernetes”可导入 kubeconfig 文件或粘贴内容，选择 context，并填写允许查询的命名空间
（逗号分隔；`*` 表示全部）。测试连接后保存，再在“访问令牌”中勾选集群；旧令牌不会自动获得集群权限。
同一个 MCP 服务新增 `list_kubernetes_clusters`、`get_kubernetes_resources`、
`get_kubernetes_pod_logs`、`query_kubernetes_container` 四个工具。

- 支持 Pod、Deployment、StatefulSet、DaemonSet、Service、ConfigMap、Ingress、Job、PVC、事件等常见资源的 YAML；列表默认 50 条，最多 100 条，使用返回的继续标识手动翻页。
- Pod 日志通过只读日志 API 获取，无需进入容器；默认最近 1 小时、500 行，最多 24 小时、2000 行和 256 KiB，不持续跟随。
- 容器内查询默认关闭，可在集群配置中单独开启。采用单次非交互 exec，只接受 `ls`、`cat`、`head`、`tail`、`ps`、`df`、`id`、`uname`、`pwd` 的有限参数，命令按参数数组传递，不经 Shell。读取文件要求绝对路径，不开放 `/dev`、`/proc`、`/sys`。
- 不提供 apply、delete、patch、扩缩容、重启、复制文件、交互式终端、代理或任意 API 路径。当前资源列表不包含 Secret 和自定义资源（CRD），也没有完整权限开关。
- 仅支持 HTTPS 及 kubeconfig 中的内嵌 Token/客户端证书认证；不执行 `exec`、`auth-provider` 插件，不读取本机证书或 Token 文件，不使用代理配置。规范化后的配置上限 24 KiB，只保留选定 context，修改其他 context 时需重新导入。

需在运行网关的电脑上已有与目标集群兼容的 `kubectl`。默认查找 Docker Desktop、Homebrew 和
PATH 中的客户端；也可通过 `--gateway.kubernetes.kubectl-path=/absolute/path/to/kubectl` 指定。
凭据持久化在 Keychain/DPAPI，调用时使用仅当前用户可读的临时文件，并在调用结束后清理。
执行用途、目标和参数进入审计，查询结果不持久化；资源 YAML 和日志本身仍可能包含敏感信息。

网关同时限制集群授权、命名空间、每集群每秒一次查询、单集群并发 1、全局并发 2、最长 20 秒等待及
1 MiB 输出，不自动重试。超时会结束本机 kubectl，但无法保证已创建的容器进程停止。
推荐使用仅有必要 get/list 及 pods/log 权限的 kubeconfig；容器 exec 需要额外授权。
Kubernetes 的 exec 权限不能限制具体命令，因此容器内只读属于网关的应用层限制，依赖容器中工具的行为，
不保证绝对无副作用，也不保证平台不会记录或触发告警。详见 [Kubernetes RBAC 文档](https://kubernetes.io/docs/reference/access-authn-authz/rbac/)。

## 数据库只读边界

The gateway deliberately does **not** inspect database account privileges. A successful
connection is marked as `COMPATIBILITY` and every query is forced through the gateway's
read-only execution path. This is an application-layer control, not a database-level
permission guarantee. For production use, pair it with a database account that has only
the required `SELECT` permissions.

## Architecture

```text
Browser console ── 本机身份 + CSRF ──┐
                                    v
AI client ── STDIO ── MCP ── token ──> Spring Boot gateway
                                      │
                                      ├─ authentication and token scope
                                      ├─ SQL AST policy and approval workflow
                                      ├─ SQLite control plane and chained HMAC audit
                                      ├─ macOS Keychain / Windows DPAPI secret references
                                      ├─ bounded JDBC pools ──> MySQL / DRDS / OceanBase
                                      ├─ SSH 命令执行 ──> Linux（直连 / 单级跳板机）
                                  └─ kubectl 只读查询 / 受限 exec ──> Kubernetes
```

服务默认监听 `127.0.0.1:8765`，不是数据库 TCP 代理，也不提供远程 HTTP MCP。
本机免登录模式会拒绝非回环监听及远程模式。

## Requirements

- macOS with Keychain access, or Windows 10/11 with current-user DPAPI
- Java 21
- Xcode Command Line Tools (macOS only, to build the Swift Keychain helper)
- Docker Desktop is optional and useful for MySQL integration tests
- Internet access on the first build so Maven and the pinned Node/npm runtime can be downloaded

The build downloads Node `22.14.0` and npm `10.9.2` into an ignored project directory; a
system-wide Node installation is not required.

## Quick start

### macOS

```bash
git clone https://github.com/tangguo95/ai-db-query-gateway.git
cd ai-db-query-gateway
./scripts/build.sh
./scripts/launchd.sh start
```

### Windows PowerShell

```powershell
git clone https://github.com/tangguo95/ai-db-query-gateway.git
Set-Location ai-db-query-gateway
.\scripts\build.ps1
.\scripts\windows-service.ps1 start
.\scripts\run-tray.ps1
```

打开 <http://127.0.0.1:8765> 即可进入控制台，使用固定的“本地管理员”身份，无需初始化密码或登录。
首次访问自动建立 CSRF cookie；写请求仍受 CSRF、Host/Origin 校验和审计保护。
MCP 仍需作用域令牌，网页免登录不会扩大已有令牌的数据库或服务器授权。
本机免登录意味着信任能访问本机控制台的程序，不用于远程部署，也不支持远程监听。
旧的 `/login`、`/setup` 页面地址会自动跳转控制台；升级沿用现有连接和令牌。

macOS 和 Windows 的网关启动脚本将 Java 初始堆设为 128 MiB，最大堆设为 1 GiB。使用 G1 时，空闲达到 5 分钟且满足回收条件后可触发周期性回收。进程总内存还包括线程栈、元空间等堆外开销。升级时请同步更新服务 JAR 和启动脚本，避免旧版全量加载审计记录时超出新堆上限。

网关每天凌晨 0 点校验审计链，清理执行时已超过 24 小时的审计记录。错过凌晨清理时，在下次启动时补清，当天再次启动只校验。升级后首次启动也会清理旧记录，如需保留历史审计，请在升级前备份。清理仅涉及审计事件，不删除查询申请和审批状态。

The default runtime directory is:

```text
macOS:   ~/Library/Application Support/AI DB Query Gateway/
Windows: %LOCALAPPDATA%\AI DB Query Gateway\
```

也可以通过 `GATEWAY_DATA_DIR` 指定运行目录。

该目录保存 SQLite 控制库、连接配置和审计元数据。数据库凭据、SSH 认证材料和审计密钥
独立保存在平台安全存储中，不进入仓库、进程参数、环境变量或普通日志。

The launchd command is a manually loaded user service, not a login shortcut. It stays running
after the terminal is closed and restarts after an unexpected crash, but it is not loaded after
macOS login or reboot. Use these commands when needed:

```bash
./scripts/launchd.sh status
./scripts/launchd.sh stop
```

For foreground troubleshooting, use `./scripts/run.sh` instead. The foreground command is tied
to its terminal and will stop when that terminal session ends.

On Windows, use `.\scripts\run.ps1` for foreground troubleshooting and
`.\scripts\windows-service.ps1 {status|stop|restart}` for the background process.

### Windows notification-area manager

`.\scripts\build.ps1` also builds a standalone Windows app image. To launch the tray app:

```powershell
.\scripts\run-tray.ps1
```

It refreshes the local gateway health every five seconds and provides start, stop, restart,
the Web console, and the service log directory from its notification-area menu. The generated
executable is under `gateway-tray\build\app-image\AI DB Query Gateway Tray\` and includes its
own Java runtime and gateway server artifact.

### macOS menu bar manager

Build and open the optional menu bar utility:

```bash
./native/statusbar/build.sh
open "native/statusbar/build/AI DB Query Gateway.app"
```

The utility exposes the launchd service status, start/stop/restart actions, the web console, and
service logs. It does not enable login startup and does not handle database credentials.

## Connect an AI client with MCP

1. 在网页中先测试连接，再新增数据源或 Linux 服务器。
2. 创建短期令牌，只勾选客户端需要的数据源和服务器，并确认结果可能发送给 AI 的提示。
3. Store the token in the local platform secure store. On macOS:

   ```bash
   ./scripts/configure-mcp-token.sh
   ```

   On Windows PowerShell:

   ```powershell
   .\scripts\configure-mcp-token.ps1
   ```

4. Start the MCP adapter in a separate terminal or from the client configuration:

   ```bash
   ./scripts/run-mcp.sh
   ```

   On Windows PowerShell:

   ```powershell
   .\scripts\run-mcp.ps1
   ```

For clients that manage MCP processes themselves, use the generated JAR and keep the token in
the client's private secret configuration:

```json
{
  "command": "java",
  "args": ["-jar", "/absolute/path/to/gateway-mcp/target/gateway-mcp.jar"],
  "env": {
    "AI_DB_GATEWAY_URL": "http://127.0.0.1:8765",
    "AI_DB_GATEWAY_TOKEN": "<scoped-token>"
  }
}
```

如果桌面客户端启动时找不到 Java，请将 `command` 改为本机 Java 21 可执行文件的绝对路径。

Never commit that configuration or paste a live token into an issue, chat, shell history, or
README. 令牌只显示一次，之后可以调整数据源和服务器范围，无需重新生成令牌或修改 MCP 配置。

## Typical AI workflow

Ask the AI client to list available data sources, inspect the target schema/table, and run a
parameterized `SELECT` with a short purpose, for example:

```text
使用“订单查询库”，先查看 order_info 的字段；然后按订单号 ? 查询该订单的状态，
用途是核对工单 123，最多返回 20 行。不要执行任何写操作。
```

Risky requests (for example `SELECT *`, system schemas, multiple schemas, more than three
tables, or more than 200 rows) are returned as pending approval by default. The administrator
can turn on **免审批执行** in 网页的“安全设置”；this only skips the one-time web approval
for high-risk AI requests. The AST read-only policy, data-source scope, timeout, concurrency,
row limit and response-size limit remain enforced. The switch applies to newly submitted
requests; existing pending requests keep their current state.

## Limits and security notes

The default policy allows 200 rows and caps a request at 1,000 rows, 32 KiB SQL, 5 MiB
response bytes, 256 KiB per field, 5–30 second data-source timeouts, two concurrent queries
per data source, four globally, and 30 requests per token per minute. These values are
server-side limits; clients cannot raise them.

Read [SECURITY.md](SECURITY.md) before connecting a production database. It documents the
same-user macOS/Windows shell boundary, the limits of local chained-HMAC audit protection, cancellation
semantics, TLS choices, and the risk that an AI provider may receive raw query results.

## Project layout

```text
gateway-server/          Spring Boot API、策略、JDBC / SSH 执行、审计和静态资源托管
gateway-mcp/              MCP 2024-11-05 STDIO adapter without database drivers
gateway-tray/             Windows notification-area app and jpackage packaging input
frontend/                 Vue 3 + TypeScript web console
native/macos-keychain/    Swift Security.framework helper
native/statusbar/         macOS menu bar gateway manager
docs/                     REST, MCP, architecture, and testing documentation
scripts/                  Reproducible build, run, and token setup scripts (shell and PowerShell)
```

## Development and verification

下面的验证命令会重新生成 `target/` 中的 JAR。网关已运行时，请先停止服务再执行，
完成后重新启动，避免覆盖正在使用的 JAR 导致页面或类加载异常。macOS 使用
`./scripts/launchd.sh stop` / `start`，Windows 使用 `.\scripts\windows-service.ps1 stop` / `start`。
仅需编译和运行测试、不重新打包时，可使用 `./mvnw test`（Windows：`.\mvnw.cmd test`）。

```bash
./mvnw clean verify
```

On Windows PowerShell, use `.\mvnw.cmd clean verify`.

The verification build runs Java, MCP, frontend, and tray tests, type-checks the Vue application,
builds the static assets, and packages the gateway, MCP, and tray JARs. On Windows,
`scripts/build.ps1` also creates the standalone tray app-image. Docker-backed MySQL tests run when Docker
is available. OceanBase connector compatibility should be checked against a non-production
tenant before use.

More details are in [docs/testing.md](docs/testing.md), [docs/api.md](docs/api.md),
[docs/mcp.md](docs/mcp.md), and [docs/architecture.md](docs/architecture.md).

## Contributing

Please keep changes local-first and fail-closed: do not add credential fields to AI responses,
do not log SQL or parameters, and add regression tests for every policy change. Use a local or
containerized test database, never a production credential. See [SECURITY.md](SECURITY.md) for
responsible vulnerability reporting.

## AI-assisted development

AI tools may be used to propose code or documentation, but every change must be reviewed by a
human, tested locally, and checked for credential leakage and SQL-policy regressions before it
is merged.

## 免责声明

本项目按“现状”提供，不就其适销性、特定用途适用性、非侵权性或持续可用性作出任何明示或暗示担保。
查询模式、权限控制和审计等功能不构成对操作安全、数据完整性或运行结果的保证。

使用者应自行评估本项目及其衍生版本是否适用于实际环境，并负责必要的测试、数据备份与恢复准备、
权限配置和操作确认。使用者应仅在获得合法授权的数据库和服务器上使用本项目。

对于因使用本项目，或基于本项目进行修改、二次开发、集成、部署、分发及使用相关衍生版本而产生
或与之相关的数据库数据丢失、损坏、泄露、服务器故障、业务中断、经济损失等，在适用法律允许的
最大范围内，相关风险和损失由使用者自行承担，项目作者、版权持有人及贡献者不承担相应赔偿责任。

本声明是对 [MIT 许可证](LICENSE) 中无担保及责任限制条款的说明，不改变许可证的授权范围，
也不排除或限制适用法律不得排除或限制的责任。

## License

Released under the [MIT License](LICENSE).

## Contact

Open an issue for reproducible bugs or feature requests. For security reports, follow the
private-reporting guidance in [SECURITY.md](SECURITY.md). Project profile: <https://github.com/tangguo95>.
