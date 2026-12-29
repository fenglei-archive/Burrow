# burrowin desktop 0.2.3

**burrowin** 是 Burrow 的独立桌面版（Windows 10/11 x64 优先，Java 17 + Swing + FlatLaf）。
无账号、无手机号，使用 Tor v3 洋葱服务、X3DH + Double Ratchet 端到端加密，与 Burrow Android 11.2.0 用户互通。

> 桌面端产品名统一为小写 **burrowin**（窗口标题、托盘、关于、jar、启动器、发行包）。
> Android 端仍叫 Burrow，Android 工程未被修改。内部 Java 包名保留 `org.securechat.desktop.*`。

## 一键产物

发布包在 `dist/`：

- `dist/burrowin-v0.2.3-win64.zip` — 自包含 Windows x64 便携包（含 `burrowin.exe`、`burrowin.jar`、`libs/`、`jre/`、`tor/`、`i2p/`、`burrowin.bat`、`run.bat`、`burrowin-debug.bat` 及文档）
- `dist/burrowin-v0.2.3-win64-setup.exe` — Windows 安装程序，创建开始菜单/桌面快捷方式与卸载项
- `dist/SHA256SUMS-0.2.3.txt` — 校验值
- `dist/burrowin.jar` + `dist/libs/` — 开发/测试用可运行 jar 与依赖
- `MSIX-STORE-CHECKLIST.md` — 离 Microsoft Store 上架还缺的账号、材料与 MSIX 步骤

Windows 安装方式：双击 `burrowin-v0.2.3-win64-setup.exe`；或解压 zip → 进入 `burrowin-v0.2.3-win64\` → 双击 `burrowin.exe`（`burrowin.bat` 仍保留为兼容入口）。
**未在真实 Windows 10/11 机器上运行过**（构建环境是 Linux 无显示服务器）；Windows 真机验证清单见“已知限制”。

## 目录结构

```
desktop/
├── src/org/securechat/desktop/
│   ├── crypto/      独立桌面包内的密码学内核（从 Android crypto 复制，只改 package）
│   ├── core/        BurrowCore、TorManager、Socks5、Invites、Models
│   └── ui/          BurrowApp、MainFrame、Theme、Ui
├── tests/           ProtocolTest（83 向量）、LoopbackNodeTest（62 项）、UiSmokeTest
├── libs/            BouncyCastle 1.78.1、FlatLaf 3.5.4、org.json 20240303
├── packaging/
│   ├── windows/     burrowin.bat、run.bat、burrowin-debug.bat、README-WINDOWS.txt、RELEASE-NOTES.md、PRIVACY-POLICY.md、THIRD-PARTY-NOTICES.txt
│   └── linux/       burrowin.sh、run.sh
├── scripts/         fetch-dependencies.sh、fetch-windows-runtime.sh、make_zip.py、verify-release.sh
├── assets/icons/    程序化生成的 burrowin PNG、.ico 与 MSIX 磁贴/商店图标资产
├── windows-runtime/ 下载解压后的 Windows JRE 17 与 Tor Expert Bundle 16.0.4（可重建）
├── build.sh         编译 + 测试（可选）+ 打包 jar/zip
├── test.sh          编译并跑全部无头测试
├── MSIX-STORE-CHECKLIST.md
└── dist/            最终产物
```

## 功能

- **身份**：首次运行生成 Ed25519/X25519 身份与预密钥（`identity.json`、`prekeys.json`，同 Android ProfileStore 格式）。
- **个人私聊节点**：Tor 与可选 I2P 双通道；Tor 发布 `9001/9000`，I2P 通过 SAM 目的地址承载私聊和群组；可复制包含 Tor、I2P、指纹的名片。
- **联系人/私聊**：添加支持 onion 或 I2P + fpr 校验；发送时 X3DH + Double Ratchet；接收时校验身份与 fromId；私聊建立后复用长连接；outbox 按联系人并行重试；用消息 id 去重；对端回 `dm-ack` 后删除 outbox。
- **图片消息**：与 Android 11.2.0 相同的 JPEG 压缩、45000 字符分块和合并显示；聊天工具栏“图片”按钮发送。
- **发送状态**：未收到 ack 的消息显示“发送中…”，收到 ack 后消失。
- **加入群组**：邀请解析（onion + fpr + 昵称，支持剪贴板、Android 名片格式、JSON）；连接 onion:9000；读取/校验群主 bundle 并比对指纹；`init` + 加密 `join`；处理 `welcome/roster/chat/dm/system`；断线自动重连；成员列表点“发私聊”。
- **创建群组（群主）**：桌面节点充当群主，9000 接受成员 X3DH 会话；维护成员/onion/历史；发送 `welcome`、广播 `roster` 与 `chat`；成员离线重连后补发历史；接收成员 9001 私聊。
- **UI**：FlatLaf 浅色/深色即时切换；会话列表（头像、预览、时间、未读）；聊天气泡；自动换行输入框（Enter 发送、Shift+Enter 换行）；成员/联系人/群组/设置窗口；系统托盘；关窗退托盘保持节点；单实例锁；关于/更新页面入口。
- **Tor**：优先使用外部 `tor`/`tor.exe`；自动寻找 `-Dburrowin.bundledTor`、jar 同级 `tor/`、工作目录 `tor/`；生成 torrc（SocksPort、DataDirectory、HiddenServiceDir、HiddenServicePort 9000/9001、GeoIP）；解析 `tor.log` 的 `Bootstrapped 100%`；读取 hostname；可附加桥接 torrc。
- **I2P**：Windows 包内自带 i2pd 3.0.0；也支持外部 SAM；设置里可启用/重启 I2P、配置 SAM 地址和端口。I2P 不可用时继续使用 Tor。

## 线协议兼容要点

与 `android/app/java/org/securechat/mobile/GroupController.java`（Android 11.2.0）一致：

- 群聊端口 9000、私聊收件箱 9001，均经 Tor SOCKS5 以域名方式（ATYP=3）连接。
- 服务端先发 `{"type":"bundle","bundle":...}`；客户端 `PreKeyStore.verifyBundle` 验签并比对邀请中的指纹；`Session.buildInit` 发 `init`。群成员随后发首条加密 `join` JSON；群主回加密 `welcome`。
- 内部 JSON 以 `{"sc":1,"kind":...}` 标识；`kind`：`join/welcome/roster/chat/dm/system`。群聊消息字段 `from/fromId/text/ts/id`；成员 `id/name/onion`。
- 私聊：`kind:"dm"` 作为 X3DH 首条密文，`fromId/fromOnion/to/text/ts/id`；对方落库后回 `{"type":"dm-ack"}`。
- 群主广播排除发送者本人；群主欢迎历史含 `history` 与 `members`，Android 端重连会清空后按历史恢复。
- 文件：`private_contacts.json`、`dm_local.json`（msgs/outbox）、`group_role.json`、`group_host.json`（群主时同时写出，供参考）、`group_state.json`（本桌面端的群状态）、`desktop.json`（桌面设置）。
- 桌面端还支持经群主中继的 `kind:"dm"` 的内部消息，但默认走“点成员 → 直接私聊”：联系人在对方自己 9001 收件箱上发 X3DH 首条密文。

## 构建

要求：JDK 17+（`javac --release 17`）、curl、unzip、tar、python3。构建不依赖 Gradle/Maven。

```bash
cd /root/workspace/desktop

