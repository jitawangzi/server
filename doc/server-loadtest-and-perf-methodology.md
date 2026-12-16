# Java 游戏服务器压力测试与 AI 协同性能优化方法论

> **定位**：面向服务端研发与运维人员的宏观性能工程指南，结合本项目实际架构（**全面采用 OpenJDK 25 LTS 运行时 + Vert.x 5 + 实体串行邮箱 `ActorMailbox`/`TaskExecutorService` + `AsyncUtils.await` + 定时全量快照保存 `PlayerSaveCoordinator`**）定义标准化压测分级、测量工具选型、云数据库/云缓存无宿主机权限观测方法与 AI 协同调优范式。  
> **单一真源约定（SSOT）**：本文档聚焦架构因果模型与方法论原理；日常运维与压测命令速查见 [.ai-workspace/context/linux-ops-and-perf.md](../.ai-workspace/context/linux-ops-and-perf.md)；**AI 自主调优的硬性红线、测量契约、A/B 类问题分流、噪声标定与两阶段裁决细则以 [.ai-workspace/skills/perf-tuning-loop/SKILL.md](../.ai-workspace/skills/perf-tuning-loop/SKILL.md) 为唯一维护真源**。

---

## 一、双视角因果模型：客户端症状 vs 服务端病因

压力测试不能只看单一端数据，必须将**外部体感（SLI/SLO）**与**内部资源消耗（Profiling & Telemetry）**在同一时间窗口对齐：

1. **客户端视角（`simulationclient` 运行于独立压测机 `192.168.109.129`）—— 体验裁判**：
   - 回答**「能扛多少同时在线（CCU）与吞吐（RPS）、慢不慢（P50/P90/P99）、丢不丢包（响应率/错误率）」**；
   - 局限：只能观测外部症状，无法直接回答“时间消耗在服务端哪一段”。
2. **服务端视角（JDK 25 JFR + 虚拟线程 JSON Dump + 进程内轻量探针）—— 病灶显微镜**：
   - 回答**「慢协议的耗时究竟花在排队、CPU、锁/Pinning、GC 还是外部数据库/缓存/跨服 RPC」**。

### 核心协议延迟分解方程

在本项目「Netty/Vert.x 接入 → 按实体 ID 虚拟线程邮箱串行 → `AsyncUtils.await` 同步化 I/O」架构下，任意单条请求的总往返耗时（RT）满足：

$$
T_{\text{协议RT}} = T_{\text{网络/EventLoop}} + T_{\text{邮箱排队(Mailbox Queue)}} + T_{\text{CPU计算/序列化}} + T_{\text{虚拟线程调度/Pinning}} + T_{\text{外部I/O(MySQL/Redis/Cross RPC)}} + T_{\text{GC/Safepoint停顿}}
$$

**性能调优的第一性原理**：
1. **按延迟分解归因**：先锁定 $T_{\text{协议RT}}$（P50/P90，样本充足时看 P99）超标的目标协议，再通过服务端 JFR 与运行时探针将耗时精确归因到上述 **6 项中的主导项**；
2. **以「单请求资源成本」为核心效率标尺**：在机器人按固定间隔发包的受控负载下，客户端吞吐（RPS）由发压速率决定而非服务端上限。因此除探顶找容量上限外，衡量优化是否有效应优先看 **每请求 CPU 毫秒数（`cpuMsPerRequest`）、每请求分配字节数（`allocBytesPerRequest`）、每请求 I/O 次数（`sqlPerRequest` / `redisPerRequest` / `rpcPerRequest`）** 与目标协议分位延迟是否显著下降。

---

## 二、云 MySQL / 云 Redis（无宿主机权限）下的客户端侧观测方法

生产或云上预发环境中，MySQL（RDS）与 Redis 通常为云托管实例，游戏服无法 SSH 登录数据库宿主机抓取 `top`/`iostat`。此时通过**游戏服侧（即 DB/Redis 客户端侧）的四维探针**，不仅能准确判断云实例健康度，而且**业务代码归因能力优于单纯看云主机 CPU 曲线**：

### 1. 连接池借用耗时 vs 实际执行耗时（区分“池饥饿”与“云端慢”）
- **MySQL（HikariCP + MyBatis）**：
  - 观测 `threadsAwaitingConnection`、`activeConnections`、`CONNECTION`（借连接耗时）与 `SQL`（实际执行耗时）：
  - 若 **借连接耗时长、单条 SQL 执行快**：说明游戏服连接池偏小，或存在未及时释放的长事务/慢逻辑占满连接；
  - 若 **借连接快、单条 SQL 执行慢**：说明云 RDS 存在慢查询（缺失索引/全表扫描）、行锁争用或云实例 IOPS/CPU 触顶。
- **Redis（Redisson / `RedisUtil`）**：
  - 观测单次命令耗时分布（`over10ms` 计数与最大值）及失败/超时计数；内网正常单次 RTT 应在 `0.2~1.5ms` 量级，若普遍涨至 `5~20ms+` 通常代表云 Redis 主线程饱和（热 Key / 大 Key / 慢命令）或网络带宽触顶。

