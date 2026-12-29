burrowin 0.2.3 — Windows 10/11 x64 自包含发行包
==================================================

一、这是什么
------------
burrowin 是 Burrow 的独立桌面客户端（小写产品名 burrowin），使用 Java 17 + Swing + FlatLaf。
它与 Burrow Android 11.2.0 使用同一套线协议，可以与 Android 群主/成员互相加入群聊、直接私聊。

核心特性
  • 无账号、无手机号：首次启动自动生成身份（Ed25519 + X25519）。
  • 私聊：每个节点通过 Tor 发布 9001 收件箱，并通过 I2P SAM 提供平级收件箱；对方用 onion 或 I2P + 指纹添加你即可端到端加密聊天。
  • 群聊：加入 Android 群主（onion:9000）或自己当群主；成员列表、群聊收发、离线重连后补发历史。
  • 点群成员即可直接发私聊（走对方 9001 收件箱）。
  • 消息和联系人保存在本机，离线 outbox 自动重试；重复投递按消息 id 去重。
  • 深色/浅色主题、系统托盘、关闭窗口退托盘但节点保持在线。
  • 私聊长连接复用、按联系人并行 outbox、发送中状态；图片支持压缩分块发送。
  • 自带 Windows JRE、Tor 与 i2pd，无需另外安装 Java、Tor 或 I2P。

二、压缩包里有什么
------------------
  burrowin.exe                 主启动程序（双击这个，无控制台窗口）
  burrowin.bat                 兼容启动脚本（双击这个也可以）
  run.bat                      兼容别名，调用 burrowin.bat
  burrowin-debug.bat           带控制台窗口的排障启动脚本
  burrowin.jar                 桌面应用
  libs\                        运行依赖：BouncyCastle 1.78.1、FlatLaf 3.5.4、org.json 20240303
  jre\                         Eclipse Temurin JRE 17.0.21.1+2（Windows x64）
  tor\                         Tor Expert Bundle 16.0.4（Windows x64）
    tor.exe、geoip、geoip6、pluggable_transports\lyrebird.exe 等
  i2p\                         i2pd 3.0.0（Windows x64）与证书
    i2pd.exe、certificates\ 等
  README-WINDOWS.txt           本文件
  RELEASE-NOTES.md             发布说明
  PRIVACY-POLICY.md            隐私说明（供测试者/商店准备参考）
  THIRD-PARTY-NOTICES.txt      第三方组件声明
  README.md                    开发者文档（构建、测试、协议说明）
  MSIX-STORE-CHECKLIST.md      Microsoft Store / MSIX 上架差距清单（给发布者）
  VERSION                      版本号文本

三、快速开始
------------
1. 将整个 zip 解压到一个普通文件夹（例如 D:\Apps\burrowin-v0.2.3-win64）。
   不要在 zip 预览窗口里直接运行，也不要只复制 burrowin.jar 一个文件。
2. 双击 burrowin.exe（或安装包创建的桌面/开始菜单快捷方式）。程序启动后会在任务栏出现 burrowin 窗口。
   也可以双击 burrowin.bat 或 run.bat，效果相同。
3. 首次启动会在 %APPDATA%\burrowin 生成身份和配置，并自动启动自带的 tor.exe。
   左侧状态栏显示 Tor 引导进度；显示“私聊节点在线 · Tor 已连接”后才能收到私聊。
   首次建立 Tor 电路通常需要几十秒到几分钟，网络受限时可能更久。
4. 主界面空闲页会显示你的“私聊名片”：
   - onion 地址（56 位 + .onion）
   - I2P B32 地址
   - 身份指纹（xxxx-xxxx-xxxx-xxxx）
   点击“复制我的名片”，把这段文本发给 Android 或桌面端朋友，对方即可添加你。
5. 添加联系人：点击左下角“＋ 联系人”，粘贴对方名片（打开窗口时会自动尝试识别剪贴板），
   核对 onion 和指纹后点击“添加联系人”。如果剪贴板没有内容，也可以手动填写。
6. 发消息：在左侧点联系人，在底部输入框输入文字，按 Enter 发送；Shift+Enter 换行。
   消息旁出现“发送中…”表示在 outbox 里等待对方确认（dm-ack）；对方离线时会自动重试。
