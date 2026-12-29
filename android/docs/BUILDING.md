# Burrow Android 构建说明

Burrow Android 使用无 Gradle 的 Java 17 工具链构建。仓库只提交源代码和构建脚本；Android SDK、第三方库、Tor / I2P / Snowflake 二进制和发布签名材料由构建者从上游获取并放在本地目录。

## 环境

- Linux（建议 x86_64 或 arm64）
- JDK 17：`javac`、`jar`
- Android SDK 工具：`aapt`、`apksigner`、`zipalign`
- Python 3
- 构建脚本使用的 Android 平台：
  - `sdk/android-35/android.jar`：编译 `android.jar`（API 35）
  - `sdk/android-12/android.jar`：`aapt` 链接资源使用的平台 jar
- D8 运行时：`sdk-dl/r8-9.6.3.jar`

## 依赖目录

`build.sh` 约定的本地路径：

```text
sdk/android-35/android.jar
sdk/android-12/android.jar
sdk-dl/r8-9.6.3.jar
sdk-dl/bcprov-jdk18on-1.78.1.jar
sdk-dl/json-20240303.jar
libs/zxing-core-3.5.3.jar
libs/sqlcipher-android-4.7.2.jar
libs/androidx-sqlite-2.2.0.jar
libs/libsqlcipher-arm64.so
libs/libi2pd.so
libs/snowflake-client-arm64
libs/tor-sources.jar
tor-aar/jni/arm64-v8a/libtor.so
```

用途说明：

- `bcprov`：X25519 / Ed25519 / ChaCha20-Poly1305
- `zxing-core`：二维码生成
- `sqlcipher-android` + `androidx-sqlite` + `libsqlcipher-arm64.so`：加密数据库
- `tor-sources.jar` + `libtor.so`：内置 Tor
- `libi2pd.so`：内置 i2pd 路由
- `snowflake-client-arm64`：Snowflake 桥
- `json`：JSON 解析

第三方二进制请从对应项目的正式发布渠道获取，并遵守各自许可证。`libs/tor-sources.jar` 内含 jtorctl 源码，构建脚本会解压后重新编译。

## 构建正式 APK

```bash
cd android

BURROW_KEYSTORE_PASS='<签名口令>' \
BURROW_KEY_PASS='<密钥口令，通常与签名口令相同>' \
bash build.sh 11.0.0 1205 Burrow-v11.0.0.apk
```

可选环境变量：

- `BURROW_KEYSTORE`：keystore 路径，默认 `build/release.keystore`
- `BURROW_KEY_ALIAS`：别名，默认 `securechat`
- `BURROW_KEYSTORE_PASS`：签名口令（必填）
- `BURROW_KEY_PASS`：密钥口令，未设置时等于 `BURROW_KEYSTORE_PASS`

若指定的 keystore 不存在，构建脚本会创建一把新的自签名密钥。贡献者请使用自己的测试密钥；正式发布密钥由项目维护者保管，不进入仓库。不要提交 keystore、口令或 GitHub Token。

构建步骤：

1. 编译 jtorctl
2. 编译 `TorService`
3. 编译应用与 i2pd JNI 桥
4. D8 生成 DEX
5. `aapt` 打包资源
6. 写入原生库并组装 APK
7. zipalign 与 apksigner 签名

## 测试

核心纯 JVM 测试位于 `tests/`，覆盖同步鉴权、同步存储、同步运行时、SyncWire、事件日志、旧数据导入、会话记录、群事件核心和传输适配器。测试使用 Java 17 编译，不依赖 Android 设备。

## 发布

`tools/release.py` 用于创建 GitHub Release、上传 APK 和 `update.json`。更新清单使用独立 Ed25519 密钥签名，客户端内置对应公钥并通过 SHA-256 校验 APK。发布密钥、GitHub Token 和 keystore 均不随源码分发。

## 许可证

源代码采用 GPL-3.0，详见仓库根目录 [LICENSE](../../LICENSE)。
