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
| Android | Burrow | **11.1.0** | [APK](https://github.com/fenglei-archive/Burrow/releases/download/v11.1.0/Burrow-v11.1.0.apk) |
| Windows 10/11 x64 | burrowin | 0.1.0 | [win64 zip](https://github.com/fenglei-archive/Burrow/releases/download/burrowin-v0.1.0/burrowin-v0.1.0-win64.zip) |

- Android 10.0.14 起内置更新器：设置 → 检查更新；使用签名更新清单校验。
- 更新通道：测试/小版本发布为 GitHub Pre-release，不在 App 内弹更新；正式 Release 才在主页弹窗提示。
- 全部历史版本：[Releases](https://github.com/fenglei-archive/Burrow/releases)
- 完整更新日志：[CHANGELOG.md](CHANGELOG.md)
- v11.1.0 更新介绍：[RELEASE_NOTES_v11.1.0.md](RELEASE_NOTES_v11.1.0.md)
- 上一个正式版 v11.0.0 更新介绍：[RELEASE_NOTES_v11.0.0.md](RELEASE_NOTES_v11.0.0.md)

## v11.1.0 更新亮点

从上一个正式版 **v11.0.0** 到 **v11.1.0**，Android 客户端补充了日常聊天所需的关键功能并修复了一组稳定性问题：

- **图片消息**：群聊和私聊支持发送图片，自动压缩、分块加密传输、接收合并、缩略图与点击查看大图。
- **主动握手**：添加联系人自动发送握手申请，不再需要双方互相扫码；聊天菜单支持重新发送。
- **会话稳定性**：修复切换会话、Tor 启动中关闭节点、`ForegroundServiceDidNotStartInTimeException` 等闪退问题。
- **并发握手修复**：OPK bundle 增加短时预留，修复 `unknown one-time prekey id` 和“no ack”重试；图片连续发送更稳定。
- **延迟与通知**：消息按发送时间排序；通知使用原始时间，超过 5 分钟的旧消息只计未读；缩短重试和副本同步周期。
- **滚动修复**：聊天页上滑查看旧消息时不再被刷新拉回最底部。
- **I2P 稳定性**：SAM 会话 ID 随机化并加入启动重试。

完整说明、安全边界和升级注意事项见 [RELEASE_NOTES_v11.1.0.md](RELEASE_NOTES_v11.1.0.md)。

## 特性

### Android：Burrow 11.1.0

- **无账号、无中心服务器**：身份密钥在本机生成，不需要手机号或邮箱。
- **端到端加密**：X3DH + Double Ratchet、ChaCha20-Poly1305、消息头认证与定长填充。
- **Tor 洋葱服务**：Android 内置 Tor 与 Snowflake 桥。
- **Tor / I2P 双通道**：群聊、私聊连接可并行尝试 Tor 和 I2P，先连通的通道生效；连接断开后重连会再次尝试两条路径。
- **群聊**：群主设备作为中转节点，成员凭 onion + 指纹邀请加入；群聊和私聊均支持 I2P 地址。
- **图片消息**：图片压缩后分块加密传输，接收端合并展示；群聊和私聊都可用。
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
