# `gm-console` 在线热修复与 JVM 代码热更新功能手册

> 本文档整理近期已完成落地与实测验收的 **在线热修复与热更新能力（一期～四期演进）**，清晰说明各自定位、支持到什么程度、不能做什么，以及生产启用配置与操作入口。
> 控制台默认地址：`http://127.0.0.1:18080/gm-console` → **运维诊断与治理中心 (`#tabOps`)**。

---

## 1. 一览：当前支持到什么程度（能力对比矩阵）

服务端热修复与热更新按**风险隔离级别**拆分为三层独立机制（区别于启动期全库批处理的 `DataFixManager` 与静态配表重载 `config.reload`）：

| 阶段 | 能力名称 | 解决什么问题 | 典型能力边界（**不能做什么**） | 生产默认开关 / 权限 |
| :--- | :--- | :--- | :--- | :--- |
| **一期** | **受控具名在线修数**（单人 + 批量 + 万级分批） | 修复**单玩家或大批量玩家数据异常**（9 个内置算子；本服/跨服/离线三路执行；在线与主库可控筛号导入 10,000+ 自动切片执行） | 仅能使用内置参数化算子或显式白名单筛查；单底层批次硬上限 200 人且禁止 `dataFix`（万级作业通过 `OpsRepairMegaJobManager` 串行自动切片） | `PRODUCTION` 仅开放 `OPS_SAFE` / `OPS_REPAIR`；筛查开关 `gm.ops.screeningEnabled = false` |
| **二期 / 四期 M2** | **`HotRepairPatch` 隔离补丁 + 在线 JDK21 编译/上传** | 线上紧急出现内置算子覆盖不了的**新修数场景**，支持**浏览器内提交 JDK 21 源码在线编译免拷热部署**，或精简 JRE 下预编译 JAR 上传并发集群 | **只新增受控修数算子**（单玩家 `playerId > 0`），经 JavaParser AST + ASM9 双重静态安全扫描拦截危险调用；不能直接修改游戏已有业务类方法体 | `gm.repair.patchEnabled = false`、`gm.repair.sourceCompileEnabled = false`、`gm.repair.dualApprovalRequired = false`（可选开启双人复核） |
| **四期 M3** | **生产沙箱自定义运维面板**（`iframe sandbox`） | 随热补丁 JAR（`META-INF/ops-panels/*.html`）或在线源码内联打包发布“类 JSP 体验但前后端安全解耦”的**热更新交互面板** | 严格运行在无 `allow-same-origin` 的不透明 `null` 源 `iframe`（双重 CSP 禁外链/表单/弹窗），无法读取宿主 Token；所有非 DryRun 写入强制弹出宿主强二次确认 | `gm.ops.customPanelEnabled = false`；60s 一次性 `ticket` 防重放，绑定 `channelNonce` + `expectedPatchSha256` |
| **三期** | **受控 JVM 字节码热更新**（`HotUpdateAgent`） | **直接替换线上已加载 Java 类的方法体逻辑**，修复现有业务逻辑 Bug，无需重启与额外补丁类 | 严格受限于 JVM `Instrumentation.redefineClasses` 约束：**只能改已有方法体**，禁止增删字段/方法、改方法签名、改继承/接口/Record/Sealed/Lambda 合成签名；禁止热更系统核心包与 `gm`/`core` 包；不重跑 `<clinit>` 与调用方已内联 `static final` 常量；仅作用于 `GameServer` 集群 | `gm.hotupdate.enabled = false`（默认关闭）；推荐启动挂 `-javaagent:hotupdate-1.0.jar`；强制 `ADMIN` + `reason` + 全集群 DryRun 预检后才可 Apply |

> 说明：`gm-console/panels/*.html` 外部运维/测试面板也独立支持免重启热重载（见 [deployment_guide.md](deployment_guide.md) 第 5.3 节），不在上述三期修数与代码热更开关约束之内。

---

## 2. 一期：受控具名在线修数与批量修数（`#tabOps -> repair`）

