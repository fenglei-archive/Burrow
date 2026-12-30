# Burrow 更新日志

## Burrow 11.2.5（2026-12-30，正式版热修复）

修复强制更新弹窗没有“立即更新”按钮：

- 更新说明改为最大高度可滚动区域，长文本不会把底部按钮挤出屏幕
- 说明截断到 500 字以内，并保留滚动
- “立即更新”按钮设置最小宽度并固定在底部按钮行
- 完整说明见 [RELEASE_NOTES_v11.2.5.md](RELEASE_NOTES_v11.2.5.md)

## Burrow 11.2.4 / burrowin 0.2.4（2026-12-30，正式版）

性能与稳定性改进：

- Android 停止/切换会话不再等待 i2pd 端口释放；旧 worker 用 epoch 隔离；UI 刷新合并为 120ms 并跳过未变化页面的整页重建
- Windows 更新检查与 zip 下载优先走 Tor SOCKS，失败回退直连；Tor 就绪后自动补查一次
- Android 11.2.4：versionCode 1234；Windows 0.2.4：安装程序与便携包均已提供
- 完整说明：[RELEASE_NOTES_v11.2.4.md](RELEASE_NOTES_v11.2.4.md) / [RELEASE_NOTES_v0.2.4.md](RELEASE_NOTES_v0.2.4.md)

## Burrow 11.2.3（2026-12-30，正式版热修复）

修复检查更新与下载 APK 直连 GitHub 超时：

- 更新检查优先走当前 Tor 的本地 SOCKS 端口
- APK 下载走 Tor 并保留直连回退
- Tor 就绪后自动补查更新
- 保留 Ed25519 签名、APK SHA-256 校验和强制更新
- 完整说明见 [RELEASE_NOTES_v11.2.3.md](RELEASE_NOTES_v11.2.3.md)

## Burrow 11.2.2（2026-12-30，正式版热修复）

修复首次进入/创建会话时被“先重置会话”阻塞：

- `+` 菜单始终提供创建群聊、加入群聊、开启私聊；已有节点时改为确认“停止当前并继续”
- 新手引导、扫码入群、识别人群邀请统一使用切换确认
- 切换保留聊天记录和联系人
- v11.2.1 已改为预发布；v11.2.2 为当前正式版
- 完整说明见 [RELEASE_NOTES_v11.2.2.md](RELEASE_NOTES_v11.2.2.md)

## Burrow 11.2.1（2026-12-30，正式版）

从 **v11.2.0** 到 **v11.2.1**，Tor 与 I2P 改为平级通道，并修复非聊天页滚动：

- 启动时 Tor/I2P 任一就绪即可；群成员不再先等 Tor；连接同时竞速，谁先连通用谁，失败时互相回退
- 主界面显示 Tor 与 I2P 两条平级状态、两条地址和“谁先连通就用谁”
- 非聊天页面收到状态刷新时保持滚动位置；只有切换页面才回到顶部
- I2P SAM 启动重试提升到 90 秒；切换/重置时停止旧 i2pd 并等待 SAM 端口释放
- 完整说明见 [RELEASE_NOTES_v11.2.1.md](RELEASE_NOTES_v11.2.1.md)

## burrowin 0.2.3（Windows 桌面版，2026-12-30）

Tor 与 I2P 改为平级通道：

- 私聊和群组连接同时尝试 Tor / I2P，谁先完成连接就用谁
- 一条通道失败时，另一条作为对方的回退
- Windows 不再固定先尝试 Tor
- 与 Android 11.2.1-rc.2 的“任一通道就绪即可”语义保持一致
- 完整说明见 [RELEASE_NOTES_v0.2.3.md](RELEASE_NOTES_v0.2.3.md)

## burrowin 0.2.2（Windows 桌面版，2026-12-29）

从 **burrowin 0.2.1** 到 **0.2.2**，补上可直接双击的 EXE 和安装程序：

- 便携 zip 新增原生 `burrowin.exe` 启动器，双击无控制台启动内置 JRE
- 新增 `burrowin-v0.2.2-win64-setup.exe` NSIS 安装程序
- 默认安装到 `%LOCALAPPDATA%\Programs\burrowin`，创建开始菜单/桌面快捷方式和卸载项
- 卸载保留 `%APPDATA%\burrowin` 用户数据
- 自动更新继续使用 zip + SHA-256；0.2.1 用户可自动升级到 0.2.2
- 详细说明见 [RELEASE_NOTES_v0.2.2.md](RELEASE_NOTES_v0.2.2.md)

