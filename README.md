# 游戏服务器工程总览（全景导航）

> **读者**：服务端研发/维护人员 & AI Coding Agent（首次进入本目录请先读本页）。  
> **原则**：本文件只提供**工程组成、多仓边界、修改红线与文档路由**，不重复抄写架构、规范或流程细节；所有细则以各层唯一真源（SSOT）为准。

---

## 1. 项目整体组成（双轨结构）

本目录 `server/` 由 **游戏服务端源码** 与 **AI 辅助研发体系** 两大部分叠加组成，外部还依赖两个平级配置/生成器目录：

```text
../configs/                       # [外部] 策划配表真源与导出产物（Excel / XML / 生成代码源）
../dic_generate/                  # [外部] 配表生成器源码及《配置表AI编码规范.md》

server/                           # [宿主主仓 server.git]
├── pom.xml                       # JDK 25 七模块聚合工程（含独立 hotupdate-agent，默认 skipTests=true）
├── hotupdate-agent/              # 零第三方依赖 JVM 热更新 Agent（产出独立 hotupdate-1.0.jar）
├── util/                         # 公共基础工具（时间/随机/配置/日志）
├── protocol/                     # [独立 Git: protocol.git] Protobuf 真源与生成代码、配置生成类
├── core/                         # 基础设施（虚拟线程邮箱、网络/RPC、缓存、Vert.x 集群）
├── game/                         # 主业务服（GameServer + CrossServer、Handler/Module、GM、验收平台）
├── login/                        # 登录服（HTTP 登录、区服列表、账号与订单入口）
├── simulationclient/             # 模拟客户端（协议场景测试、白盒测试 SDK、压测）
├── gm-console/                   # GM Web 控制台外部热重载面板（panels/）
├── doc/                          # 面向人类研发与运维的部署/热修热更手册、历史专项档案与阶段性全景汇读本
├── tools/                        # 工具 JAR 与 AI-SOP/Stack 版本锁（tools/ai-sop/ai-sop.lock.json、ai-stack.lock.json）
│
├── .ai-sop/                      # [Git Submodule: agent-sop.git] 第 1 层通用 AI 开发工作流引擎（只读治理层，严禁宿主手改）
├── .ai-stack/                    # [独立只读挂载: agent-sop-java-game.git] 第 2 层 Java 游戏服通用规则与 JVM 测试门禁（SyncStack -StackRef main 升级）
├── AGENTS.md / ANTIGRAVITY.md    # [投影生成] AI 公共与各工具入口指令（严禁手改）
├── CLAUDE.md / GEMINI.md         # [投影生成] Claude / Legacy Gemini 入口指令（严禁手改）
├── ai-sop.ps1                    # [投影生成] SOP CLI 统一入口（严禁手改）
├── .agents/ .claude/ .codex/     # [投影生成] 各 AI 客户端 Hook 与 Skill 投影目录（严禁手改）
├── .cursor/ .github/ .pi/        # [投影生成] 其余 AI 客户端 Hook/扩展投影（严禁手改）
│
├── .ai-workspace/                # [独立 Git: ai-workspace.git] 第 3 层本服领域上下文、自建 Skill 与校验脚本
│   ├── context/                  # [AI 唯一知识真源 / SSOT] 编码规范、业务模式、模块地图、实战配方与排障手册
│   ├── skills/                   # 本服自建 Skill 真源（如 module-acceptance-tester，安装后投影至 .agents/.claude）
│   ├── scripts/                  # 本服工作区校验、真服双轨验收与回归脚本
│   ├── templates/                # 本服标准资产骨架模板（如 GM 业务测试页四段式填空骨架）
│   └── workflows/                # 并行开发、发布恢复与迁移记录
│
└── .ai-specs/                    # [独立 Git: game_specs.git] 根目录平铺，本服功能设计文档、任务记录与验证证据
    ├── features/                 # 各业务功能/专项规格（01/04/05/06/07 与 tasks/）
    └── .artifacts/               # 不可变输入清单（inputs/）与变更清单（changes/）
```

---

## 2. 多仓库归属与修改红线

提交代码或文档前，必须确认文件所属的真实 Git 仓库，**不能在宿主根执行一次 `git add` 就以为所有目录都已提交**：

