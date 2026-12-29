# burrowin 0.1.0 发布说明

发布日期：2026-12-29
产品名：**burrowin**（桌面端独立命名，小写；Android 端仍叫 Burrow）
窗口标题 / 托盘 / 关于：burrowin
发行包：`burrowin-v0.1.0-win64.zip`（Windows 10/11 x64，自包含）
版本号：`0.1.0`（应用版本；未来 MSIX 版本号使用 `0.1.0.0`）

## 这一版是什么

burrowin 0.1.0 是 Burrow 加密聊天软件的独立桌面客户端，优先支持 Windows 10/11 x64，使用 Java 17 + Swing + FlatLaf 实现。它复用了 Burrow 的 X3DH + Double Ratchet 密码学内核与线协议，但不依赖 Android 类，可以与 Burrow Android 10.0.14 群主/成员互通。

这是一个**可分发、可复现打包的 0.1.0 发行版本**，同时仍带有 0.1.x 原型的已知限制（见下）。发布渠道为 GitHub Releases，未提交 Microsoft Store。

## 交付物

| 文件 | 说明 |
|---|---|
| `burrowin-v0.1.0-win64.zip` | 自包含 Windows x64 发行包：`burrowin.jar`、`libs/`、`jre/`、`tor/`、`burrowin.bat`、`run.bat`、`burrowin-debug.bat`、Windows README、本说明、隐私说明、第三方声明 |
| `SHA256SUMS-0.1.0.txt` | zip、jar、依赖库的 SHA-256 |
| `burrowin.jar` + `libs/`（开发区） | Linux/已安装 Java 17 环境的可运行 jar 与依赖 |

zip 内目录为 `burrowin-v0.1.0-win64/`。详见包内 `README-WINDOWS.txt`。

## 主要功能

- **本机身份（无账号）**：首次启动自动创建 Ed25519 / X25519 身份和预密钥，无需手机号、邮箱或账号；身份与预密钥沿用 Android `ProfileStore` 的 JSON 格式。
- **个人私聊节点（solo）**：外部 Tor 进程发布 9001 收件箱；界面显示/复制个人名片（onion + 指纹）；添加联系人、联系人列表、私聊收发、本地持久化、离线 outbox 自动重试与 dm-ack 确认。
- **加入 Android 群组**：自动解析剪贴板邀请，填写 onion + 指纹 + 昵称；接入群主 9000 端口，处理 `welcome` / `roster` / `chat` / `dm` / `system` 内部消息，断线自动重连；成员列表一键进入私聊。
- **创建群组（群主）**：桌面节点作为群主，接受成员经 9000 加入；向新成员发 `welcome`（含成员列表、历史）；广播 `roster` 和群聊；成员离线后重连可补发历史；通过 9001 接收成员私聊。
- **桌面 UI**：现代 IM 布局（会话列表 + 聊天气泡 + 输入区），浅色/深色即时切换，系统托盘与关闭退托盘，联系人/群组/设置/成员/资料窗口，中文界面。
- **设置**：昵称、主题、关闭到托盘、Tor 可执行文件路径、附加 torrc（桥接）、Tor 状态、关于、更新页面入口、数据目录。
- **发布包装**：Windows x64 自带 Eclipse Temurin JRE 17 与 Tor Expert Bundle；Windows 启动脚本；SHA-256；可复现的拉取依赖/运行时和打包脚本。

## 互操作与协议

- 群聊（9000）：SOCKS5 → 群主 onion:9000 → 读取 `bundle` JSON → X3DH `init`（首条密文为空）→ 首条加密 `join` → 后续 X3DH / Double Ratchet `{"type":"msg","dr":...}` 消息。内部 JSON 使用 `sc:1`，`kind` 支持 `join` / `welcome` / `roster` / `chat` / `dm` / `system`，成员项包含 `id` / `name` / `onion`。
- 私聊（9001）：SOCKS5 → 对方 onion:9001 → 读取 bundle → 校验对方身份指纹 → `Session.buildInit` 将 `kind:"dm"` 的内部 JSON 作为首条密文发送 → 对方回 `{"type":"dm-ack"}`。
- 本地文件参考 Android：`identity.json`、`prekeys.json`、`private_contacts.json`、`dm_local.json`、`group_role.json`、`group_host.json`、`group_state.json`、`desktop.json`。
- 密码学内核从 Android 工程复制到桌面独立包 `org.securechat.desktop.crypto`，只改包名；BouncyCastle 1.78.1 与 org.json 20240303 与 Android 同版本。

## 验证记录

以下测试在 Linux 构建环境实际执行并通过：