### 2.1 支持的功能
1. **9 个内置修数算子**（`OpsRepairService`）：
   - 原有 6 个：`tdlv`、`questState`、`battleHighest`、`recalcPower`、`deductDuplicateItem`、`dataFix`。
   - 新增 3 个高频通用算子：`adjustResourceOrItem`（统一货币/道具增减与钳位）、`fixQuestStateGeneric`（通用任务状态修复）、`fixUnlockOrProgress`（通用系统解锁/关卡/副本进度修复），并支持元数据 `OpsRepairUiSchema` 驱动动态表单生成。
2. **三路自动定位执行**：
   - **本服在线**：进入 `Processor.process(playerId, ...)` 邮箱 + `PlayerWriteGuard` 串行修改、持久化。
   - **跨服在线**：通过严格点对点代理 `ServerHelper.getGameServerProxy(serverId)`（`objectId=0` 防邮箱自死锁）路由至玩家所在节点 `GameServerInterface.executeOpsRepair(...)` 执行，并合并审计。
   - **全服离线**：获取分布式离线锁（`PRODUCTION` / 已初始化 Redis 时失败立即中止，不降级单机锁），加载临时玩家并在邮箱内执行；退出时仅当 `PlayerHelper.clearPlayer` 返回 `true` 才删除 Redis `CacheType.PLAYER_SERVER_ID` 路由键。
3. **沙箱演练 (`dryRun`) 与 Diff 预览**：
   - 支持单人及批量先跑 `dryRun=true`，仅拷贝玩家受影响数据与标量字段在沙箱计算 Before/After Diff，不落盘持久化、不刷新 Redis。
4. **修后可选安全踢下线重连 (`kickAfterRepair`)**：
   - 仅当 `!dryRun && isOnline && saveSucceeded` 时触发完整 `GameClientManager.logout(..., LogoutType.GMKick)` 或 `PlayerHelper.logout(playerId)`，促使客户端重连拉取最新数据。
5. **受控异步批量修数**（`OpsRepairBatchManager`）：
   - 异步提交返回 `batchId`，不阻塞 HTTP EventLoop；自动去重保序。
   - 默认单批硬上限 `HARD_MAX_BATCH_SIZE = 200`（可通过 `-Dgm.repair.batchMaxSize` 调低，不可突破 200）；默认节流 `100ms`（范围 `0..5000ms`）；默认连续失败阈值 `5`（`failFast=true` 时为 `1`）触发熔断并将剩余玩家标为 `SKIPPED_CIRCUIT_OPEN`；支持中途取消 (`cancelBatch`)；显式禁止批量调用 `dataFix`。
6. **可控全服/主库玩家筛查**（`OpsPlayerScreeningService`）：
   - 支持 **全集群在线筛查 (`ONLINE_CLUSTER`)** 与无从库环境下的 **MySQL 主库游标筛查 (`DB_CURSOR`)**（强制单飞锁、仅查 `Base_Column_List` 不拉取 `modules` 大字段 BLOB、带最大扫描行数/最大命中数/最小节流/超时保护），命中名单支持排除与一键导入大批量作业。
7. **万级自动切片串行执行器**（`OpsRepairMegaJobManager`）：
   - 保持底层 `HARD_MAX_BATCH_SIZE = 200` 约束不变，上层支持接收 10,000+（上限 `gm.repair.megaJobMaxPlayers` 默认 50,000）`playerIds` 或关联 `screenId`，自动去重保序并按 `<= 200` 人/批、间隔 `batchIntervalMs`（`50..10000ms`）在虚拟线程内自动串行提交，直到全批完成、熔断或被人工中止。

### 2.2 控制台与接口
- `#tabOps -> 🔧 在线修数 (repair)`（支持从 `players` 玩家检索详情一键跳转预填 `playerId`）。
- 基础与单批接口：`GET /gm-console/api/ops/repair/operators`、`POST /gm-console/api/ops/repair/execute`、`POST /gm-console/api/ops/repair/batch`、`GET /gm-console/api/ops/repair/batch/:batchId`、`POST /gm-console/api/ops/repair/batch/:batchId/cancel`、`GET /gm-console/api/ops/repair/audit`。
- 筛查与万级自动分批接口：`POST /gm-console/api/ops/screening`、`GET /gm-console/api/ops/screening/:screenId`、`POST /gm-console/api/ops/screening/:screenId/cancel`、`POST /gm-console/api/ops/repair/mega-batch`、`GET /gm-console/api/ops/repair/mega-batch/:jobId`、`POST /gm-console/api/ops/repair/mega-batch/:jobId/cancel`。