## burrowin 0.2.1（Windows 桌面版，2026-12-29）

从 **burrowin 0.2.0** 到 **0.2.1**，补上 Windows 自动更新器：

- 启动 6 秒后静默检查 GitHub 最新 `burrowin-v*` Release；设置页可手动检查
- 发现新版本提示下载；读取同 Release 的 `SHA256SUMS` 并校验 zip
- 下载解压后生成临时 `cmd` 脚本，等待旧进程退出，替换安装目录并重启
- 更新依赖 GitHub Release 资产；从 0.2.0 首次升级到 0.2.1 需手动下载，之后进入自动更新链
- 版本号 0.2.1；完整说明见 [RELEASE_NOTES_v0.2.1.md](RELEASE_NOTES_v0.2.1.md)

## burrowin 0.2.0（Windows 桌面版，2026-12-29）

从 **burrowin 0.1.0** 到 **0.2.0**，以 Android 11.2.0 为基准补齐桌面端：

- 私聊长连接复用、按联系人并行 outbox、15 秒超时、稳定 ID 去重和发送中状态
- I2P SAM 私聊/群聊和 Tor 回退；Windows 包内置 i2pd 3.0.0
- 群成员、名片、群邀请和 welcome/roster 同步 I2P 地址
- 图片消息 JPEG 压缩、45000 字符分块、合并显示和发送状态
- 设置页 I2P 开关、SAM 地址/端口、独立重启 I2P
- 已验证：协议 83、loopback 62、假 SAM I2P 17、UI/图片 25
- 已知限制：Windows 真机未验证；未接 SQLCipher、自动强制更新和离线中继

完整说明见 [RELEASE_NOTES_v0.2.0.md](RELEASE_NOTES_v0.2.0.md)。

## Burrow 11.2.0（2026-12-29，正式版）

从 **v11.1.0** 到 **v11.2.0**。完整发行说明见
[RELEASE_NOTES_v11.2.0.md](RELEASE_NOTES_v11.2.0.md)。

- **已读持久化**：已读状态写回 live_messages / legacy_messages 的 read_flag，群主历史同步更新；重启后不再全部变未读。
- **私聊可靠性**：修复单条消息重复投递和接收端重复显示；稳定 outbox ID、接收端幂等去重、按发送者/时间/正文兜底去重。
- **私聊延迟**：建立后可复用同一 Double Ratchet 长连接；按联系人并行 outbox worker；连接/确认超时从 30 秒降到 15 秒；自动回退 Tor/I2P。
- **状态反馈**：私聊消息未收到 ack 前显示“发送中…”；重启后未完成 outbox 仍保留状态。
- **地址同步**：群成员 I2P 地址随加入包、welcome、名册和资料同步；修复单向可见。
- **I2P**：设置中增加独立“重启 I2P 路由”按钮；节点运行时重建内置路由与 SAM 会话，不影响 Tor。
- **输入与滚动**：修复键盘弹出后输入框遮挡和聊天页滚动位置问题。
- **强制更新**：11.2.0 启动时立即检查 GitHub 稳定版；发现新版本显示不可关闭的强制更新弹窗，下载并安装后才能继续。后续正式版沿用此规则。

兼容性：Android 8.0+，`arm64-v8a`，版本号 1225，可直接覆盖 11.1.0 及旧正式版。已知边界：无离线消息中继；已安装的旧版二进制只能收到其自身更新器的普通提示，无法远程改成强制弹窗；安装 11.2.0 后未来正式版强制更新才生效。

## Burrow 11.1.0（2026-12-29，正式版）

从 **v11.0.0** 到 **v11.1.0**。完整发行说明见
[RELEASE_NOTES_v11.1.0.md](RELEASE_NOTES_v11.1.0.md)。