# 1) 拉取并校验库（已有 libs 会跳过）
bash scripts/fetch-dependencies.sh

# 2) 拉取并校验 Windows JRE / Tor Expert Bundle（约 66 MB 下载，解压约 200 MB）
bash scripts/fetch-windows-runtime.sh

# 3) 编译 + 测试
bash test.sh

# 4) 编译 + 打包 jar、zip、SHA256SUMS
bash build.sh
```

`build.sh` 默认带 Windows 运行时（`windows-runtime/jre`、`windows-runtime/tor-bundle` 存在时）；可用
`BUNDLE_WINDOWS_RUNTIME=0 bash build.sh` 打一个仅 jar+libs 的小包（不推荐发布）。
产物时间戳固定（jar `--date=2026-01-01T00:00:00Z`；zip 条目 2026-01-01 00:00:00），库/运行时 SHA-256 固定在
`scripts/fetch-*.sh`；同一 JDK 版本下可复现。

Linux 开发直接运行（JDK 17+）：

```bash
# 在 dist/ 内已放好 burrowin.jar 与 libs/，可直接用 -jar（manifest 的 Class-Path 会找到 libs/）
java -Dfile.encoding=UTF-8 -jar dist/burrowin.jar
# 或者：
java -cp "dist/burrowin.jar:dist/libs/*" org.securechat.desktop.ui.BurrowApp
```

Linux 下如果本机 `tor` 在 PATH 中，设置里的 Tor 路径可以留空；Windows 包内会自动找到 `tor/tor.exe`。

测试（无头）：

```bash
bash test.sh
```

### 测试内容

- `tests/ProtocolTest.java`：复用 Android 的 Python 协议向量（`tests/vectors.json`）验证密码学内核复制无误；83 项。包含 X25519/Ed25519/HKDF/AEAD/消息密钥/填充/header AD/安全码/指纹、Double Ratchet 双向与乱序、重复/篡改拒绝、身份与 OPK 持久化。
- `tests/LoopbackNodeTest.java`：启动两个真实 `BurrowCore` 节点，用本地 SOCKS5 中继代替 Tor 路由假 `.onion` 到真实 9000/9001 socket，62 项覆盖私聊、dm-ack、重复投递去重、离线 outbox 重试、群主创建、成员加入、`welcome/roster`、双向群聊、发送者单副本、成员点私聊、成员/群主重启后的自动重连与持久化、设置更新。
- `tests/UiSmokeTest.java`：无头构建 Theme、BubblePanel、头像图标并渲染到图片，21 项验证 UI 组件可实例化/绘制、邀请解析与名片品牌。

网络相关的额外实测（不计入 `test.sh`，因为依赖公网）：在 Linux 上用真实 `/usr/sbin/tor`（0.4.9.11）启动 `BurrowCore(useTor=true)`，日志解析到 Bootstrapped 100% 并成功从 `HiddenServiceDir/hostname` 读出 v3 onion 地址；结果保存在 `build/test-logs/tor-live-probe.log`（若存在）。这一步验证了外部 Tor 进程、torrc、隐藏服务发布与日志解析在 Linux 上可用；Windows 上的 Tor 引导仍需真机验证。

## 数据目录

默认：

- Windows：`%APPDATA%\burrowin`
- Linux：`$XDG_DATA_HOME/burrowin` 或 `~/.local/share/burrowin`
- macOS：`~/Library/Application Support/burrowin`

可用 `BURROWIN_HOME` 或 `-Dburrowin.home=...` 覆盖。身份、会话状态和 Tor 隐藏服务均保存在这里；不写入安装目录。

## Windows 发行包

zip 内顶层目录 `burrowin-v0.2.3-win64/`：

- `burrowin.exe`：NSIS 静默启动器，启动同目录 `jre\bin\javaw.exe -jar burrowin.jar`，无控制台
- `burrowin.jar`：manifest 含 `Main-Class: org.securechat.desktop.ui.BurrowApp`、`Class-Path: libs/...`
- `libs/`：BouncyCastle 1.78.1、FlatLaf 3.5.4、org.json 20240303
- `jre/`：Eclipse Temurin JRE 17.0.21.1+2（Windows x64，已裁剪为 JRE）
- `tor/`：Tor Expert Bundle 16.0.4 的 `tor.exe`、GeoIP、lyrebird 插件、文档
- `burrowin.bat`：优先用 `jre\bin\javaw.exe` 与 `tor\tor.exe`；`run.bat` 为兼容别名；`burrowin-debug.bat` 带控制台
- 文档：`README-WINDOWS.txt`、`RELEASE-NOTES.md`、`PRIVACY-POLICY.md`、`THIRD-PARTY-NOTICES.txt`
- `SHA256SUMS-0.2.3.txt` 在 zip 同级目录发布（不放在 zip 内，避免自引用）。

发布与校验：`scripts/verify-release.sh` 会 `unzip -t`、列 zip 关键条目、用 `unzip -p` 检查 jar 清单、检查运行时文件、计算哈希。

## 已知限制与未验证项

- **未在真实 Windows 10/11 上运行**：构建机为 Linux 无显示服务器；Swing GUI 的窗口级行为、中文字体、DPI、系统托盘、关窗退托盘、真实 Tor 引导和防火墙未能实测。发布前需在 Windows 真机按 `packaging/windows/README-WINDOWS.txt` 验证。
- 未做代码签名（SmartScreen 可能提示）；未做 MSIX；未上架 Microsoft Store。见 `MSIX-STORE-CHECKLIST.md`。
- 真实公网 Tor 引导受网络限制；可在设置里配置桥接 torrc；默认未启用 Snowflake。 
- 单个当前群组；替换当前群会清空其群状态。成员完全离线时无法发送群消息，重连后通过 `welcome` 历史补齐；没有给未连接成员的离线群消息队列。
- 私聊 outbox 只在本进程运行期间重试；没有第三方离线存储。
- I2P 集成已通过本地假 SAM 的端到端私聊/群聊测试；真实 i2pd 引导、Windows 真机 SAM 和跨网络 I2P 仍需 Windows 真机验证。
- 身份/聊天记录未用口令加密；未接 Windows DPAPI。
- 无文件/语音/视频、撤回、多设备、二维码、自动更新安装。
- Windows 暂未接入 Android 11.2.0 的启动强制更新和发送者已读状态 SQLCipher 存储；桌面端使用本机 JSON 持久化。
- 正式隐私政策 URL、商店素材、商店账号尚未准备（见 Store 清单）；项目许可证见仓库根目录 `LICENSE`（GPL-3.0）。
- 测试用本地 SOCKS5 中继代替 Tor，验证的是应用层线协议与 SOCKS 客户端，不含真实 Tor 引导/洋葱服务发布。
- 测试中曾观察到同进程关闭后立即复用同一本地监听端口会 `Address already in use`；端到端测试在重启阶段改用新的临时端口，正常单实例运行不受影响。OS 在进程退出后会释放端口，但同进程“重启节点”能力未实现/未保证。

## 仓库说明

- 本目录为 Windows 桌面客户端源码；Android 客户端位于仓库的 `android/` 目录。
- 桌面端加密内核与 Android 保持独立源码副本，协议测试向量来自同一套密码学规则。
- 桌面版代码与文档中不包含任何 GitHub 凭据；发行发布由主项目维护者统一处理，未提交 Microsoft Store。