---

## 3. 二期 / 四期 M2 & M3：`HotRepairPatch`、在线 JDK21 编译与沙箱自定义面板

### 3.1 支持到什么程度
- 适用于“线上玩家数据异常需要自定义复杂修数脚本 + 定制修复交互页面，且不想为了修数或改界面重启服务器”的场景。
- **支持**：
  - **三条零旁路加载路径**：本地目录加载、**浏览器提交 Java 源码在线 JDK 21 内存编译 (`-proc:none --release 21`) 与集群免拷分发**、**精简 JRE 环境回退（前端上传预编译 JAR + SHA-256 校验分发）**，并可选开启 `gm.repair.dualApprovalRequired`（默认 `false`）启用提交人/复核人互斥的草稿复核流程。
  - **全路径 AST + ASM9 静态安全扫描 (`HotRepairStaticSecurityScanner`)**：基于 JavaParser + ByteBuddy ASM9 在源码/字节码层阻断 `System.exit`、反射/`MethodHandle`/`Unsafe`、`ClassLoader` 派生、线程构造、文件/网络/JDBC 直连及高危宿主类（含 `invokedynamic` / 方法引用绕过）。
  - **沙箱自定义运维面板 (`OpsCustomPanelService`, M3)**：支持在补丁 JAR（`META-INF/ops-panels/*.html`）或在线编译表单内随补丁携带原生 HTML/JS 面板；以一次性 `ticket`（默认 60s TTL，阅后即焚）在无 `allow-same-origin` 的 `<iframe sandbox="allow-scripts">` 中运行，通过 `postMessage` 绑定 `channelNonce` + `repairIds` + `expectedPatchSha256`，并由宿主页面强制弹出不可绕过的二次确认弹窗。
  - 完成后支持全集群**非阻塞排空卸载**并释放 JAR 文件句柄与 `ClassLoader`。
- **不支持 / 边界**：只服务受控修数算子作用域（单人 `playerId > 0`），禁止直接篡改宿主业务类方法体（后者走第三期 `HotUpdateAgent`）；无 `jdk.compiler` 的精简 JRE 节点会自动返回 `JDK_COMPILER_UNAVAILABLE`，需走“预编译 JAR 上传”降级通道；自定义面板 HTML 禁止引用外链脚本/样式/框架（`http(s):`、`<iframe>`、`<script src>`）；暂不覆盖 `CrossServer` 与 `LoginServer`。

### 3.2 安全隔离与生命周期机制
1. **隔离类加载 (`HotRepairPatchClassLoader`)**：
   - 严格 **Parent-First + 仅白名单包前缀**（默认 `cn.game.games.net.game.gm.repair.patch.impl.`）由子加载器加载，避免 `LinkageError`；预扫描拒绝路径穿越、`ZipSlip`、`META-INF/versions/`、`module-info.class` 及超过 `1024` 条目或 `64MB` 解压体积的归档；禁止与 6 个内置算子重名。
2. **强制 DryRun 门禁与 SHA-256 防篡改**：
   - 加载时常量时间比对 `expectedSha256`，防止 TOCTOU 与未授权 JAR；
   - 执行单人 `/execute` 或批量 `/batch` 时，必须命中**同一 `repairId + expectedPatchSha256` 已在集群侧通过至少 1 次真实 `DryRun`**，否则拒绝真实执行。
3. **集群一致性与排空卸载 (`HotRepairPatchClusterCoordinator`)**：
   - 通过 `GameServerInterface.loadHotRepairPatch / unloadHotRepairPatch / queryHotRepairPatchStatus / executeOpsRepairWithPatch` 全集群同步加载/卸载；某节点失败或超时自动回滚已加载节点；
   - 卸载时状态机从 `ACTIVE -> DRAINING -> UNLOADED`，立即拒绝新请求，等待在途修数计数归零后关闭 `URLClassLoader`（Windows 下卸载后可直接删除源 JAR）。

