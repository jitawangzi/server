# 第七章双轨并行开发与 S8 SPI 接口握手约定（Step 0）

> 创建日期：2026-12-29  
> 上游总蓝图：[代码质量保障体系与零缺陷工程专题文档（第七章 / 第八章）](03_代码质量保障体系专题文档.md)  
> 适用范围：工作区 A（治理与编排轨）与工作区 B（Java 引擎轨）双订阅账号独立物理副本并行实施 **S1～S7**，并在新代码中按 **S8** 预先隔离 `HostQualitySpi` 边界。  
> 并行纪律依据：[parallel-development.md](../.ai-workspace/workflows/parallel-development.md) · [AGENTS.md](../AGENTS.md)

---

## 一、 双工作区多仓所有权矩阵（零冲突红线）

两工作区共享同一份总蓝图与本握手约定，通过**仓库物理边界与 `.ai-specs` 功能目录隔离**实现无冲突并行推进：

| 维度 | 工作区 A（账号 1 · 治理与编排轨） | 工作区 B（账号 2 · Java 引擎轨） |
|---|---|---|
| **独占写入仓库** | `.ai-workspace.git`（模板、Skill、PowerShell 门禁脚本、[verification-commands.json](../.ai-workspace/context/verification-commands.json)、`test-suites/*.json`） | `server.git`（`core/` 与 `game/` Java 源码、测试基座与测试资源） |
| **`.ai-specs.git` 隔离目录** | 仅写入 `.ai-specs/features/ZeroBugWorkflowGate/` | 仅写入 `.ai-specs/features/ZeroBugEngineKit/` |
| **只读层红线** | 严禁修改 `.ai-sop/`（L1）与 `.ai-stack/`（L2） | 同左；S1～S7 全部在宿主可写层落地，S8 再统一上浮抽离 |
| **跨轨禁写红线** | 不修改 `server.git` 下的任何 Java 生产/测试源码 | 不修改 `.ai-workspace/scripts/`、`skills/`、`templates/`、`verification-commands.json`、`test-suites/*.json` |
| **SOP 执行档位** | `S1`、`S3`、`S4` 及门禁整合统一按 **T2** 执行 | **`S2` 按 T3 执行**（触碰生产核心基类 [BasePlayerModule.java](../game/src/main/java/cn/game/games/core/BasePlayerModule.java) 与 [RequestInvariantAuditor.java](../game/src/main/java/cn/game/games/core/guard/RequestInvariantAuditor.java)）；`S5`、`S6`、`S7`（纯 `src/test` 测试层）按 **T2** 执行 |
| **同机运行防撞约定** | 进程内脚本/单测可与 B 轨随时并发跑 | 进程内 `arch-guard` / `stateful-pbt` / `dst-gate` 可与 A 轨并发跑；仅涉及 `18080` 真服端口（`live-acceptance`）或外部共享 MySQL/Redis 写库时与 A 轨错峰执行 |

> **合流同步节奏**：不在 S1～S7 全部写完后才首次合并，而是严格按 **Wave 1 完 → 合流联调**、**Wave 2 完 → 合流联调**、**Wave 3 完 → 合流联调** 三次小合流推进。每次合流由工作区 A 将工作区 B 新增的 JUnit 类统一登记进 `.ai-workspace/context/test-suites/*.json` 与对应门禁脚本/Profile。

---

## 二、 跨轨四项硬接口握手约定（A 轨脚本 ↔ B 轨引擎）

### 2.1 新增 `ArchitectureInvariantError` 标准不变量码

B 轨所有新守卫、预言机、攻击探针与故障仿真一旦检出违背，统一抛出 [ArchitectureInvariantError.java](../core/src/main/java/cn/game/core/guard/ArchitectureInvariantError.java)（继承 `AssertionError`，沿用第一阶段全链路穿透纪律，严禁被业务 `catch (Exception)` 吞没）：

| 不变量码（`invariantCode`） | 归属步骤 | 触发语义 |
|---|---|---|
| `MODULE_INVARIANT_VIOLATION` | **S2** | `BasePlayerModule#checkModuleInvariants()` 自检违背模块内生不变量 |
| `CLIENT_VIEW_TRI_STATE_MISMATCH` | **S2** | `ClientViewEquivalenceOracle` 检出三态视图不等：`View A（初始全量 ⊕ 增量 Response/Push 折叠） != View B（断线重登全量）` 或 `!= View C（真冷重载后全量）` |
| `EXPLOIT_INVARIANT_BREACHED` | **S5** | `ProtocolExploitFuzzer` 八大攻击向量（`EXP-01`～`EXP-08`）击穿系统不变量、产生资产刷取/吞噬或未捕获崩溃 |
| `EXHAUSTIVE_FAULT_RECONCILIATION_FAILED` | **S6** | SQLite 式第 $k$ 切点故障注入后重试/冷启恢复不满足总账与状态守恒 |
| `ACTOR_EVICTION_INFLIGHT_CORRUPTION` | **S7** | Orleans 式离线驱逐与在途异步回调对撞产生幽灵写入、旧实例覆盖或新节点数据污染 |
| `SNAPSHOT_BACKWARD_COMPAT_BROKEN` | **S7** | 历史存档二进制兼容语料库冷反序列化失败或字段语义回退 |

