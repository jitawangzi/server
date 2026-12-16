# Java 游戏服务器压力测试与 AI 协同性能优化方法论

> **定位**：面向服务端研发与运维人员的宏观性能工程指南，结合本项目实际架构（**JDK 21/25 虚拟线程 + Vert.x 5 + 实体串行邮箱 `ActorMailbox`/`TaskExecutorService` + `AsyncUtils.await` + 定时全量快照保存 `PlayerSaveCoordinator`**）定义标准化压测分级、云数据库/云缓存无宿主机权限观测方法与 AI 自主闭环调优范式。  
> **AI 实操真源**：具体命令参数与自主调优 SOP 见 [.ai-workspace/context/linux-ops-and-perf.md](../.ai-workspace/context/linux-ops-and-perf.md) 与 [.ai-workspace/skills/perf-tuning-loop/SKILL.md](../.ai-workspace/skills/perf-tuning-loop/SKILL.md)。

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

**性能调优的第一性原理**：先通过压测客户端锁定 $T_{\text{协议RT}}$（尤其是 P99）超标的目标协议，再通过服务端 JFR 与运行时探针将耗时精确归因到上述 **6 项中的主导项**，每次只针对占比最高的单一瓶颈做可证伪优化。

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

---

## 四、结合本服架构的「六维服务端体检清单」

每次压测采样后，按以下 6 个维度逐项过筛：

1. **虚拟线程与实体邮箱层（最高优先级）**
   - **Carrier Pinning（平台线程钉住）**：检查 JFR `pinned-threads` 与虚拟线程 Dump 中持锁阻塞项。一旦虚拟线程在 `synchronized` 块内触发阻塞 I/O，会钉死底层 Carrier 线程（数量通常等于 CPU 核数），引发全服吞吐骤降而 CPU 利用率偏低。
   - **虚拟线程挂起泄漏（等效死锁）**：检查 `ExecutionMonitor` 超时告警与 `vthreads-end.json` 中大量停留在同一 `cn.game.*` 栈帧的 `WAITING` 虚拟线程（常见于外部 Future 未完成或死等回调，导致对应玩家邮箱永久停摆）。
   - **热点邮箱积压（Mailbox Backlog）**：检查单邮箱 `queueSize` 与 `MAILBOX_QUEUE` 分位耗时，识别公共业务单点串行瓶颈。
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

## 五、AI 协同的「双机物理隔离 + 取舍确认 + 单问题实证闭环」工作流

### 1. 物理隔离三端拓扑
- **Windows 开发控制机**：AI 主控端（代码修改、本地编译与 JUnit/双轨正确性门禁、下发部署与压测指令、汇总对比报告）；
- **Linux 压测客户端（`192.168.109.129` / `loadgen`）**：独立运行 `simulationclient`（`/server/stress` + `/server/jdk25`），消除发压端与被测端争抢 CPU/网卡以及 Windows 本机后台干扰；
- **Linux 游戏服务端（`192.168.109.128` / `test`）**：独立运行中间件与 `LoginServer`/`CrossServer`/`GameServer`，由 `/server/ops/bin/profile.sh` 采集无干扰运行时画像。

### 2. 两大核心调优纪律（动刀前必守）

#### 纪律一：区分「纯 Bug 直修」与「设计取舍先和开发者确认」
游戏服务器中的许多“性能开销”并非低级编码错误，而是架构师在**数据一致性、弱网容错、并发安全、排障可观测性**与**极致性能**之间有意识做出的设计取舍。因此 AI 在动手修改前必须先定性分流：

| 问题分类 | 判定准则 | 典型案例 | 处置规则 |
|---|---|---|---|
| **A 类：纯实现缺陷 / 无损等价优化** | 修改后对外协议语义、实时一致性、并发串行保护边界、断线重放能力及日常排障体验**100% 不变** | 分页参数漏传、每次 SQL 重复查找不变的 Spring Mapper Bean、同语义无锁 `java.time` 替代高频 `Calendar` 分配、Log4j2 `additivity="true"` 误配导致同一条日志重复写 3 个文件 | AI 说明根因后，可直接进入单问题修改与压测验证闭环 |
| **B 类：设计取舍 / 架构与运维契约变更** | 触及实时性、可观测性、内存换容错、串行锁粒度或落盘安全窗口的折中权衡 | 关闭测试服 `Net` 协议明文日志（影响客户端联调抓包）、对公会列表/排行榜加本地 TTL 缓存（牺牲强实时可见性）、裁剪 `GameClient.recentMessages` 弱网重放包缓存、拆分 `playerId == 0` 登录串行邮箱、修改 `DAO` 线程模型/连接池并发度或存档脏标记窗口 | **严禁 AI 擅自修改**；必须先向开发者说明「原设计意图 → 拟改/折中方案 → 预期收益与副作用」，由开发者拍板确认后再执行 |