### 3.3 关键配置（`GmSecurityPolicy`）与接口
- 配置项（优先级：`JVM -D -> 环境变量 -> Apollo`）：
  - `gm.repair.patchEnabled` / `GM_REPAIR_PATCH_ENABLED`：是否启用（默认 `false`）
  - `gm.repair.patchDir` / `GM_REPAIR_PATCH_DIR`：受控补丁 JAR 目录（默认 `ops-repair-patches`）
  - `gm.repair.patchPackagePrefix` / `GM_REPAIR_PATCH_PACKAGE_PREFIX`：白名单包前缀（默认 `cn.game.games.net.game.gm.repair.patch.impl.`，禁止设为系统根包或宽泛宿主包）
  - `gm.repair.patchMaxBytes` / `GM_REPAIR_PATCH_MAX_BYTES`：单 JAR 上限（默认 `16MB`）
  - `gm.repair.sourceCompileEnabled` / `gm.repair.dualApprovalRequired` / `gm.repair.artifactMaxBytes`：在线 JDK21 编译开关、可选双人复核开关与免拷分发制品大小限制
  - `gm.ops.screeningEnabled` / `gm.repair.megaJobMaxPlayers`：全服/主库筛查开关与万级作业最大去重人数上限（默认 `50000`）
  - `gm.ops.customPanelEnabled` / `gm.ops.customPanelMaxBytes`：沙箱 `iframe` 自定义运维面板开关与 HTML 体积限制
- 路由：`GET /gm-console/api/ops/repair/patches`、`GET /gm-console/api/ops/repair/patches/available`、`POST /gm-console/api/ops/repair/patches/load`、`POST /gm-console/api/ops/repair/patches/unload`、`POST /gm-console/api/ops/repair/patches/compile-and-deploy`、`POST /gm-console/api/ops/repair/patches/upload-and-deploy`、`GET /gm-console/api/ops/repair/patches/drafts`、`POST /gm-console/api/ops/repair/patches/drafts/:draftId/approve`、`POST /gm-console/api/ops/panels/:patchId/:panelId/ticket`、`GET /gm-console/ops-panels/:patchId/:panelId?ticket=...`。

---

## 4. 三期：受控 JVM 字节码方法体热更新（`HotUpdateAgent` 工程化）

三期实现了无需新增补丁接口、直接在线热替换游戏逻辑类方法体字节码并支持分级原子回滚的能力，同时保留了严格的 Fail-Closed 安全隔离。

### 4.1 独立 Agent 与旧版兼容（`hotupdate-agent` & `loadagent`）
1. **仓内独立子模块 `hotupdate-agent`**：
   - `hotupdate-agent/pom.xml` 脱离父 POM 依赖继承（**零第三方依赖**，仅用 JDK 21 标准库与 `java.lang.System.Logger`），产物为 `hotupdate-agent/target/hotupdate-1.0.jar`。
   - Manifest 完整声明：`Premain-Class: cn.game.hotupdate.agent.HotUpdateAgent`、`Agent-Class: cn.game.hotupdate.agent.HotUpdateAgent`、`Can-Redefine-Classes: true`、`Can-Retransform-Classes: true`。
   - **安全化改造**：仅捕获并持有 `Instrumentation`，彻底禁用旧版自动扫描工作目录 `./cn` 的 `WatchDir` 无人值守 `redefineClasses`。
   - 注意：`hotupdate-1.0.jar` 严禁放入 `game/target/lib` 类路径，生产通过 JVM 参数 `-javaagent:/path/to/hotupdate-1.0.jar` 挂载。
