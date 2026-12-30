# Burrow / burrowin

**无账号、端到端加密、Tor / I2P 双通道的自托管聊天。**

- **Burrow**：Android 手机客户端（包名 `org.securechat.mobile`）
- **burrowin**：Windows 10/11 x64 桌面客户端（独立设备身份，可与 Android 互通）

> 当前仍为原型阶段，未经独立安全审计，请勿用于高风险场景。

## 下载

| 平台 | 产品 | 当前版本 | 下载 |
|---|---|---|---|
| Android | Burrow | 10.0.14 | [APK](https://github.com/fenglei-archive/Burrow/releases/download/v10.0.14/Burrow-v10.0.14.apk) |
| Windows 10/11 x64 | burrowin | 0.2.4 | [win64 zip](https://github.com/fenglei-archive/Burrow/releases/download/burrowin-v0.2.4/burrowin-v0.2.4-win64.zip) |

- Android 11.2.0 起内置更新器：设置 → 检查更新；使用签名更新清单校验。
- burrowin Windows 包自带 JRE 17 与 Tor Expert Bundle，解压后双击 `burrowin.bat`；暂未自动更新。
- 全部历史版本：[Releases](https://github.com/fenglei-archive/Burrow/releases)
- 完整更新日志：[CHANGELOG.md](CHANGELOG.md)

## 特性

- **无账号、无中心服务器**：身份密钥在本机生成，不需要手机号或邮箱
- **端到端加密**：X3DH + Double Ratchet、ChaCha20-Poly1305、消息头认证与定长填充
- **Tor / I2P**：Android 与 Windows 均支持 Tor/I2P 双通道；Windows 随包 Tor 和 i2pd
- **群聊**：群主设备作为中转节点，成员凭 onion + 指纹邀请加入
- **独立私聊**：每个人有私聊收件箱端口 9001，直连对方 onion，不经群主
- **个人私聊节点**：不建群也能添加联系人、一对一聊天
- **本地持久化**：联系人、会话、历史与 outbox 重试
- **Android**：通知、每会话免打扰、深浅色、头像裁剪、剪贴板邀请、开机/后台恢复
- **Windows**：系统托盘、深浅色、单实例、图片、长连接私聊、I2P、可作群主或成员加入群组

## 安全模型

- 群聊由群主设备中转，**群主可以看到群消息**；群消息会为每个成员分别建立加密通道。
- 独立私聊直接投递到对方的 `.onion:9001`；**需要双方设备在线/节点运行**，没有离线消息服务器。
- 群主需要保持在线；离线成员重连后通过 `welcome` 历史补齐。
- Android 更新清单使用独立 Ed25519 密钥签名，客户端内置公钥；更新包还需通过 SHA-256 校验。
- Windows 桌面版是独立身份，不自动同步手机聊天记录；本地文档为明文 JSON，未接入 DPAPI。
- 真实网络中的 Tor 引导受网络环境影响；当前不保证所有网络都能连通。

## 验证状态

- 加密协议测试：83 项通过
- Windows 桌面版：协议 83、loopback 62、假 SAM I2P 17、UI/图片 25 项通过
- **尚未在真实 Windows 10/11 机器上测试 GUI、托盘、Tor 引导与防火墙**
- **Android 与 Windows 的真机互通尚未实测**，需测试者按各自 README 验证

## 仓库说明

- 本仓库当前用于发布二进制版本、更新清单与更新日志
- 源码与正式许可证（LICENSE）暂未上传；当前默认保留所有权利

## 已知限制

- 原型阶段，未经独立安全审计
- 桌面端只维护一个当前群；群主不保存未连接成员的离线群消息
- 私聊 outbox 只在发送方进程运行时重试
- 无文件/语音/视频、撤回、多设备同步、二维码或完整备份 UI
- 本地密钥与聊天记录未做系统密钥库加密
