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

## 五、AI 协同的「双机物理隔离 + 阶梯探顶 + 单假设闭环」工作流

### 1. 物理隔离三端拓扑
- **Windows 开发控制机**：AI 主控端（代码修改、本地编译与 JUnit/双轨正确性门禁、下发部署与压测指令、汇总对比报告）；
- **Linux 压测客户端（`192.168.109.129` / `loadgen`）**：独立运行 `simulationclient`（`/server/stress` + `/server/jdk25`），消除发压端与被测端争抢 CPU/网卡以及 Windows 本机后台干扰；
- **Linux 游戏服务端（`192.168.109.128` / `test`）**：独立运行中间件与 `LoginServer`/`CrossServer`/`GameServer`，由 `/server/ops/bin/profile.sh` 采集无干扰运行时画像。

### 2. 标准四步闭环流程
1. **阶梯探顶找拐点（Step-Load Knee-Point Discovery）**：
   - 使用 `ops/deploy/run-stepload.ps1` 按阶梯（如 `20 -> 50 -> 100 -> 200 -> 400` 机器人）自动递增施压；
   - 找到**吞吐量（RPS）增速放缓或持平、同时 P99 延迟开始陡增（或 CPU 达到 60%~80%）的拐点负载**——只有在拐点附近抓取 JFR，热点才是真正的容量瓶颈。
2. **锁定基线与五维分诊（Baseline & Triage）**：
   - 在拐点负载跑出干净基线 `perf-report.json`，结合 JFR 视图与服务端 `/gm-console/api/ops/perf` I/O 放大指标定位 **Top 1 瓶颈**。
3. **单假设修改与本地正确性硬门禁（Single-Hypothesis & Correctness Gate）**：
   - 每轮迭代**只修改一个明确假设**；
   - **严禁牺牲业务正确性换取跑分**（不删校验、不破持久化语义、不引并发竞态）；部署前必须先在本地通过 `mvn compile` 与相关 JUnit / 模块验收回归。
4. **重部署同口径复测与自动裁决（Keep or Revert）**：
   - 部署至 `test` 服后，由 `loadgen` 以**完全相同**的负载参数复测并与基线自动对比：
   - 响应率不降且核心指标显著改善 → **保留（KEEP）**并进入下一瓶颈；
   - 无明显收益或出现延迟/错误率退化 → **立即回退（REVERT）**代码与远端版本，杜绝无效复杂代码残留。
