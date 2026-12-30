# burrowin 0.2.4 发布说明

- 发布日期：2026-12-30
- 产品名：burrowin（Windows 10/11 x64 桌面客户端）
- 版本号：`0.2.4`
- 对应 Android：Burrow 11.2.4

## 这一版

- Windows 更新检查与 zip 下载优先使用当前 Tor 的本地 SOCKS 端口
- Tor 不可用或失败时自动回退直连
- Tor 就绪后自动补查一次更新，覆盖启动时节点尚未就绪的情况
- 更新检查、下载、`SHA256SUMS` 校验和自动替换安装目录保持原有流程
- 保留 0.2.3 的 Tor/I2P 平级双通道、图片、长连接私聊和发送状态

## 已知限制

- 尚未在真实 Windows 10/11 机器上验证 GUI、Tor、i2pd、系统托盘和自动替换
- 未做代码签名和 MSIX；SmartScreen 可能提示
- 没有中央离线消息服务器；对方离线时消息在本机 outbox 等待
- 未接入 Android 的启动强制更新和 SQLCipher；桌面端使用本机 JSON 持久化
- 协议未经独立安全审计

## 下载与校验

- 便携包：`burrowin-v0.2.4-win64.zip`
- 安装程序：`burrowin-v0.2.4-win64-setup.exe`
- zip SHA-256：`2be7dfd00dd593055ad603090d0b277b7b789ed1c701407d652f2e4e2dc4293f`
- setup SHA-256：`de45e749d79e6aa4d37e2e65ac0d4dc13be99bfcd7b91e5a5da78cc34275f370`
- 下载地址：<https://github.com/fenglei-archive/Burrow/releases/tag/burrowin-v0.2.4>