- **图片消息**：群聊与私聊支持发送图片；自动压缩为 JPEG、分块加密传输、接收端合并、缩略图与点击查看大图；分块在后台串行发送并缓存解码结果。
- **主动握手**：添加联系人自动打开聊天并发送握手申请；对方在线收到后自动建立联系人，无需双方互相扫码；聊天菜单可重新发送。修复仅 I2P 地址可回复。
- **会话稳定性**：修复切换会话、Tor 启动中关闭节点、`ForegroundServiceDidNotStartInTimeException`；Tor 服务每次 onStartCommand 确保前台，显式 dataSync 类型；旧 worker 代际隔离；切换时等待旧 Tor 退出。
- **并发握手修复**：OPK bundle 短时预留，避免并发请求使用同一个一次性预密钥，修复 `unknown one-time prekey id` 与“no ack”。
- **延迟与通知**：消息按发送时间排序；会话摘要取最大时间戳；通知显示原消息时间，超过 5 分钟的旧消息只计未读；缩短 outbox、群重连与副本同步周期。
- **滚动修复**：聊天页上滑阅读旧消息时保持滚动位置，不再被刷新拉回底部。
- **I2P 稳定性**：SAM 会话 ID 改为随机 UUID，并增加启动重试。

兼容性：Android 8.0+，`arm64-v8a`，版本号 1217，可直接覆盖旧正式版。当前边界：无中央离线消息服务器、前台单活动会话、群主中转；视频/文件/语音尚未加入。

## Burrow 11.0.0（2026-12-29，正式版）

从上一个正式版 **v10.0.22** 到 **v11.0.0** 的一次架构级更新。完整发行说明见
[RELEASE_NOTES_v11.0.0.md](RELEASE_NOTES_v11.0.0.md)。

- **安全存储**：SQLCipher 全库加密；Android Keystore AES-GCM 包装数据库口令；旧明文数据库自动迁移与后续清理；群聊/私聊状态 JSON 加密；群密钥和群签名公钥受保护。
- **多会话基础**：数据库 v5 会话注册表；会话中心可查看并切换已保存的 host/join/solo 会话；会话配置和活动会话持久化；重启后可恢复。当前前台仍为单活动会话。
- **副本同步**：SyncWire v1、事件日志、主机签名事件、Ed25519 校验、群密钥 AEAD 加密、群密钥分发、同步端点双向 HMAC 鉴权、按来源游标增量拉取、后台副本同步与事件投影。
- **数据可靠性**：补齐迁移到实时镜像之间的消息缺口；群主历史读取切换到新数据库；欢迎历史写入实时消息表并去重；私聊 outbox 数据库化并支持跨重启恢复。
- **Tor / I2P 自动双通道**：内置 i2pd 3.0.0 路由与内部 SAM；群聊和私聊均可并行尝试 Tor 与 I2P，先连通的通道生效；失败自动切换；群主可接受 I2P 成员连接；群 I2P 地址写入会话配置。
- **地址与邀请**：名片、私聊二维码、群邀请和复制文本同时携带 Tor + I2P；I2P 地址在个人页与首页显示；剪贴板可识别 Tor、指纹、完整 I2P 地址和 `.b32.i2p`。
- **界面与新手体验**：启动动画、首次使用引导、首页“?”帮助、设置分组、会话中心入口、简化按钮文案、移除实验标签。
- **修复**：I2P 启停代际竞态与状态刷新、内置路由启动阶段诊断、SAM 超时、迁移完成后的消息缺口、会话切换时的旧线程重叠、旧库迁移备份与回滚。
- **开源**：Burrow / burrowin 源码以 GPL-3.0 公开。

兼容性：Android 8.0+，`arm64-v8a`，版本号 1205；可直接覆盖旧正式版。已知限制：同一时间只有一个活动前台会话；群主仍为中转节点；网络引导受外部环境影响；未经独立安全审计。

## Burrow v11 alpha.28（11.0.0-alpha.28，预发布）

Burrow v11 alpha.28：成员 welcome 后从群主 onion:9002 拉事件，验签、群密钥解密、按消息 ID 去重后投影到群聊和 live_messages；当前只拉群主，端点无鉴权，历史未回填。

## Burrow v11 alpha.27（11.0.0-alpha.27，预发布）

Burrow v11 alpha.27：每个会话本地启动 SyncListener，并通过 Tor 隐藏服务 9002 暴露；服务主机事件拉取，尚无客户端拉取/解密、鉴权和 9002 端口文档；旧群聊仍为主。

## Burrow v11 alpha.26（11.0.0-alpha.26，预发布）