### 2.2 `06_design_contract.md` 契约元数据与表 3 扩展（A 轨 S1/S3 校验，B 轨对齐）

1. **100% 向后兼容既有元数据块**：保留 [check-design-contract.ps1](../.ai-workspace/scripts/check-design-contract.ps1) 既有的 `acceptance-target`、`mutation-target`、`dst-target`、`quint-spec` 校验规则不变。
2. **新增两项可选单行 JSON 元数据块**（单行 JSON 注释格式，严禁换行与 `TODO_CONTRACT_` 残留）：
   ```markdown
   <!-- pbt-target: {"testClasses":["cn.game.games.net.game.module.xxx.XxxStatefulPbtTest"],"minTrials":20,"stepsPerTrial":30,"requireClientViewOracle":true} -->
   <!-- exploit-target: {"moduleIds":["0x15"],"fuzzerTestClasses":["cn.game.games.core.guard.exploit.XxxExploitTest"],"vectors":["EXP-01","EXP-02","EXP-03","EXP-04","EXP-05","EXP-06","EXP-07","EXP-08"]} -->
   ```
3. **表 3（`PFS-*`）新增列**：在 [design-contract-starter.md](../.ai-workspace/templates/design-contract-starter.md) 的持久化与故障恢复语义表补充 **`客户端同步契约`** 列，显式声明字段下发方式（`PlayerAllInfo全量` / `按需Response` / `主动*Push` / `无前端视图`），由 `check-design-contract.ps1` 在严格模式下校验非空。

### 2.3 B 轨测试类与 A 轨门禁脚本/Profile 对接清单

为防止双工作区在开发期同时改 `.ai-workspace/context/test-suites/*.json` 与脚本产生合并冲突，双方提前锁定精确类名与入口名：

| 步骤 | B 轨交付的 JUnit 入口全限定类名（`game/src/test/java/`） | A 轨合流挂载入口与 Profile |
|---|---|---|
| **S2** | `cn.game.games.core.guard.view.ClientViewOraclePlatformTest` | Wave 1 合流挂入 `run-arch-guard.ps1` 与 `test-suites/arch-guard.json` |
| **S5** | `cn.game.games.core.guard.exploit.ExploitRedTeamPlatformTest` | A 轨新增 `.ai-workspace/scripts/run-exploit-gate.ps1`，注册 Profile `exploit-gate`（支持 `-Feature` / `-TestClass`） |
| **S6** | `cn.game.games.core.dst.SwarmAndExhaustiveFaultTest` | Wave 3 合流分别接入 `stateful-pbt` / `dst-gate`（支持 `-Seed <long>` 单种子重放） |
| **S7** | `cn.game.games.core.dst.ActorEvictionAndSnapshotCompatTest` | Wave 3 合流接入 `dst-gate`（历史二进制语料固定存放于 `game/src/test/resources/snapshots/`） |

### 2.4 S4 反证式审计证据卡 Schema（A 轨 S4 落地，总闭环两轨共用）

- **落盘路径**：`.ai-specs/features/<Feature>/findings/audit-evidence-card-<role>.json`
- **三路正交角色枚举（`auditorRole`）**：
  - `NUMERICAL_ASSET`：数值溢出、负数/零边界、重复 ID 扣费聚合与满上限吞资产猎手；
  - `CROSS_TABLE_LEGACY`：跨表父子配置 ID 归属越权与 `04_change_impact.json` 遗留切面核对猎手；
  - `ASYNC_VIEW_SYNC`：`AsyncUtils.await` / `LockUtil` 恢复快照一致性与增量 Push / 重登全量视图同步猎手。