7. 加入 Android 群组：点击左下角“＋ 群组” → “加入群组”。
   打开窗口时会自动识别剪贴板里的群组邀请；没有的话，粘贴群主发来的 onion 和 fpr 即可。
   填写群内昵称后点击“加入群组”。连接成功后，群聊窗口右上角“成员”可查看成员和发私聊。
8. 创建群组（可选）：点击“＋ 群组” → “创建群组”。创建后打开“成员”窗口，点击“复制群组邀请”
   把 onion + fpr 发给朋友。群主节点在线期间负责中转并保存群历史；桌面版关闭窗口退到托盘时仍在线。
9. 系统托盘：关闭窗口（X）不会退出程序，节点继续运行；双击托盘图标恢复窗口。
   要真正退出，请在托盘图标上右键 → “退出 burrowin”。Windows 没有系统托盘时，关闭窗口会直接退出。
10. 设置（左下角“设置”）：
    - 通用：昵称、浅色/深色主题、关闭到托盘开关。
    - 网络与 Tor：Tor 可执行文件路径、附加 torrc（桥接配置）、查看状态。
    - 关于：版本、协议说明、更新页面入口、本机数据目录。

四、首次运行与 Windows SmartScreen
---------------------------------
本预览包目前没有代码签名证书。首次双击 burrowin.bat 或 burrowin.jar 时，Windows 可能弹出
“Microsoft Defender SmartScreen 已阻止启动未识别的应用”。确认文件来自你信任的发布渠道且
SHA-256 与发布页一致后，点击“更多信息” → “仍要运行”。正式上架 Microsoft Store 需要签名和
MSIX 打包，见 RELEASE-NOTES.md 与 MSIX-STORE-CHECKLIST.md；本包不是已上架商店的版本。

五、Tor 与桥接配置
------------------
• 本包自动优先使用 tor\tor.exe，并在设置里把路径写入 desktop.json。不要删除 tor 文件夹。
• 如果 tor 文件夹缺失，也可以自行安装 Tor Browser 或 Tor Expert Bundle，然后在“设置 → 网络与 Tor”
  里选择 tor.exe 的完整路径并保存；保存后程序会自动重启 Tor。
• 若所在网络封锁 Tor 直连，可在“设置 → 网络与 Tor → 高级：附加 torrc 行”里加入桥接配置。
  本包自带 lyrebird.exe（obfs4 传输插件），配置示例（把路径替换为你的解压路径）：

      UseBridges 1
      ClientTransportPlugin obfs4 exec D:\Apps\burrowin-v0.2.3-win64\tor\pluggable_transports\lyrebird.exe
      Bridge obfs4 192.0.2.30:443 0123456789ABCDEF0123456789ABCDEF01234567 cert=REPLACE_WITH_BRIDGE_CERT iat-mode=0

  桥接地址（Bridge 行）需要从 https://bridges.torproject.org/ 或 Tor 官方渠道获取；
  不要把示例中的占位 Bridge 当成可用桥接。桥接配置保存后会自动重启 Tor；引导进度仍看左下角状态。
• Snowflake 插件没有随包附带；可以自行下载 snowflake-client.exe 并用相同的 ClientTransportPlugin 方式配置。
• 手动检查 Tor 日志：%APPDATA%\burrowin\tor\tor.log 与 tor-stdout.log。
  常见原因：网络不允许出站、系统代理拦截、杀毒软件拦截 tor.exe、时间不正确。

六、数据目录与隐私
------------------
本机数据目录（默认）：%APPDATA%\burrowin
  identity.json, prekeys.json       长期身份与预密钥（私钥！）
  private_contacts.json             私聊联系人
  dm_local.json                     私聊记录与 outbox
  group_role.json / group_state.json / group_host.json   群组角色、成员、历史
  desktop.json                      设置（昵称、主题、Tor 路径等）
  tor\hs\                           v3 洋葱服务密钥与 hostname
  tor\tor.log, tor\tor-stdout.log   Tor 日志