Burrow v11 alpha.26：主机新群聊消息生成群密钥 AEAD 加密、Ed25519 签名的 Event 并写入 events；链尾从数据库恢复。历史未回填，成员尚未同步解密，旧群聊仍为主路径。

## Burrow v11 alpha.25（11.0.0-alpha.25，预发布）

Burrow v11 alpha.25：群密钥通过加密 welcome 分发并持久化；新增 GroupMessageCrypto/HostEventChain（测试 472）。事件生成与同步尚未接入；群密钥当前为应用私有明文文件。

## Burrow v11 alpha.24（11.0.0-alpha.24，预发布）

Burrow v11 alpha.24：SQLite 升级前尽量备份 DB/WAL/SHM；会话切换时旧 worker 未退出会保留引用，避免线程重叠。多群并发和真实副本同步仍未接入。

## Burrow v11 alpha.23（11.0.0-alpha.23，预发布）

Burrow v11 alpha.23：设置新增只读“本地数据库自检”，展示 schema 与 sessions/conversations/events/outbox 等计数及 all_messages 视图状态。多群并发、多副本真实网络接入和正式版测试仍未完成。

## Burrow v11 alpha.22（11.0.0-alpha.22，预发布）

Burrow v11 alpha.22：group_role.json 缺失时从会话注册表恢复活动会话；每个会话持久化 useBridge 并在切换时沿用。多群并发和同步运行时接入仍未完成。

## Burrow v11 alpha.21（11.0.0-alpha.21，预发布）

Burrow v11 alpha.21：ReplicaSyncPeer、TransportSyncRuntime、SyncListener；Endpoint 优先级/回退拉取，来源游标持久化，本地回环同步服务；SyncRuntimeTest 191 通过。尚未接 UI/TorService 入站，多会话并发未实现。

## Burrow v11 alpha.20（11.0.0-alpha.20，预发布）

Burrow v11 alpha.20：eventsAfter 查询、DatabaseReplicaStore、SyncCursorStore/DatabaseSyncCursorStore、ReplicaSyncCoordinator、Ed25519EventValidator；SyncStoreTest 90 通过。尚未接入 UI/真实网络，多会话并发未实现。

## Burrow v11 alpha.19（11.0.0-alpha.19，预发布）

Burrow v11 alpha.19：会话注册表可点击切换已保存 host/join/solo 会话；先停当前节点再启目标，同一时间仍单活动会话。多会话并发尚未实现。

## Burrow v11 alpha.18（11.0.0-alpha.18，预发布）

Burrow v11 alpha.18：新增复制同步拉取线协议 SyncWire v1、ReplicaSyncServer/Client、ReplicaEventStore 与内存适配器；SyncWireTest 212、SyncCoreTest 230 通过。尚未接入 UI/数据库与认证，多会话仍未实现。

## Burrow v11 alpha.17（11.0.0-alpha.17，预发布）

Burrow v11 alpha.17：Tor/I2P 出站网络路径接入 Transport 适配器；群主连接用 TorSocksTransport，私聊收件箱按 I2pSamTransport→TorSocksTransport 回退。多会话切换仍在后续。

## Burrow v11 alpha.16（11.0.0-alpha.16，预发布）

Burrow v11 alpha.16：数据库 v5 sessions 注册表、SessionRegistry；host/join/solo 就绪时登记当前活动会话，设置可查看会话注册表；新增 Tor/I2P 出站传输适配器（未接线）。仍是单活动会话网络。

## Burrow v11 alpha.15（11.0.0-alpha.15，预发布）

Burrow v11 alpha.15：私聊发送 outbox 数据库化；pending/failed 跨重启恢复，JSON outbox 仅作迁移兜底；稳定 outbox id 去重，发送成功标记 done。旧 JSON 仍保留；群消息发送队列和多会话运行时后续。

## Burrow v11 alpha.14（11.0.0-alpha.14，预发布）

Burrow v11 alpha.14：群成员 welcome history 写入 live_messages 并按签名去重；成员连接前从新库恢复本地群历史，welcome 到达后合并。

## Burrow v11 alpha.13（11.0.0-alpha.13，预发布）

Burrow v11 alpha.13：群主的群历史读取从旧 JSON 切到新数据库，数据库为空时回退 JSON；群主欢迎使用同一份历史。群成员欢迎历史还未切库。

## Burrow v11 alpha.12（11.0.0-alpha.12，预发布）