### 2. 单协议 I/O 放大系数（云环境头号隐形瓶颈）
- 核心指标：**`sqlPerRequest = 窗口内 SQL 总次数 / 协议总请求数`**、**`redisPerRequest = 窗口内 Redis 总次数 / 协议总请求数`**、**`rpcPerRequest = 窗口内跨服 RPC 总次数 / 协议总请求数`**。
- 本机回环测试时单次 Redis 仅 `0.05ms`，循环调用 50 次（N+1 查询）不易察觉；迁移到云实例后内网单次 RTT 为 `0.5~1ms`，50 次串行 `AsyncUtils.await` 会直接叠加出 `25~50ms` 的硬延迟。通过放大系数可一眼识别 N+1 调用并改为批量（Pipeline / `RBatch` / 内存缓存）。

### 3. 读写负载体积（Payload Size）
- 观测快照压缩后字节数（`PlayerDataSnapshot` / `CborSnappyUtil` 的平均与最大字节数）与高频大报文读写。
- 云 Redis 与云 RDS 的**内网吞吐带宽（MB/s）**往往比 CPU 更早达到实例规格上限；控制单玩家快照体积与避免全量读写大 Hash/List 是云上扩容的关键。

### 4. JDK 原生与自定义 JFR 事件（同一时间轴对齐）
- JDK 25 JFR 原生采集 `socket-reads-by-host` / `socket-writes-by-host`（直接按云 MySQL `3306`、云 Redis `6379` 聚合网络等待总时长）；
- 结合进程内零开销自定义 JFR 事件（`cn.game.perf.SqlOp`、`cn.game.perf.RedisOp`、`cn.game.perf.RpcOp`），在 `profile.sh` 未开启录制时由 JVM JIT 内联为空操作（零开销），开启录制时自动写入 `recording.jfr`，无需任何外部 APM Agent 即可与 CPU 热点同屏分析。

---

## 三、游戏服压测的「四层阶梯模型」（L1 → L4）

游戏服务器是**强有状态服务**（内存常驻玩家对象、跨服共享公会/排行榜、周期性异步全量落盘），严禁一上来只跑模糊的大杂烩混压。标准压测按四层推进：

| 层级 | 模型名称 | 施压方式 | 核心检验目标 |
|---|---|---|---|
| **L1** | **单协议/单模块基准压测（Micro-Load）** | 使用 `-ProtocolFilter` 仅发送单一高频模块协议（如战斗结算、抽卡、商店、公会列表） | 测算模块纯代码吞吐上限、排查配表全表扫描（未走索引 Map）、高频临时对象分配与单协议 N+1 Redis/SQL |
| **L2** | **开服登录风暴压测（Login Storm）** | 高并发速率（`LoginConcurrency` 调高、`LoginIntervalMs` 调小）集中涌入大量新建/存量账号 | 检验 `LoginServer` HTTP 鉴权、创角唯一约束与 ID 生成、`GameServer` 冷加载玩家全量数据及 HikariCP 峰值承受力 |
| **L3** | **共享状态热点争用压测（Contention）** | 多机器人同时针对**同一共享实体**发起操作（同公会、同跨服活动、世界聊天广播、同排行榜刷新） | 专门暴露单实体邮箱（如热点 `guildId` 的 `ActorMailbox`）队列积压、Redisson 分布式锁排队与跨服 EventBus 吞吐上限 |
| **L4** | **稳态混压与浸泡压测（Soak & Save-Storm）** | 按真实在线行为权重持续运行 `30min ~ 2h+`，覆盖多个定时全量存库周期与整点/跨天重置 | 检验老年代（Old Gen）与物理内存（RSS）是否存在内存泄漏、`PlayerSaveCoordinator` 批量写库是否引发协议 P99 周期性毛刺、是否存在虚拟线程永久挂起泄漏 |

### 压测工具演进与针对性测试用例开发（M1 / M2 / M3）

现有的 `simulationclient`（`ServerTestContext` + `messages.csv`）早期主要面向**协议级随机混压**快速构建，适合宏观端到端体检（**M1**），但面对需要复杂前置业务状态、多机器人并发争抢同一公会/活动实体（L3）或局部底层算法/序列化热点时，直接跑随机协议往往打不到痛点或信噪比极低。因此性能优化应**按问题选工具**：
- **M1（协议级通用远端压测）**：使用 `run-loadtest.ps1` / `run-stepload.ps1` 跑全协议混压、`-ProtocolFilter` 单模块压测或长时浸泡，并可按需独立迭代增强 `simulationclient` 本身的发压与统计能力；
- **M2（针对性业务场景压测）**：由 AI 复用 `simulationclient` 客户端测试 SDK 编写专门的场景压测类（例如构造 50 个账号加入同一公会并发砍价/刷榜，或高并发集中登录），在独立压测机 `129` 上精准复现热点；
- **M3（进程内组件微基准）**：针对纯 CPU / 内存分配热点（如配表检索、快照压缩、高频时间/集合工具），编写带预热与分配统计的独立 JUnit 基准（`*PerfBenchmark`），在毫秒级低噪声下验证微观收益。