2. **外部 `D:\work-all\game\loadagent` 兼容与启动保护**：
   - `HotUpdateInstrumentationBridge` 顺序反射探测 `cn.game.hotupdate.agent.HotUpdateAgent` 与旧外部类 `cn.syq.hot.agent.HotUpdateAgent` 的 `getInstrumentation()`（若继续独立发版外部 `loadagent`，需移除其中 `logback-classic` 依赖、补齐 `Premain-Class` 并关闭 `./cn` 自动监听）。
   - `ServerContext.initHotUpdate()` 优先复用 `-javaagent` (`PREMAIN_ACTIVE`)；仅显式开启 `gm.hotupdate.allowDynamicAttach=true`（或遗留 `Config.hotUpdate=true`）时才尝试动态 Attach，缺失 JAR 或附加失败仅降级记录 `JAR_NOT_FOUND` / `ATTACH_FAILED`，**不再触发 `handleStartFail` / `System.exit(1)` 导致开服失败**。
   - 废弃旧版 `cn.game.util.HotUpdateAgent` 内的 `WatchDir` 与存在 `in.available()` 截断风险的读取方法。
3. **`RuntimeIdentityInventory` 严格运行身份联动**：
   - 保留既有启动参数拦截（Apollo `config/hot.update = true` 时拒绝）；
   - 仅当进程**实际执行过 `redefineClasses`**（`HotUpdateRuntimeState.redefineGeneration()` 单调递增）后，严格运行身份校验才会不可逆拒绝（`RUNTIME_CODE_HOT_UPDATED`）；**仅预挂 `-javaagent` 但未发生热更的进程仍可正常通过严格身份校验**。

### 4.2 支持更新什么 & 严格结构预检规则（JDK 21 v65）
1. **支持制品格式**：
   - 位于各 `GameServer` 本机受控目录 `gm.hotupdate.dir` 内的单个 `.class` 文件（按文件名或包路径存放），以及多类联合热更包 `.zip` / `.jar`（适合主类连同静态内部类/匿名类或关联多类一次原子替换）。
2. **包名与类边界限制**：
   - **白名单前缀**：必须匹配 `gm.hotupdate.allowedPackages`（默认 `cn.game.games.`）。
   - **不可覆盖的硬黑名单**：拒绝 `java.`、`javax.`、`jdk.`、`sun.`、`com.sun.`、`io.vertx.`、`org.springframework.`、`cn.game.core.`、`cn.game.hotupdate.`、`cn.syq.hot.`、`cn.game.games.net.game.gm.`、`cn.game.games.core.runtime.`、`cn.game.games.net.game.remote.`，以及动态代理类（`$Proxy`、`$$ByteBuddy$$`、`$$SpringCGLIB$$`）。
   - 仅替换 `GameServer` 宿主类加载器**已加载且 `isModifiableClass` 为 `true`** 的类（绝不调用 `Class.forName` 触发 `<clinit>`，排除二期补丁类加载器内的类）。
3. **JDK 21 结构兼容预检 (`ClassFileCompatibilityChecker`)**：
   - 基于 ByteBuddy shaded ASM9 (`Opcodes.ASM9`) 与原始字节头校验，要求：
     - 魔数必须为 `0xCAFEBABE`，主版本号 ∈ `[45, 当前 JVM 主版本]`，未启用 `--enable-preview` 时拒绝预览次版本 `65535`。
     - 与当前线上内存字节码相比，**类名、父类、接口列表、类/字段/方法访问修饰符、全部字段名与描述符、全部方法名与描述符（含 Lambda 合成方法）、`NestHost` / `NestMembers` / `PermittedSubclasses` (sealed) / `RecordComponents` 必须完全一致**。
   - **精准语义警示**（提示而不阻断）：检测到 `static final` 编译期常量变更时提示“调用方已内联常量不会刷新”；检测到 `<clinit>` 方法体摘要变更时提示“JVM 不会重跑静态初始化块”；固定提示“正在执行栈帧中的旧方法需退出重入后生效”。

### 4.3 两阶段集群协议、快照与原子回滚
1. **阶段 1 — 全集群 DryRun 预检 (`POST /gm-console/api/ops/hotupdate/dryrun`)**：
   - 全部活跃 `GameServer` 节点（`10s` RPC 超时，虚拟线程隔离 0 号邮箱）各自从本机受控目录流式读取制品并核对 SHA-256，捕获基线字节码并跑结构预检。
   - 100% 节点通过后，协调器签发一次性 `dryRunToken`（默认 5 分钟 TTL，绑定制品名、SHA-256、排序后节点集合及各节点当前基线摘要）。
