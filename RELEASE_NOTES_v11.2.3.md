# Burrow 11.2.3 正式版热修复

**检查更新与 APK 下载改走 Tor，修复直连 GitHub 超时**

- 发布日期：2026-12-30
- 版本名：`11.2.3`
- 版本号：`1233`
- 最低系统：Android 8.0（API 26）
- 架构：`arm64-v8a`

## 修复内容

旧更新器直接用系统网络访问 `github.com`。在网络受限环境下会出现：

```text
failed to connect to github.com ... after 15000ms
```

本版本：

- Tor 就绪后把当前 SOCKS 端口提供给更新器
- 更新检查和 APK 下载优先走 Tor SOCKS
- Tor 通道失败时回退直连
- Tor 就绪时若启动检查失败过，自动再检查一次
- 继续保留 Ed25519 更新清单签名、APK SHA-256 校验和强制更新弹窗
- 不改变更新源和签名公钥

## 版本状态

- 11.2.3 为当前正式版，versionCode 1233
- 11.2.2 的创建/切换会话热修复继续保留
- Windows 版最新仍为 `burrowin 0.2.3`

## 验证

- 协议回归：83 项通过
- APK 构建、zipalign、apksigner v2/v3 校验通过

## 下载与校验

- APK：`Burrow-v11.2.3.apk`
- SHA-256：`6896585ed5d75c23a4365bfdb8a014fcb8af6e82b46710978c5ed738add125ac`
- 下载地址：<https://github.com/fenglei-archive/Burrow/releases/tag/v11.2.3>