Burrow v11 alpha.12：修复迁移完成后到实时镜像启用前产生的私聊/群主历史消息缺口；启动时按稳定签名补齐到 live_messages，避免切换到数据库读取时丢消息。

## Burrow v11 alpha.11（11.0.0-alpha.11，预发布）

Burrow v11 alpha.11：当前群聊的新消息实时镜像进 live_messages，conversations 增加群会话；本地会话库合并显示旧迁移群消息和新群消息。旧 JSON 仍是群聊当前读取来源，群聊读取切换、outbox 和多会话运行时下一阶段。

## Burrow v11 alpha.10（11.0.0-alpha.10，预发布）

Burrow v11 alpha.10：迁移完成后私聊从新数据库恢复（all_messages），迁移未完成回退 JSON；旧 JSON 继续保存 outbox 并作备份；群消息和多群网络运行时下一阶段接入。

## Burrow v11 alpha.9（11.0.0-alpha.9，预发布）

Burrow v11 alpha.9：数据库 v4 增加 live_messages 和 all_messages 视图；当前控制器新私聊实时写入新库，设置“本地会话库”可同时查看迁移旧消息和新的私聊消息。旧 JSON 仍是当前聊天读取来源，群消息和发送路径下一阶段切换。

## Burrow v11 alpha.8（11.0.0-alpha.8，预发布）

Burrow v11 alpha.8：设置新增“本地会话库（只读）”，展示已迁移到新 SQLite 的多个会话和消息，验证重开 App 后数据仍在。旧 JSON 和旧控制器继续使用；发送、群切换、网络多会话下一阶段接入。

## Burrow v11 alpha.7（11.0.0-alpha.7，预发布）

Burrow v11 alpha.7：Phase 2 开始。App 启动后台把旧 JSON 迁移到 SQLite v3；联系人/会话/群/成员进入正式表，旧消息/outbox 进 legacy_* 暂存表；设置新增“旧数据迁移”；DB v3 含冲突表、带 author_id 的游标、端点 priority 和 mergeRemoteEvents。旧 JSON 保留，当前 UI 仍走旧控制器。

## Burrow v11 alpha.6（11.0.0-alpha.6，预发布）

Burrow v11 alpha.6：内置 i2pd 改用专用内部 SAM 端口 127.0.0.1:17656，不再误连外部 i2pd 的 7656；SAM 各操作单独报告超时，控制读超时从 20 秒提高到 60 秒，避免首次会话创建误报 Read timed out。

## Burrow v11 alpha.5（11.0.0-alpha.5，预发布）

Burrow v11 alpha.5：内置 I2P 启动超时诊断。I2P 状态和通知显示阶段（准备资源/加载原生库/初始化/启动/等待 SAM），超时会附带最后阶段；命令行强制开启 127.0.0.1:7656 的 SAM；初始化/启动错误附加 i2pd 最近日志。

## Burrow v11 alpha.4（11.0.0-alpha.4，预发布）

Burrow v11 alpha.4：内置 I2P 排障版。I2P 状态显示内置路由的真实失败原因（初始化/启动错误或超时）；设置说明页显示内置路由状态；i2pd 配置更接近官方默认并补充 addressbook。VPN 不是本地 SAM 启动的必要条件。

## Burrow v11 alpha.3（11.0.0-alpha.3，预发布）

Burrow v11 alpha.3：开始内置 I2P。APK 打包官方 i2pd 3.0.0 的 libi2pd.so（arm64-v8a）、配置和 reseed 证书；新增独立 :i2p 进程前台服务，通过 JNI 启动 i2pd 并监听本机 SAM 127.0.0.1:7656。I2P 开关会自动启动内置路由；外部 SAM 存在时优先使用外部；关闭开关会停止内置路由。用户不再需要另装 i2pd。群聊仍走 Tor。

## Burrow v11 alpha.2（11.0.0-alpha.2，预发布）

Burrow v11 alpha.2：修复开启 I2P 实验开关后状态仍显示“未启用”的问题；开关切换后立即刷新设置状态；节点运行中开启 I2P 会立即尝试启动 SAM 会话，不需要先重置；关闭会立即关闭当前 I2P 会话；未启动节点时显示“已启用，等待启动节点”；区分用户开关与 I2P 运行时状态，并加入启停代际号防止竞态。仍需外部 i2pd/Java I2P 的 SAM 桥。