---

## 四、结合本服架构的「六维服务端体检清单」

每次压测采样后，按以下 6 个维度逐项过筛：

1. **虚拟线程、锁竞争与实体邮箱层（最高优先级，对齐 JDK 25 JEP 491）**
   - **热点邮箱积压与锁竞争（Mailbox Backlog & Monitor Contention）**：优先检查 `MAILBOX_QUEUE` 分位耗时、单邮箱 `queueSize` 与 JFR `contention-by-site`。本项目统一运行在 **OpenJDK 25 LTS** 上，得益于 JDK 24 引入的 **JEP 491**，纯 Java `synchronized` 块内阻塞 I/O 已可正常卸载虚拟线程而**不再常规钉死（Pin）底层 Carrier 平台线程**；因此调优重点应放在**真正的锁竞争串行等待与公共邮箱（如 `0` 号邮箱、热门公会邮箱）阻塞**，切勿盲目为“防 Pinning”把 `synchronized` 机械替换为 `ReentrantLock`。
   - **残余 Native / `<clinit>` Pinning**：仅当 JFR `pinned-threads`（`VirtualThreadPinned`）实际计数 `> 0` 时，定向排查 JNI/本地栈帧或类初始化期阻塞。
   - **虚拟线程挂起泄漏（等效死锁）**：检查 `ExecutionMonitor` 超时告警与 `vthreads-end.json` 中大量停留在同一 `cn.game.*` 栈帧的 `WAITING` 虚拟线程（常见于外部 Future 未完成或死等回调，导致对应玩家邮箱永久停摆）。
2. **Netty / Vert.x EventLoop 接入层**
   - 确保 `vert.x-eventloop-thread` 无重度业务逻辑、无同步文件/网络阻塞；关注广播型协议（聊天、视野、全服推送）引起的序列化放大与写缓冲积压。
3. **CPU 计算与序列化层（JDK 25 JEP 509 `cpu-time-hot-methods`）**
   - 优先看 `cpu-time-hot-methods`（真实 CPU 时间，不受 Safepoint 偏差误导）：重点排查 `Manager.list().stream().filter(...)` 全表遍历、重复属性重算、JSON/Protobuf 冗余编解码、压测期未关闭的高频大文本日志。
4. **内存分配与 GC 停顿层**
   - **单玩家在线内存成本**：稳态 FullGC 后老年代存活内存 ÷ 在线人数 = 单 CCU 内存开销，据此核算单节点最大安全承载人数；
   - **分配热点与停顿**：检查 `allocation-by-site`（消除高频 `Calendar`、装箱、集合扩容、临时 `byte[]`），确保 `gcPauseRatioPercent < 1%`、单次最大 GC STW `< 50ms`（避免触发 ZooKeeper/Netty 心跳超时）。
5. **持久化与数据库/缓存层**
   - 核对 `/gm-console/api/ops/perf`（及 `TimingMetrics`）中的 `SQL`、`CONNECTION`、`REDIS`、`RPC_WAIT`、`SNAPSHOT`、`TRANSACTION` 耗时分布与 `over10ms` 比例，确认定时存库平滑无尖刺。
6. **宿主机系统水位**
   - 核对 CPU（探顶压至 `70%~80%` 最易暴露真实热点）、可用物理内存（严禁触发 Swap）、文件句柄（`ulimit -n >= 65535`）与临时端口范围。

---

## 五、AI 协同的双机物理隔离与闭环调优架构

### 1. 物理隔离三端拓扑
- **Windows 开发控制机**：AI 主控端（热点归因、A/B 类问题分流与开发者取舍确认、单问题代码修改、表征单测与本地编译门禁、下发部署与压测指令、执行规则化对比裁决）；
- **Linux 压测客户端（`192.168.109.129` / `loadgen`）**：独立运行 OpenJDK 25 LTS 与 M1/M2 压测负载（`/server/stress`），消除发压端与被测端争抢 CPU/网卡以及 Windows 本机后台干扰；
- **Linux 游戏服务端（`192.168.109.128` / `test`）**：独立运行 OpenJDK 25 LTS、中间件与 `LoginServer`/`CrossServer`/`GameServer`，由 `/server/ops/bin/profile.sh` 与 `/gm-console/api/ops/perf` 采集对齐稳态窗口的运行时画像。

### 2. 闭环调优执行规程（单一真源引用）

AI 与研发协作开展性能调优时，核心遵循**「测量有效性契约先行 → A/A 噪声标定 → 可证伪假设 → 纯 Bug 直修 vs B 类设计取舍一次性向开发者确认 → 严格一次只改一个问题（压测工具改造与服务端改动分轮隔离）→ 两阶段自适应复测与规则化裁决（保留滚动基线 / 补丁级精准回退）」**。

为避免多处文档规则漂移，上述全部执行红线、判定阈值、`state.json` 状态持久化与 Phase 0 ~ Phase 7 操作细则统一维护于唯一真源：
- **[.ai-workspace/skills/perf-tuning-loop/SKILL.md](../.ai-workspace/skills/perf-tuning-loop/SKILL.md)**
