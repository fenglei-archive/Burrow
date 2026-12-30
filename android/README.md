# Burrow Android 11.2.5

Burrow Android 客户端源码。无账号、端到端加密、内置 Tor 与 I2P 的自托管聊天应用。

- 包名：`org.securechat.mobile`
- 版本：`11.2.5`（versionCode `1235`）
- 最低系统：Android 8.0（API 26）
- 架构：`arm64-v8a`
- 许可证：GPL-3.0（项目根目录 [LICENSE](../LICENSE)）

## 文档

- [v11.2.5 发行说明](../RELEASE_NOTES_v11.2.5.md)
- [构建说明](docs/BUILDING.md)
- [更新日志](CHANGELOG.md)
- [社区协议架构](docs/COMMUNITY_ARCHITECTURE.md)
- 主仓库：[fenglei-archive/Burrow](https://github.com/fenglei-archive/Burrow)

## 源码结构

```text
app/          Android 应用源码与资源
  java/       Java 源码（UI、控制器、同步、数据库、crypto、传输）
  res/        资源与图标
  assets/     内置 Tor/I2P 配置与证书
tests/        纯 JVM 回归测试
tools/        发布脚本
docs/         架构与构建文档
build.sh      无 Gradle 构建脚本
```

## 构建

需要 Java 17、Android SDK 平台 jar、`aapt`、`apksigner`、`zipalign` 以及第三方加密/数据库/Tor/I2P 依赖。完整依赖列表与放置路径见 [docs/BUILDING.md](docs/BUILDING.md)。

```bash
cd android
BURROW_KEYSTORE_PASS='<你的签名口令>' \
  bash build.sh 11.2.5 1235 Burrow-v11.2.5.apk
```

构建脚本不会从仓库读取发布签名私钥；发布签名材料由维护者单独保管。

## 主要能力

- X3DH + Double Ratchet 端到端加密
- 内置 Tor / Snowflake 桥，Tor / I2P 自动双通道
- 群聊与独立私聊，群主中转、群消息逐成员加密
- 群聊/私聊图片消息，自动压缩、分块加密传输与合并显示
- 添加联系人自动握手，支持单方发起私聊与重新发送握手申请
- 多会话注册表、会话中心与后台副本同步
- SQLCipher 数据库与 Keystore 口令保护
- 启动动画、新手引导、二维码 / 剪贴板邀请
- 私聊长连接复用、按联系人并行 outbox、发送状态提示
- Tor / I2P 平级双通道、双向回退；启动自动检查稳定版，强制更新弹窗

## 安全边界

本版本仍未经独立安全审计。同一时间只有一个活动前台会话；已保存的加入群会在后台同步副本。群主仍为中转节点并可看到群消息。详见发行说明中的“已知限制”。

## 许可证

源代码采用 GNU General Public License v3.0，详见 [LICENSE](../LICENSE)。第三方组件说明见 [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md)。
