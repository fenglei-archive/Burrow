# Burrow 社区协议与本地优先架构

## 目标

让每个已安装 Burrow 的设备保存并可转发群/社区的加密副本：

> 只要至少有一台成员设备在线并且还持有副本，社区就可以被发现、读取和同步；不依赖某个永久在线的“群主手机”。

这是“多副本、最终一致、尽力而为的移动节点”模型，不是承诺每台手机 24 小时在线。需要 24×7 可用性时，可以由旧手机、电脑或 VPS 充当可选常驻节点。

## 不变量

1. **身份与传输解耦**  
   账户/设备身份由密钥定义；地址只是可替换的端点。Tor、I2P、以后加入的中继都实现同一个 Transport 接口。
2. **事件不可变**  
   消息、成员变化、群设置都写成事件；事件不原地修改，只追加。
3. **确定性排序**  
   按 `lamport, authorId, id` 排序；不依赖设备系统时间。正文是否正确由签名和上层加密验证。
4. **去重与冲突**  
   事件 `id` 全局唯一；同一 `(groupId, authorId, authorSeq)` 只接受第一条，第二条记录为冲突。
5. **作者链**  
   同一作者在同一群的每条事件带 `prevHash`，指向作者上一条事件。缺口表示需要向其他副本补拉。
6. **本地优先**  
   UI 从本地数据库读取，网络层在后台补拉/重试。网络断开不能清空历史或阻塞发送队列。
7. **加密正文**  
   `Event.payload` 是加密后的不透明字节。转发节点不应获得消息明文；元数据（谁在何时发了多少数据）仍需在威胁模型中说明。

## 第一阶段数据结构

核心类：

- `core/Event`：事件模型、签名字段顺序、正文不透明字节
- `core/EventOrdering`：确定性排序
- `core/EventLog`：内存模型，去重、缺口检测、游标之后事件
- `core/CommunityDatabase`：SQLiteOpenHelper 骨架

SQLite v1 表：

- `accounts`：本地身份/设备
- `communities`：社区清单与元数据
- `chat_groups`：群/频道与 epoch
- `group_members`：成员、角色、状态
- `events`：事件日志，含 payload/signature/prevHash 和唯一约束
- `endpoints`：设备的多传输端点
- `outbox`：持久化发送队列
- `sync_cursors`：每个来源的增量游标

当前 `CommunityDatabase` **尚未接入** 现有 `GroupController`，旧数据仍由 JSON 文件驱动。这是有意的分阶段迁移，先固定数据模型和 API，再逐个模块替换。

## 迁移顺序

### 当前进度（v11.0.0）

- `CommunityDatabase` 已到 v5：sessions、conversations、live_messages、events、event_conflicts、endpoints、outbox、sync_cursors 和 all_messages 视图
- SQLCipher 全库加密已接入，数据库口令由 Android Keystore AES-GCM 包装；旧明文数据库支持迁移和后续清理
- 旧 JSON 状态已迁移到数据库；群角色、群主状态、私聊联系人和本地私聊等状态文件已接入加密读写
- 同步层已接入真实传输：SyncWire v1、Ed25519 事件校验、群密钥 AEAD、群密钥双向 HMAC 鉴权、持久化游标和后台副本拉取
- 群主新群聊消息生成主机签名事件并写入事件日志；成员拉取、验签、解密、去重后投影到群聊和 live_messages
- 旧 JSON 导入器在后台把旧状态写入新库的正式表 + `legacy_*` 暂存表；旧消息保持可验证的迁移路径，不伪造成加密事件
- `SessionRegistry` 和会话中心支持已保存 host/join/solo 会话切换；当前前台仍只有一个活动会话，其他已保存加入群通过后台副本同步
- I2P 内置路由、私聊与群聊的 Tor / I2P 双通道并行竞速已接入运行路径

### Phase 1：本地内核
- 事件模型、排序、去重、作者序号缺口
- SQLite 表结构与 outbox
- 纯 JVM 测试
- 这一步完成前不动现有 UI

### Phase 2：多会话状态
- 账户、社区、群从单会话 `GroupController` 拆出
- 旧 JSON 导入到数据库，保留回滚路径
- 启动时从 DB 恢复所有群/私聊，而不是只恢复一个 mode
- 保持现有 Tor/I2P 协议作为第一阶段载荷编码

### Phase 3：多副本同步
- 任意在线成员设备可提供事件增量
- 客户端向多个副本拉取并合并
- 用持久化 outbox 重试
- 成员变化/加密密钥轮换作为普通事件进入日志

### Phase 4：发现与社区
- 签名社区清单
- 端点列表与 bootstrap 节点
- 可选常驻节点/种子节点
- 社区级频道、角色、保留策略、反滥用

### Phase 5：生产化
- SQLCipher/应用层加密和 Keystore 密钥
- 数据库迁移、备份恢复、损坏检测
- 多设备身份和撤销
- MLS/Sender Keys 等群组加密
- 真机进程杀死/重启/断网/跨网络测试

## 需要避免的实现

- 不把“所有手机都当服务器”解释为“每台手机必须随时在线”
- 不用整份 JSON 覆盖写整个社区状态
- 不在重连时清空本地历史或 outbox
- 不把 Tor/I2P 地址写死到身份模型
- 不用系统时间做唯一排序依据
- 不在第一版就假设所有人都能永久访问全部历史