- 全量 `javac --release 17` 编译通过（应用主代码 + 测试）。
- 密码学协议向量：**83 项通过**（Python 原型向量：X25519、Ed25519、HKDF、AEAD、消息密钥、填充、header AD、安全码、指纹、随机顺序消息、重复/篡改拒绝、身份持久化、OPK 消耗持久化）。
- 无头端到端 loopback 协议测试：**62 项通过**。测试使用真实 socket 和本地 SOCKS5 中继（代替 Tor，路由假 `.onion` 到各节点真实 9000/9001 端口），覆盖：
  - 两名独立节点启动、名片解析；
  - 联系人校验与添加、A↔B 私聊加密收发、dm-ack、未读/已读；
  - 同一消息 id 重投只入库一次；
  - 对端离线时 outbox 重试并在恢复后送达；
  - 群主创建群组、成员加入、`join/welcome/roster` 流程；
  - 群聊双向收发、发送方本地只保留一份、成员 onion 名单；
  - 群成员点开群主私聊；
  - 成员重启后联系人/私聊历史/群角色持久化并自动重连；
  - 群主重启后群主状态与历史恢复、成员自动重连；
  - 设置持久化。
- 无头 UI 组件冒烟测试：**21 项通过**（主题、自绘气泡的 HTML 文本与渲染、头像图标、邀请解析、名片前缀 burrowin）。
- 真实 Tor 探针（Linux，额外手工执行）：外部 Tor 0.4.9.11 在临时数据目录由 `BurrowCore` 启动，torrc 生成、SocksPort 监听、日志解析 `Bootstrapped 100%`、`hostname` 读取 onion 均成功（`build/test-logs/tor-live-probe.log`）。
- `--version` 输出 `burrowin 0.1.0`；打包后在解压目录用 `java -jar burrowin.jar --version` 验证 manifest Class-Path 可解析。
- 打包后用 `unzip -t` 校验 zip、检查 jar 清单及 SHA-256（见最终交付报告/验证日志）。
- 发布前桌面主窗口无头启动冒烟（Linux Xvfb 虚拟显示）：实际创建并显示主窗口、运行 9 秒无异常；同时发现并修复了等宽字体无法显示中文占位文字（“等待 Tor 分配洋葱地址…”、“未公开”、中文数据目录）的问题。

**没有在真实 Windows 10/11 机器上运行过 GUI、Tor 或系统托盘**；Linux 上仅用 Xvfb 做了窗口级启动冒烟，不能替代 Windows 实机测试。真实 Windows 运行需要测试者按 README 验证。

## 自包含运行时

- Eclipse Temurin JRE **17.0.21.1+2**（Windows x64），来自 Adoptium 官方发布，SHA-256 固定。
- Tor Expert Bundle **16.0.4**（Windows x86_64），含 `tor.exe`、`geoip`/`geoip6`、`lyrebird.exe` 等；SHA-256 固定。
- 默认由 `burrowin.bat` 自动指向包内 `tor/tor.exe`；也可在设置里改路径。
- 未内置 Snowflake / conjure 客户端（Tor 包内有 lyrebird obfs4 插件和 conjure 原文件；桥接配置说明见 README）。

## 已知限制

- 尚未代码签名：Windows SmartScreen 可能提示未知发布者；尚未做 MSIX / Microsoft Store 上架。上架所需账号、证书、素材、MSIX 步骤见 `MSIX-STORE-CHECKLIST.md`。
- 未在 Windows 真机验证 GUI、托盘、中文字体、DPI、Tor 实际引导和防火墙行为。
- Android ↔ Windows 真实互通（群主/成员邀请、群聊、私聊、真实 Tor）尚未在双机环境实测；当前依据是相同线协议实现、83 项协议向量和 62 项 loopback 端到端测试，需测试者重点验证。
- 真实公网 Tor 引导受网络影响；本次构建环境无法验证 Windows 上的 Tor 引导。
- 单群组：同时只保留一个群；加入/创建新群会替换当前群。
- 群成员完全离线时不能发送群消息；重连后通过 `welcome` 历史补齐；私聊才有 outbox 重试。
- 群主采用单机内存连接表 + 本地持久化，没有离线消息队列给未连接的成员（依赖重连 `welcome`）。
- 没有文件、语音、视频、消息编辑/撤回、多设备同步、二维码或备份 UI。
- 私钥和聊天记录以明文 JSON 存储在本机（依赖系统账户与目录权限），未接入 Windows 凭据管理器 / DPAPI。
- 协议未经独立安全审计；0.1.0 仍为原型阶段实现。
- 更新入口只打开浏览器中的更新页面，不自动下载/安装更新。
- 产品与代码许可证文件、隐私政策正式法务文本、商店素材仍需发布者补齐（见 `MSIX-STORE-CHECKLIST.md`）。

## 复现构建

在 Linux/macOS 或 WSL（JDK 17+、curl、unzip、tar、python3）：

```bash
cd desktop
bash scripts/fetch-dependencies.sh
bash scripts/fetch-windows-runtime.sh
bash test.sh
bash build.sh
```

生成物在 `desktop/dist/`。脚本固定了依赖/运行时版本与 SHA-256；zip 条目时间戳固定为 2026-01-01，jar 使用 `jar --date` 固定时间，实现可复现构建（前提是依赖缓存与 JDK 版本一致）。

## 不做的事

- 没有触碰或写入 GitHub token / Actions Secrets；没有创建 commit、tag 或 Release。
- 没有修改 `android/` 工程源码或 `build.sh`。
- 没有向 Microsoft Store 提交任何内容。