## Burrow v11 alpha（11.0.0-alpha，预发布）

Burrow v11 alpha（11.0.0-alpha）实验预发布：开始尝试 I2P + Tor 并存的联系方式。Tor 仍然保留；设置里开启 I2P 联系人后，通过外部 I2P 路由器的 SAM 桥（默认 127.0.0.1:7656）创建持久 I2P 目的地址和并行收件箱，群主/成员/个人私聊模式均可接收 I2P 私聊；私聊发送优先尝试 I2P，失败回退 Tor；名片与私聊二维码携带 I2P 地址，分享名片图片显示 I2P b32。限制：需要自行运行 i2pd/Java I2P 并开启 SAM 桥，I2P 路由未内置；群聊仍走 Tor；真机与真实 I2P 路由器尚未验证。

# Burrow / securechat 历史版本更新日志

所有历史版本的 APK 与更新说明见 GitHub Releases，以下为从新到旧排序。

## Burrow 10.0.22

Burrow 10.0.22：重构扫码页界面（暗色取景遮罩、四角框、扫描线动画、顶部返回与手电筒、底部相册入口、启动/失败重试状态）；优化相机启动：Camera1 的所有操作串行放到后台 HandlerThread，不再在 Surface 未就绪时提前或重复打开，等权限和 Surface 都就绪后只打开一次；优先 1280×720/960×540 预览；启动超过 6 秒或失败时显示重试和相册入口；扫码结果处理逻辑保持不变。

## Burrow 10.0.21

Burrow 10.0.21：设置页新增“Snowflake 桥”开关，可随时开启或关闭网络桥接；设置会持久保存，并在下次启动节点或重置会话后生效。

## Burrow 10.0.20

Burrow 10.0.20：名片和二维码图片的保存目录从 Download/DSH-Go 改为 Download/Burrow；首次保存时系统会自动创建该目录；路径与保存提示同步更新。

## Burrow 10.0.19

Burrow 10.0.19：点击“分享名片”先打开名片预览，不再直接保存或拉起分享；预览支持墨绿、极简、深夜、暖色四种名片风格切换；预览内直接提供保存图片、分享、只看二维码（面对面扫码）和关闭按钮；不点保存/分享不会生成文件；设置菜单里的“分享我的名片”也进入预览。

## Burrow 10.0.18

Burrow 10.0.18：新增扫码加私聊好友、扫码加入群组；新增“我的二维码”和“群邀请二维码”；新增分享名片图片，自动生成含自定义头像、昵称、二维码、洋葱地址和身份指纹的 PNG，保存到下载目录并调起系统分享；扫码页支持相机扫码和从相册选择二维码；旧版文本邀请也可选择加好友或加群。Windows 桌面版暂未支持这些功能。

## Burrow 10.0.17

Burrow 10.0.17：支持同步并显示对方自定义头像。群聊 join/welcome/roster 携带头像缩略图，换头像/昵称通过 profile 更新并由群主广播；私聊消息携带发送方头像并保存到联系人；聊天页消息气泡、聊天头部、会话列表和联系人列表都显示真实头像；头像为 96×96 JPEG 缩略图并限制大小。Windows 桌面版 burrowin 0.1.0 暂未支持头像同步。

## Burrow 10.0.16

Burrow 10.0.16：聊天消息显示发送者昵称和头像（群聊/私聊，自己使用自定义头像），聊天页头部显示头像；发现稳定版更新时在主页弹窗（每个版本一次）；App 内下载更新前自动引导开启“安装未知应用”权限，返回后自动继续下载，并显示下载进度条；小版本/测试版使用 GitHub Pre-release，不触发 App 内更新，正式版才提示。

## Burrow 10.0.15

Burrow 10.0.15：修复群聊运行时不能同时使用独立私聊。群聊模式下会加载并保留独立联系人；非群成员来信自动归入独立联系人，不写入群名册、不广播给群成员；入群/重连 welcome 不再清空本地私聊记录；联系人页可同时添加和查看群成员与独立联系人。

## Burrow 10.0.14

Burrow 10.0.14：内置 GitHub Releases 更新器（检查更新、签名校验、下载并安装）；设置页新增“检查更新”。

## Burrow 10.0.13

内置 GitHub Releases 更新器构建（内部版本；通知去重细节在 10.0.14 修正并正式发布）。