2. **阶段 2 — 全集群原子应用 (`POST /gm-console/api/ops/hotupdate/apply`)**：
   - 协调器单飞锁互斥（并发提交返回 HTTP `409`），原子消费 `dryRunToken`，确认活跃节点集合未变化后分配 `txId` 并行下发各节点单次 `redefineClasses`。
   - **失败自动补偿**：任意节点失败或 RPC 超时，立即向已成功节点与超时节点并发补偿下发 `rollbackCodeHotUpdate(txId)`（`5s` 超时），并在未执行过该 `txId` 的节点登记 `abortedTxIds` 墓碑（10 分钟 TTL / 上限 1024）防止迟到 `apply` 导致集群状态分裂。
3. **快照保留与多级回滚 (`POST /gm-console/api/ops/hotupdate/rollback`)**：
   - 首次热更前捕获并永久锁定 `baseline`（永不淘汰）；中间历史默认单类最多保留 `5` 版，全局中间缓存默认上限 `32MB`。
   - 支持三种回滚模式：
     - `TX`：按栈顶 `txId` 撤销该批次（校验位于全部受影响类栈顶，防止乱序覆盖）。
     - `PREVIOUS`：回滚最近一次生效批次，恢复到上一版本。
     - `BASELINE`：一键将所有热更类恢复至进程最初的 `baseline` 并清空前向批次栈。

### 4.4 三期关键配置项（`GmSecurityPolicy`）与接口
- 配置项（默认值均 Fail-Closed）：
  - `gm.hotupdate.enabled` / `GM_HOTUPDATE_ENABLED`：是否启用（默认 `false`）
  - `gm.hotupdate.dir` / `GM_HOTUPDATE_DIR`：受控字节码目录（默认 `ops-hotupdate`）
  - `gm.hotupdate.allowedPackages` / `GM_HOTUPDATE_ALLOWED_PACKAGES`：逗号分隔允许包前缀（默认 `cn.game.games.`）
  - `gm.hotupdate.maxBytes` / `GM_HOTUPDATE_MAX_BYTES`：单制品体积上限（默认 `16MB`）
  - `gm.hotupdate.maxHistoryPerClass` / `GM_HOTUPDATE_MAX_HISTORY_PER_CLASS`：单类中间版本上限（默认 `5`，范围 `[1, 100]`）
  - `gm.hotupdate.maxSnapshotCacheBytes` / `GM_HOTUPDATE_MAX_SNAPSHOT_CACHE_BYTES`：全局中间快照缓存上限（默认 `32MB`）
  - `gm.hotupdate.allowDynamicAttach` / `GM_HOTUPDATE_ALLOW_DYNAMIC_ATTACH`：是否允许启动回退动态 Attach（默认 `false`）
- 控制台接口（`GmWebConsoleServer`）与界面（`#tabOps -> 🔥 代码热更新`）：
  - `GET /gm-console/api/ops/hotupdate/status`（`READONLY`，`?cluster=true|false`，脱敏不回传物理目录与原始字节码）
  - `GET /gm-console/api/ops/hotupdate/available`（`ADMIN`，扫描受控目录候选文件与 SHA-256）
  - `POST /gm-console/api/ops/hotupdate/dryrun`（`ADMIN` + 非空 `reason`）
  - `POST /gm-console/api/ops/hotupdate/apply`（`ADMIN` + 非空 `reason` + `dryRunToken`）
  - `POST /gm-console/api/ops/hotupdate/rollback`（`ADMIN` + 非空 `reason`，`mode=TX|PREVIOUS|BASELINE`）
  - `GET /gm-console/api/ops/hotupdate/audit`（`READONLY`，读取持久化 `hotupdate.*` 审计日志）

---

## 5. 上线与快速操作检查清单

1. **构建独立的 `hotupdate-1.0.jar`**：
   ```powershell
   mvn -B -pl hotupdate-agent clean package
   # 输出: hotupdate-agent/target/hotupdate-1.0.jar（勿复制进 game/target/lib/）
   ```