| 路径 | 归属仓库 / 跟踪状态 | 能否直接修改 | 说明 |
|---|---|---|---|
| `server/` 业务代码、`doc/`、`README.md` | `server.git`（宿主主仓跟踪） | 可修改 | 宿主已忽略 `.ai-workspace/`、`protocol/` 等独立仓 |
| `protocol/` | `protocol.git`（独立仓库） | 改 `.proto` 后由 `protocol.bat` 生成 | 单独检查 `git -C protocol status` 与提交 |
| `.ai-sop/`、`tools/ai-sop/` | `agent-sop.git`（Git Submodule + 锁文件，`server.git` 跟踪） | **禁止在宿主直接修改** | 通用 SOP 引擎与技术栈版本锁（`ai-sop.lock.json`、`ai-stack.lock.json`） |
| `AGENTS.md`、`CLAUDE.md`、`ANTIGRAVITY.md`、`GEMINI.md`、`ai-sop.ps1` | 投影生成（**由 `server.git` 跟踪**） | **禁止手工编辑** | 随 SOP 升版由 `install-ai-sop.ps1` 重新投影，变更需随 `server.git` 提交 |
| `.agents/`、`.claude/`、`.codex/`、`.cursor/`、`.github/hooks/ai-sop.json`、`.github/hook-wrapper.ps1`、`.pi/` | 投影生成（**由 `.gitignore` 忽略**） | **禁止手工编辑** | 本机安装器按 `L1 -> L2 -> L3` 叠加投影生成；自建 Skill 请改 `.ai-workspace/skills/` 后重投 |
| `.ai-stack/` | `agent-sop-java-game.git`（独立只读挂载） | **禁止在宿主直接修改** | 第 2 层 Java 游戏服通用规则、双轨验收方法论与 JVM 测试门禁；升级版本通过 `ai-sop.ps1 SyncStack -StackRef main`（无参在 detached HEAD 下仅刷新当前投影） |
| `.ai-workspace/` | `ai-workspace.git`（独立仓库） | 可修改 | 存放本服领域知识、验证配置、自建 Skill 真源与脚本；提交使用其独立 Git / `commit.cmd` |
| `.ai-specs/` | `game_specs.git`（独立仓库） | 可修改（状态由引擎写入） | 根目录平铺，仅保存**本服功能/平台**的设计文档、任务与 `.artifacts/`；由宿主 `.gitignore` 隔离 |

---

## 3. 文档分层边界与导航地图（AI-First）

本项目采用 **AI-First 单一真源（SSOT）** 原则划分四层文档边界，避免同一份规范在多个目录双边维护导致漂移：

| 层级 / 目录 | 唯一职责（放什么） | 绝对不放什么 | 主要读者 |
|---|---|---|---|
| **`.ai-sop/`** | 跨项目通用工作流引擎、T1~T4 档位与门禁规则 | 任何本服具体包名、类名、表名或架构细则 | AI 编排引擎 |
| **`.ai-stack/`** | Java 游戏服通用编码/架构/缺陷规则、双轨验收方法论与 JVM 测试门禁 | 任何本服私有类名、包名或端口 | AI 编排与审核 |
| **`.ai-workspace/context/`** | **AI 开发知识唯一真源（SSOT）**：架构与并发红线、模块全景地图、业务实战配方、协议/配表/测试/排障规范与工具链 | 历史改造流水账、一次性需求细节、人类环境安装图文教程 | **AI 为主**（人类研发可查） |
| **`.ai-specs/`** | 具体业务功能与长期专项的需求规则、设计契约、测试计划、任务留痕与跨任务 Findings | 跨模块通用的架构规范或公共框架用法（成熟后沉淀回 `context/`） | AI（改该功能时）+ 人工审阅 |
| **`doc/`** | **人类运维/部署手册与历史专项技术档案**（本地部署、GM 热修热更、支付加固技术档案、新人图文手册；`doc/01`、`doc/02`、`doc/03` 作为人类阶段性全景汇读与代码质量专题） | 日常编码规范、新增模块 API 配方（一律收敛到 `.ai-workspace/context/`，不再双边同步） | **人类研发 / 运维为主**（AI 仅做部署/运维/专项时按需查阅） |

### 3.1 我是 AI Agent（冷启动阅读顺序）
1. **流程入口与红线**：先遵循 [AGENTS.md](AGENTS.md)（Antigravity 同步看 [ANTIGRAVITY.md](ANTIGRAVITY.md)，Claude Code 同步看 [CLAUDE.md](CLAUDE.md)）。
   - 纯问答 / 只读审查：直接按需读文档与代码，**不启动 Task**。
   - 准备修改代码/配置/文档：按 `AGENTS.md` 执行 `Task Discover` → `Start/Resume`（默认 T2）。
2. **领域知识总索引（唯一真源入口）**：加载 [.ai-workspace/context/README.md](.ai-workspace/context/README.md)（包含 5 篇“始终加载”精简核心文档 + 按任务意图路由的“按需加载”表）。
3. **本服功能设计与任务**：查阅 [.ai-specs/README.md](.ai-specs/README.md) 定位 `.ai-specs/features/<FeatureName>/`（仅收录本服自有功能与平台基建）。

