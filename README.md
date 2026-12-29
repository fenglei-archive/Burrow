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
| Android | Burrow | **11.0.0** | [APK](https://github.com/fenglei-archive/Burrow/releases/download/v11.0.0/Burrow-v11.0.0.apk) |
| Windows 10/11 x64 | burrowin | 0.1.0 | [win64 zip](https://github.com/fenglei-archive/Burrow/releases/download/burrowin-v0.1.0/burrowin-v0.1.0-win64.zip) |

- Android 10.0.14 起内置更新器：设置 → 检查更新；使用签名更新清单校验。
- 更新通道：测试/小版本发布为 GitHub Pre-release，不在 App 内弹更新；正式 Release 才在主页弹窗提示。
- 全部历史版本：[Releases](https://github.com/fenglei-archive/Burrow/releases)
- 完整更新日志：[CHANGELOG.md](CHANGELOG.md)
- v11.0.0 更新介绍：[RELEASE_NOTES_v11.0.0.md](RELEASE_NOTES_v11.0.0.md)

## v11.0.0 更新亮点

从上一个正式版 **v10.0.22** 到 **v11.0.0**，Android 客户端完成了一次架构级升级：

- **本地数据加密**：SQLCipher 全库加密、Android Keystore 包装数据库口令、旧明文数据库自动迁移；群聊/私聊状态 JSON 也接入加密。
- **多会话基础**：会话注册表、会话中心、已保存会话切换；已保存的加入群在后台同步副本。
- **多副本同步**：签名事件、Ed25519 校验、群密钥 AEAD 加密、副本双向 HMAC 鉴权、持久化游标和后台增量拉取。
- **Tor / I2P 自动双通道**：群聊和私聊都可以同时尝试 Tor 与 I2P，先连通用先成功；失败自动切换。
- **I2P 正式化**：内置 i2pd 路由，不再需要另装 Java I2P / i2pd；名片、二维码、群邀请和剪贴板都支持 Tor + I2P 地址。
- **界面与新手体验**：启动动画、首次使用引导、简化入口、分组设置页和随屏帮助。

完整说明、安全边界和升级注意事项见 [RELEASE_NOTES_v11.0.0.md](RELEASE_NOTES_v11.0.0.md)。

## 特性

### Android：Burrow 11.0.0

- **无账号、无中心服务器**：身份密钥在本机生成，不需要手机号或邮箱。
- **端到端加密**：X3DH + Double Ratchet、ChaCha20-Poly1305、消息头认证与定长填充。
- **Tor 洋葱服务**：Android 内置 Tor 与 Snowflake 桥。
- **Tor / I2P 双通道**：群聊、私聊连接可并行尝试 Tor 和 I2P，先连通的通道生效；连接断开后重连会再次尝试两条路径。
- **群聊**：群主设备作为中转节点，成员凭 onion + 指纹邀请加入；群聊和私聊均支持 I2P 地址。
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

- Android 11.0.0：正式构建通过 `javac → D8 → aapt → zipalign → apksigner` 全套流程，APK 已签名并通过 v2/v3 校验。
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
  bash build.sh 11.0.0 1205 Burrow-v11.0.0.apk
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