2. **启动命令接入三期能力（按需组合参数）**：
   ```bash
   # GameServer JVM 参数示例（推荐生产通过 -javaagent 挂载）
   -javaagent:/path/to/hotupdate-1.0.jar \
   -Dgm.repair.patchEnabled=true \
   -Dgm.repair.patchDir=/path/to/ops-repair-patches \
   -Dgm.hotupdate.enabled=true \
   -Dgm.hotupdate.dir=/path/to/ops-hotupdate
   ```
   - 运维投放补丁 JAR 或字节码制品（`.class`/`.zip`/`.jar`）前，需同步到**集群全部活跃 `GameServer` 节点**对应的本机目录。
3. **标准操作节奏**：
   - **二期补丁**：扫描目录 → 核对 SHA-256 集群加载 → 选单人先跑 `DryRun` 通过 → 解锁真实执行（单人/批量）→ 用毕「排空卸载」。
   - **三期热更**：扫描目录 → 核对 SHA-256 → 点「1. 全集群 DryRun 结构预检」确认 100% 通过 → 填 `reason` 点「2. 确认全集群应用」→ 观测业务效果，异常随时点 `TX` / `PREVIOUS` / `BASELINE` 回滚。
4. **核心回归验证命令**：
   ```powershell
   mvn -B -pl hotupdate-agent clean package
   pwsh -NoProfile -File .ai-workspace/scripts/run-java-tests.ps1 -Project game -Test *HotRepair*Test,*OpsRepair*Test,*PlayerScreening*Test,*CustomPanel*Test,*HotUpdate*Test,ClassFileCompatibilityCheckerTest,RuntimeIdentityInventoryTest,GmSecurityPolicyAnd0x77Test,GmWebConsole*Test,GmPlatformOptimizationTest,MiniClientGmWorkbenchHttpTest,GmSchemaCompletenessTest
   ```

---

## 6. 核心源码文件索引

| 模块 | 关键文件 |
| :--- | :--- |
| Agent | `hotupdate-agent/pom.xml`、`hotupdate-agent/src/main/java/cn/game/hotupdate/agent/HotUpdateAgent.java` |
| Core 桥接与身份 | `core/src/main/java/cn/game/core/hotupdate/{ClassRedefiner,HotUpdateRuntimeState,HotUpdateInstrumentationBridge}.java`、`core/src/main/java/cn/game/core/base/ServerContext.java`、`core/src/main/java/cn/game/core/runtime/RuntimeIdentityInventory.java` |
| 一期与万级分批/筛查 | `game/src/main/java/cn/game/games/net/game/gm/repair/{OpsRepairService,OpsRepairBatchManager,OpsRepairMegaJobManager,OpsPlayerScreeningService}.java` |
| 二期/M2/M3 补丁与沙箱面板 | `game/src/main/java/cn/game/games/net/game/gm/repair/patch/{HotRepairPatch,HotRepairPatchState,HotRepairPatchClassLoader,HotRepairPatchBundle,HotRepairPatchRegistry,HotRepairPatchClusterCoordinator,HotRepairSourceCompiler,HotRepairStaticSecurityScanner,HotRepairQuerySpec,HotRepairPatchConflictException}.java`、`game/src/main/java/cn/game/games/net/game/gm/web/OpsCustomPanelService.java` |
| 三期代码热更新 | `game/src/main/java/cn/game/games/net/game/gm/hotupdate/{HotUpdateArtifactLoader,ClassFileCompatibilityChecker,HotUpdateSnapshotStore,CodeHotUpdateManager,HotUpdateClusterCoordinator}.java` |
| 安全、RPC 与控制台 | `game/src/main/java/cn/game/games/net/game/gm/GmSecurityPolicy.java`、`game/src/main/java/cn/game/games/net/game/remote/{GameServerInterface,GameServerImpl}.java`、`game/src/main/java/cn/game/games/net/game/gm/web/GmWebConsoleServer.java`、`game/src/main/resources/gm-console/index.html` |