- **结构硬约束**（由 A 轨新建校验脚本核验）：
  - `checks[]`：逐协议/逐写入口登记 `{ "protocol", "checkPoint", "file", "line", "symbol", "verdict": "OK|RISK" }`，校验脚本核实 `file:line` 在当前工作区物理存在且非空行/非纯注释行，杜绝敷衍 `PASS`；
  - `findings[]`：记录 `{ "id", "severity": "HIGH|MEDIUM|LOW", "file", "line", "summary", "proofStatus": "UNPROVEN_OBSERVATION|CONFIRMED_RED", "reproTest" }`；高危业务逻辑缺陷必须先经最小复现用例跑出真实 `RED`（`CONFIRMED_RED`）方可修改 `src/main`，严禁凭猜测改坏生产代码。

---

## 三、 S8 预留：五大轻量 `HostQualitySpi` 接口边界草图

> **黄金原则（轻预留、零过早重构）**：
> 1. **新代码（S2 / S5 / S6 / S7）从第一天起按下方 SPI 分层编写**；Phase 1～4 既有代码（`ArchitectureBytecodeScanner`、`InJvmMutationEngine`、`PlayerStatefulTestBase`、`DeterministicClusterSim`）保持不动，待 S8 时统一打包上浮至跨项目组件 `zero-bug-game-kit`。
> 2. **包隔离铁律**：
>    - 通用接口与无业务耦合引擎内核位于 `game/src/test/java/cn/game/games/core/guard/spi/`（以及 `view/`、`exploit/` 核心引擎），**严禁 `import cn.game.games.*` 下的具体游戏玩法模块、Handler 或配表类**，仅允许依赖 JDK 25、JUnit 5、Protobuf 标准 `Message`/`Descriptors` 及 `cn.game.core.guard.ArchitectureInvariantError`。
>    - 本服薄适配桥接实现集中放在 `game/src/test/java/cn/game/games/core/guard/host/`，负责对接 `Player`、`InProcessAcceptanceKit`、`CborSnappyUtil`、`DateUtil`、`Rnd`、`DeterministicClusterSim`。
> 3. **生产零开销与 Fail-Closed 底线**：
>    - `BasePlayerModule#checkModuleInvariants()` 为默认空方法，**生产/压测模式绝对不调用**（由 `RequestInvariantAuditor` 与 `PlayerDataSnapshot` 非生产态判空保护触发）；
>    - 所有新引擎、Swarm 变异器与 Fuzzer 入口首行均须校验 `RunMode != PRODUCTION && RunMode != PRESSURE`；`SwarmConfigSpi#applyMinimalLimits` 返回 `AutoCloseable`，强制在 `finally` 中无损还原内存配表，零跨测试污染。

```java
package cn.game.games.core.guard.spi;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

import com.google.protobuf.Message;

/**
 * 1. 时钟与可控随机源 SPI（桥接宿主 DateUtil / Rnd；供 S5/S6 消费）
 */
public interface ClockAndRngSpi {
    long nowMillis();
    void advanceMillis(long deltaMillis);
    void setFixedTimeMillis(long epochMillis);
    void clearFixedTime();
    void resetSeed(long seed);
}

/**
 * 2. 单实体串行域与生命周期 SPI（桥接宿主 MailboxExecutionScope / 驱逐逻辑；供 S2/S7 消费）
 */
public interface ActorScopeSpi {
    <T> T callInEntityScope(long entityId, Callable<T> action) throws Exception;
    void evictEntity(long entityId);
}

/**
 * 通用协议分发观测结果值对象（不含宿主 Player/GameClient 类型）
 */
public record ProtocolDispatchResult(
        int requestMsgId,
        int errorCode,
        Message response,
        List<Message> pushes) {
}

/**
 * 3. 协议执行与三态视图 SPI（供 S2 ClientViewEquivalenceOracle 与 S5 ProtocolExploitFuzzer 核心消费）
 */
public interface ProtocolAndViewSpi<TView> {
    ProtocolDispatchResult sendProtocol(long entityId, int msgId, Message request);
    List<ProtocolDispatchResult> sendProtocolConcurrent(long entityId, int msgId, Message request, int concurrency);
    /** 触发断线重登（内存态重下发，不走磁盘冷反序列化）并提取全量视图 View B */
    TView captureReloginFullView(long entityId);
    /** 触发真实持久化冷重载构建全新实体实例并提取全量视图 View C */
    TView coldReloadAndCaptureFullView(long entityId);
    /** 主动触发实体级内生不变量自检 */
    void assertEntityInvariants(long entityId);
}

/**
 * 4. 持久化编解码与第 k 切点穷举故障 SPI（供 S6 ExhaustiveFaultCampaign 与 S7 历史存档兼容语料库消费）
 */
public interface PersistenceAndFaultSpi {
    byte[] encodeSnapshot(long entityId);
    /** 对当前或历史版本二进制快照执行冷反序列化并校验可读与语义完整 */
    void decodeAndVerifySnapshot(long entityId, byte[] rawBytes);
    /** Pass 0：零故障运行场景，返回链路经过的副作用切点总数 N */
    int recordFaultCutPoints(Runnable scenario);
    /** Pass k：仅在第 k 个切点注入目标故障（如 TIMEOUT / COMMITTED_BUT_TIMEOUT / POWER_LOSS） */
    void runWithFaultAt(int cutPointIndex, String faultKind, Runnable scenario);
}

/**
 * 5. Swarm 配置极小化变异 SPI（供 S6 SwarmConfigMutator 消费）
 * 返回的 AutoCloseable 必须在 finally 中无条件恢复原始内存配表/阈值，杜绝跨测试污染。
 */
public interface SwarmConfigSpi {
    AutoCloseable applyMinimalLimits(long seed, Map<String, Integer> overrides);
}
```

