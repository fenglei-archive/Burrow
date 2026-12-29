# burrowin 0.2.2 — Microsoft Store / MSIX 上架差距清单

> 当前状态：**未上架，也未生成 MSIX**。已有 Windows x64 自包含便携 zip（未签名，可直接解压运行）。
> 本清单只列事实与步骤，不代替微软当前政策、法务或税务意见。
> 参考（2026-12 查询）：Microsoft Store readiness checklist for MSIX apps、免费个人开发者注册公告、Get started with Microsoft Store FAQ。

## 一、现在离“可上架”还缺什么

### 1. 账号与身份
- [ ] Microsoft 账户（MSA）并注册 **Microsoft Partner Center** 开发者账号。
  - 个人开发者：2025 年起新流程免注册费（约 200 个市场），需政府签发身份证件 + 自拍完成身份验证、MFA、个人资料。以 Partner Center 当前页面为准。
  - 公司开发者：企业法定名称、地址、联系人、税务/财务资料、企业验证（按当前 Partner Center 公司账户流程；可能涉及 D-U-N-S 或额外材料）；可能有注册费。
- [ ] 在 Partner Center 保留应用名称 **burrowin**（并确认不与既有商标/应用名冲突）。
- [ ] 确认应用发布主体（个人或公司）与隐私政策/支持页上的主体一致。
- [ ] 如面向中国大陆等地区，另行评估加密通信、Tor、隐私与内容合规要求；这不属于 Partner Center 技术步骤。

### 2. 代码签名与 MSIX 包
- [ ] **通过商店分发时**：按微软当前 Store readiness checklist，商店会为 MSIX 包签名，不需要自备代码签名证书；本地开发可用测试证书。证书只用于本地安装测试。
- [ ] **通过 zip/网页直接分发时**：需要受信任的代码签名证书（OV/EV 或 Azure Trusted Signing 等），对 exe/MSIX 签名，否则 SmartScreen 会提示。当前 zip 未签名。
- [ ] 为 Java 应用生成 Windows 原生启动器：
  - 推荐在 Windows 上用 JDK 17 的 `jpackage --type app-image --name burrowin ...` 生成 `burrowin.exe` 与精简运行时。
  - 注意 `jpackage` 不直接输出 MSIX；MSIX 仍需 MSIX Packaging Tool 或 Windows SDK 的 `MakeAppx.exe` 制作。
  - 应用代码需要能从自身目录找到 `tor/tor.exe`（`burrowin.jar` 同级的 `tor` 或 `jpackage` app 目录下的 `tor`）；当前 `BurrowCore` 已加入对该布局的探测，但未在 Windows 的 MSIX 容器里验证。
- [ ] 准备 MSIX 清单 `Package.appxmanifest`：
  - `Identity Name` = Partner Center 分配的包标识；`Publisher` = Partner Center 中的发布者名称；`Version="0.2.2.0"`；`ProcessorArchitecture="x64"`。
  - `Application Executable="burrowin.exe"`、`EntryPoint="Windows.FullTrustApplication"`。
  - 全信任 Win32 应用需要 `rescap:Capability Name="runFullTrust"`（受限能力，提交时需在备注中说明原因：Swing 桌面 UI、本地 Tor 子进程、SOCKS5、本地身份文件）。
  - 图标/磁贴资源（PNG，多缩放尺寸）。
- [ ] 制作 MSIX，做安装、启动、卸载、升级（版本号四段式，例如 0.2.2.0 → 0.2.3.0）测试。
- [ ] 通过 Windows App Certification Kit（WACK）本地测试；至少在一台干净的 Windows 10/11 x64 上验证。
- [ ] 若使用 jpackage 的 exe/MSI 安装器而不是 MSIX：Microsoft Store 也接受 MSI/EXE 安装器（按当前政策）；需要按“MSI/EXE 应用”的要求提供安装包、卸载、静默安装参数、签名等。
- [ ] 生成 `.msix` / `.msixbundle` / `.msixupload`（以 Partner Center 提交页面接受的格式为准）并上传。

### 3. 应用功能/内容素材
- [x] 应用图标基础资产已生成：`assets/icons/burrowin-1024.png`、`burrowin.ico`，以及 `assets/icons/msix/` 下的 StoreLogo、Square44x44Logo、Square150x150Logo、Wide310x150Logo、SmallTile、LargeTile、SplashScreen 和部分 targetsize 变体。
  - [ ] 仍需按 Partner Center 的最新 MSIX 资产尺寸/缩放规范补齐并挂进清单；图标由程序化生成，发布前建议设计复核。