• burrowin 没有账号系统、没有运营方服务器、没有遥测/统计/崩溃上报；消息只在本机和聊天对端之间加密传输。
• Tor / I2P 是平级通道：连接时同时尝试两条路，谁先连通用谁；一条失败时另一条可作为对方的回退。
• identity.json 和 tor\hs 目录包含私钥且未用口令加密。备份或迁移电脑时请把整个 %APPDATA%\burrowin
  当作敏感数据保管；删除该目录即可清除本机身份、联系人、历史与配置（不可恢复）。
• 剪贴板：只在打开“添加联系人/加入群组”窗口或点击“从剪贴板识别”时读取，用于自动填充邀请；
  “复制名片/复制邀请”会写入剪贴板。不会后台读取剪贴板。
• “检查更新”只是用系统默认浏览器打开更新页面，不自动下载或安装。浏览器访问更新站点时，
  该站点会收到正常的浏览器请求信息；burrowin 本身不上传数据。

七、已知限制（0.2.3）
--------------------
• 本构建在 Linux 环境交叉编译和打包，使用无头协议测试验证了加解密、SOCKS5、私聊/群聊流程和假 SAM 的 I2P 流程；
  未在真实 Windows 10/11 机器上运行过 GUI、Tor、i2pd 和系统托盘。请测试者重点验证启动、Tor/I2P 引导、
  中文显示、托盘、关闭/恢复、杀毒/防火墙提示和真实 Android 互通。
• 目前未签名、未做 MSIX，也不是 Microsoft Store 已上架版本；SmartScreen 可能提示。
• 群聊仅维护一个当前群组；加入/创建新群组会替换当前群组（私聊和联系人保留）。
• 群成员离线期间错过的群消息不会逐条排队：重新连接后会收到群主保存的历史；完全断开时不能发送群消息。
• 私聊 outbox 只在本程序运行期间重试；双方都不在线时不会经过第三方离线服务器暂存。
• 尚无文件/语音、消息撤回、已读回执、多设备同步、联系人验证二维码、自动更新安装器；图片已支持。
• 身份密钥文件没有口令加密；单实例运行；Windows 没有系统托盘时会直接退出。
• 加密协议为原型实现，尚未经过独立安全审计，请勿用于高风险场景。

八、排障
--------
• 窗口没出现或想查看错误：在解压目录打开命令提示符，运行 burrowin-debug.bat；启动失败时窗口会保留错误码。
  也可以运行 `burrowin.bat --version` 检查 Java/包是否完整（应输出 burrowin 0.2.3）。
• 一直“正在启动 Tor…”：检查 %APPDATA%\burrowin\tor\tor-stdout.log 是否有 “Bootstrapped 100%”。
  若网络封锁，按第五节配置桥接；确认防火墙允许 tor.exe 访问网络。
• 提示“地址被占用”：上一次 burrowin 可能仍在运行（检查任务管理器/托盘），或者端口被其他程序占用，
  重启电脑后再试；不要同时手动启动多个 Tor 使用同一隐藏服务目录。
• 消息一直“发送中”：确认对方 burrowin 或 Android 在线并已启动节点，对方 onion/I2P 地址正确，
  且节点状态栏显示 Tor 或 I2P 已连接。待对方上线后 outbox 会自动重试。
• 群聊加入失败：核对群主 onion/fpr；Android 群主必须正在运行群组节点并保持在线。
• 启动器闪退：确认没有在 zip 内部直接双击；确认 jre、libs、tor 文件夹完整；可运行 burrowin-debug.bat 查看错误。

九、校验
--------
zip 同级目录会发布 SHA256SUMS-0.2.3.txt。PowerShell 校验示例：

    Get-FileHash .\burrowin-v0.2.3-win64.zip -Algorithm SHA256

输出应与 SHA256SUMS-0.2.3.txt 中对应行一致。该文件与 zip 同级发布，列出 zip、jar、libs 的校验值。

十、版本与第三方
----------------
burrowin 0.2.3
JRE：Eclipse Temurin 17.0.21.1+2（GPLv2 + Classpath Exception）
Tor：Tor Expert Bundle 16.0.4 for Windows x86_64（tor.exe 及随附组件；许可见 tor\docs）
FlatLaf 3.5.4（Apache-2.0）
BouncyCastle bcprov-jdk18on 1.78.1（MIT 风格 Bouncy Castle License）
org.json 20240303（JSON License）
详见 THIRD-PARTY-NOTICES.txt。