> 注：文档第七章规划的第 5 项元数据 `DomainBytecodeSemantics.json` 主要面向 Phase 1 静态扫描器与 Phase 2 热变异算子的跨项目解耦，Wave 1～3 暂不触碰现有扫描/热变异核心类，留待 S8 统一抽离。

---

## 四、 分波次并行排期与总收官闭环

| 波次 | 工作区 A（治理与编排轨 · T2） | 工作区 B（Java 引擎轨 · S2 走 T3 / 其余 T2） | 合流交付标准 |
|---|---|---|---|
| **Wave 1** | **S1**（审批前 Spec 反诘 Skill + `PFS-*` 同步列 + `check-design-contract.ps1`）→ **S3**（T4 动态分级门禁焊死与 `tooling.tests.ps1` 回归） | **S2**（`BasePlayerModule#checkModuleInvariants` + `ClientViewEquivalenceOracle` + `ProtocolAndViewSpi` + 商店 `0x15` 正反例校准） | Wave 1 合流：A 轨将 `ClientViewOraclePlatformTest` 挂入 `arch-guard`，全量跑绿 `workspace-syntax` / `workspace-contract` / `workspace-script-tests` / `arch-guard` |
| **Wave 2** | **S4**（三路正交窄域猎手 Skill + `audit-evidence-card` 校验脚本 + `RED` 反证路由） | **S5-Engine**（`ProtocolExploitFuzzer` 八大外挂攻击向量引擎 + 8 漏洞靶场回归 + 真实模块首测） | Wave 2 合流：A 轨补齐 `exploit-red-teamer` Skill 与 `run-exploit-gate.ps1`，全量跑绿 `exploit-gate` 与 `workspace-script-tests` |
| **Wave 3** | 接入 S6/S7 门禁 Profile，整理全链路回归与多轮盲审验收清单，选 1 个标杆模块试跑 S1～S5 端到端闭环 | **S6**（Swarm 极小容量变异 + SQLite 第 $k$ 切点穷举故障循环）→ **S7**（Orleans 驱逐在途回调对撞 + 历史存档兼容语料库） | Wave 3 合流：A 轨将 S6/S7 测试类纳入 `stateful-pbt` / `dst-gate`，跑绿全套质量门禁 |
| **总收官闭环** | **双轨合流后统一启动多轮“异构窄域盲审 → `RED` 复现确认 → 修复 → 全套门禁回归”大闭环**（直接用刚建好的 S4 证据卡与 S5 探针自举反审全部新代码） | 同左 | 全部门禁零失败、多轮盲审高危 `CONFIRMED_RED` 清零 |
| **独立伴随轨** | — | 分批消化 [arch-guard-baseline.json](../game/src/test/resources/arch-guard-baseline.json) 存量冻结条目（当前 4,975 行），不阻塞主线收官 | 按模块收紧棘轮 |

---

## 五、 工作区 B 开工启动指令参考

待基于本提交新建工作区 B 独立物理副本与新分支后，可直接向工作区 B 会话发送以下开场指令：

> 你是第七章双轨并行开发的**工作区 B（Java 引擎轨）**。请先阅读 `doc/03_代码质量保障体系专题文档.md`（第七、八章）与 `doc/03_第七章双轨并行与SPI握手约定.md`。你独占 `server.git` 与 `.ai-specs/features/ZeroBugEngineKit/`，严禁修改 `.ai-workspace/`。请按 **T3** 档位启动 **Wave 1 / S2**：落地 `BasePlayerModule#checkModuleInvariants()`、预留 `cn.game.games.core.guard.spi` 轻量 SPI、实现 `ClientViewEquivalenceOracle` 与本服薄适配，并用商店模块 `0x15` 完成正反例校准。