## Burrow 10.0.12

开机自启动：新增 BOOT_COMPLETED / QUICKBOOT_POWERON / MY_PACKAGE_REPLACED 接收器；TorService 改 START_STICKY，进程被系统回收后自动恢复上次保存的会话。

## Burrow 10.0.11

修正 Vivo 系统设置跳转：自启动改用权限管理器自启动页；后台高耗电改走系统“忽略电池优化”授权框，不再误跳手机管家。

## Burrow 10.0.10

首次启动后台权限引导：自启动设置与后台高耗电 / 电池优化入口；设置页新增后台运行权限状态显示。

## Burrow 10.0.9

节点改为进程级常驻：GroupController 单例、Tor 绑定改用应用上下文；从最近任务划掉后节点线程仍可运行；Tor 前台通知文案改为 Burrow。

## Burrow 10.0.8

返回键改为退到后台，不再销毁 Activity / 停止 Tor；下次点图标直接恢复当前会话，无需重新引导。

## Burrow 10.0.7

更名为 Burrow：应用名、消息首页标题、个人页页脚、关于、分享名片和通知默认标题同步更新；包名和协议保持不变。

## securechat 10.0.6

修复头像显示错位：AvatarView 先把图片居中裁成方形，再用源矩形 → 目标矩形绘制，避免系统密度缩放造成放大偏移。

## securechat 10.0.5

完善头像裁剪排查导出：修正 debug 图片 / 参数文件的写出路径，便于核对裁剪输出。

## securechat 10.0.4

修复裁剪预览与实际范围不一致：裁剪方形固定、画面裁剪到方形内、圆外压暗，预览和输出使用同一套缩放平移。

## securechat 10.0.3

相册头像支持裁剪：拖动调整位置、双指缩放、EXIF 方向修正、输出 512×512 方形 PNG。

## securechat 10.0.2

底部导航重做：矢量图标替代 emoji、选中 / 未选中统一着色、未读徽标叠加到图标右上角。

## securechat 10.0.1

修复启动闪退：底部导航项被重复 addView 导致 IllegalStateException。

## securechat 10.0.0

会话列表未读 / 时间 / 排序；消息唯一 ID、时间与已读状态；打开会话自动已读；聊天消息时间分隔；设置页收尾与持久化修复。

## securechat 10.0.0-beta

系统通知：Android 13+ 通知权限请求、通知渠道、新消息通知与点击跳转；每个会话独立的免打扰开关并持久化。

## securechat 10.0.0-alpha

界面重构：消息 / 联系人 / 个人 底部导航；会话列表与全屏聊天页；个人页头像与昵称；深浅色切换；剪贴板自动识别邀请；设置页基础。

## securechat 8.0.0

个人私聊节点（不建群）：开启个人节点、私聊名片（洋葱地址 + 指纹）、添加联系人、自动记录来信联系人；保留群聊。

## securechat 7.0.0

独立直连私聊：每人洋葱收件箱 9001，私聊不经群主；成员洋葱随名册同步；直连 X3DH、outbox 重试、本地私聊历史；群聊与私聊并存。

## securechat 6.0.0

群内私聊（经群主转发）、成员列表点击进入私聊、状态与重置卡片整理、历史与界面改进。

## securechat 5.0.0

群聊版本的界面与构建流程整理，稳定群主 / 加入流程。

## securechat 0.3.0

加入群聊：群主本地节点、邀请加入、成员与昵称、群消息广播；Tor 前台服务。

## securechat 0.2.3

Tor 连接与启动稳定性修补（早期原型迭代）。

## securechat 0.2.2

连接与界面稳定性修补（早期原型迭代）。

## securechat 0.2.1

Tor / Snowflake 引导与连接稳定性修补（早期原型迭代）。

## securechat 0.2.0

内置 Snowflake 桥与 CA 证书；Tor 引导等待、SOCKS 连接重试；完善 Android 端依赖与构建。

## securechat 0.1.1

早期原型修复版：协议互通与启动流程修正（历史版本，改动未单独细分记录）。

## securechat 0.1.0

Android 原型首版：本地身份（Ed25519 + X25519）、X3DH + Double Ratchet、1:1 加密会话、Tor v3 洋葱服务与邀请（洋葱地址 + 指纹）、安全码。