#### 纪律二：严格「一次只改一个问题」+「用测试数据证明实际有效（滚动基线）」
1. **单变量控制（禁止打包混改）**：即便火焰图同时暴露了多个瓶颈，每一轮构建、部署与压测**只允许修改唯一 1 个问题**。若把两个优化打包在同一轮上线压测，将无法归因各自贡献比例，甚至可能出现“A 优化提升了 30%，B 改动实际负优化了 10%，合起来看似提升 20% 却把劣化代码永久留在了主干”的隐患。
2. **双端数据实证（拒绝“理论上更快”）**：每一项修改必须在完全相同的压测负载参数下复测，并**同时在两端测试数据中得到证实**：
   - **客户端体感证据**：目标协议平均耗时 / P99 显著下降或整体 RPS 提升，且响应率不降、零报错；
   - **服务端病灶证据**：该问题直接对应的 JFR 采样热点帧、`MAILBOX_QUEUE` 排队、`sqlPerRequest`/`redisPerRequest`、锁等待或 GC 暂停占比同步显著下降。
3. **滚动基线（Rolling Baseline）与无实证即回滚**：
   - `Baseline_0` $\rightarrow$ 仅改问题 1 $\rightarrow$ 复测 `Iter_1` 实证有效（`KEEP`）$\rightarrow$ **将 `Iter_1` 锁定为新基线 `Baseline_1`** $\rightarrow$ 再仅改问题 2 $\rightarrow$ 复测 `Iter_2`（对比 `Baseline_1`）；
   - 若复测数据落在噪声区间（如 ±3% 内且服务端目标病灶未明显消除）或出现退化，说明**测试数据未能证明该修改实际有效**，立即执行回退（`REVERT`），绝不保留未经数据证实的复杂代码。

### 3. 标准五步闭环流程
1. **阶梯探顶找拐点（Step-Load Knee-Point Discovery）**：
   - 使用 `ops/deploy/run-stepload.ps1` 按阶梯（如 `20 -> 50 -> 100 -> 200 -> 400` 机器人）自动递增施压；
   - 找到**吞吐量（RPS）增速放缓或持平、同时 P99 延迟开始陡增（或 CPU 达到 60%~80%）的拐点负载**——只有在拐点附近抓取 JFR，热点才是真正的容量瓶颈。
2. **锁定基线与五维分诊（Baseline & Triage）**：
   - 在拐点负载跑出干净基线 `perf-report.json`，结合 JFR 视图与服务端 `/gm-console/api/ops/perf` I/O 放大指标列出瓶颈清单，并锁定**当前排第 1 的单一问题**。
3. **纯 Bug / 设计取舍定性与开发者确认（Classification & Confirmation Gate）**：
   - 判定该单一问题属于 **A 类（纯缺陷/无损等价优化）** 还是 **B 类（设计取舍）**；凡属 B 类或边界存疑项，先与开发者对齐取舍方案（如通过压测开关隔离调试日志 vs 压测性能）。
4. **单问题修改与本地正确性硬门禁（Single-Problem Edit & Correctness Gate）**：
   - **只落地这 1 个问题**的代码或配置变更；
   - **严禁牺牲业务正确性换取跑分**（不删校验、不破持久化语义、不引并发竞态）；部署前必须先在本地通过 `mvn compile` 与相关 JUnit / 模块验收回归。
5. **重部署同口径复测、数据实证与滚动基线（Prove, Keep & Roll Baseline, or Revert）**：
   - 部署至 `test` 服后，由 `loadgen` 以与当前活动基线**完全相同**的负载参数复测并自动对比：
   - 双端数据同时证实该单项优化显著有效 → **保留（KEEP），并将本轮报告设为下一问题的滚动新基线**；
   - 测试数据未能证实有效或出现延迟/错误率退化 → **立即回退（REVERT）**代码与远端版本，杜绝无效复杂代码残留。