- [ ] 至少 1 张（建议 4–6 张）桌面应用截图：推荐 1366×768 或 1920×1080，PNG，展示私聊、群聊、联系人名片、设置/主题；当前 Linux 构建机无显示服务器，**尚未拍摄真实 Windows 截图**。
- [ ] 简短描述、完整描述（中文；可加英文）、功能列表、搜索关键词、支持语言、分类（社交/通信）。
- [ ] 支持网站/邮箱 URL（用于 Store 列表和隐私政策）。
- [ ] 公开可访问的隐私政策 URL（可用 `PRIVACY-POLICY.md` 为依据，由发布主体审阅并托管；需要补充联系邮箱/主体名称）。
- [ ] 定价与可用市场（0.2.2 计划免费、全部市场？由发布者决定）。
- [ ] 年龄分级问卷（IARC）、内容声明。
- [ ] 加密/出口合规问卷：应用使用端到端加密与 Tor；按 Partner Center 问卷如实填写。
- [ ] 应用许可证/EULA（当前仓库无项目 LICENSE；需发布者补充）。
- [ ] 更新说明、版本号策略、客服/反馈渠道。
- [ ] **提交认证的测试说明**（重要）：
  - 应用用途是无账号加密聊天；首次启动需等待 Tor 引导；需要解释 Tor 及隐藏服务（9000/9001 回环转发）用途。
  - 提供两个可测试场景：单人启动后的名片/设置；若审核需要双端互通，说明 Android 10.0.14 或第二台桌面节点如何加入。
  - 说明无遥测、本地数据目录、`runFullTrust` 的必要性、子进程 `tor.exe` 的来源（官方 Tor Expert Bundle）与 SHA-256、JRE 来源与版本。
  - 说明应用没有自动更新器；更新通过 Store 提交。

### 4. 认证与发布步骤
- [ ] Partner Center → Apps and games → 新建产品 → 选择 MSIX（或 MSI/EXE）→ 保留名称 burrowin。
- [ ] 设置产品身份（Package/Identity/Name、Publisher、PublisherDisplayName）并与清单一致。
- [ ] 上传包 → 等待自动验证/认证（证书、能力、崩溃、安全扫描、人工政策审核）。
  - Tor/匿名通信类应用可能触发额外人工审核；准备技术说明和隐私政策。
  - 全信任权限、子进程、本地网络端口（127.0.0.1）需要有正当理由。
- [ ] 填写 Store listing、隐私政策、支持信息、年龄分级、定价与市场。
- [ ] 提交认证；处理认证报告；通过后选择发布（立即/计划日期）。
- [ ] 发布后验证商店安装、启动、Tor 引导、私聊/群聊互通；准备 0.1.1 修复提交流程。

## 二、当前仓库已有的材料

- 自包含 Windows x64 zip：`dist/burrowin-v0.2.2-win64.zip`（JRE、Tor、jar、启动脚本、README、发布说明、隐私说明、第三方声明）。
- 隐私说明草稿：`packaging/windows/PRIVACY-POLICY.md`。
- 第三方声明：`packaging/windows/THIRD-PARTY-NOTICES.txt`。
- 发布说明：`packaging/windows/RELEASE-NOTES.md`。
- 可复现构建脚本：`build.sh`、`scripts/fetch-dependencies.sh`、`scripts/fetch-windows-runtime.sh`。
- 测试：密码学向量测试、无头 loopback 私聊/群聊测试（Linux 执行通过）。

## 三、关键技术与审核风险

1. **未做 Windows 真机测试**：Tor 引导、系统托盘、防火墙、SmartScreen、DPI 缩放、中文字体、关窗退托盘均需真机验证。
2. **MSIX 与 Java 的兼容性**：有公开案例显示 MSIX 下 Java NIO Selector 可能初始化失败（本应用主要用 `java.net.Socket/ServerSocket` 与文件锁，不依赖 NIO Selector，但仍需在 MSIX 容器中验证 127.0.0.1 监听与 SOCKS 连接）。
3. **子进程 tor.exe**：MSIX 全信任应用可以在包内启动子进程，但 Tor 写 DataDirectory/隐藏服务目录、打开本地端口必须实测；可能被端点安全软件拦截。
4. **应用体积**：zip 约 100 MB 级（含 JRE 与 Tor，压缩后减少）；需确认商店对包体/下载体验的要求。
5. **Tor 与加密通信的政策风险**：确保用途描述真实（端到端加密聊天，不是匿名浏览/VPN），并遵守目标市场上架规则、出口管制与制裁要求；这部分需发布者法务确认。
6. **许可证与隐私政策**：项目 LICENSE、正式隐私政策 URL、支持联系方式必须补齐；当前隐私说明只是草稿。
7. **许可证合规**：Tor Expert Bundle 内含 OpenSSL、libevent、zlib、lyrebird 等组件，第三方声明需结合官方 bundle 许可证复核。

## 四、参考链接

- Microsoft Store readiness checklist for MSIX apps: https://learn.microsoft.com/windows/apps/publish/store-readiness-checklist
- Get started with Microsoft Store FAQ: https://learn.microsoft.com/windows/apps/publish/faq/get-started-with-the-microsoft-store
- Free developer registration for individual developers (2025-09): https://blogs.windows.com/windowsdeveloper/2025/09/10/free-developer-registration-for-individual-developers-on-microsoft-store/
- MSIX Packaging Tool: https://learn.microsoft.com/windows/msix/packaging-tool/tool-overview
- jpackage: https://docs.oracle.com/en/java/javase/17/jpackage/
- Partner Center: https://partner.microsoft.com/dashboard

> 具体费用、材料与提交格式会随微软政策变化，提交前以 Partner Center 当前页面为准。