### 3.2 我是人类研发 / 运维人员
| 需求 | 目标文档 |
|---|---|
| 了解系统拓扑、节点职责、邮箱线程、存储与容错边界（人类阶段性汇读本） | [doc/01_系统架构设计全景文档.md](doc/01_系统架构设计全景文档.md) |
| 了解研发流程与工程规范全景（人类阶段性汇读本；AI 开发细则以 `context/` 为准） | [doc/02_开发流程与研发规范手册.md](doc/02_开发流程与研发规范手册.md) |
| 了解代码质量保障全景（T4 双轨验收资产、零缺陷四阶段质量铁笼、17 项缺陷模式与工程护栏） | [doc/03_代码质量保障体系专题文档.md](doc/03_代码质量保障体系专题文档.md) |
| 搭建 Windows 本地环境（MySQL/Redis/ZK/Apollo）、启停服务与 GM 控制台（`18080`） | [doc/deployment_guide.md](doc/deployment_guide.md) |
| 查看 `gm-console` 一/二/三期在线修数、隔离补丁与 JVM 代码热更新功能边界与使用指南 | [doc/gm-hot-repair-and-hotupdate.md](doc/gm-hot-repair-and-hotupdate.md) |
| 了解 Java 游戏服分层压测（L1~L4）、云 DB/Redis 客户端侧观测与 AI 协同性能调优方法论 | [doc/server-loadtest-and-perf-methodology.md](doc/server-loadtest-and-perf-methodology.md) |
| 快速定位 27 个 Game 业务模块、5 个 Cross 子系统与 Login 入口 | [.ai-workspace/context/module-map.md](.ai-workspace/context/module-map.md) |
| 新增常规功能/独立表（`DbEntity`）/Login 路由/Redis 与面板配方 | [.ai-workspace/context/dev-recipes.md](.ai-workspace/context/dev-recipes.md) |
| 新人图文快速上手配置文档（**仅面向开发者人工阅读，AI 无需加载**） | [doc/Party项目服务端快速上手配置文档.docx](doc/Party项目服务端快速上手配置文档.docx) |
| 排查线上/本地 Bug、查看日志与使用 GM Web 工作台 | [.ai-workspace/context/debugging-playbook.md](.ai-workspace/context/debugging-playbook.md) |
| 查看充值跨进程与崩溃恢复专项验收标准、S2～S4 专项加固技术档案 | [doc/payment-process-recovery.md](doc/payment-process-recovery.md)、[doc/payment-save-hardening-notes.md](doc/payment-save-hardening-notes.md) |
| 查看配表结构与生成器规则（外部平级仓库） | [../dic_generate/配置表AI编码规范.md](../dic_generate/配置表AI编码规范.md) |
| 了解 `.ai-workspace` 恢复与多仓同步方式 | [.ai-workspace/README.md](.ai-workspace/README.md) |

---

## 4. 新机器冷启动与高频命令速查（均在 `server/` 根目录执行）

新机器首次拉取完整开发与 AI 研发环境（避免先 `Install` 漏投 L3 Skill，按以下顺序执行）：

```powershell
# 1. 克隆宿主与独立协作仓（protocol / .ai-workspace / .ai-specs）
git clone <server-repo-url> server
cd server
git clone <protocol-repo-url> protocol
git clone https://github.com/jitawangzi/ai-workspace.git .ai-workspace
git clone https://github.com/jitawangzi/game_specs.git .ai-specs

# 2. 一键初始化 L1 子模块、按 ai-stack.lock.json 恢复 L2 .ai-stack、生成 L1->L2->L3 投影并自检
pwsh -NoProfile -File ./ai-sop.ps1 Install
# （若不慎先执行了 Install 后再克隆 .ai-workspace，补执行 ./ai-sop.ps1 Update 刷新 L3 Skill 投影）
```

日常高频命令：

```powershell
# 1. Maven 编译（根 POM 默认 skipTests=true，构建成功不代表执行了测试）
mvn -B '-DskipTests' compile
mvn -B '-DskipTests' test-compile

# 2. SOP 安装与环境诊断
pwsh -NoProfile -File ./ai-sop.ps1 Verify
pwsh -NoProfile -File ./ai-sop.ps1 Doctor

# 3. 任务发现与验证 Profile（开发修改前先 Discover -> Start/Resume）
pwsh -NoProfile -File ./ai-sop.ps1 Task -Operation Discover
pwsh -NoProfile -File ./ai-sop.ps1 Task -Operation Run -Feature <Feature> -TaskId <TaskId> -Agent <Agent> -Profile compile
pwsh -NoProfile -File ./ai-sop.ps1 Task -Operation Run -Feature <Feature> -TaskId <TaskId> -Agent <Agent> -Profile workspace-contract

# 4. 协议生成 / 定向 JUnit 5 单测 / 模拟客户端 / 本地启停
.\protocol.bat
pwsh -NoProfile -File ./.ai-stack/scripts/run-jvm-tests.ps1 -Project game -Test <测试类名>
pwsh -NoProfile -File ./run_client.ps1 -TestClass <完整测试类名>
.\run_cross.bat   # 联调公会/跨服活动时按需拉起 CrossServer；GM 控制台默认 http://127.0.0.1:18080/gm-console
```

> 核心 API 不再维护静态导出快照（旧 `export_api.bat` 已退役），直接通过 [.ai-workspace/context/ai-coding.md](.ai-workspace/context/ai-coding.md) 第 16 节类路径速查源码；更多验证 Profile、定向 JUnit 脚本、运行实例联调与多仓同步命令，见 [.ai-workspace/context/project-tooling.md](.ai-workspace/context/project-tooling.md)。
