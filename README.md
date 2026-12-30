# Burrow / burrowin

**无账号、端到端加密、自托管的私密聊天。**

- **Burrow**：Android 手机客户端（包名 `org.securechat.mobile`）
- **burrowin**：Windows 10/11 x64 桌面客户端（独立设备身份，可与 Android 互通）

> **开源公告：Burrow 与 burrowin 的源代码现已公开，采用 GNU General Public License v3.0（GPL-3.0）。**  
> 欢迎安全审计、代码审查、独立构建、提交 Issue 和 Pull Request。源码就在本仓库，不再只是二进制发布页。

> 当前版本仍未经独立安全审计，请勿直接用于高风险场景。

## 下载

| 平台 | 产品 | 当前版本 | 下载 |
|---|---|---|---|
| Android | Burrow | **11.2.5** | [APK](https://github.com/fenglei-archive/Burrow/releases/download/v11.2.5/Burrow-v11.2.5.apk) |
| Windows 10/11 x64 | burrowin | **0.2.4** | [setup.exe](https://github.com/fenglei-archive/Burrow/releases/download/burrowin-v0.2.4/burrowin-v0.2.4-win64-setup.exe) / [便携 zip](https://github.com/fenglei-archive/Burrow/releases/download/burrowin-v0.2.4/burrowin-v0.2.4-win64.zip) |

- Android 10.0.14 起内置更新器：设置 → 检查更新；使用签名更新清单校验。11.2.0 起启动时检查稳定版，发现更新后强制弹窗。
- 更新通道：测试/小版本发布为 GitHub Pre-release，不在 App 内弹更新；正式 Release 在主页强制更新。已安装的旧二进制只能显示自身已有的普通更新提示。
- 全部历史版本：[Releases](https://github.com/fenglei-archive/Burrow/releases)
- 完整更新日志：[CHANGELOG.md](CHANGELOG.md)
- v11.2.5 更新介绍：[RELEASE_NOTES_v11.2.5.md](RELEASE_NOTES_v11.2.5.md)
- v11.2.4 更新介绍：[RELEASE_NOTES_v11.2.4.md](RELEASE_NOTES_v11.2.4.md)
- v11.2.3 更新介绍：[RELEASE_NOTES_v11.2.3.md](RELEASE_NOTES_v11.2.3.md)
- v11.2.2 更新介绍：[RELEASE_NOTES_v11.2.2.md](RELEASE_NOTES_v11.2.2.md)
- v11.2.1 更新介绍：[RELEASE_NOTES_v11.2.1.md](RELEASE_NOTES_v11.2.1.md)
- v11.2.0 更新介绍：[RELEASE_NOTES_v11.2.0.md](RELEASE_NOTES_v11.2.0.md)
- burrowin 0.2.4（Windows）更新介绍：[RELEASE_NOTES_v0.2.4.md](RELEASE_NOTES_v0.2.4.md)
- burrowin 0.2.3（Windows）更新介绍：[RELEASE_NOTES_v0.2.3.md](RELEASE_NOTES_v0.2.3.md)
- burrowin 0.2.2（Windows）更新介绍：[RELEASE_NOTES_v0.2.2.md](RELEASE_NOTES_v0.2.2.md)
- v11.1.0 更新介绍：[RELEASE_NOTES_v11.1.0.md](RELEASE_NOTES_v11.1.0.md)
- 上一个正式版 v11.0.0 更新介绍：[RELEASE_NOTES_v11.0.0.md](RELEASE_NOTES_v11.0.0.md)

## v11.2.0 更新亮点

从 **v11.1.0** 到 **v11.2.0**，重点修复私聊可靠性、延迟和历史状态：

- **私聊长连接**：建立后复用同一 Double Ratchet 会话，连续文本和图片分块不再每条重新握手。
- **重复消息修复**：去掉重复投递线程，outbox 使用稳定 ID，接收端按 ID 与内容兜底去重。
- **并行 outbox**：每个联系人独立 worker，一个离线联系人不阻塞其他会话。
- **已读持久化**：已读状态写回 SQLCipher 的 live/legacy 消息表，重启后不再全部变未读。
- **发送状态**：未收到 ack 的私聊显示“发送中…”，收到后消失；重启后仍保留。
- **单向私聊**：群成员 I2P 地址随加入包、welcome、名册和资料同步。
- **I2P 重启**：设置中可单独重启 I2P 路由和 SAM 会话，不影响 Tor。
- **强制更新**：启动时检查稳定版，发现更新后显示不可关闭的强制更新弹窗；安装 11.2.0 后未来正式版沿用此规则。

完整说明、安全边界和升级注意事项见 [RELEASE_NOTES_v11.2.0.md](RELEASE_NOTES_v11.2.0.md)。

## burrowin 0.2.0 更新亮点

基于 Burrow Android 11.2.0 同步 Windows 桌面端：

- 私聊长连接复用、按联系人并行 outbox、稳定 ID 去重和发送中状态
- Tor / I2P 自动双通道；Windows 包内置 i2pd 3.0.0，设置中可独立重启
- 私聊、群聊和图片均支持 I2P；名片/邀请/名册携带 I2P 地址
- 与 Android 相同的图片压缩、45000 字符分块和合并显示
- 设置、联系人、群组、home 页面适配 I2P 地址与状态

已知限制：Windows 真机 GUI/Tor/i2pd 尚未验证；已加入自动更新器（从 0.2.1 起），未接 SQLCipher、强制更新和离线中继。

## 特性

### Android：Burrow 11.2.0

- **无账号、无中心服务器**：身份密钥在本机生成，不需要手机号或邮箱。
- **端到端加密**：X3DH + Double Ratchet、ChaCha20-Poly1305、消息头认证与定长填充。
- **Tor 洋葱服务**：Android 内置 Tor 与 Snowflake 桥。
- **Tor / I2P 双通道**：群聊、私聊连接可并行尝试 Tor 和 I2P，先连通的通道生效；连接断开后重连会再次尝试两条路径。
- **群聊**：群主设备作为中转节点，成员凭 onion + 指纹邀请加入；群聊和私聊均支持 I2P 地址。
- **图片消息**：图片压缩后分块加密传输，接收端合并展示；群聊和私聊都可用。
- **私聊可靠性**：长连接复用、按联系人并行 outbox、发送中状态和重复消息去重。
- **强制更新**：11.2.0 起启动检查稳定版并强制安装。
- **联系人握手**：添加联系人后可自动发送握手申请，接收端无需提前扫描发起方二维码。
- **独立私聊**：每个人拥有私聊收件箱，直连对方 onion 或 I2P 地址，不经群主。
- **个人私聊节点**：不建群也能添加联系人、一对一聊天。
- **多会话**：会话注册表与会话中心；当前前台只能有一个活动会话，其他已保存加入群通过后台副本同步。
- **多副本同步**：群主签名事件、群密钥加密、Ed25519 校验、群密钥双向 HMAC 鉴权、按来源游标增量拉取。
- **本地加密存储**：SQLCipher 数据库、Keystore 口令包装、旧库迁移与清理、状态 JSON 加密。
- **本机界面**：启动动画、新手引导、通知、每会话免打扰、深浅色、头像裁剪、二维码邀请、剪贴板识别、开机/后台恢复。

### Windows：burrowin 0.1.0

- 独立设备身份，可与 Android 互通。
- 系统托盘、深浅色、单实例、剪贴板邀请、可作群主或成员加入群组。
- Windows 包自带 JRE 17 与 Tor Expert Bundle，解压后双击 `burrowin.bat`；暂未自动更新。

## 安全模型

- 群聊由群主设备中转，**群主可以看到群消息**；群消息会为每个成员分别建立加密通道。
- 私聊直接投递到对方的收件地址；需要双方设备在线/节点运行，没有离线消息服务器。
- 群主需要保持在线；离线成员重连后通过 `welcome` 历史或副本事件补齐。
- Android 更新清单使用独立 Ed25519 密钥签名，客户端内置公钥；更新包还需通过 SHA-256 校验。
- Windows 桌面版是独立身份，不自动同步手机聊天记录。
- I2P 双通道提升的是连通性与可用性；它不改变端到端加密和群主中转的信任模型。
- 真实网络中的 Tor/I2P 引导受网络环境影响；当前不保证所有网络都能连通。

## 验证状态

- Android 11.1.0：正式构建通过 `javac → D8 → aapt → zipalign → apksigner` 全套流程，APK 已签名并通过 v2/v3 校验。
- Android 核心纯 JVM 回归测试覆盖同步鉴权、同步存储、运行时、线协议、事件日志、旧数据导入、会话记录、群事件核心和传输适配器。
- Windows 桌面版：62 项 loopback 端到端测试、21 项 UI 组件测试通过；Linux Xvfb 下做过窗口启动冒烟。
- **尚未在真实 Windows 10/11 机器上测试 GUI、托盘、Tor 引导与防火墙。**
- **Android 与 Windows 的真机互通尚未实测。**

## 仓库结构

```text
.
├── android/                   Android 客户端源码、测试、工具与文档
├── desktop/                   Windows 客户端源码、打包脚本与测试
├── README.md
├── CHANGELOG.md
├── RELEASE_NOTES_v11.1.0.md
├── RELEASE_NOTES_v11.0.0.md
├── LICENSE                    GPL-3.0
└── THIRD_PARTY_NOTICES.md
```

各平台的构建说明：

- Android：[android/docs/BUILDING.md](android/docs/BUILDING.md)
- Windows：[desktop/README.md](desktop/README.md)

## 构建（摘要）

Android 使用 Java 17 与 Android SDK 工具链，不依赖 Gradle：

```bash
cd android
# 先准备 sdk/、sdk-dl/、libs/、tor-aar/ 中的依赖，详见 docs/BUILDING.md
BURROW_KEYSTORE_PASS='<你的签名口令>' \
  bash build.sh 11.1.0 1217 Burrow-v11.1.0.apk
```

Windows 桌面版：

```bash
cd desktop
bash scripts/fetch-dependencies.sh
bash build.sh
```

## 已知限制

- 原型阶段，未经独立安全审计。
- 同一时间只有一个活动前台会话；其他已保存加入群依靠后台副本同步。多群同时在前台连接尚未实现。
- 群主仍为群聊中转节点；群主不保存未连接成员的离线群消息。
- 私聊 outbox 只在发送方进程运行时重试。
- I2P 双通道要求双方启用 I2P，并让邀请中包含可用的 I2P 地址；群主未开启 I2P 时群聊退化为 Tor。
- Windows 桌面版本地文档仍为明文 JSON，未接入 DPAPI；Android 11 的本地社区数据库使用 SQLCipher 加密，但并非所有系统文件都加密。
- 无文件/语音/视频、撤回、完整多设备同步或完整备份 UI。

## 许可证

本项目源代码采用 **GNU General Public License v3.0**，全文见 [LICENSE](LICENSE)。第三方组件与二进制依赖的许可证见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
