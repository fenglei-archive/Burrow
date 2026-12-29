# burrowin 0.2.3 发布说明

- 发布日期：2026-12-29
- 产品名：burrowin（Windows 10/11 x64 桌面客户端）
- 发行包：`burrowin-v0.2.3-win64.zip`
- 版本号：`0.2.3`
- 对应 Android：Burrow 11.2.0

## 这一版

burrowin 0.2.3 以 Android 11.2.0 的协议与可靠性实现为基准，补齐桌面端最影响日常聊天的部分。

### 私聊可靠性

- 私聊建立后复用同一条 Double Ratchet 长连接，连续文本和图片分块不再每条重新握手
- 按联系人并行 outbox worker；一个离线联系人不阻塞其他联系人
- 单次连接 / ack 超时缩短到 15 秒
- 稳定 outbox ID 与接收端按消息 ID 去重
- 未收到 ack 的私聊和图片分块显示“发送中…”
- 已读状态继续保存在本机 `dm_local.json`

### I2P

- 新增 I2P SAM v3 客户端和 I2P 收件箱
- 私聊可仅凭 I2P 地址添加；Tor / I2P 为平级通道，同时竞速，谁先连通用谁，失败时互相回退
- 群主可通过 I2P 接受成员加入，成员可使用 I2P 加入群组
- 名片、群邀请、群名册、welcome 均携带 I2P 地址
- Windows 发行包内置 i2pd 3.0.0
- 设置中可启用/关闭 I2P、配置 SAM 地址/端口，并独立重启 I2P 路由
- I2P 不可用时不影响 Tor 私聊和群聊

### 图片与界面

- 与 Android 11.2.0 相同的 JPEG 压缩、`45000` 字符分块、接收合并显示
- 聊天工具栏新增“图片”按钮
- 图片分块未完成时显示接收占位
- 私聊/群聊气泡显示发送中状态
- 主页增加 I2P B32 地址；联系人详情和加入群组窗口支持 I2P 地址
- 设置页新增 I2P 配置页

## 自动更新器

- 设置 → 检查更新：查询 GitHub 最新 Windows Release（`burrowin-v*`），比较版本
- 发现新版本后提示下载并更新；下载 zip 后读取同 Release 的 SHA256SUMS 并校验
- 解压到数据目录，退出前生成临时 `cmd` 脚本；脚本等待旧进程退出后替换安装目录并重启 `burrowin.bat`
- 启动 6 秒后会自动静默检查一次；没有新版本时不打扰
- 不替代 Windows 签名安装器，更新依赖 GitHub Release 资产；首次从 0.2.0 升级到 0.2.3 需要手动下载，之后才进入自动更新链

## EXE 与安装包

- 便携包新增 `burrowin.exe`：原生 Windows EXE 启动器，双击后无控制台启动内置 JRE
- 新增 `burrowin-v0.2.3-win64-setup.exe`：NSIS 安装程序
  - 默认安装到 `%LOCALAPPDATA%\Programs\burrowin`
  - 创建开始菜单和桌面快捷方式
  - 提供卸载程序，卸载时保留 `%APPDATA%\burrowin` 用户数据
- 便携 zip 仍可解压后直接运行；`burrowin.bat` 保留为兼容入口
- 自动更新仍下载 zip、校验 SHA-256 并替换安装目录

## 验证

- 密码学协议向量：83 项通过
- Loopback 私聊/群聊/持久化：62 项通过
- 假 SAM I2P 私聊/群聊端到端：17 项通过
- UI 组件与图片/名片解析：25 项通过
- Windows 自包含 zip 构建通过，包含 JRE、Tor、i2pd

## 已知限制

- 尚未在真实 Windows 10/11 机器上验证 GUI、Tor、i2pd、系统托盘和防火墙提示
- 未做代码签名和 MSIX；SmartScreen 可能提示
- 没有中央离线消息服务器；对方离线时消息在本机 outbox 等待
- 未接入 Android 11.2.0 的启动强制更新和 SQLCipher；桌面端使用本机 JSON 持久化
- 没有文件/语音/视频、撤回、已读回执、多设备同步、二维码或自动更新安装器
- 当前只有一个活动群组；本地密钥和聊天记录未接 Windows DPAPI
- 协议未经独立安全审计


## 下载与校验

- 便携包：`burrowin-v0.2.3-win64.zip`
- 安装程序：`burrowin-v0.2.3-win64-setup.exe`
- zip SHA-256：`6e5818caec2998c96a22c9b69802e3b2900f4bfc419e1e23a406cd4b219ea3fd`
- setup SHA-256：`4f08cb613abb4426f91a1e7ba20da8014b3e95ffffa6d5922f28b826face2338`
- 下载地址：<https://github.com/fenglei-archive/Burrow/releases/tag/burrowin-v0.2.3>
