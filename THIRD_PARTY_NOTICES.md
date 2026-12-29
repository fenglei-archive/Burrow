# Third-Party Notices / 第三方组件说明

Burrow 的源代码采用 GPL-3.0。项目使用或随 APK/Windows 包分发的第三方组件保留其各自许可证；本文件是概览，具体条款以各上游项目随附的许可证为准。

## Android 及共享协议组件

| 组件 | 用途 | 许可证（以上游为准） |
|---|---|---|
| Bouncy Castle `bcprov-jdk18on` | X25519 / Ed25519 / ChaCha20-Poly1305 | Bouncy Castle License（MIT 风格） |
| ZXing Core | 二维码生成 | Apache License 2.0 |
| SQLCipher / `sqlcipher-android` | 全库加密 | BSD 风格 / SQLCipher Community Edition（见上游） |
| AndroidX SQLite | SQLite 接口适配 | Apache License 2.0 |
| Tor / `tor-android` | 洋葱服务与 SOCKS 传输 | Tor 为 BSD 风格；`tor-android` 见 Guardian Project 上游许可证 |
| jtorctl | Tor 控制端口客户端 | 见 `libs/tor-sources.jar` 内源码与上游许可证 |
| i2pd (`libi2pd.so`) | 内置 I2P 路由 | BSD 风格 |
| Snowflake client | Tor Snowflake 桥 | BSD 风格 / Tor Project 上游许可证 |
| `org.json` | JSON 解析 | 见 JSON-java 上游许可证 |
| R8 / D8 | DEX 编译工具（仅构建时使用） | Apache License 2.0 |
| Android SDK 平台 jar | 编译工具（不随仓库分发） | Android SDK License |

## Windows 桌面组件

| 组件 | 用途 | 许可证（以上游为准） |
|---|---|---|
| FlatLaf | Swing 外观 | Apache License 2.0 |
| Bouncy Castle | 加密协议 | Bouncy Castle License |
| org.json | JSON 解析 | 见 JSON-java 上游许可证 |
| Eclipse Temurin JRE 17 | Windows 随包运行时 | GPL-2.0 with Classpath Exception（见 Adoptium） |
| Tor Expert Bundle | Windows 随包 Tor | BSD 风格（见 Tor Project） |

## 说明

- 仓库的 `android/libs/`、`android/sdk/`、`android/sdk-dl/`、`android/tor-aar/`、`desktop/libs/` 和 `desktop/windows-runtime/` 目录不随源码提交这些第三方二进制；使用方需从上游获取，并遵守对应许可证。
- 第三方商标和设备名称归其各自权利人所有。
- 如发现遗漏或需要补充的声明，请通过仓库 Issue 提供组件名称、版本和许可证信息。
