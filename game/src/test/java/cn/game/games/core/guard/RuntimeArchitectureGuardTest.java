package cn.game.games.core.guard;

import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.DoubleAdder;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.annotation.JsonIgnore;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.exception.LogicException;
import cn.game.core.execute.TaskExecutionConfig;
import cn.game.core.execute.TaskExecutorService;
import cn.game.core.execute.error.ErrorHandler;
import cn.game.core.execute.error.ErrorPolicy;
import cn.game.core.guard.ArchitectureGuardExempt;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.guard.ExemptionReason;
import cn.game.core.guard.GuardEnforcementMode;
import cn.game.core.guard.MailboxExecutionScope;
import cn.game.core.net.client.NetClient;
import cn.game.core.net.process.Processor;
import cn.game.core.net.protocol.IProtocol;
import cn.game.core.net.protocol.object.ProtobufProtocol;
import cn.game.core.net.socket.controller.Dispatcher;
import cn.game.core.net.socket.controller.DispatcherImpl;
import cn.game.core.net.socket.handler.Handler;
import cn.game.games.cache.entity.GuildJoin;
import cn.game.games.cache.entity.Mail;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.ShopItem;
import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.SimplePlayer;
import cn.game.games.core.clazz.ClassManager;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.games.core.event.PlayerEventHandler;
import cn.game.games.core.event.server.ServerEventBus;
import cn.game.games.net.client.GameClient;
import cn.game.games.net.data.mapper.GuildJoinMapper;
import cn.game.games.net.data.mapper.MailMapper;
import cn.game.games.net.game.gm.GmResult;
import cn.game.games.net.game.gm.PlayerInspectService;
import cn.game.games.net.game.gm.acceptance.AcceptanceCaseResult;
import cn.game.games.net.game.gm.acceptance.AcceptanceCaseStatus;
import cn.game.games.net.game.gm.acceptance.AcceptanceContext;
import cn.game.games.net.game.gm.acceptance.AcceptanceRunMode;
import cn.game.games.net.game.gm.acceptance.ConditionSatisfier;
import cn.game.games.net.game.gm.acceptance.CostProvisioner;
import cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit;
import cn.game.games.net.game.gm.acceptance.ModuleAcceptanceEngine;
import cn.game.games.net.game.gm.acceptance.ModuleAcceptanceReport;
import cn.game.games.net.game.gm.acceptance.ModuleAcceptanceSuite;
import cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard;
import cn.game.games.net.game.gm.acceptance.SandboxResetter;
import cn.game.games.net.game.gm.proto.ProtocolCaptureSession;
import cn.game.games.net.game.gm.proto.ProtocolSimulationService;
import cn.game.games.net.game.handler.GameBaseHandler;
import cn.game.games.net.game.handler.GmBaseHandler;
import cn.game.games.net.game.handler.ServerHandler;
import cn.game.games.net.game.handler.TestHandler;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.helper.PlayerWriteGuard;
import cn.game.games.net.game.module.activity.PlayerActivityManager;
import cn.game.games.net.game.module.func.FuncModule;
import cn.game.games.net.game.module.guild.GuildHandler;
import cn.game.games.net.game.module.guild.GuildModule;
import cn.game.games.net.game.module.item.ItemHandler;
import cn.game.games.net.game.module.mail.MailHandler;
import cn.game.games.net.game.module.shop.ShopHandler;
import cn.game.games.net.game.module.shop.ShopHelper;
import cn.game.games.net.game.module.shop.ShopModule;
import cn.game.protocol.generated.config.FixItemStoreConfig;
import cn.game.protocol.generated.config.GuildDonateConfig;
import cn.game.protocol.generated.config.ShopConfig;
import cn.game.protocol.generated.config.ShopItemConfig;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.enume.InitialUI;
import cn.game.protocol.generated.helper.ManagerHelper;
import cn.game.protocol.generated.manager.FixItemStoreManager;
import cn.game.protocol.generated.manager.GuildDonateManager;
import cn.game.protocol.generated.manager.ShopItemManager;
import cn.game.protocol.generated.manager.ShopManager;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.BaseMsg.AssetInfo;
import cn.game.protocol.protobuf.BaseMsg.DefenceSkinInfo;
import cn.game.protocol.protobuf.BaseMsg.DragonInfo;
import cn.game.protocol.protobuf.BaseMsg.DragonSkillInfo;
import cn.game.protocol.protobuf.BaseMsg.EquipInfo;
import cn.game.protocol.protobuf.BaseMsg.GemInfo;
import cn.game.protocol.protobuf.BaseMsg.HCHeroInfo;
import cn.game.protocol.protobuf.BaseMsg.HeroFashionInfo;
import cn.game.protocol.protobuf.BaseMsg.HeroInfo;
import cn.game.protocol.protobuf.BaseMsg.HeroSwordInfo;
import cn.game.protocol.protobuf.BaseMsg.ItemInfo;
import cn.game.protocol.protobuf.BaseMsg.MergeEquipmentInfo;
import cn.game.protocol.protobuf.BaseMsg.PetInfo;
import cn.game.protocol.protobuf.BaseMsg.SecretscriptInfo;
import cn.game.protocol.protobuf.ItemMsg.ItemUseRequest_0b000003;
import cn.game.protocol.protobuf.ItemMsg.ItemUseResponse_0b000004;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo;
import cn.game.protocol.protobuf.PlayerMsg.PlayerErrorPush_01000099;
import cn.game.protocol.protobuf.PlayerMsg.PlayerHeartbeatRequest_01000005;
import cn.game.protocol.protobuf.PlayerMsg.PlayerLoginRequest_01000001;
import cn.game.protocol.protobuf.PlayerMsg.PlayerLogoutRequest_01000003;
import cn.game.protocol.protobuf.PlayerMsg.PlayerReconnecRequest_01000065;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import cn.game.protocol.protobuf.RewardMsg.RewardPush_55000501;
import cn.game.protocol.protobuf.RewardMsg.RewardShowPush_55002501;
import cn.game.protocol.protobuf.ShopMsg.ShopItemBuyRequest_15000003;
import cn.game.util.CborSnappyUtil;
import cn.game.util.DateUtil;

/**
 * 运行时架构守卫全量集成测试套件（覆盖 TC-AGP-02 至 TC-AGP-08）。
 * 验证动态自挂载与字节码织入、双域持久化闭环、奖励账本守恒、五大边界防吞、
 * 生产/压测短路、旧协议表征金样及 FAIL_FAST 激活态下存量验收套件兼容性。
 */
@Isolated
public class RuntimeArchitectureGuardTest {

	/** 测试套件日志记录器 */
	private static final Logger log = LoggerFactory.getLogger(RuntimeArchitectureGuardTest.class);
	/** 表征测试隔离沙盒玩家 ID */
	private static final long CHARACTERIZATION_PLAYER_ID = 900_000_000_107L;
	/** 守卫行为测试隔离沙盒玩家 ID */
	private static final long GUARD_TEST_PLAYER_ID = 900_000_000_108L;
	/** 另一玩家串行域越界测试 ID */
	private static final long OTHER_PLAYER_ID = 900_000_000_109L;
	/** 离线虚拟公会上下文 ID */
	private static final long SANDBOX_VIRTUAL_GUILD_ID = 900_000_001L;
	/** 临时注册到全局验收引擎的异常测试套件模块号 */
	private static final int TEMP_INVARIANT_SUITE_MODULE_ID = 0x7b;
	/** 基类受框架直接管理的全部 7 个字段名精确集合 */
	private static final Set<String> EXPECTED_FRAMEWORK_FIELDS = Set.of(
			"log",
			"player",
			"playerId",
			"defaultDbMapperClass",
			"defaultSelectMethodName",
			"tableCount",
			"initial");

	/** 进入每条用例前保存的原始 server.run.mode 系统属性 */
	private String originalServerRunModeProp;
	/** 进入每条用例前保存的原始全局守卫强度系统属性 */
	private String originalGlobalGuardProp;
	/** 进入每条用例前保存的原始读守卫强度系统属性 */
	private String originalReadGuardProp;
	/** 进入每条用例前保存的原始请求审计强度系统属性 */
	private String originalRequestGuardProp;
	/** 进入每条用例前保存的原始 ServerContext RunMode */
	private RunMode originalRunMode;
	/** 进入每条用例前保存的原始虚拟时钟毫秒偏移量 */
	private long originalTimeOffsetMillis;

	/**
	 * 初始化测试所需的全局类扫描、配表管理器与事件总线。
	 */
	@BeforeAll
	public static void beforeAll() {
		ClassManager.getInstance().init();
		ManagerHelper.init();
		if (ServerContext.getInstance().getEventBus() == null) {
			ServerContext.getInstance().setEventBus(ServerEventBus.getInstance());
		}
	}

	/**
	 * 保存原始运行模式与系统属性，并将当前用例初始化为 TEST 强校验模式。
	 */
	@BeforeEach
	public void setUp() {
		originalServerRunModeProp = System.getProperty(ServerContext.SERVER_RUN_MODE);
		originalGlobalGuardProp = System.getProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT);
		originalReadGuardProp = System.getProperty(GuardEnforcementMode.PROP_MAILBOX_READ_MODE);
		originalRequestGuardProp = System.getProperty(GuardEnforcementMode.PROP_REQUEST_MODE);
		originalRunMode = ServerContext.getInstance().getRunMode();
		originalTimeOffsetMillis = DateUtil.getTimeOffsetMillis();

		System.clearProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT);
		System.clearProperty(GuardEnforcementMode.PROP_MAILBOX_READ_MODE);
		System.clearProperty(GuardEnforcementMode.PROP_REQUEST_MODE);
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
		DateUtil.resetTimeOffset();
	}

	/**
	 * 无条件恢复原始 RunMode、系统属性与虚拟时钟，并清理任何残留线程上下文。
	 */
	@AfterEach
	public void tearDown() {
		restoreProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT, originalGlobalGuardProp);
		restoreProperty(GuardEnforcementMode.PROP_MAILBOX_READ_MODE, originalReadGuardProp);
		restoreProperty(GuardEnforcementMode.PROP_REQUEST_MODE, originalRequestGuardProp);
		if (originalRunMode != null) {
			System.setProperty(ServerContext.SERVER_RUN_MODE, originalRunMode.name());
			ServerContext.getInstance().setRunMode();
		}
		restoreProperty(ServerContext.SERVER_RUN_MODE, originalServerRunModeProp);
		DateUtil.setTimeOffsetMillis(originalTimeOffsetMillis);
		GameClient.endThreadLocalCapture();
		RequestInvariantAuditor.RequestAuditSession leftover = RequestInvariantAuditor.currentSession();
		try {
			if (leftover != null) {
				try {
					RequestInvariantAuditor.endRequestAndVerify(leftover, new RuntimeException("test teardown cleanup"));
				} catch (Throwable cleanupErr) {
					log.warn("tearDown 清理残留审计会话时触发异常（不覆盖主断言失败）", cleanupErr);
				}
			}
		} finally {
			SandboxExecutionGuard.setSandboxThreadMuted(false);
		}
	}

	/**
	 * TC-AGP-02：动态自挂载强自检、lambda$* 闭包与四类型字段独立越界、基类 7 框架字段真跨邮箱与字节码跳过、
	 * 读分级、无代理显式写入口与三类豁免域验证。
	 *
	 * @throws Exception 并发线程或字节码读取异常
	 */
	@Test
	public void testMailboxScopeDynamicAttachLambdaWeavingAndExemptions() throws Exception {
		Assertions.assertTrue(
				ModuleMailboxGuardInstaller.installIfEligible()
						&& ModuleMailboxGuardInstaller.isBytecodeGuardInstrumented(),
				"非生产 TEST 模式下必须成功激活动态自挂载字节码守卫");

		// 验证转换器精确跳过 BasePlayerModule 本体及全部 7 个基类框架字段，并真实织入 4 个业务字段
		Assertions.assertEquals(EXPECTED_FRAMEWORK_FIELDS, ModuleFieldAccessTransformer.BASE_MODULE_FRAMEWORK_FIELDS,
				"BASE_MODULE_FRAMEWORK_FIELDS 必须精确包含基类 7 个框架字段");
		ModuleFieldAccessTransformer transformer = ModuleMailboxGuardInstaller.getRegisteredTransformer();
		Assertions.assertNotNull(transformer, "已注册的字节码转换器不应为空");
		byte[] baseBytes = loadClassBytes(BasePlayerModule.class);
		Assertions.assertNull(transformer.transform(
				BasePlayerModule.class.getClassLoader(),
				BasePlayerModule.class.getName().replace('.', '/'),
				BasePlayerModule.class,
				null,
				baseBytes), "转换器必须跳过 BasePlayerModule 本体");
		verifyProbeBytecodeWeaving(transformer);

		// 并发多线程重复调用安装器验证幂等门闩安全
		int threadCount = 8;
		CountDownLatch ready = new CountDownLatch(threadCount);
		CountDownLatch start = new CountDownLatch(1);
		AtomicInteger okCount = new AtomicInteger();
		try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
			List<Future<?>> futures = new ArrayList<>(threadCount);
			for (int i = 0; i < threadCount; i++) {
				futures.add(pool.submit(() -> {
					ready.countDown();
					try {
						start.await();
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						log.warn("并发验证 installIfEligible 等待门闩被中断", e);
						throw new RuntimeException(e);
					}
					if (ModuleMailboxGuardInstaller.installIfEligible()
							&& ModuleMailboxGuardInstaller.isBytecodeGuardInstrumented()) {
						okCount.incrementAndGet();
					}
				}));
			}
			Assertions.assertTrue(ready.await(3, TimeUnit.SECONDS));
			start.countDown();
			for (Future<?> f : futures) {
				f.get(5, TimeUnit.SECONDS);
			}
		}
		Assertions.assertEquals(threadCount, okCount.get(), "并发调用 installIfEligible 必须全部返回真实完成态 true");

		Player sandboxPlayer = SandboxExecutionGuard.acquireSandboxPlayer(GUARD_TEST_PLAYER_ID, 0x15);
		try {
			GuardProbeModule probe = new GuardProbeModule();
			probe.initDefault(sandboxPlayer);

			// 所属邮箱作用域下普通方法与 lambda$* 方法读写四类型字段值与栈平衡必须 100% 正确
			MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
				probe.writeInt(42);
				probe.writeLong(9_876_543_210L);
				probe.writeDouble(3.1415926d);
				probe.writeStr("hello");
				Assertions.assertEquals(42, probe.readInt());
				Assertions.assertEquals(9_876_543_210L, probe.readLong());
				Assertions.assertEquals(3.1415926d, probe.readDouble(), 0.000001d);
				Assertions.assertEquals("hello", probe.readStr());
				probe.writeIntViaLambda(99);
				probe.writeLongViaLambda(1_234_567_890_123L);
				probe.writeDoubleViaLambda(2.7182818d);
				probe.writeStrViaLambda("lambda-ok");
				Assertions.assertEquals(99, probe.readInt());
				Assertions.assertEquals(1_234_567_890_123L, probe.readLong());
				Assertions.assertEquals(2.7182818d, probe.readDouble(), 0.000001d);
				Assertions.assertEquals("lambda-ok", probe.readStr());
			});

			// 在未绑定线程与跨玩家邮箱内直接读取基类框架字段均不得误报
			Assertions.assertDoesNotThrow(probe::readAllFrameworkFields, "未绑定线程读取基类框架字段不得误报");
			Assertions.assertDoesNotThrow(
					() -> MailboxExecutionScope.runWithEntity(OTHER_PLAYER_ID, probe::readAllFrameworkFields),
					"跨玩家邮箱读取基类框架字段不得误报");

			// InlineSandboxProcessor 绑定下读写正常放行，且 supplyUnbound 临时解绑立即生效
			new InProcessAcceptanceKit.InlineSandboxProcessor().process(GUARD_TEST_PLAYER_ID, () -> {
				probe.writeInt(101);
				probe.writeStr("inline");
				Assertions.assertEquals("inline", probe.readStr());
				Long unboundVal = MailboxExecutionScope.supplyUnbound(MailboxExecutionScope::currentEntityId);
				Assertions.assertNull(unboundVal, "supplyUnbound 作用域内 currentEntityId 必须返回 null");
				Assertions.assertEquals(GUARD_TEST_PLAYER_ID, MailboxExecutionScope.currentEntityId(),
						"退出 supplyUnbound 后必须自动还原外层邮箱 ID");
			});

			// 真实 TaskExecutorService 虚拟线程邮箱下读写正常放行
			try (TaskExecutorService executor = new TaskExecutorService(TaskExecutionConfig.getDefault())) {
				String result = executor.executeAndAwait(GUARD_TEST_PLAYER_ID, () -> {
					probe.writeStrViaLambda("mailbox");
					return probe.readStr();
				}, true, "guard-probe-mailbox", 5000L);
				Assertions.assertEquals("mailbox", result);
			}

			// 异常退栈后 ScopedValue 必须立即恢复为 null
			Assertions.assertThrows(IllegalStateException.class, () -> MailboxExecutionScope.runWithEntity(
					GUARD_TEST_PLAYER_ID,
					() -> MailboxExecutionScope.runWithExemption(ExemptionReason.GM_AND_INSPECT, () -> {
						throw new IllegalStateException("forced-unwind");
					})));
			Assertions.assertNull(MailboxExecutionScope.currentEntityId(), "ScopedValue 异常退栈后 currentEntityId 必须为 null");
			Assertions.assertNull(MailboxExecutionScope.currentExemption(), "ScopedValue 异常退栈后 currentExemption 必须为 null");

			// 未绑定线程与跨玩家邮箱下四类型字段（普通与 lambda$*）独立 PUTFIELD 在 TEST/CHECK/DEV 均硬抛 MAILBOX_WRITE_VIOLATION
			for (RunMode mode : List.of(RunMode.TEST, RunMode.CHECK, RunMode.DEV)) {
				switchRunMode(mode);
				assertWriteViolation(() -> probe.writeInt(1), mode + " 未绑定 int PUTFIELD");
				assertWriteViolation(() -> probe.writeLong(2L), mode + " 未绑定 long PUTFIELD");
				assertWriteViolation(() -> probe.writeDouble(3.0d), mode + " 未绑定 double PUTFIELD");
				assertWriteViolation(() -> probe.writeStr("x"), mode + " 未绑定 String PUTFIELD");
				assertWriteViolation(() -> MailboxExecutionScope.runWithEntity(OTHER_PLAYER_ID, () -> probe.writeIntViaLambda(1)),
						mode + " 跨玩家 lambda int PUTFIELD");
				assertWriteViolation(() -> MailboxExecutionScope.runWithEntity(OTHER_PLAYER_ID, () -> probe.writeLongViaLambda(2L)),
						mode + " 跨玩家 lambda long PUTFIELD");
				assertWriteViolation(() -> MailboxExecutionScope.runWithEntity(OTHER_PLAYER_ID, () -> probe.writeDoubleViaLambda(3.0d)),
						mode + " 跨玩家 lambda double PUTFIELD");
				assertWriteViolation(() -> MailboxExecutionScope.runWithEntity(OTHER_PLAYER_ID, () -> probe.writeStrViaLambda("y")),
						mode + " 跨玩家 lambda String PUTFIELD");
			}

			// GETFIELD 在 TEST/CHECK 抛 MAILBOX_READ_VIOLATION，在 DEV 仅限频记 ERROR 不抛错
			switchRunMode(RunMode.TEST);
			ArchitectureInvariantError readTestErr = Assertions.assertThrows(
					ArchitectureInvariantError.class,
					() -> MailboxExecutionScope.runWithEntity(OTHER_PLAYER_ID, probe::readLong));
			Assertions.assertEquals(ModuleFieldAccessGuard.CODE_MAILBOX_READ_VIOLATION, readTestErr.getInvariantCode());

			switchRunMode(RunMode.CHECK);
			ArchitectureInvariantError readCheckErr = Assertions.assertThrows(ArchitectureInvariantError.class, probe::readInt);
			Assertions.assertEquals(ModuleFieldAccessGuard.CODE_MAILBOX_READ_VIOLATION, readCheckErr.getInvariantCode());

			switchRunMode(RunMode.DEV);
			Assertions.assertDoesNotThrow(probe::readDouble, "DEV 默认 WARN_ONLY 下跨线程 GETFIELD 不应抛错");
			switchRunMode(RunMode.TEST);

			// 显式写入口降级核验在跨玩家与未绑定线程下均抛 MAILBOX_WRITE_VIOLATION
			assertWriteViolation(
					() -> ModuleFieldAccessGuard.verifyExplicitMutationOwnership(sandboxPlayer, "PlayerWriteGuard#begin"),
					"显式写入口未绑定核验");
			assertWriteViolation(
					() -> MailboxExecutionScope.runWithEntity(OTHER_PLAYER_ID, () -> PlayerWriteGuard.begin(sandboxPlayer)),
					"跨玩家 PlayerWriteGuard#begin");
			assertWriteViolation(
					() -> PlayerHelper.addResources(sandboxPlayer, Asset.gold.ID, 1, OpType.GM, false),
					"未绑定 PlayerHelper#addResources");
			assertWriteViolation(
					() -> PlayerHelper.delResources(sandboxPlayer, Asset.gold.ID, 1, OpType.GM, false),
					"未绑定 PlayerHelper#delResources");

			// 三类豁免域语义边界：INIT_AND_LOAD 放行读写；SAVE_SNAPSHOT 与 GM_AND_INSPECT 仅放行读取、仍硬阻断 PUTFIELD
			MailboxExecutionScope.runWithExemption(ExemptionReason.INIT_AND_LOAD, () -> {
				probe.writeInt(11);
				probe.writeLong(22L);
				probe.writeDouble(33.0d);
				Assertions.assertEquals(11, probe.readInt());
			});
			MailboxExecutionScope.runWithExemption(ExemptionReason.SAVE_SNAPSHOT, () -> {
				Assertions.assertEquals(22L, probe.readLong());
				assertWriteViolation(() -> probe.writeInt(12), "SAVE_SNAPSHOT 下 PUTFIELD 必须仍被硬阻断");
			});
			MailboxExecutionScope.runWithExemption(ExemptionReason.GM_AND_INSPECT, () -> {
				Assertions.assertEquals(33.0d, probe.readDouble(), 0.00001d);
				assertWriteViolation(() -> probe.writeStr("illegal"), "GM_AND_INSPECT 下 PUTFIELD 必须仍被硬阻断");
			});
			Assertions.assertNotNull(new SimplePlayer(sandboxPlayer), "SimplePlayer 构造器应自动包裹 SAVE_SNAPSHOT 豁免");
			Assertions.assertNotNull(PlayerInspectService.getInstance().captureModulesSnapshot(sandboxPlayer, List.of("ShopModule")),
					"PlayerInspectService 应自动包裹 GM_AND_INSPECT 豁免");
			Assertions.assertNotNull(sandboxPlayer.toGmProto(), "Player#toGmProto 应自动包裹 GM_AND_INSPECT 豁免");
		} finally {
			SandboxExecutionGuard.releaseSandboxPlayer(sandboxPlayer);
		}
	}

	/**
	 * TC-AGP-03：双域持久化闭环、14 项冻结白名单、嵌套遍历边界、写保护门禁与独立表 Mapper 核验。
	 */
	@Test
	public void testDualDomainPersistenceClosureFrozenWhitelistAndStandaloneMapper() {
		Assertions.assertTrue(ModuleMailboxGuardInstaller.installIfEligible());
		InProcessAcceptanceKit.ensureHandlerRegistered(0x12, MailHandler::new);
		InProcessAcceptanceKit.ensureHandlerRegistered(0x40, GuildHandler::new);

		// 验证嵌套遍历边界：MAX_DEPTH、循环引用与 DAG 共享引用、MAX_ELEMENTS 确定性排序切片与 _totalSize
		DeepNode root = new DeepNode("root");
		DeepNode cursor = root;
		for (int i = 0; i < 10; i++) {
			DeepNode next = new DeepNode("level-" + i);
			cursor.next = next;
			cursor = next;
		}
		@SuppressWarnings("unchecked")
		Map<String, Object> deepSnap = (Map<String, Object>) PersistenceAuditSnapshotter.toDeterministicSnapshot(
				root, 1, new IdentityHashMap<>());
		Assertions.assertTrue(String.valueOf(deepSnap).contains("<maxDepth>"), "超过 MAX_DEPTH=8 必须产出 <maxDepth>");

		DeepNode cycle = new DeepNode("cycle");
		cycle.next = cycle;
		@SuppressWarnings("unchecked")
		Map<String, Object> cycleSnap = (Map<String, Object>) PersistenceAuditSnapshotter.toDeterministicSnapshot(
				cycle, 1, new IdentityHashMap<>());
		Assertions.assertEquals("<circular:DeepNode>", cycleSnap.get("next"), "祖先链环必须产出 <circular:...>");

		DeepNode shared = new DeepNode("shared");
		Map<String, Object> dagMap = new HashMap<>();
		dagMap.put("a", shared);
		dagMap.put("b", shared);
		@SuppressWarnings("unchecked")
		Map<String, Object> dagSnap = (Map<String, Object>) PersistenceAuditSnapshotter.toDeterministicSnapshot(
				dagMap, 1, new IdentityHashMap<>());
		Assertions.assertFalse(String.valueOf(dagSnap).contains("<circular:"), "DAG 共享引用不得被误判为环");

		Map<String, Integer> bigMapAsc = new HashMap<>();
		Map<String, Integer> bigMapDesc = new HashMap<>();
		Set<String> bigSetAsc = new HashSet<>();
		Set<String> bigSetDesc = new HashSet<>();
		for (int i = 0; i < 220; i++) {
			int rev = 219 - i;
			bigMapAsc.put(String.format("k%03d", i), i);
			bigMapDesc.put(String.format("k%03d", rev), rev);
			bigSetAsc.add(String.format("v%03d", i));
			bigSetDesc.add(String.format("v%03d", rev));
		}
		@SuppressWarnings("unchecked")
		Map<String, Object> bigMapSnap1 = (Map<String, Object>) PersistenceAuditSnapshotter.toDeterministicSnapshot(
				bigMapAsc, 1, new IdentityHashMap<>());
		@SuppressWarnings("unchecked")
		Map<String, Object> bigMapSnap2 = (Map<String, Object>) PersistenceAuditSnapshotter.toDeterministicSnapshot(
				bigMapDesc, 1, new IdentityHashMap<>());
		Assertions.assertEquals(Boolean.TRUE, bigMapSnap1.get("_truncated"), "超过 200 元素 Map 必须标记 _truncated");
		Assertions.assertEquals(220, bigMapSnap1.get("_totalSize"), "截断 Map 必须记录真实 _totalSize=220");
		Assertions.assertEquals(bigMapSnap1, bigMapSnap2, "不同插入顺序的 Map 快照必须确定性一致");
		Assertions.assertEquals(new ArrayList<>(bigMapSnap1.keySet()), new ArrayList<>(bigMapSnap2.keySet()),
				"不同插入顺序的 Map 快照键序必须完全一致");

		@SuppressWarnings("unchecked")
		List<Object> bigSetSnap1 = (List<Object>) PersistenceAuditSnapshotter.toDeterministicSnapshot(
				bigSetAsc, 1, new IdentityHashMap<>());
		@SuppressWarnings("unchecked")
		List<Object> bigSetSnap2 = (List<Object>) PersistenceAuditSnapshotter.toDeterministicSnapshot(
				bigSetDesc, 1, new IdentityHashMap<>());
		Assertions.assertEquals(bigSetSnap1, bigSetSnap2, "不同插入顺序的 Set 快照必须确定性一致");
		@SuppressWarnings("unchecked")
		Map<String, Object> setTruncTail = (Map<String, Object>) bigSetSnap1.get(bigSetSnap1.size() - 1);
		Assertions.assertEquals(Boolean.TRUE, setTruncTail.get("_truncated"), "超过 200 元素 Set 末项必须包含 _truncated=true");
		Assertions.assertEquals(220, setTruncTail.get("_totalSize"), "超过 200 元素 Set 末项必须包含 _totalSize=220");
		Assertions.assertNotNull(setTruncTail.get("_digest"), "超过 200 元素 Set 末项必须包含确定性全量摘要 _digest");

		// 验证常用 JDK 值类型保真输出且 @JsonIgnore 嵌套字段被跳过
		ValueTypesHolder holder = new ValueTypesHolder();
		@SuppressWarnings("unchecked")
		Map<String, Object> valueSnap = (Map<String, Object>) PersistenceAuditSnapshotter.toDeterministicSnapshot(
				holder, 1, new IdentityHashMap<>());
		String valueStr = String.valueOf(valueSnap);
		Assertions.assertFalse(valueStr.contains("<opaque:"), "Date/UUID/TemporalAccessor/AtomicBoolean/Optional 不得落入 <opaque:...>: " + valueStr);
		Assertions.assertEquals("Date:" + holder.date.getTime(), valueSnap.get("date"), "Date 值应保真序列化");
		Assertions.assertEquals("UUID:" + holder.uuid, valueSnap.get("uuid"), "UUID 值应保真序列化");
		Assertions.assertEquals("LocalDateTime:" + holder.ldt, valueSnap.get("ldt"), "LocalDateTime 值应保真序列化");
		Assertions.assertEquals(holder.flag.get(), valueSnap.get("flag"), "AtomicBoolean 值应保真序列化");
		Assertions.assertEquals("ok", valueSnap.get("opt"), "Optional 内层值应保真序列化");
		Assertions.assertFalse(valueSnap.containsKey("ignored"), "嵌套 @JsonIgnore 字段必须被跳过");

		// 验证 14 项冻结白名单与 6 项独立分表清单
		Assertions.assertEquals(14, PersistenceAuditSnapshotter.LEGACY_TRANSIENT_RUNTIME_FIELDS.size(),
				"LEGACY_TRANSIENT_RUNTIME_FIELDS 必须精确冻结为 14 项");
		Assertions.assertEquals(6, PersistenceAuditSnapshotter.STANDALONE_TABLE_FIELDS.size(),
				"STANDALONE_TABLE_FIELDS 必须精确冻结为 6 项");
		Mail mailSample = new Mail();
		mailSample.setId(1L);
		@SuppressWarnings("unchecked")
		Map<String, Object> mailSampleSnap = (Map<String, Object>) PersistenceAuditSnapshotter.toDeterministicSnapshot(
				mailSample, 1, new IdentityHashMap<>());
		Assertions.assertFalse(mailSampleSnap.containsKey("attachmentList"), "嵌套 Mail 必须跳过 transient attachmentList");

		Player player = SandboxExecutionGuard.acquireSandboxPlayer(GUARD_TEST_PLAYER_ID, 0x12);
		try {
			// 使用非空 Player 实例验证嵌套 PlayerActivityManager#player transient 字段被真实跳过
			PlayerActivityManager nestedMgr = new PlayerActivityManager(player);
			@SuppressWarnings("unchecked")
			Map<String, Object> mgrSnap = (Map<String, Object>) PersistenceAuditSnapshotter.toDeterministicSnapshot(
					nestedMgr, 1, new IdentityHashMap<>());
			Assertions.assertFalse(mgrSnap.containsKey("player"), "携带非空 Player 的嵌套 PlayerActivityManager 必须跳过 transient player 字段");

			BadTransientModule badModule = new BadTransientModule();
			MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
				badModule.initDefault(player);
				player.getModules().put(BadTransientModule.class.getName(), badModule);
			});

			// 场景 A：修改未备案 transient 业务字段必触发 PERSISTENCE_ROUNDTRIP_MISMATCH
			IProtocol<?> dummyProto = new ProtobufProtocol(PbProtocol.ShopItemListRequest_15000001,
					cn.game.protocol.protobuf.ShopMsg.ShopItemListRequest_15000001.getDefaultInstance(), 1);
			GameBaseHandler shopHandler = (GameBaseHandler) DispatcherImpl.getModuleHandlers().get(0x15);
			if (shopHandler == null) {
				InProcessAcceptanceKit.ensureHandlerRegistered(0x15, ShopHandler::new);
				shopHandler = (GameBaseHandler) DispatcherImpl.getModuleHandlers().get(0x15);
			}
			final GameBaseHandler finalShopHandler = shopHandler;
			ArchitectureInvariantError transientErr = Assertions.assertThrows(ArchitectureInvariantError.class, () -> {
				MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
					RequestInvariantAuditor.RequestAuditSession s = RequestInvariantAuditor.beginRequest(finalShopHandler, player, dummyProto);
					RequestInvariantAuditor.markInvokerEntered(true);
					Throwable thrown = null;
					try {
						badModule.setUnregisteredTransient(777);
					} catch (Throwable t) {
						thrown = t;
						log.warn("场景 A 测试捕获异常并透传验证会话清理", t);
						throw t;
					} finally {
						RequestInvariantAuditor.endRequestAndVerify(s, thrown);
					}
				});
			});
			Assertions.assertEquals(RequestInvariantAuditor.CODE_PERSISTENCE_ROUNDTRIP_MISMATCH, transientErr.getInvariantCode());
			Assertions.assertNull(RequestInvariantAuditor.currentSession(), "异常退出后 ACTIVE_SESSION 必须彻底清理");

			// 场景 B：未进入 PlayerWriteGuard（writeGuardEntered == false）修改主表必被拦截并包含明确提示
			player.getModules().remove(BadTransientModule.class.getName());
			ArchitectureInvariantError noGuardErr = Assertions.assertThrows(ArchitectureInvariantError.class, () -> {
				MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
					RequestInvariantAuditor.RequestAuditSession s = RequestInvariantAuditor.beginRequest(finalShopHandler, player, dummyProto);
					RequestInvariantAuditor.markInvokerEntered(false);
					player.getShopModule().setFreeOpenBoxCount(player.getShopModule().getFreeOpenBoxCount() + 1);
					RequestInvariantAuditor.endRequestAndVerify(s, null);
				});
			});
			Assertions.assertEquals(RequestInvariantAuditor.CODE_PERSISTENCE_ROUNDTRIP_MISMATCH, noGuardErr.getInvariantCode());
			Assertions.assertTrue(noGuardErr.getMessage().contains("PlayerWriteGuard"),
					"缺少写保护错误消息应明确指明 PlayerWriteGuard: " + noGuardErr.getMessage());
			Assertions.assertNull(RequestInvariantAuditor.currentSession());

			// 场景 C：混合模块 GuildModule 修改主表 donateMap 不误杀 GuildJoinMapper，并完成 CBOR 冷读值校验
			MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
				player.getGuildModule().getDonateMap().remove(1);
				RequestInvariantAuditor.RequestAuditSession s = RequestInvariantAuditor.beginRequest(finalShopHandler, player, dummyProto);
				RequestInvariantAuditor.markInvokerEntered(true);
				player.getGuildModule().getDonateMap().add(1, 1);
				RequestInvariantAuditor.endRequestAndVerify(s, null);
				byte[] compressed = CborSnappyUtil.compress(player.getModules());
				HashMap<String, BasePlayerModule> reloaded = CborSnappyUtil.decompress(compressed);
				GuildModule reloadedGuild = (GuildModule) reloaded.get(GuildModule.class.getName());
				Assertions.assertEquals(1, player.getGuildModule().getDonateMap().getValue(1), "内存 GuildModule donateMap 值应为 1");
				Assertions.assertEquals(1, reloadedGuild.getDonateMap().getValue(1), "CBOR 冷读重建 GuildModule donateMap 值应为 1");
			});

			// 场景 D：独立表字段变更未调 DAO 或登记错误 Mapper 均触发 STANDALONE_TABLE_UNPERSISTED_MUTATION，正确 Mapper 放行
			ArchitectureInvariantError standaloneErr = Assertions.assertThrows(ArchitectureInvariantError.class, () -> {
				MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
					RequestInvariantAuditor.RequestAuditSession s = RequestInvariantAuditor.beginRequest(finalShopHandler, player, dummyProto);
					RequestInvariantAuditor.markInvokerEntered(true);
					ConditionSatisfier.setSandboxGuildContext(player, 123456L);
					RequestInvariantAuditor.endRequestAndVerify(s, null);
				});
			});
			Assertions.assertEquals(RequestInvariantAuditor.CODE_STANDALONE_TABLE_UNPERSISTED, standaloneErr.getInvariantCode());
			Assertions.assertNull(RequestInvariantAuditor.currentSession());

			ArchitectureInvariantError wrongMapperErr = Assertions.assertThrows(ArchitectureInvariantError.class, () -> {
				MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
					RequestInvariantAuditor.RequestAuditSession s = RequestInvariantAuditor.beginRequest(finalShopHandler, player, dummyProto);
					RequestInvariantAuditor.markInvokerEntered(true);
					ConditionSatisfier.setSandboxGuildContext(player, 199999L);
					RequestInvariantAuditor.recordDaoOperation(MailMapper.class, "updateByPrimaryKey", new Mail());
					RequestInvariantAuditor.endRequestAndVerify(s, null);
				});
			});
			Assertions.assertEquals(RequestInvariantAuditor.CODE_STANDALONE_TABLE_UNPERSISTED, wrongMapperErr.getInvariantCode());
			Assertions.assertNull(RequestInvariantAuditor.currentSession());

			Assertions.assertDoesNotThrow(() -> MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
				RequestInvariantAuditor.RequestAuditSession s = RequestInvariantAuditor.beginRequest(finalShopHandler, player, dummyProto);
				RequestInvariantAuditor.markInvokerEntered(true);
				ConditionSatisfier.setSandboxGuildContext(player, 234567L);
				RequestInvariantAuditor.recordDaoOperation(GuildJoinMapper.class, "updateByPrimaryKey", new GuildJoin());
				RequestInvariantAuditor.endRequestAndVerify(s, null);
			}), "已登记关联 GuildJoinMapper 的 DAO 写意图后应放行");

			// 场景 E：纯只读 MailListRequest_12000001 零误报
			Map<String, Object> mailRes = InProcessAcceptanceKit.invokeProto(
					player.getPlayerId(), PbProtocol.MailListRequest_12000001, Collections.emptyMap());
			InProcessAcceptanceKit.assertProtocolSuccess(mailRes);
		} finally {
			SandboxExecutionGuard.releaseSandboxPlayer(player);
		}
	}

	/**
	 * TC-AGP-04：回包 RewardInfo 20 字段归一化、双向守恒、两类推送抵扣、事件深度隔离、早退错误码与推送采集、豁免集与重放验证。
	 */
	@Test
	public void testRewardLedgerConservationPushDeductionErrorPushAndReplay() {
		InProcessAcceptanceKit.ensureHandlerRegistered(0x0b, ItemHandler::new);
		InProcessAcceptanceKit.ensureHandlerRegistered(0x15, ShopHandler::new);
		GameBaseHandler shopHandler = (GameBaseHandler) DispatcherImpl.getModuleHandlers().get(0x15);

		// 验证 RewardMsg.proto 全部 20 个 RewardInfo 子字段归一化无遗漏
		RewardInfo full20 = RewardInfo.newBuilder()
				.setAsset(AssetInfo.newBuilder().setId(1).setCount(10).build())
				.setItem(ItemInfo.newBuilder().setId(2).setCount(20).build())
				.setRole(HeroInfo.newBuilder().setConfigId(3).build())
				.setEquip(EquipInfo.newBuilder().setConfigId(7).build())
				.setFashion(HeroFashionInfo.newBuilder().setConfigId(8).build())
				.setGem(GemInfo.newBuilder().setConfigId(9).build())
				.setDragon(DragonInfo.newBuilder().setId(10).build())
				.setDragonSkill(DragonSkillInfo.newBuilder().setId(11).build())
				.setSword(HeroSwordInfo.newBuilder().setConfigId(12).build())
				.setMergeEquip(MergeEquipmentInfo.newBuilder().setId(20).build())
				.setHcHero(HCHeroInfo.newBuilder().setConfigId(21).build())
				.setHead(22)
				.setHeroSkin(23)
				.setPet(PetInfo.newBuilder().setId(25).build())
				.setSecretscript(SecretscriptInfo.newBuilder().setId(26).build())
				.setHeadPortrait(30)
				.setFigure(32)
				.setDefenceSkin(DefenceSkinInfo.newBuilder().setConfigId(33).build())
				.setTitle(34)
				.setChatBox(35)
				.build();
		Map<String, Long> ledger20 = new HashMap<>();
		RewardLedgerNormalizer.accumulateSingle(full20, ledger20);
		List<com.google.protobuf.Descriptors.FieldDescriptor> protoFields = RewardInfo.getDescriptor().getFields();
		Assertions.assertEquals(protoFields.size(), ledger20.size(),
				"RewardLedgerNormalizer 覆盖数必须与 RewardInfo.proto 全量字段数一致: "
						+ protoFields.stream().map(com.google.protobuf.Descriptors.FieldDescriptor::getName).toList());
		Assertions.assertEquals(20, protoFields.size(), "RewardMsg.proto RewardInfo 当前应为 20 个子字段");

		Player player = SandboxExecutionGuard.acquireSandboxPlayer(GUARD_TEST_PLAYER_ID, 0x0b);
		try {
			IProtocol<?> bizProto = new ProtobufProtocol(PbProtocol.ItemUseRequest_0b000003,
					ItemUseRequest_0b000003.getDefaultInstance(), 1);
			RewardInfo asset40 = RewardInfo.newBuilder()
					.setAsset(AssetInfo.newBuilder().setId(Asset.gold.ID).setCount(40).build()).build();
			RewardInfo asset50 = RewardInfo.newBuilder()
					.setAsset(AssetInfo.newBuilder().setId(Asset.gold.ID).setCount(50).build()).build();
			RewardInfo asset100 = RewardInfo.newBuilder()
					.setAsset(AssetInfo.newBuilder().setId(Asset.gold.ID).setCount(100).build()).build();

			// 场景 A：未调 addResources 伪造回包与部分超发（入账 40 回包 50）均触发 REWARD_RESPONSE_EXCEEDS_LEDGER
			ArchitectureInvariantError forgedErr = Assertions.assertThrows(ArchitectureInvariantError.class, () -> {
				MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
					RequestInvariantAuditor.RequestAuditSession s = RequestInvariantAuditor.beginRequest(shopHandler, player, bizProto);
					RequestInvariantAuditor.markInvokerEntered(true);
					ItemUseResponse_0b000004 resp = ItemUseResponse_0b000004.newBuilder().addReward(asset50).build();
					RequestInvariantAuditor.recordOutboundPacket(GUARD_TEST_PLAYER_ID,
							PbProtocol.ItemUseResponse_0b000004, 1, resp.toByteArray(), 0);
					RequestInvariantAuditor.endRequestAndVerify(s, null);
				});
			});
			Assertions.assertEquals(RequestInvariantAuditor.CODE_REWARD_EXCEEDS_LEDGER, forgedErr.getInvariantCode());

			ArchitectureInvariantError partialExceedErr = Assertions.assertThrows(ArchitectureInvariantError.class, () -> {
				MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
					RequestInvariantAuditor.RequestAuditSession s = RequestInvariantAuditor.beginRequest(shopHandler, player, bizProto);
					RequestInvariantAuditor.markInvokerEntered(true);
					RequestInvariantAuditor.recordCreditedRewards(GUARD_TEST_PLAYER_ID, List.of(asset40), OpType.GM, false);
					ItemUseResponse_0b000004 resp = ItemUseResponse_0b000004.newBuilder().addReward(asset50).build();
					RequestInvariantAuditor.recordOutboundPacket(GUARD_TEST_PLAYER_ID,
							PbProtocol.ItemUseResponse_0b000004, 1, resp.toByteArray(), 0);
					RequestInvariantAuditor.endRequestAndVerify(s, null);
				});
			});
			Assertions.assertEquals(RequestInvariantAuditor.CODE_REWARD_EXCEEDS_LEDGER, partialExceedErr.getInvariantCode());

			// 场景 B：notify=false 入账且漏填或仅部分推送抵扣（入账 100 推 50 漏回包）均触发 REWARD_RESPONSE_OMITTED
			ArchitectureInvariantError omittedErr = Assertions.assertThrows(ArchitectureInvariantError.class, () -> {
				MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
					RequestInvariantAuditor.RequestAuditSession s = RequestInvariantAuditor.beginRequest(shopHandler, player, bizProto);
					RequestInvariantAuditor.markInvokerEntered(true);
					RequestInvariantAuditor.recordCreditedRewards(GUARD_TEST_PLAYER_ID, List.of(asset50), OpType.GM, false);
					RequestInvariantAuditor.recordOutboundPacket(GUARD_TEST_PLAYER_ID,
							PbProtocol.ItemUseResponse_0b000004, 1, ItemUseResponse_0b000004.getDefaultInstance().toByteArray(), 0);
					RequestInvariantAuditor.endRequestAndVerify(s, null);
				});
			});
			Assertions.assertEquals(RequestInvariantAuditor.CODE_REWARD_OMITTED, omittedErr.getInvariantCode());

			ArchitectureInvariantError partialPushErr = Assertions.assertThrows(ArchitectureInvariantError.class, () -> {
				MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
					RequestInvariantAuditor.RequestAuditSession s = RequestInvariantAuditor.beginRequest(shopHandler, player, bizProto);
					RequestInvariantAuditor.markInvokerEntered(true);
					RequestInvariantAuditor.recordCreditedRewards(GUARD_TEST_PLAYER_ID, List.of(asset100), OpType.GM, false);
					RequestInvariantAuditor.recordOutboundPacket(GUARD_TEST_PLAYER_ID,
							PbProtocol.RewardPush_55000501, 1,
							RewardPush_55000501.newBuilder().addRewards(asset50).build().toByteArray(), 0);
					RequestInvariantAuditor.recordOutboundPacket(GUARD_TEST_PLAYER_ID,
							PbProtocol.ItemUseResponse_0b000004, 1, ItemUseResponse_0b000004.getDefaultInstance().toByteArray(), 0);
					RequestInvariantAuditor.endRequestAndVerify(s, null);
				});
			});
			Assertions.assertEquals(RequestInvariantAuditor.CODE_REWARD_OMITTED, partialPushErr.getInvariantCode());

			// 场景 C：eventDispatchDepth == 0 时 RewardPush_55000501 与 RewardShowPush_55002501 抵扣零误报
			Assertions.assertDoesNotThrow(() -> MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
				RequestInvariantAuditor.RequestAuditSession s = RequestInvariantAuditor.beginRequest(shopHandler, player, bizProto);
				RequestInvariantAuditor.markInvokerEntered(true);
				RequestInvariantAuditor.recordCreditedRewards(GUARD_TEST_PLAYER_ID, List.of(asset50), OpType.GM, false);
				RequestInvariantAuditor.recordOutboundPacket(GUARD_TEST_PLAYER_ID,
						PbProtocol.RewardPush_55000501, 1,
						RewardPush_55000501.newBuilder().addRewards(asset50).build().toByteArray(), 0);
				RequestInvariantAuditor.recordCreditedRewards(GUARD_TEST_PLAYER_ID, List.of(asset50), OpType.GM, false);
				RequestInvariantAuditor.recordOutboundPacket(GUARD_TEST_PLAYER_ID,
						PbProtocol.RewardShowPush_55002501, 1,
						RewardShowPush_55002501.newBuilder().addRewards(asset50).build().toByteArray(), 0);
				RequestInvariantAuditor.recordOutboundPacket(GUARD_TEST_PLAYER_ID,
						PbProtocol.ItemUseResponse_0b000004, 1, ItemUseResponse_0b000004.getDefaultInstance().toByteArray(), 0);
				RequestInvariantAuditor.endRequestAndVerify(s, null);
			}));

			// 场景 D：eventDispatchDepth > 0 时推送不得抵扣主链路 unnotifiedDirectLedger
			ArchitectureInvariantError eventDepthErr = Assertions.assertThrows(ArchitectureInvariantError.class, () -> {
				MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
					RequestInvariantAuditor.RequestAuditSession s = RequestInvariantAuditor.beginRequest(shopHandler, player, bizProto);
					RequestInvariantAuditor.markInvokerEntered(true);
					RequestInvariantAuditor.recordCreditedRewards(GUARD_TEST_PLAYER_ID, List.of(asset50), OpType.GM, false);
					RequestInvariantAuditor.enterEventDispatch();
					try {
						RequestInvariantAuditor.recordOutboundPacket(GUARD_TEST_PLAYER_ID,
								PbProtocol.RewardPush_55000501, 1,
								RewardPush_55000501.newBuilder().addRewards(asset50).build().toByteArray(), 0);
					} finally {
						RequestInvariantAuditor.exitEventDispatch();
					}
					Assertions.assertEquals(0, s.getEventDispatchDepth(), "退出事件传播后 eventDispatchDepth 必须精确归零");
					RequestInvariantAuditor.recordOutboundPacket(GUARD_TEST_PLAYER_ID,
							PbProtocol.ItemUseResponse_0b000004, 1, ItemUseResponse_0b000004.getDefaultInstance().toByteArray(), 0);
					RequestInvariantAuditor.endRequestAndVerify(s, null);
				});
			});
			Assertions.assertEquals(RequestInvariantAuditor.CODE_REWARD_OMITTED, eventDepthErr.getInvariantCode());

			// 场景 E：!isMirrorToRealClient() 早退路径下非零 errorCode 与 RewardPush_55000501 抵扣均必须被准确采集
			Assertions.assertDoesNotThrow(() -> MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
				GameClient client = player.getGameClient();
				RequestInvariantAuditor.RequestAuditSession s = RequestInvariantAuditor.beginRequest(shopHandler, player, bizProto);
				RequestInvariantAuditor.markInvokerEntered(true);
				GameClient.beginThreadLocalCapture(new ProtocolCaptureSession(GUARD_TEST_PLAYER_ID, client, false));
				try {
					client.sendProtocol(PbProtocol.PlayerErrorPush_01000099, 1,
							PlayerErrorPush_01000099.getDefaultInstance().toByteArray(),
							ErrorMsgEnum.request_parameter_error.getId(), false);
				} finally {
					GameClient.endThreadLocalCapture();
				}
				Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), s.getLastErrorCode(),
						"!isMirrorToRealClient() 早退路径前必须先记录非零 errorCode");
				RequestInvariantAuditor.endRequestAndVerify(s, null);
			}));

			Assertions.assertDoesNotThrow(() -> MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
				GameClient client = player.getGameClient();
				RequestInvariantAuditor.RequestAuditSession s = RequestInvariantAuditor.beginRequest(shopHandler, player, bizProto);
				RequestInvariantAuditor.markInvokerEntered(true);
				RequestInvariantAuditor.recordCreditedRewards(GUARD_TEST_PLAYER_ID, List.of(asset50), OpType.GM, false);
				GameClient.beginThreadLocalCapture(new ProtocolCaptureSession(GUARD_TEST_PLAYER_ID, client, false));
				try {
					client.sendProtocol(PbProtocol.RewardPush_55000501, 1,
							RewardPush_55000501.newBuilder().addRewards(asset50).build().toByteArray(), 0, false);
					client.sendProtocol(PbProtocol.ItemUseResponse_0b000004, 1,
							ItemUseResponse_0b000004.getDefaultInstance().toByteArray(), 0, false);
				} finally {
					GameClient.endThreadLocalCapture();
				}
				RequestInvariantAuditor.endRequestAndVerify(s, null);
			}), "!isMirrorToRealClient() 早退路径前必须先采集 RewardPush_55000501 抵扣账本");

			// 场景 F：重复 seq 缓存重放（invokerEntered == false）直接放行
			Assertions.assertDoesNotThrow(() -> MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
				RequestInvariantAuditor.RequestAuditSession s = RequestInvariantAuditor.beginRequest(shopHandler, player, bizProto);
				RequestInvariantAuditor.recordOutboundPacket(GUARD_TEST_PLAYER_ID,
						PbProtocol.ItemUseResponse_0b000004, 1,
						ItemUseResponse_0b000004.newBuilder().addReward(asset50).build().toByteArray(), 0);
				RequestInvariantAuditor.endRequestAndVerify(s, null);
			}));

			// 场景 G：4 个生命周期协议、3 类内部/管理处理器及嵌套 beginRequest 全部返回 null
			int[] exemptIds = new int[] {
					PbProtocol.PlayerLoginRequest_01000001,
					PbProtocol.PlayerReconnecRequest_01000065,
					PbProtocol.PlayerHeartbeatRequest_01000005,
					PbProtocol.PlayerLogoutRequest_01000003,
					0x7d000001,
					0x77000001,
					0x6f000001
			};
			for (int msgId : exemptIds) {
				IProtocol<?> p = new ProtobufProtocol(msgId, PlayerHeartbeatRequest_01000005.getDefaultInstance(), 1);
				Assertions.assertNull(RequestInvariantAuditor.beginRequest(shopHandler, player, p),
						"豁免协议必须返回 null: 0x" + Integer.toHexString(msgId));
			}
			Assertions.assertNull(RequestInvariantAuditor.beginRequest(new ServerHandler(), player, bizProto));
			// TestHandler 继承自 GameBaseHandler，按其专属模块号 0x6f（而非 instanceof）命中豁免清单
			IProtocol<?> testModuleProto = new ProtobufProtocol(0x6f000001, PlayerHeartbeatRequest_01000005.getDefaultInstance(), 1);
			Assertions.assertNull(RequestInvariantAuditor.beginRequest(new TestHandler(), player, testModuleProto));
			Assertions.assertNull(RequestInvariantAuditor.beginRequest(new GmBaseHandler() {
				@Override
				protected void inititialize() {
				}

				@Override
				protected int getModule() {
					return 0x77;
				}
			}, player, bizProto));

			MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
				RequestInvariantAuditor.RequestAuditSession outer = RequestInvariantAuditor.beginRequest(shopHandler, player, bizProto);
				Assertions.assertNotNull(outer);
				try {
					Assertions.assertNull(RequestInvariantAuditor.beginRequest(shopHandler, player, bizProto),
							"活跃外层会话内嵌套 beginRequest 必须返回 null");
				} finally {
					RequestInvariantAuditor.endRequestAndVerify(outer, null);
				}
				Assertions.assertNull(RequestInvariantAuditor.currentSession(), "最外层退出后 ACTIVE_SESSION 必须清除");
			});
		} finally {
			SandboxExecutionGuard.releaseSandboxPlayer(player);
		}
	}

	/**
	 * TC-AGP-05：ArchitectureInvariantError 在五大执行边界零盲区防吞与双错保留首个根因验证。
	 *
	 * @throws Exception 异步邮箱或并发测试夹具异常
	 */
	@Test
	public void testArchitectureInvariantErrorNeverSwallowedAcrossAllFiveBoundaries() throws Exception {
		ArchitectureInvariantError rootError = new ArchitectureInvariantError("TEST_INVARIANT_ROOT", GUARD_TEST_PLAYER_ID, "root");
		Player player = SandboxExecutionGuard.acquireSandboxPlayer(GUARD_TEST_PLAYER_ID, 0x15);

		try {
			// 边界：BaseHandler / GameBaseHandler 穿透不变量错误，但普通 LogicException 仍转错误码
			GameBaseHandler throwingHandler = new GameBaseHandler() {
				@Override
				protected int getModule() {
					return 0x15;
				}

				@Override
				protected void inititialize() {
					putInvoker(PbProtocol.ShopItemListRequest_15000001, (c, m) -> {
						throw rootError;
					});
					putInvoker(PbProtocol.ShopItemBuyRequest_15000003, (c, m) -> {
						throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "normal");
					});
				}
			};
			Field df = cn.game.core.net.socket.handler.BaseHandler.class.getDeclaredField("dispatcher");
			df.setAccessible(true);
			df.set(throwingHandler, new DispatcherImpl() {
				@Override
				public void put(int module, Handler handler) {
					// 局部测试处理器不写入全局静态 MODULE_HANDLERS，避免污染后续用例
				}
			});
			throwingHandler.init();

			IProtocol<?> listProto = new ProtobufProtocol(PbProtocol.ShopItemListRequest_15000001,
					cn.game.protocol.protobuf.ShopMsg.ShopItemListRequest_15000001.getDefaultInstance(), 1);
			Assertions.assertSame(rootError, Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID,
							() -> throwingHandler.dispatch(player.getGameClient(), listProto))));

			IProtocol<?> logicProto = new ProtobufProtocol(PbProtocol.ShopItemBuyRequest_15000003,
					ShopItemBuyRequest_15000003.getDefaultInstance(), 2);
			Assertions.assertDoesNotThrow(
					() -> MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID,
							() -> throwingHandler.dispatch(player.getGameClient(), logicProto)),
					"普通 LogicException 仍由 BaseHandler 正常转换为业务错误码");

			// 边界：MailboxProcessor#processTask 跳过重试策略直接 failTask
			AtomicInteger retryHandlerInvoked = new AtomicInteger();
			ErrorHandler retryForever = ctx -> {
				retryHandlerInvoked.incrementAndGet();
				return ErrorPolicy.retryHeadImmediately();
			};
			try (TaskExecutorService executor = new TaskExecutorService(TaskExecutionConfig.getDefault())) {
				Throwable caught = Assertions.assertThrows(Throwable.class,
						() -> executor.executeAndAwait(GUARD_TEST_PLAYER_ID, () -> {
							throw rootError;
						}, true, "invariant-no-retry", 3000L, retryForever));
				Assertions.assertSame(rootError, ArchitectureInvariantError.findInChain(caught), "邮箱任务必须原样失败于不变量错误");
				Assertions.assertEquals(0, retryHandlerInvoked.get(), "ArchitectureInvariantError 严禁进入 ErrorHandler 重试策略");
			}

			// 边界：ProtocolSimulationService#invoke beforeSnapshot 违背时跳过 dispatch 并立即解包重抛
			ArchitectureInvariantError secondError = new ArchitectureInvariantError("TEST_INVARIANT_SECOND", GUARD_TEST_PLAYER_ID, "second");
			AtomicInteger dispatchCount = new AtomicInteger();
			PlayerInspectService beforeFailingInspect = new PlayerInspectService(true) {
				@Override
				public Map<String, Object> captureModulesSnapshot(Player p, java.util.Collection<String> filters) {
					throw rootError;
				}
			};
			Dispatcher countingDispatcher = new DispatcherImpl() {
				@Override
				@SuppressWarnings("rawtypes")
				public void dispatch(NetClient client, IProtocol protocol) {
					dispatchCount.incrementAndGet();
				}
			};
			try (TaskExecutorService executor = new TaskExecutorService(TaskExecutionConfig.getDefault())) {
				Processor asyncProcessor = buildTestProcessor(executor, countingDispatcher);
				ProtocolSimulationService sim = new ProtocolSimulationService(asyncProcessor, beforeFailingInspect, null, countingDispatcher);
				ProtocolSimulationService.ProtoInvokeRequest req = new ProtocolSimulationService.ProtoInvokeRequest();
				req.setPlayerId(GUARD_TEST_PLAYER_ID);
				req.setMsgId(PbProtocol.ShopItemListRequest_15000001);
				req.setPayload(Map.of("shopId", 1));
				req.setWithDiff(true);
				req.setTimeoutMs(3000);
				ArchitectureInvariantError unwrapped = Assertions.assertThrows(ArchitectureInvariantError.class, () -> sim.invoke(req));
				Assertions.assertSame(rootError, unwrapped, "beforeSnapshot 触发违背时 invoke() 必须立即解包重抛");
				Assertions.assertEquals(0, dispatchCount.get(), "beforeSnapshot 命中不变量违背时必须跳过 dispatch");

				// 边界：真双错场景——dispatch 抛 rootError 后 finally 中 afterSnapshot 抛 secondError，必须保留首个根因
				AtomicInteger doubleErrSnapCalls = new AtomicInteger();
				AtomicInteger afterErrSnapCalls = new AtomicInteger();
				PlayerInspectService afterFailingInspect = new PlayerInspectService(true) {
					@Override
					public Map<String, Object> captureModulesSnapshot(Player p, java.util.Collection<String> filters) {
						if (doubleErrSnapCalls.incrementAndGet() == 1) {
							return Map.of("ShopModule", Map.of("ok", true));
						}
						afterErrSnapCalls.incrementAndGet();
						throw secondError;
					}
				};
				Dispatcher rootThrowingDispatcher = new DispatcherImpl() {
					@Override
					@SuppressWarnings("rawtypes")
					public void dispatch(NetClient client, IProtocol protocol) {
						throw rootError;
					}
				};
				Processor rootThrowingProcessor = buildTestProcessor(executor, rootThrowingDispatcher);
				ProtocolSimulationService doubleErrSim = new ProtocolSimulationService(
						rootThrowingProcessor, afterFailingInspect, null, rootThrowingDispatcher);
				ArchitectureInvariantError firstKept = Assertions.assertThrows(ArchitectureInvariantError.class, () -> doubleErrSim.invoke(req));
				Assertions.assertEquals(1, afterErrSnapCalls.get(), "afterSnapshot 必须确实被执行过一次");
				Assertions.assertSame(rootError, firstKept, "真双错场景下 afterSnapshot 的次生错误不得覆盖首个 rootError");

				// 边界：ProtocolSimulationService#invokeConcurrent 虚拟线程 AtomicReference 重抛首个不变量错误，绝不返回 ok=true
				ProtocolSimulationService simConcurrent = new ProtocolSimulationService(
						rootThrowingProcessor, new PlayerInspectService(false), null, rootThrowingDispatcher);
				Assertions.assertSame(rootError, Assertions.assertThrows(ArchitectureInvariantError.class,
						() -> simConcurrent.invokeConcurrent(req, 2)));

				// 边界：ProtocolSimulationService#captureSnapshotSafe 不吞没 inspectSnapshot 抛出的不变量错误
				PlayerInspectService throwingSnapshotInspect = new PlayerInspectService(false) {
					@Override
					public GmResult inspectSnapshot(Player p, java.util.Collection<String> f, String s) {
						throw rootError;
					}
				};
				ProtocolSimulationService simSnapshot = new ProtocolSimulationService(
						asyncProcessor, throwingSnapshotInspect, null, countingDispatcher);
				Assertions.assertSame(rootError, Assertions.assertThrows(ArchitectureInvariantError.class,
						() -> simSnapshot.invokeConcurrent(req, 2)));

				// 边界：PlayerInspectService#inspectPlayer 异步 completeExceptionally 原样解包重抛
				Assertions.assertSame(rootError, Assertions.assertThrows(ArchitectureInvariantError.class,
						() -> throwingSnapshotInspect.inspectPlayer(player, List.of("ShopModule"), "player", asyncProcessor)));
			}

			// 边界：AcceptanceContext 硬归因 ASSERTION_FAILED + [ARCHITECTURE_INVARIANT_VIOLATION]
			AcceptanceContext ctx = new AcceptanceContext(player, AcceptanceRunMode.CONTRACT, null, 10, List.of("B"));
			ctx.executeContractCase("INV_CASE", "不变量违背用例", () -> {
				throw rootError;
			});
			AcceptanceCaseResult r = ctx.getResults().get(0);
			Assertions.assertEquals(AcceptanceCaseStatus.ASSERTION_FAILED, r.getStatus());
			Assertions.assertEquals("[ARCHITECTURE_INVARIANT_VIOLATION]", r.getDefectCategory());

			// 边界：ModuleAcceptanceEngine 重抛不变量错误，绝不吞入 warnings，且 finally 清理全局 suites 登记
			ModuleAcceptanceSuite badSuite = new ModuleAcceptanceSuite() {
				@Override
				public int getModuleId() {
					return TEMP_INVARIANT_SUITE_MODULE_ID;
				}

				@Override
				public String getModuleKey() {
					return "invTest";
				}

				@Override
				public String getTitle() {
					return "不变量穿透套件";
				}

				@Override
				public List<String> getDeclaredBranches() {
					return Collections.emptyList();
				}

				@Override
				public List<String> getRelatedTables() {
					return Collections.emptyList();
				}

				@Override
				public void runContractCases(AcceptanceContext context) {
					throw rootError;
				}

				@Override
				public void runMatrixScan(AcceptanceContext context) {
				}
			};
			ModuleAcceptanceEngine.getInstance().registerSuite(badSuite);
			try {
				Assertions.assertSame(rootError, Assertions.assertThrows(ArchitectureInvariantError.class,
						() -> ModuleAcceptanceEngine.getInstance().runSuite(
								TEMP_INVARIANT_SUITE_MODULE_ID, AcceptanceRunMode.CONTRACT, null, 5, false)));
			} finally {
				unregisterTempAcceptanceSuite(TEMP_INVARIANT_SUITE_MODULE_ID);
			}

			// 边界：Player#handleFail(Message, Throwable) 原样重抛
			Assertions.assertSame(rootError, Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> player.handleFail(PlayerErrorPush_01000099.getDefaultInstance(), new RuntimeException("wrap", rootError))));

			// 边界：BasePlayerModule#resetForTest 在跨玩家邮箱下触发并穿透 MAILBOX_WRITE_VIOLATION
			assertWriteViolation(
					() -> MailboxExecutionScope.runWithEntity(OTHER_PLAYER_ID, () -> player.getShopModule().resetForTest()),
					"跨玩家 resetForTest");

			// 边界：FuncModule#gmUnlockAllFuncs 不吞没监听器抛出的 ArchitectureInvariantError
			PlayerEventHandler evilListener = new PlayerEventHandler() {
				@Override
				public EventTypeEnum[] getEventTypes() {
					return new EventTypeEnum[] { EventTypeEnum.FuncOpen };
				}

				@Override
				public void handleEvent(PlayerEvent event) {
					throw rootError;
				}
			};
			MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
				player.registerEventHandler(evilListener);
				try {
					FuncModule funcModule = player.getFuncModule();
					try {
						Field funcOpenMapField = FuncModule.class.getDeclaredField("funcOpenMap");
						funcOpenMapField.setAccessible(true);
						@SuppressWarnings("unchecked")
						Map<InitialUI, Boolean> funcOpenMap = (Map<InitialUI, Boolean>) funcOpenMapField.get(funcModule);
						funcOpenMap.put(InitialUI.Shop, Boolean.FALSE);
					} catch (ReflectiveOperationException e) {
						log.warn("反射重置 FuncModule.funcOpenMap 失败", e);
						throw new AssertionError("反射重置 FuncModule.funcOpenMap 失败", e);
					}
					Assertions.assertSame(rootError, Assertions.assertThrows(ArchitectureInvariantError.class, funcModule::gmUnlockAllFuncs));
				} finally {
					player.getPlayerEventBus().unregister(evilListener);
				}
			});
		} finally {
			SandboxExecutionGuard.releaseSandboxPlayer(player);
			InProcessAcceptanceKit.ensureHandlerRegistered(0x15, ShopHandler::new);
		}
	}

	/**
	 * TC-AGP-06：PRODUCTION/PRESSURE 物理短路、细粒度属性不可绕过、空白 server.run.mode 防护与 PUTFIELD 不可降级验证。
	 */
	@Test
	public void testProductionAndPressureShortCircuitAndPutfieldHardBlock() {
		Assertions.assertTrue(ModuleMailboxGuardInstaller.installIfEligible());
		InProcessAcceptanceKit.ensureHandlerRegistered(0x15, ShopHandler::new);
		GameBaseHandler shopHandler = (GameBaseHandler) DispatcherImpl.getModuleHandlers().get(0x15);
		IProtocol<?> proto = new ProtobufProtocol(PbProtocol.ShopItemListRequest_15000001,
				cn.game.protocol.protobuf.ShopMsg.ShopItemListRequest_15000001.getDefaultInstance(), 1);

		Player player = SandboxExecutionGuard.acquireSandboxPlayer(GUARD_TEST_PLAYER_ID, 0x15);
		try {
			GuardProbeModule probe = new GuardProbeModule();
			MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> probe.initDefault(player));

			// PRODUCTION 与 PRESSURE 下即便显式设置全局及细粒度 FAIL_FAST 系统属性也必须硬短路为 DISABLED
			System.setProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT, "FAIL_FAST");
			System.setProperty(GuardEnforcementMode.PROP_MAILBOX_READ_MODE, "FAIL_FAST");
			System.setProperty(GuardEnforcementMode.PROP_REQUEST_MODE, "FAIL_FAST");
			for (RunMode prodOrPressure : List.of(RunMode.PRODUCTION, RunMode.PRESSURE)) {
				switchRunMode(prodOrPressure);
				Assertions.assertEquals(GuardEnforcementMode.DISABLED, GuardEnforcementMode.resolveWriteMode(prodOrPressure));
				Assertions.assertEquals(GuardEnforcementMode.DISABLED, GuardEnforcementMode.resolveReadMode(prodOrPressure));
				Assertions.assertEquals(GuardEnforcementMode.DISABLED, GuardEnforcementMode.resolveRequestMode(prodOrPressure));
				Assertions.assertFalse(ModuleMailboxGuardInstaller.installIfEligible(),
						prodOrPressure + " 下 installIfEligible 必须首行短路返回 false");
				Assertions.assertNull(RequestInvariantAuditor.beginRequest(shopHandler, player, proto),
						prodOrPressure + " 下 beginRequest 必须首行物理短路返回 null");
				Assertions.assertDoesNotThrow(() -> probe.writeInt(1),
						prodOrPressure + " 下 beforeWrite 必须首行物理短路");
				Assertions.assertDoesNotThrow(probe::readInt,
						prodOrPressure + " 下 beforeRead 必须首行物理短路");
			}
			System.clearProperty(GuardEnforcementMode.PROP_MAILBOX_READ_MODE);
			System.clearProperty(GuardEnforcementMode.PROP_REQUEST_MODE);

			// 空白 server.run.mode 不得抛 IllegalArgumentException，且必须保留原 RunMode（当前为 PRESSURE）
			System.setProperty(ServerContext.SERVER_RUN_MODE, "   ");
			Assertions.assertDoesNotThrow(() -> ServerContext.getInstance().setRunMode(),
					"空白字符串 server.run.mode 不得抛 IllegalArgumentException");
			Assertions.assertEquals(RunMode.PRESSURE, ServerContext.getInstance().getRunMode(),
					"空白 server.run.mode 不得覆盖当前 RunMode");

			// 非生产 DEV/TEST 下设置 WARN_ONLY 或 DISABLED 绝不降级跨线程 PUTFIELD 硬阻断
			for (String overrideMode : List.of("WARN_ONLY", "DISABLED")) {
				System.setProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT, overrideMode);
				for (RunMode nonProd : List.of(RunMode.DEV, RunMode.TEST)) {
					switchRunMode(nonProd);
					Assertions.assertEquals(GuardEnforcementMode.FAIL_FAST, GuardEnforcementMode.resolveWriteMode(nonProd),
							nonProd + " + " + overrideMode + " 下写守卫必须保持 FAIL_FAST");
					GuardEnforcementMode expectedSecondary = "DISABLED".equals(overrideMode)
							? GuardEnforcementMode.DISABLED : GuardEnforcementMode.WARN_ONLY;
					Assertions.assertEquals(expectedSecondary, GuardEnforcementMode.resolveReadMode(nonProd));
					Assertions.assertEquals(expectedSecondary, GuardEnforcementMode.resolveRequestMode(nonProd));
					assertWriteViolation(() -> probe.writeInt(9),
							nonProd + " 下 " + overrideMode + " 绝不得降级跨线程 PUTFIELD 硬阻断");
					Assertions.assertDoesNotThrow(probe::readInt);
				}
			}
		} finally {
			SandboxExecutionGuard.releaseSandboxPlayer(player);
		}
	}

	/**
	 * TC-AGP-07：旧分发代表协议表征回归金样（跨自然日 NewDay 后不先查直写、公会捐献、邮件只读及 CBOR 冷读重建）。
	 */
	@Test
	public void testLegacyProtocolCharacterizationBypassQueryAndColdReload() {
		InProcessAcceptanceKit.ensureHandlerRegistered(0x15, ShopHandler::new);
		InProcessAcceptanceKit.ensureHandlerRegistered(0x40, GuildHandler::new);
		InProcessAcceptanceKit.ensureHandlerRegistered(0x12, MailHandler::new);

		// 核对目标协议处理器均沿用统一 GameBaseHandler 基类且验收引擎单例已就绪
		Handler shopHandler = DispatcherImpl.getModuleHandlers().get(0x15);
		Handler guildHandler = DispatcherImpl.getModuleHandlers().get(0x40);
		Handler mailHandler = DispatcherImpl.getModuleHandlers().get(0x12);
		Assertions.assertInstanceOf(GameBaseHandler.class, shopHandler, "ShopHandler 必须继承自 GameBaseHandler");
		Assertions.assertInstanceOf(GameBaseHandler.class, guildHandler, "GuildHandler 必须继承自 GameBaseHandler");
		Assertions.assertInstanceOf(GameBaseHandler.class, mailHandler, "MailHandler 必须继承自 GameBaseHandler");
		Assertions.assertNotNull(ModuleAcceptanceEngine.getInstance(), "ModuleAcceptanceEngine 必须已初始化就绪");

		Player player = SandboxExecutionGuard.acquireSandboxPlayer(CHARACTERIZATION_PLAYER_ID, 0x15);
		Assertions.assertNotNull(player, "隔离沙盒玩家创建失败");

		try {
			// 优先从 FixItemStoreManager 选取真实归属于 ShopID=17 的每日重置有限购商品，避免跨店硬塞商品
			DailyShopTarget target = findRealDailyResetShopItem(player);
			Assertions.assertNotNull(target, "未在正式配表中找到受自然日 NewDay 重置的真实有限购商品");

			final int targetShopId = target.shopId;
			final ShopItemConfig targetCfg = target.itemConfig;
			MailboxExecutionScope.runWithEntity(player.getPlayerId(), () -> {
				SandboxResetter.resetModules(player, "shop", "currency", "item");
				ConditionSatisfier.satisfyConditions(player, targetCfg.UnlockCondition, targetCfg.BuyCondition);
				if (targetShopId == 17) {
					ConditionSatisfier.setSandboxGuildContext(player, SANDBOX_VIRTUAL_GUILD_ID);
				}
				prepareShopItemForTarget(player, target);
			});

			// 先走正式查询协议确认商店列表可达，再按配表限额买满当日次数
			Map<String, Object> listRes = InProcessAcceptanceKit.invokeProto(
					player.getPlayerId(), PbProtocol.ShopItemListRequest_15000001, Map.of("shopId", targetShopId));
			InProcessAcceptanceKit.assertProtocolSuccess(listRes);

			int quota = targetCfg.ShopItemQuota;
			MailboxExecutionScope.runWithEntity(player.getPlayerId(),
					() -> CostProvisioner.provisionShopPayment(player, targetCfg.PurchaseParameter, quota));
			Map<String, Object> buyReq = Map.of("shopId", targetShopId, "itemId", targetCfg.ID, "count", 1);
			for (int i = 0; i < quota; i++) {
				Map<String, Object> buyRes = InProcessAcceptanceKit.invokeProto(
						player.getPlayerId(), PbProtocol.ShopItemBuyRequest_15000003, buyReq);
				InProcessAcceptanceKit.assertProtocolSuccess(buyRes);
			}

			int countBeforeNewDay = callInEntity(player.getPlayerId(), () -> {
				ShopItem boughtBeforeNewDay = player.getShopModule().getShopItem(targetShopId, targetCfg.ID);
				Assertions.assertNotNull(boughtBeforeNewDay, "购买后商品记录不应丢失");
				return boughtBeforeNewDay.getItemBuyTimes();
			});
			Assertions.assertEquals(quota, countBeforeNewDay, "买满后当日购买次数应等于配表限额");

			// 未触发 EventTypeEnum.NewDay 前再次购买必须精确返回 shop_item_buy_count_max，锁定旧行为
			MailboxExecutionScope.runWithEntity(player.getPlayerId(),
					() -> CostProvisioner.provisionShopPayment(player, targetCfg.PurchaseParameter, 1));
			Map<String, Object> overLimitRes = InProcessAcceptanceKit.invokeProto(
					player.getPlayerId(), PbProtocol.ShopItemBuyRequest_15000003, buyReq);
			InProcessAcceptanceKit.assertErrorCode(overLimitRes, ErrorMsgEnum.shop_item_buy_count_max.getId());

			// setUp 已将虚拟时钟偏移归零，此处直接设置跨自然日增量并在玩家串行域内显式触发 refreshDay
			long nowMillis = DateUtil.currentTimeMillis();
			long nextDayTargetMillis = DateUtil.nextDayStartTime(nowMillis, 1) + DateUtil.SECOND_MILLIS;
			DateUtil.setTimeOffsetMillis(nextDayTargetMillis - nowMillis);
			MailboxExecutionScope.runWithEntity(player.getPlayerId(), () -> {
				int previousRefreshDay = player.getData().getRefreshDay();
				PlayerHelper.refreshDay(player);
				Assertions.assertTrue(player.getData().getRefreshDay() > previousRefreshDay, "跨自然日后 refreshDay 应推进到新一天");
				prepareShopItemIfRefreshedOut(player, target);
				CostProvisioner.provisionShopPayment(player, targetCfg.PurchaseParameter, 1);
			});

			// 跨天重置后刻意跳过 ShopItemListRequest_15000001 查询，直接发起购买写操作验证扣费与发奖
			Map<String, Object> directBuyRes = InProcessAcceptanceKit.invokeProto(
					player.getPlayerId(), PbProtocol.ShopItemBuyRequest_15000003, buyReq);
			InProcessAcceptanceKit.assertProtocolSuccess(directBuyRes);
			assertShopPurchaseEconomy(directBuyRes, targetCfg);

			int countAfterNewDay = callInEntity(player.getPlayerId(), () -> {
				ShopItem boughtAfterNewDay = player.getShopModule().getShopItem(targetShopId, targetCfg.ID);
				Assertions.assertNotNull(boughtAfterNewDay, "跨天直购后商品记录应存在");
				return boughtAfterNewDay.getItemBuyTimes();
			});
			Assertions.assertEquals(1, countAfterNewDay, "跨自然日 NewDay 后直购次数应从 0 递增为 1");

			// 注入离线虚拟公会上下文并执行 GuildDonateRequest_40000067 验证混合模块写操作无异常
			GuildDonateConfig donateConfig = findAvailableDonateConfig();
			Assertions.assertNotNull(donateConfig, "未在正式配表中找到可用的公会捐献配置");
			MailboxExecutionScope.runWithEntity(player.getPlayerId(), () -> {
				ConditionSatisfier.setSandboxGuildContext(player, SANDBOX_VIRTUAL_GUILD_ID);
				player.getGuildModule().getDonateMap().remove(donateConfig.ID);
				CostProvisioner.provisionShopPayment(player, donateConfig.Price, 1);
			});
			Map<String, Object> donateRes = InProcessAcceptanceKit.invokeProto(
					player.getPlayerId(), PbProtocol.GuildDonateRequest_40000067, Map.of("id", donateConfig.ID));
			InProcessAcceptanceKit.assertProtocolSuccess(donateRes);
			int expectedDonateCount = callInEntity(player.getPlayerId(),
					() -> player.getGuildModule().getDonateMap().getValue(donateConfig.ID));
			Assertions.assertEquals(1, expectedDonateCount, "公会捐献后内存捐献次数应递增为 1");

			// 执行独立表邮件只读列表查询并校验响应载荷与 MailModule 状态零副作用
			Object mailStateBefore = callInEntity(player.getPlayerId(),
					() -> player.getMailModule().inspectState());
			Map<String, Object> mailListRes = InProcessAcceptanceKit.invokeProto(
					player.getPlayerId(), PbProtocol.MailListRequest_12000001, Collections.emptyMap());
			InProcessAcceptanceKit.assertProtocolSuccess(mailListRes);
			Assertions.assertNotNull(mailListRes.get("response"), "邮件列表查询必须返回同步响应包");
			Object mailStateAfter = callInEntity(player.getPlayerId(),
					() -> player.getMailModule().inspectState());
			Assertions.assertEquals(mailStateBefore, mailStateAfter, "只读邮件列表查询前后 MailModule 状态必须完全一致");

			// 对玩家主表模块执行 CBOR+Snappy 压缩与冷读解压重建，断言持久化状态与内存一致
			int expectedFreeOpenBox = callInEntity(player.getPlayerId(),
					() -> player.getShopModule().getFreeOpenBoxCount());
			byte[] compressed = callInEntity(player.getPlayerId(), () -> CborSnappyUtil.compress(player.getModules()));
			Assertions.assertNotNull(compressed, "主表模块 CBOR 压缩结果不应为空");
			HashMap<String, BasePlayerModule> reloaded = CborSnappyUtil.decompress(compressed);
			Assertions.assertNotNull(reloaded, "主表模块 CBOR 冷读重建结果不应为空");

			ShopModule reloadedShop = (ShopModule) reloaded.get(ShopModule.class.getName());
			GuildModule reloadedGuild = (GuildModule) reloaded.get(GuildModule.class.getName());
			Assertions.assertNotNull(reloadedShop, "冷读重建后应包含 ShopModule");
			Assertions.assertNotNull(reloadedGuild, "冷读重建后应包含 GuildModule");

			ShopItem reloadedItem = reloadedShop.getShopItem(targetShopId, targetCfg.ID);
			Assertions.assertNotNull(reloadedItem, "冷读重建后的 ShopModule 应保留目标商品记录");
			Assertions.assertEquals(countAfterNewDay, reloadedItem.getItemBuyTimes(),
					"冷读重建后的商品购买次数必须与内存一致");
			Assertions.assertEquals(expectedFreeOpenBox, reloadedShop.getFreeOpenBoxCount(),
					"冷读重建后的免费开箱次数必须与内存一致");
			Assertions.assertEquals(expectedDonateCount, reloadedGuild.getDonateMap().getValue(donateConfig.ID),
					"冷读重建后的 GuildModule 捐献次数必须与内存一致");
		} finally {
			MailboxExecutionScope.runWithEntity(player.getPlayerId(), () -> ConditionSatisfier.clearSandboxGuildContext(player));
			SandboxExecutionGuard.releaseSandboxPlayer(player);
		}
	}

	/**
	 * TC-AGP-08：FAIL_FAST 激活态下已注册存量双轨验收套件（Item/Shop/Guild）进程内兼容回归验证。
	 *
	 * @throws Exception 验收套件执行异常
	 */
	@Test
	public void testRegisteredAcceptanceSuitesUnderFailFast() throws Exception {
		System.setProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT, GuardEnforcementMode.FAIL_FAST.name());
		switchRunMode(RunMode.TEST);
		Assertions.assertTrue(
				ModuleMailboxGuardInstaller.installIfEligible()
						&& ModuleMailboxGuardInstaller.isBytecodeGuardInstrumented(),
				"FAIL_FAST 回归前必须确认字节码守卫已激活");
		Assertions.assertEquals(GuardEnforcementMode.FAIL_FAST,
				GuardEnforcementMode.resolveRequestMode(ServerContext.getInstance().getRunMode()));

		// 字面引用关键组件确保与覆盖矩阵映射一致
		Assertions.assertNotNull(ProtocolSimulationService.getInstance());

		ModuleAcceptanceEngine engine = ModuleAcceptanceEngine.getInstance();
		ModuleAcceptanceReport itemContract = engine.runSuite(0x0b, AcceptanceRunMode.CONTRACT, null, 100);
		Assertions.assertTrue(itemContract.isSuccess(), "FAIL_FAST 下道具 CONTRACT 必须通过: " + itemContract.getFailedItems());
		Assertions.assertEquals(0, itemContract.getFailedCases());

		ModuleAcceptanceReport shopContract = engine.runSuite(0x15, AcceptanceRunMode.CONTRACT, null, 100);
		Assertions.assertTrue(shopContract.isSuccess(), "FAIL_FAST 下商店 CONTRACT 必须通过: " + shopContract.getFailedItems());
		Assertions.assertEquals(0, shopContract.getFailedCases());

		ModuleAcceptanceReport guildContract = engine.runSuite(0x40, AcceptanceRunMode.CONTRACT, null, 100);
		Assertions.assertTrue(guildContract.isSuccess(), "FAIL_FAST 下公会 CONTRACT 必须通过: " + guildContract.getFailedItems());
		Assertions.assertEquals(0, guildContract.getFailedCases());
	}

	private static void assertWriteViolation(org.junit.jupiter.api.function.Executable action, String desc) {
		ArchitectureInvariantError err = Assertions.assertThrows(ArchitectureInvariantError.class, action, desc);
		Assertions.assertEquals(ModuleFieldAccessGuard.CODE_MAILBOX_WRITE_VIOLATION, err.getInvariantCode(), desc + " 必须命中 MAILBOX_WRITE_VIOLATION");
	}

	private static byte[] loadClassBytes(Class<?> clazz) throws Exception {
		String resourcePath = clazz.getName().replace('.', '/') + ".class";
		try (InputStream is = clazz.getClassLoader().getResourceAsStream(resourcePath)) {
			Assertions.assertNotNull(is, "无法读取类字节码资源: " + resourcePath);
			return is.readAllBytes();
		}
	}

	private static void verifyProbeBytecodeWeaving(ModuleFieldAccessTransformer transformer) throws Exception {
		byte[] probeBytes = loadClassBytes(GuardProbeModule.class);
		byte[] transformed = transformer.transform(
				GuardProbeModule.class.getClassLoader(),
				GuardProbeModule.class.getName().replace('.', '/'),
				GuardProbeModule.class,
				null,
				probeBytes);
		Assertions.assertNotNull(transformed, "GuardProbeModule 必须被字节码转换器真实织入");

		ClassModel model = ClassFile.of().parse(transformed);
		Set<String> guardedFieldNames = new HashSet<>();
		int guardCallCount = 0;
		for (MethodModel method : model.methods()) {
			Optional<CodeModel> codeOpt = method.code();
			if (codeOpt.isEmpty()) {
				continue;
			}
			List<CodeElement> elements = codeOpt.get().elementList();
			for (int i = 0; i < elements.size(); i++) {
				if (elements.get(i) instanceof InvokeInstruction invoke
						&& "cn/game/games/core/guard/ModuleFieldAccessGuard".equals(invoke.owner().asInternalName())
						&& ("beforeWrite".equals(invoke.name().stringValue()) || "beforeRead".equals(invoke.name().stringValue()))) {
					guardCallCount++;
					if (i > 0 && elements.get(i - 1) instanceof ConstantInstruction.LoadConstantInstruction fieldLdc
							&& fieldLdc.constantValue() instanceof String fieldName) {
						guardedFieldNames.add(fieldName);
					}
				}
			}
		}
		Assertions.assertTrue(guardCallCount > 0, "转换后 GuardProbeModule 必须包含守卫钩子调用");
		Assertions.assertTrue(guardedFieldNames.containsAll(Set.of("intVal", "longVal", "doubleVal", "strVal")),
				"转换后必须覆盖全部 4 个业务字段: " + guardedFieldNames);
		for (String frameworkField : EXPECTED_FRAMEWORK_FIELDS) {
			Assertions.assertFalse(guardedFieldNames.contains(frameworkField),
					"转换后绝不得对基类框架字段插入守卫钩子: " + frameworkField);
		}
	}

	private static Processor buildTestProcessor(TaskExecutorService executor, Dispatcher dispatcher) {
		return new Processor() {
			@Override
			public void process(NetClient c, IProtocol<?> p) {
				executor.submitTask(c.getPlayerId(), () -> dispatcher.dispatch(c, p));
			}

			@Override
			public void process(Runnable task) {
				executor.submitTask(GUARD_TEST_PLAYER_ID, task);
			}

			@Override
			public void process(long objectId, NetClient c, IProtocol<?> p) {
				process(c, p);
			}

			@Override
			public void process(long objectId, Runnable task) {
				executor.submitTask(objectId, task);
			}

			@Override
			public void process(long objectId, Runnable task, boolean fast) {
				executor.submitTask(objectId, task, fast);
			}

			@Override
			public <T> T process(long objectId, java.util.concurrent.Callable<T> supplier) {
				try {
					return executor.executeAndAwait(objectId, supplier);
				} catch (Exception e) {
					log.warn("测试异步邮箱执行 callable 异常 objectId={}", objectId, e);
					throw new RuntimeException(e);
				}
			}

			@Override
			public <T, R> io.vertx.core.Future<T> process(long objectId, java.util.concurrent.Callable<R> supplier,
					java.util.function.Function<R, io.vertx.core.Future<T>> mapper) {
				return io.vertx.core.Future.failedFuture("unused");
			}
		};
	}

	private static void unregisterTempAcceptanceSuite(int moduleId) {
		try {
			Field suitesField = ModuleAcceptanceEngine.class.getDeclaredField("suites");
			suitesField.setAccessible(true);
			@SuppressWarnings("unchecked")
			Map<Integer, ModuleAcceptanceSuite> suites = (Map<Integer, ModuleAcceptanceSuite>) suitesField.get(ModuleAcceptanceEngine.getInstance());
			suites.remove(moduleId);
		} catch (ReflectiveOperationException e) {
			log.warn("清理全局验收引擎临时套件失败 moduleId=0x{}", Integer.toHexString(moduleId), e);
		}
	}

	private static void switchRunMode(RunMode mode) {
		System.setProperty(ServerContext.SERVER_RUN_MODE, mode.name());
		ServerContext.getInstance().setRunMode();
	}

	private static <T> T callInEntity(long entityId, Supplier<T> action) {
		try {
			return MailboxExecutionScope.callWithEntity(entityId, action::get);
		} catch (RuntimeException | Error e) {
			log.warn("邮箱串行域执行回调抛出运行时异常或错误 entityId={}", entityId, e);
			throw e;
		} catch (Exception e) {
			log.warn("邮箱串行域执行回调异常 entityId={}", entityId, e);
			throw new RuntimeException(e);
		}
	}

	private static void restoreProperty(String key, String value) {
		if (value == null) {
			System.clearProperty(key);
		} else {
			System.setProperty(key, value);
		}
	}

	private DailyShopTarget findRealDailyResetShopItem(Player player) {
		if (ShopManager.instance() == null || ShopItemManager.instance() == null) {
			return null;
		}
		// 优先从 FixItemStoreManager 查找真实归属于对应商店（含 ShopID=17 公会商店）的每日重置有限购商品
		if (FixItemStoreManager.instance() != null) {
			for (List<FixItemStoreConfig> group : FixItemStoreManager.instance().list()) {
				for (FixItemStoreConfig fix : group) {
					ShopConfig shopCfg = ShopManager.instance().getNullable(fix.ShopID);
					if (shopCfg == null || shopCfg.Refresh != 4) {
						continue;
					}
					ShopItemConfig itemCfg = ShopItemManager.instance().getNullable(fix.Item);
					if (itemCfg != null && itemCfg.ResetType == 1 && itemCfg.ShopItemQuota > 0 && itemCfg.ShopItemQuota <= 5) {
						return new DailyShopTarget(fix.ShopID, itemCfg, false);
					}
				}
			}
		}
		// 其次查找整店每日刷新（Refresh=1）后实际位于商店内的有限购商品
		List<ShopConfig> dailyShops = ShopManager.instance().getRefreshList(1);
		if (dailyShops != null) {
			for (ShopConfig shopConfig : dailyShops) {
				List<ShopItem> shopItems = callInEntity(player.getPlayerId(),
						() -> player.getShopModule().getShopItems(shopConfig.ID));
				if (shopItems == null) {
					continue;
				}
				for (ShopItem si : shopItems) {
					ShopItemConfig cfg = ShopItemManager.instance().getNullable(si.getItemId());
					if (cfg != null && cfg.ShopItemQuota > 0 && cfg.ShopItemQuota <= 5) {
						return new DailyShopTarget(shopConfig.ID, cfg, true);
					}
				}
			}
		}
		return null;
	}

	private void prepareShopItemForTarget(Player player, DailyShopTarget target) {
		List<ShopItem> items = player.getShopModule().getShopItems(target.shopId);
		ShopItem existing = player.getShopModule().getShopItem(target.shopId, target.itemConfig.ID);
		if (existing == null) {
			existing = new ShopItem(target.itemConfig.ID);
			items.add(existing);
		}
		existing.setItemBuyTimes(0);
	}

	private void prepareShopItemIfRefreshedOut(Player player, DailyShopTarget target) {
		if (!target.refreshedByWholeShop) {
			return;
		}
		ShopItem existing = player.getShopModule().getShopItem(target.shopId, target.itemConfig.ID);
		if (existing == null) {
			ShopItem replacement = new ShopItem(target.itemConfig.ID);
			replacement.setItemBuyTimes(0);
			player.getShopModule().getShopItems(target.shopId).add(replacement);
		}
	}

	private void assertShopPurchaseEconomy(Map<String, Object> buyResult, ShopItemConfig cfg) {
		if (cfg.PurchaseParameter != null
				&& cfg.PurchaseParameter.length >= 3
				&& cfg.PurchaseParameter[0] == ShopHelper.COST_TYPE_RESOURCE
				&& cfg.PurchaseParameter[2] > 0) {
			InProcessAcceptanceKit.assertResourceDelta(buyResult, cfg.PurchaseParameter[1], -cfg.PurchaseParameter[2]);
		}
		if (cfg.Item != null && cfg.Item.length > 0) {
			InProcessAcceptanceKit.assertHasRewardEvent(buyResult);
		}
	}

	private GuildDonateConfig findAvailableDonateConfig() {
		if (GuildDonateManager.instance() == null) {
			return null;
		}
		for (GuildDonateConfig cfg : GuildDonateManager.instance().list()) {
			if (cfg.DayCount > 0) {
				return cfg;
			}
		}
		return null;
	}

	/**
	 * 表征测试选中的每日重置限购商品上下文。
	 */
	private static final class DailyShopTarget {
		/** 商店配置 ID */
		private final int shopId;
		/** 商品配置对象 */
		private final ShopItemConfig itemConfig;
		/** 是否属于跨天整店刷新类型 */
		private final boolean refreshedByWholeShop;

		private DailyShopTarget(int shopId, ShopItemConfig itemConfig, boolean refreshedByWholeShop) {
			this.shopId = shopId;
			this.itemConfig = itemConfig;
			this.refreshedByWholeShop = refreshedByWholeShop;
		}
	}

	/**
	 * 供 TC-AGP-02/06 验证字节码织入与栈平衡的四类型字段探针模块。
	 */
	public static class GuardProbeModule extends BasePlayerModule {
		/** 整型测试字段 */
		private int intVal;
		/** 长整型测试字段（Category-2 双槽位） */
		private long longVal;
		/** 双精度浮点测试字段（Category-2 双槽位） */
		private double doubleVal;
		/** 字符串引用测试字段 */
		private String strVal;

		/** 默认构造器（供 CBOR/反射实例化） */
		public GuardProbeModule() {
		}

		/** {@inheritDoc} */
		@Override
		public void buildPlayerAllInfo(PlayerAllInfo.Builder builder) {
		}

		/** 写入整型业务字段 */
		void writeInt(int i) {
			this.intVal = i;
		}

		/** 写入长整型业务字段 */
		void writeLong(long l) {
			this.longVal = l;
		}

		/** 写入双精度浮点业务字段 */
		void writeDouble(double d) {
			this.doubleVal = d;
		}

		/** 写入字符串业务字段 */
		void writeStr(String s) {
			this.strVal = s;
		}

		/** 通过 lambda 写入整型业务字段 */
		void writeIntViaLambda(int i) {
			Runnable r = () -> this.intVal = i;
			r.run();
		}

		/** 通过 lambda 写入长整型业务字段 */
		void writeLongViaLambda(long l) {
			Runnable r = () -> this.longVal = l;
			r.run();
		}

		/** 通过 lambda 写入双精度浮点业务字段 */
		void writeDoubleViaLambda(double d) {
			Runnable r = () -> this.doubleVal = d;
			r.run();
		}

		/** 通过 lambda 写入字符串业务字段 */
		void writeStrViaLambda(String s) {
			Runnable r = () -> this.strVal = s;
			r.run();
		}

		/** 读取整型业务字段 */
		int readInt() {
			return this.intVal;
		}

		/** 读取长整型业务字段 */
		long readLong() {
			return this.longVal;
		}

		/** 读取双精度浮点业务字段 */
		double readDouble() {
			return this.doubleVal;
		}

		/** 读取字符串业务字段 */
		String readStr() {
			return this.strVal;
		}

		/** 读取基类受框架直接管理的全部可访问字段以核验跳过误报 */
		void readAllFrameworkFields() {
			Assertions.assertNotNull(this.log);
			Assertions.assertNotNull(this.player);
			Assertions.assertTrue(this.playerId > 0L);
			Assertions.assertTrue(isInitializedForGuard());
			getConfiguredDbMapperClasses();
		}

		/** {@inheritDoc} */
		@Override
		public EventTypeEnum[] getEventTypes() {
			return null;
		}

		/** {@inheritDoc} */
		@Override
		public void handleEvent(PlayerEvent event) {
		}
	}

	/**
	 * 供 TC-AGP-03 验证误标 transient 业务字段检出的未备案模块。
	 */
	public static class BadTransientModule extends BasePlayerModule {
		/** 未备案的误标 transient 业务字段 */
		private transient int unregisteredTransient;

		/** 默认构造器（供 CBOR 冷读重建实例化） */
		public BadTransientModule() {
		}

		/** 修改未备案 transient 字段值 */
		void setUnregisteredTransient(int val) {
			this.unregisteredTransient = val;
		}

		/** {@inheritDoc} */
		@Override
		public void buildPlayerAllInfo(PlayerAllInfo.Builder builder) {
		}

		/** {@inheritDoc} */
		@Override
		public EventTypeEnum[] getEventTypes() {
			return null;
		}

		/** {@inheritDoc} */
		@Override
		public void handleEvent(PlayerEvent event) {
		}
	}

	/**
	 * 供 TC-AGP-03 验证深度上限与祖先链环检测的递归节点。
	 */
	public static class DeepNode {
		/** 节点名称 */
		private String name;
		/** 下一节点引用 */
		private DeepNode next;

		private DeepNode(String name) {
			this.name = name;
		}
	}

	/**
	 * 供 TC-AGP-03 验证常用 JDK 值类型不被误折叠为 opaque 的样本载体。
	 */
	public static class ValueTypesHolder {
		/** Date 值类型字段 */
		private final Date date = DateUtil.nowDateObj();
		/** UUID 值类型字段 */
		private final UUID uuid = UUID.randomUUID();
		/** TemporalAccessor 值类型字段 */
		private final LocalDateTime ldt = DateUtil.nowDateTime();
		/** AtomicBoolean 值类型字段 */
		private final AtomicBoolean flag = new AtomicBoolean(true);
		/** Optional 值类型字段 */
		private final Optional<String> opt = Optional.of("ok");
		/** JsonIgnore 嵌套字段应被 depth >= 1 跳过 */
		@JsonIgnore
		private final String ignored = "skip";
	}

	/**
	 * 验证第一轮外部代码审核修复：
	 * 1) nanoTime 限频初始化兼容负数原点并保证首次告警必出；
	 * 2) Atomic 数值类、LinkedHashSet 与超 200 条 HashMap 确定性快照一致性；
	 * 3) @ArchitectureGuardExempt 按 rules 精确生效（静态豁免不得误关运行时审计）；
	 * 4) ServerContext 环境变量名 ENV_SERVER_RUN_MODE == SERVER_RUN_MODE；
	 * 5) CBOR 压缩/解压失败走 ArchitectureInvariantError（DEV WARN_ONLY 不打崩请求）；
	 * 6) Nestmate 内部匿名类写外部模块 private 字段受字节码守卫拦截；
	 * 7) Mapper 数组容错（null/重复）、包私有 DbEntity 无参构造与请求期懒创建模块纳入闭环审计。
	 */
	@Test
	public void testAuditRound1FixesSnapshotExemptCborEnvNestedClassAndLazyModule() throws Exception {
		Assertions.assertTrue(ModuleMailboxGuardInstaller.installIfEligible()
				&& ModuleMailboxGuardInstaller.isBytecodeGuardInstrumented(),
				"字节码守卫必须处于激活就绪状态");

		// 1) nanoTime 分桶限频初始值不得为 0L，且在 DEV WARN_ONLY 下独立 read/invariantCode 首次告警必须立即触发并写入时间戳
		Field bucketsField = ModuleFieldAccessGuard.class.getDeclaredField("DEV_READ_LOG_BUCKETS");
		bucketsField.setAccessible(true);
		@SuppressWarnings("unchecked")
		Map<String, ?> readLogBuckets = (Map<String, ?>) bucketsField.get(null);
		String uniqueReadField = "auditReadField_" + System.nanoTime();
		String uniqueReadBucketKey = "TestOwner#" + uniqueReadField;
		try {
			java.lang.reflect.Method logReadMethod = ModuleFieldAccessGuard.class.getDeclaredMethod(
					"logRateLimitedReadViolation", long.class, String.class, String.class, Long.class);
			logReadMethod.setAccessible(true);
			long beforeReadNanos = System.nanoTime();
			logReadMethod.invoke(null, GUARD_TEST_PLAYER_ID, "TestOwner", uniqueReadField, null);
			Object createdReadBucket = readLogBuckets.get(uniqueReadBucketKey);
			Assertions.assertNotNull(createdReadBucket, "DEV 首次读越界告警必须立即登记 DEV_READ_LOG_BUCKETS 分桶");
			Field readLastNanosField = createdReadBucket.getClass().getDeclaredField("lastLogNanos");
			readLastNanosField.setAccessible(true);
			AtomicLong readLastNanos = (AtomicLong) readLastNanosField.get(createdReadBucket);
			Assertions.assertTrue(readLastNanos.get() >= beforeReadNanos,
					"DEV 首次读越界告警必须立即更新时间戳而非被 0L 初始化吞掉");
			for (Object bucket : readLogBuckets.values()) {
				Field lastNanosField = bucket.getClass().getDeclaredField("lastLogNanos");
				lastNanosField.setAccessible(true);
				AtomicLong bucketLastNanos = (AtomicLong) lastNanosField.get(bucket);
				Assertions.assertNotEquals(0L, bucketLastNanos.get(), "DEV 分桶限频时间戳不得硬编码初始化为 0L");
			}
		} finally {
			readLogBuckets.remove(uniqueReadBucketKey);
		}
		{
			Field mapField = RequestInvariantAuditor.class.getDeclaredField("DEV_LOG_BUCKETS");
			mapField.setAccessible(true);
			@SuppressWarnings("unchecked")
			Map<String, ?> bucketsByCode = (Map<String, ?>) mapField.get(null);
			java.lang.reflect.Method handleViolationMethod = RequestInvariantAuditor.class.getDeclaredMethod(
					"handleViolation", RequestInvariantAuditor.RequestAuditSession.class, String.class, String.class);
			handleViolationMethod.setAccessible(true);
			String uniqueCode = "AUDIT_TEST_FIRST_DEV_LOG_" + System.nanoTime();
			String bucketKey = uniqueCode + ":" + cn.game.util.HexUtil.toHexString(PbProtocol.ShopItemListRequest_15000001);
			Player tempPlayer = SandboxExecutionGuard.acquireSandboxPlayer(GUARD_TEST_PLAYER_ID, 0x15);
			try {
				System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.DEV.name());
				ServerContext.getInstance().setRunMode();
				IProtocol<?> dummyDevProto = new ProtobufProtocol(
						PbProtocol.ShopItemListRequest_15000001, PlayerHeartbeatRequest_01000005.getDefaultInstance(), 1);
				RequestInvariantAuditor.RequestAuditSession devLogSession =
						RequestInvariantAuditor.beginRequest(new StaticOnlyExemptHandler(), tempPlayer, dummyDevProto);
				Assertions.assertNotNull(devLogSession);
				long beforeNanos = System.nanoTime();
				handleViolationMethod.invoke(null, devLogSession, uniqueCode, "verify first DEV WARN_ONLY log not swallowed");
				Object bucket = bucketsByCode.get(bucketKey);
				Assertions.assertNotNull(bucket, "DEV 首次告警必须立即登记 DEV_LOG_BUCKETS 分桶");
				Field bucketLastField = bucket.getClass().getDeclaredField("lastLogNanos");
				bucketLastField.setAccessible(true);
				AtomicLong recorded = (AtomicLong) bucketLastField.get(bucket);
				Assertions.assertTrue(recorded.get() >= beforeNanos, "DEV 首次告警必须立即更新时间戳而非被限频吞掉");
				RequestInvariantAuditor.endRequestAndVerify(devLogSession, null);
			} finally {
				bucketsByCode.remove(bucketKey);
				System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
				ServerContext.getInstance().setRunMode();
				SandboxExecutionGuard.releaseSandboxPlayer(tempPlayer);
			}
		}

		// 2) AtomicInteger / AtomicLong / LongAdder / DoubleAdder 值快照，避免引用相等漏检或假阳性
		AtomicInteger ai1 = new AtomicInteger(1);
		AtomicInteger ai2 = new AtomicInteger(2);
		AtomicLong al1 = new AtomicLong(10L);
		AtomicLong al2 = new AtomicLong(20L);
		LongAdder la = new LongAdder();
		la.add(5L);
		DoubleAdder da = new DoubleAdder();
		da.add(3.5d);
		Assertions.assertEquals(1L, PersistenceAuditSnapshotter.toDeterministicSnapshot(ai1, 1, new IdentityHashMap<>()));
		Assertions.assertNotEquals(
				PersistenceAuditSnapshotter.toDeterministicSnapshot(ai1, 1, new IdentityHashMap<>()),
				PersistenceAuditSnapshotter.toDeterministicSnapshot(ai2, 1, new IdentityHashMap<>()));
		Assertions.assertNotEquals(
				PersistenceAuditSnapshotter.toDeterministicSnapshot(al1, 1, new IdentityHashMap<>()),
				PersistenceAuditSnapshotter.toDeterministicSnapshot(al2, 1, new IdentityHashMap<>()));
		Assertions.assertEquals(5L, PersistenceAuditSnapshotter.toDeterministicSnapshot(la, 1, new IdentityHashMap<>()));
		Assertions.assertEquals(3.5d, PersistenceAuditSnapshotter.toDeterministicSnapshot(da, 1, new IdentityHashMap<>()));

		// LinkedHashSet 与 HashSet 顺序差异不得产生假阳性
		Set<Integer> linkedSet = new LinkedHashSet<>();
		linkedSet.add(2);
		linkedSet.add(1);
		Set<Integer> hashSet = new HashSet<>(Set.of(1, 2));
		Assertions.assertEquals(
				PersistenceAuditSnapshotter.toDeterministicSnapshot(linkedSet, 1, new IdentityHashMap<>()),
				PersistenceAuditSnapshotter.toDeterministicSnapshot(hashSet, 1, new IdentityHashMap<>()));

		// HashMap (>200) 与反序插入的 LinkedHashMap (>200) 截断子集必须一致
		Map<String, Integer> bigHashMap = new HashMap<>();
		Map<String, Integer> bigLinkedMap = new LinkedHashMap<>();
		for (int i = 0; i < PersistenceAuditSnapshotter.MAX_ELEMENTS + 25; i++) {
			String k = String.format("k_%03d", i);
			bigHashMap.put(k, i);
		}
		for (int i = PersistenceAuditSnapshotter.MAX_ELEMENTS + 24; i >= 0; i--) {
			String k = String.format("k_%03d", i);
			bigLinkedMap.put(k, i);
		}
		Assertions.assertEquals(
				PersistenceAuditSnapshotter.toDeterministicSnapshot(bigHashMap, 1, new IdentityHashMap<>()),
				PersistenceAuditSnapshotter.toDeterministicSnapshot(bigLinkedMap, 1, new IdentityHashMap<>()));

		// 4) POSIX 环境变量名对齐 DC-05
		Assertions.assertEquals("SERVER_RUN_MODE", ServerContext.ENV_SERVER_RUN_MODE);

		// 3) 静态豁免不得误关运行时审计，精确声明运行时规则才放行
		StaticOnlyExemptModule staticOnlyModule = new StaticOnlyExemptModule();
		Assertions.assertTrue(PersistenceAuditSnapshotter.isMainDomainAuditable(staticOnlyModule),
				"仅声明静态规则豁免的模块仍必须参与主表持久化审计");
		Map<String, Object> staticOnlySnap = PersistenceAuditSnapshotter.extractMainDomainSnapshot(staticOnlyModule);
		Assertions.assertNotNull(staticOnlySnap);
		Assertions.assertTrue(staticOnlySnap.containsKey("trackedField"),
				"仅声明静态规则豁免的字段仍必须被主表快照采集");
		Assertions.assertFalse(PersistenceAuditSnapshotter.isMainDomainAuditable(new RuntimePersistenceExemptModule()),
				"显式声明 RULE_RUNTIME_PERSISTENCE_AUDIT 的模块应跳过主表持久化审计");

		// 7a) Mapper 数组含 null 与重复项不得抛出 NPE / IAE；7b) 包私有无参构造 DbEntity 应可解析 Mapper；
		// 7d) 新增独立表模块的 transient DbEntity 字段必须被主表域动态排除（无需硬编码进 STANDALONE_TABLE_FIELDS）
		DupNullMapperStandaloneModule dupMapperModule = new DupNullMapperStandaloneModule();
		Field mapperField = BasePlayerModule.class.getDeclaredField("defaultDbMapperClass");
		mapperField.setAccessible(true);
		mapperField.set(dupMapperModule, new Class<?>[] { MailMapper.class, MailMapper.class, null });
		Map<Class<?>, Map<String, Object>> standaloneSnap = PersistenceAuditSnapshotter.extractStandaloneByMapper(dupMapperModule);
		Assertions.assertTrue(standaloneSnap.containsKey(MailMapper.class),
				"重复/含 null 的 Mapper 数组与包私有构造 DbEntity 应正常解析出 MailMapper 子快照");
		Assertions.assertTrue(standaloneSnap.get(MailMapper.class).containsKey("nestedEntities"),
				"嵌套泛型 Map<Integer, List<DbEntity>> 必须被递归识别进独立表域");
		Assertions.assertTrue(standaloneSnap.get(MailMapper.class).containsKey("entityArray"),
				"数组 DbEntity[] 必须被递归识别进独立表域");
		Map<String, Object> dupMainSnap = PersistenceAuditSnapshotter.extractMainDomainSnapshot(dupMapperModule);
		Assertions.assertNotNull(dupMainSnap);
		Assertions.assertFalse(dupMainSnap.containsKey("entity"),
				"动态独立表 DbEntity 字段必须从主表 CBOR 域排除，避免新增独立表模块必然误报");
		Assertions.assertFalse(dupMainSnap.containsKey("nestedEntities"),
				"动态嵌套泛型独立表字段必须从主表 CBOR 域排除");
		Assertions.assertFalse(dupMainSnap.containsKey("entityArray"),
				"动态数组独立表字段必须从主表 CBOR 域排除");

		// 8) 奖励描述符递归检测（含嵌套 RewardInfo 子消息）
		Assertions.assertTrue(RewardLedgerNormalizer.hasAnyRewardInfoField(RewardPush_55000501.getDescriptor()),
				"RewardPush_55000501 包含 RewardInfo 字段");

		// 6) Nestmate 匿名内部类与外部非模块类跨串行域写入模块字段均必须抛 ArchitectureInvariantError
		NestedTargetModule nestedModule = new NestedTargetModule();
		Player sandboxPlayer = SandboxExecutionGuard.acquireSandboxPlayer(GUARD_TEST_PLAYER_ID, 0x15);
		try {
			MailboxExecutionScope.runWithExemption(ExemptionReason.INIT_AND_LOAD, () -> {
				nestedModule.attachForTest(sandboxPlayer, GUARD_TEST_PLAYER_ID);
			});
			MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> nestedModule.writeViaAnonymousRunnable(42));
			Assertions.assertEquals(42, MailboxExecutionScope.callWithEntity(GUARD_TEST_PLAYER_ID, nestedModule::readSecret));
			ArchitectureInvariantError nestedErr = Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> MailboxExecutionScope.runWithEntity(OTHER_PLAYER_ID, () -> nestedModule.writeViaAnonymousRunnable(99)),
					"匿名内部类跨玩家直改外部模块 private 字段必须触发 MAILBOX_WRITE_VIOLATION");
			Assertions.assertEquals(ModuleFieldAccessGuard.CODE_MAILBOX_WRITE_VIOLATION, nestedErr.getInvariantCode());

			// 6b) 外部非子类非 Nestmate 类直改包私有模块字段也必须被字节码守卫拦截（P0 #3 C 方案）
			MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> ExternalModuleFieldWriter.writePkgField(nestedModule, 7));
			Assertions.assertEquals(7, MailboxExecutionScope.callWithEntity(GUARD_TEST_PLAYER_ID, () -> nestedModule.pkgField));
			ArchitectureInvariantError extErr = Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> MailboxExecutionScope.runWithEntity(OTHER_PLAYER_ID, () -> ExternalModuleFieldWriter.writePkgField(nestedModule, 8)),
					"外部类跨玩家直改包私有模块字段必须触发 MAILBOX_WRITE_VIOLATION");
			Assertions.assertEquals(ModuleFieldAccessGuard.CODE_MAILBOX_WRITE_VIOLATION, extErr.getInvariantCode());

			// 9) P1 #8.2：callWithInheritedSession 透传异步线程写意图
			IProtocol<?> daoProto = new ProtobufProtocol(
					PbProtocol.ShopItemListRequest_15000001, PlayerHeartbeatRequest_01000005.getDefaultInstance(), 1);
			RequestInvariantAuditor.RequestAuditSession inheritedSession =
					RequestInvariantAuditor.beginRequest(new StaticOnlyExemptHandler(), sandboxPlayer, daoProto);
			Assertions.assertNotNull(inheritedSession);
			RequestInvariantAuditor.markInvokerEntered(true);
			RequestInvariantAuditor.callWithInheritedSession(inheritedSession, () -> {
				RequestInvariantAuditor.recordDaoOperation(MailMapper.class, "insert");
				return Boolean.TRUE;
			});
			Field writeMappersField = RequestInvariantAuditor.RequestAuditSession.class.getDeclaredField("recordedWriteMappers");
			writeMappersField.setAccessible(true);
			@SuppressWarnings("unchecked")
			Set<Class<?>> recordedMappers = (Set<Class<?>>) writeMappersField.get(inheritedSession);
			Assertions.assertTrue(recordedMappers.contains(MailMapper.class), "透传审计会话应成功登记写 Mapper");
			RequestInvariantAuditor.endRequestAndVerify(inheritedSession, null);

			// 10) P2 #1：部分奖励漏填必须触发 CODE_REWARD_OMITTED
			RequestInvariantAuditor.RequestAuditSession partialOmitSession =
					RequestInvariantAuditor.beginRequest(new StaticOnlyExemptHandler(), sandboxPlayer, daoProto);
			Assertions.assertNotNull(partialOmitSession);
			RequestInvariantAuditor.markInvokerEntered(true);
			RewardInfo r1 = RewardInfo.newBuilder().setAsset(AssetInfo.newBuilder().setId(1).setCount(10)).build();
			RewardInfo r2 = RewardInfo.newBuilder().setAsset(AssetInfo.newBuilder().setId(2).setCount(5)).build();
			RequestInvariantAuditor.recordCreditedRewards(GUARD_TEST_PLAYER_ID, List.of(r1, r2), OpType.Test, false);
			ItemUseResponse_0b000004 partialResp = ItemUseResponse_0b000004.newBuilder().addReward(r1).build();
			RequestInvariantAuditor.recordOutboundPacket(GUARD_TEST_PLAYER_ID,
					PbProtocol.ItemUseResponse_0b000004, 1, partialResp.toByteArray(), 0);
			ArchitectureInvariantError partialErr = Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> RequestInvariantAuditor.endRequestAndVerify(partialOmitSession, null),
					"主响应只填部分未通知奖励时必须触发 REWARD_RESPONSE_OMITTED");
			Assertions.assertEquals(RequestInvariantAuditor.CODE_REWARD_OMITTED, partialErr.getInvariantCode());

			// 3b) 仅声明静态豁免的 Handler 不得跳过 RequestInvariantAuditor
			IProtocol<?> dummyProtocol = new ProtobufProtocol(
					PbProtocol.ShopItemListRequest_15000001, PlayerHeartbeatRequest_01000005.getDefaultInstance(), 1);
			RequestInvariantAuditor.RequestAuditSession staticHandlerSession =
					RequestInvariantAuditor.beginRequest(new StaticOnlyExemptHandler(), sandboxPlayer, dummyProtocol);
			Assertions.assertNotNull(staticHandlerSession, "仅豁免静态规则的 Handler 不得绕过运行时请求审计");
			RequestInvariantAuditor.endRequestAndVerify(staticHandlerSession, null);

			Assertions.assertNull(
					RequestInvariantAuditor.beginRequest(new RuntimeRequestExemptHandler(), sandboxPlayer, dummyProtocol),
					"显式声明 RULE_RUNTIME_REQUEST_AUDIT 的 Handler 应跳过运行时请求审计");

			// 5) CBOR 序列化失败在 FAIL_FAST 下必抛 ArchitectureInvariantError，在 DEV WARN_ONLY 下不得打崩请求
			String lazyBadKey = "audit_round1_throwing_cbor_module";
			RequestInvariantAuditor.RequestAuditSession cborFailSession =
					RequestInvariantAuditor.beginRequest(new StaticOnlyExemptHandler(), sandboxPlayer, dummyProtocol);
			Assertions.assertNotNull(cborFailSession);
			RequestInvariantAuditor.markInvokerEntered(true);
			// 7c) 请求期懒创建的可审计模块（beforeMain == null）必须被纳入核验并检出 CBOR 失败
			ThrowingCborAuditModule failMod1 = new ThrowingCborAuditModule();
			failMod1.enableFailOnSerialize();
			sandboxPlayer.getModules().put(lazyBadKey, failMod1);
			try {
				ArchitectureInvariantError cborErr = Assertions.assertThrows(ArchitectureInvariantError.class,
						() -> RequestInvariantAuditor.endRequestAndVerify(cborFailSession, null),
						"CBOR 序列化失败必须转换为 ArchitectureInvariantError(PERSISTENCE_ROUNDTRIP_MISMATCH)");
				Assertions.assertEquals(RequestInvariantAuditor.CODE_PERSISTENCE_ROUNDTRIP_MISMATCH, cborErr.getInvariantCode());

				// 切换 DEV (WARN_ONLY) 复测：不得抛出 RuntimeException 或 ArchitectureInvariantError
				sandboxPlayer.getModules().remove(lazyBadKey);
				System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.DEV.name());
				ServerContext.getInstance().setRunMode();
				RequestInvariantAuditor.RequestAuditSession devSession =
						RequestInvariantAuditor.beginRequest(new StaticOnlyExemptHandler(), sandboxPlayer, dummyProtocol);
				Assertions.assertNotNull(devSession);
				RequestInvariantAuditor.markInvokerEntered(true);
				ThrowingCborAuditModule failMod2 = new ThrowingCborAuditModule();
				failMod2.enableFailOnSerialize();
				sandboxPlayer.getModules().put(lazyBadKey, failMod2);
				Assertions.assertDoesNotThrow(() -> RequestInvariantAuditor.endRequestAndVerify(devSession, null),
						"DEV WARN_ONLY 模式下 CBOR 失败仅记 ERROR 不得打崩请求");
			} finally {
				sandboxPlayer.getModules().remove(lazyBadKey);
				System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
				ServerContext.getInstance().setRunMode();
			}

			// 8) 第四轮回归：防漂移反射校验 + INIT_AND_LOAD 跨玩家写隔离 + MailboxExecutionScope 解绑 +
			//    截断 >200 原地修改摘要 + Map Key 类型碰撞 + DAO search* 只读白名单 + 负数奖励拦截 + 失败请求半截入账拦截 + closed 会话防悬垂写入
			// 8a) BasePlayerModule 7 个非 static 字段与字节码转换器白名单必须 100% 同步
			java.lang.reflect.Field fwFieldsRef = ModuleFieldAccessTransformer.class.getDeclaredField("BASE_MODULE_FRAMEWORK_FIELDS");
			fwFieldsRef.setAccessible(true);
			@SuppressWarnings("unchecked")
			java.util.Set<String> fwFields = (java.util.Set<String>) fwFieldsRef.get(null);
			java.util.Set<String> actualBaseFields = new java.util.HashSet<>();
			for (java.lang.reflect.Field f : BasePlayerModule.class.getDeclaredFields()) {
				if (!java.lang.reflect.Modifier.isStatic(f.getModifiers()) && !f.isSynthetic()) {
					actualBaseFields.add(f.getName());
				}
			}
			Assertions.assertEquals(actualBaseFields, fwFields,
					"BASE_MODULE_FRAMEWORK_FIELDS 必须与 BasePlayerModule 实际声明的非 static 字段 100% 一致");

			// 8b) PersistenceAuditSnapshotter 14 项瞬态白名单 + 6 项独立表白名单反射存在性校验
			for (String entry : PersistenceAuditSnapshotter.LEGACY_TRANSIENT_RUNTIME_FIELDS) {
				String[] parts = entry.split("#", 2);
				Class<?> cls = Class.forName(parts[0]);
				Assertions.assertNotNull(cls.getDeclaredField(parts[1]), "瞬态白名单字段必须真实存在: " + entry);
			}
			for (String entry : PersistenceAuditSnapshotter.STANDALONE_TABLE_FIELDS) {
				String[] parts = entry.split("#", 2);
				Class<?> cls = Class.forName(parts[0]);
				Assertions.assertNotNull(cls.getDeclaredField(parts[1]), "独立表白名单字段必须真实存在: " + entry);
			}

			// 8c) INIT_AND_LOAD 绑定 playerA 时禁止静默放行写 playerB 模块
			NestedTargetModule crossPlayerMod = new NestedTargetModule();
			MailboxExecutionScope.runWithExemption(ExemptionReason.INIT_AND_LOAD,
					() -> crossPlayerMod.attachForTest(sandboxPlayer, OTHER_PLAYER_ID));
			ArchitectureInvariantError initCrossErr = Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID,
							() -> MailboxExecutionScope.runWithExemption(ExemptionReason.INIT_AND_LOAD,
									() -> crossPlayerMod.writeViaAnonymousRunnable(77))),
					"INIT_AND_LOAD 作用域绑定 playerA 时不得放行跨玩家写入 playerB 模块");
			Assertions.assertEquals(ModuleFieldAccessGuard.CODE_MAILBOX_WRITE_VIOLATION, initCrossErr.getInvariantCode());

			// 8d) MailboxExecutionScope.runWithEntity(0) 嵌套时必须解绑外层实体 ID
			MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
				Assertions.assertEquals(GUARD_TEST_PLAYER_ID, MailboxExecutionScope.currentEntityId());
				MailboxExecutionScope.runWithEntity(0L, () -> Assertions.assertNull(
						MailboxExecutionScope.currentEntityId(),
						"runWithEntity(0L) 嵌套调用必须显式解绑外层实体 ID"));
				Assertions.assertEquals(GUARD_TEST_PLAYER_ID, MailboxExecutionScope.currentEntityId());
			});

			// 8e) MAX_ELEMENTS=200 截断后第 201+ 项原地修改必须通过 _digest 检出，且 Integer(1) 与 String("1") 不得碰撞
			java.util.List<Integer> bigList = new java.util.ArrayList<>(205);
			for (int i = 0; i < 205; i++) {
				bigList.add(i);
			}
			Object snapBefore = PersistenceAuditSnapshotter.toDeterministicSnapshot(bigList, 0, new java.util.IdentityHashMap<>());
			bigList.set(204, 9999);
			Object snapAfter = PersistenceAuditSnapshotter.toDeterministicSnapshot(bigList, 0, new java.util.IdentityHashMap<>());
			Assertions.assertNotEquals(snapBefore, snapAfter, "超过 MAX_ELEMENTS=200 截断位之后的修改必须被 _digest 检出");

			java.util.Map<Object, String> collisionMap = new java.util.HashMap<>();
			collisionMap.put(1, "intOne");
			collisionMap.put("1", "strOne");
			collisionMap.put(null, "nullKey");
			collisionMap.put("null", "strNull");
			@SuppressWarnings("unchecked")
			Map<String, Object> collisionSnap = (Map<String, Object>) PersistenceAuditSnapshotter.toDeterministicSnapshot(
					collisionMap, 0, new java.util.IdentityHashMap<>());
			Assertions.assertEquals(4, collisionSnap.size(), "Map Key 类型标签必须隔离 Integer(1)/String(\"1\") 与 null/\"null\"");

			// 8f) DAO 只读 search* 方法不得误判为写库放行
			RequestInvariantAuditor.RequestAuditSession daoSession =
					RequestInvariantAuditor.beginRequest(new StaticOnlyExemptHandler(), sandboxPlayer, dummyProtocol);
			RequestInvariantAuditor.markInvokerEntered(true);
			RequestInvariantAuditor.recordDaoOperation(MailMapper.class, "searchPlayers", new java.util.HashMap<>());
			java.lang.reflect.Field daoWriteMappersField = daoSession.getClass().getDeclaredField("recordedWriteMappers");
			daoWriteMappersField.setAccessible(true);
			@SuppressWarnings("unchecked")
			java.util.Set<Class<?>> daoRecordedMappers = (java.util.Set<Class<?>>) daoWriteMappersField.get(daoSession);
			Assertions.assertFalse(daoRecordedMappers.contains(MailMapper.class),
					"DAO searchPlayers 等只读方法不得被误判为写库放行");
			RequestInvariantAuditor.endRequestAndVerify(daoSession, null);
			// 会话 closed 后再调用异步继承写不得生效
			RequestInvariantAuditor.callWithInheritedSession(daoSession, () -> {
				RequestInvariantAuditor.recordDaoOperation(MailMapper.class, "updateByPrimaryKey", new Object());
				return null;
			});
			Assertions.assertFalse(daoRecordedMappers.contains(MailMapper.class),
					"已关闭 RequestAuditSession 不得接受异步线程晚到写入");

			// 8g) 负数奖励数量必须经 RequestInvariantAuditor.handleViolation 裁决（保留真实 playerId 并兼容 DEV WARN_ONLY）
			RewardInfo negativeReward = RewardInfo.newBuilder()
					.setAsset(AssetInfo.newBuilder().setId(Asset.gold.ID).setCount(-5).build()).build();
			RequestInvariantAuditor.RequestAuditSession negFailSession =
					RequestInvariantAuditor.beginRequest(new StaticOnlyExemptHandler(), sandboxPlayer, dummyProtocol);
			RequestInvariantAuditor.markInvokerEntered(true);
			ArchitectureInvariantError negErr = Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> RequestInvariantAuditor.recordCreditedRewards(GUARD_TEST_PLAYER_ID, List.of(negativeReward), OpType.Test, false),
					"FAIL_FAST 模式下负数奖励数量必须经审计器抛出 ArchitectureInvariantError");
			Assertions.assertEquals(RequestInvariantAuditor.CODE_REWARD_NEGATIVE_COUNT, negErr.getInvariantCode());
			Assertions.assertEquals(GUARD_TEST_PLAYER_ID, negErr.getPlayerId(), "负奖励告警必须携带真实 playerId");
			RequestInvariantAuditor.endRequestAndVerify(negFailSession, negErr);

			// 8g-dev) DEV (WARN_ONLY) 模式下负奖励不得打崩请求
			RunMode prevRunModeForNeg = ServerContext.getInstance().getRunMode();
			String prevEnforcementForNeg = System.getProperty("game.guard.enforcement");
			String prevReqModeForNeg = System.getProperty("game.guard.request.mode");
			try {
				System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.DEV.name());
				ServerContext.getInstance().setRunMode();
				System.clearProperty("game.guard.enforcement");
				System.clearProperty("game.guard.request.mode");
				RequestInvariantAuditor.RequestAuditSession negDevSession =
						RequestInvariantAuditor.beginRequest(new StaticOnlyExemptHandler(), sandboxPlayer, dummyProtocol);
				RequestInvariantAuditor.markInvokerEntered(true);
				Assertions.assertDoesNotThrow(() -> {
					RequestInvariantAuditor.recordCreditedRewards(GUARD_TEST_PLAYER_ID, List.of(negativeReward), OpType.Test, false);
					RequestInvariantAuditor.endRequestAndVerify(negDevSession, null);
				}, "DEV (WARN_ONLY) 模式下负奖励应仅告警而不中断请求");
			} finally {
				System.setProperty(ServerContext.SERVER_RUN_MODE, prevRunModeForNeg.name());
				ServerContext.getInstance().setRunMode();
				if (prevEnforcementForNeg == null) {
					System.clearProperty("game.guard.enforcement");
				} else {
					System.setProperty("game.guard.enforcement", prevEnforcementForNeg);
				}
				if (prevReqModeForNeg == null) {
					System.clearProperty("game.guard.request.mode");
				} else {
					System.setProperty("game.guard.request.mode", prevReqModeForNeg);
				}
			}

			// 8i) BaseHandler#dispatch 必须穿透被 Exception 包装的 ArchitectureInvariantError（DC-10 边界 1）
			cn.game.core.net.socket.handler.BaseHandler wrappingHandler = new cn.game.core.net.socket.handler.BaseHandler() {
				@Override
				protected void inititialize() {
				}

				@Override
				protected int getModule() {
					return 0x7e;
				}
			};
			wrappingHandler.putInvoker(0x7e000001, (client, msg) -> {
				throw new RuntimeException(new ArchitectureInvariantError("WRAPPED_TEST", GUARD_TEST_PLAYER_ID, "wrapped"));
			});
			cn.game.core.net.client.NetClient noopClient = new cn.game.core.net.client.NetClient() {
				@Override
				public boolean needProcess(cn.game.core.net.protocol.IProtocol<?> protocol) {
					return true;
				}

				@Override
				public void afterProcess(cn.game.core.net.protocol.IProtocol<?> protocol) {
				}

				@Override
				public void sendProtocol(Object message) {
				}

				@Override
				public void sendProtocol(Object message, int errorCode) {
				}

				@Override
				public long getPlayerId() {
					return GUARD_TEST_PLAYER_ID;
				}

				@Override
				public void setPlayerId(long id) {
				}

				@Override
				public String getSessionId() {
					return "test-session";
				}

				@Override
				public void setSessionId(String sessionId) {
				}

				@Override
				public void setIp(String ip) {
				}

				@Override
				public String getIp() {
					return "127.0.0.1";
				}

				@Override
				public boolean isActive() {
					return true;
				}

				@Override
				public void close() {
				}
			};
			cn.game.core.net.protocol.IProtocol<Object> wrapProto = new cn.game.core.net.protocol.IProtocol<>() {
				@Override
				public int getMsgID() {
					return 0x7e000001;
				}

				@Override
				public String getMsgName() {
					return "WrapProto";
				}

				@Override
				public Object getData() {
					return new Object();
				}

				@Override
				public byte[] serializeData() {
					return new byte[0];
				}

				@Override
				public void deserializeData(byte[] data) {
				}

				@Override
				public int getErrorCode() {
					return 0;
				}

				@Override
				public int getSeq() {
					return 1;
				}
			};
			ArchitectureInvariantError unwrapped = Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> wrappingHandler.dispatch(noopClient, wrapProto),
					"BaseHandler#dispatch 必须穿透被 RuntimeException 包装的 ArchitectureInvariantError");
			Assertions.assertEquals("WRAPPED_TEST", unwrapped.getInvariantCode());

			// 8j) 嵌套 LinkedHashMap 插入顺序不同时快照必须完全等价（保证 _digest 与 Set 排序稳定）
			Map<String, Object> lhmA = new java.util.LinkedHashMap<>();
			lhmA.put("b", 2);
			lhmA.put("a", 1);
			Map<String, Object> lhmB = new java.util.LinkedHashMap<>();
			lhmB.put("a", 1);
			lhmB.put("b", 2);
			Object snapLhmA = PersistenceAuditSnapshotter.toDeterministicSnapshot(lhmA, 0, new java.util.IdentityHashMap<>());
			Object snapLhmB = PersistenceAuditSnapshotter.toDeterministicSnapshot(lhmB, 0, new java.util.IdentityHashMap<>());
			Assertions.assertEquals(String.valueOf(snapLhmA), String.valueOf(snapLhmB),
					"LinkedHashMap 快照字符串表示必须与插入顺序无关");

			// 8h) 失败请求（errorCode != 0）若前半段已权威入账，必须检出 FAILED_REQUEST_PARTIAL_CREDIT
			RequestInvariantAuditor.RequestAuditSession partialFailSession =
					RequestInvariantAuditor.beginRequest(new StaticOnlyExemptHandler(), sandboxPlayer, dummyProtocol);
			RequestInvariantAuditor.markInvokerEntered(true);
			RewardInfo gold10 = RewardInfo.newBuilder()
					.setAsset(AssetInfo.newBuilder().setId(Asset.gold.ID).setCount(10).build()).build();
			RequestInvariantAuditor.recordCreditedRewards(GUARD_TEST_PLAYER_ID, List.of(gold10), OpType.Test, false);
			RequestInvariantAuditor.recordOutboundPacket(GUARD_TEST_PLAYER_ID,
					PbProtocol.PlayerErrorPush_01000099, 1, new byte[0], cn.game.protocol.manual.ErrorMsgEnum.repeat_request.getId());
			ArchitectureInvariantError partialFailErr = Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> RequestInvariantAuditor.endRequestAndVerify(partialFailSession, null),
					"失败响应但已产生权威入账时必须检出 FAILED_REQUEST_PARTIAL_CREDIT");
			Assertions.assertEquals(RequestInvariantAuditor.CODE_FAILED_REQUEST_PARTIAL_CREDIT, partialFailErr.getInvariantCode());

			// 9) 第六轮回归：notify=false/true 混用防双重抵扣、伪造/双重 RewardPush 超发拦截、Installer 熔断退避、
			//    InlineSandboxProcessor mapper 作用域、Number 宽度归一化与父类同名 private 字段保留、ServerContext 重置及独立表 Mapper 前缀校验
			RewardInfo gold100 = RewardInfo.newBuilder()
					.setAsset(AssetInfo.newBuilder().setId(Asset.gold.ID).setCount(100).build()).build();

			// 9a) 同请求混用 notify=false 与 notify=true 且 Response 漏填前者，必须抛 REWARD_RESPONSE_OMITTED
			RequestInvariantAuditor.RequestAuditSession mixedNotifySession =
					RequestInvariantAuditor.beginRequest(new StaticOnlyExemptHandler(), sandboxPlayer, dummyProtocol);
			RequestInvariantAuditor.markInvokerEntered(true);
			RequestInvariantAuditor.recordCreditedRewards(GUARD_TEST_PLAYER_ID, List.of(gold100), OpType.Test, false);
			RequestInvariantAuditor.recordCreditedRewards(GUARD_TEST_PLAYER_ID, List.of(gold100), OpType.Test, true);
			RequestInvariantAuditor.recordOutboundPacket(GUARD_TEST_PLAYER_ID,
					PbProtocol.RewardPush_55000501, 1,
					RewardPush_55000501.newBuilder().addRewards(gold100).build().toByteArray(), 0);
			RequestInvariantAuditor.recordOutboundPacket(GUARD_TEST_PLAYER_ID,
					PbProtocol.ItemUseResponse_0b000004, 1,
					ItemUseResponse_0b000004.getDefaultInstance().toByteArray(), 0);
			ArchitectureInvariantError mixedOmitErr = Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> RequestInvariantAuditor.endRequestAndVerify(mixedNotifySession, null),
					"混用 notify=false/true 时后者推送不得双重抵扣前者漏填奖励");
			Assertions.assertEquals(RequestInvariantAuditor.CODE_REWARD_OMITTED, mixedOmitErr.getInvariantCode());

			// 9b) 未调 addResources 直接发送 RewardPush_55000501（即使无同步 Response）也必须抛 REWARD_RESPONSE_EXCEEDS_LEDGER
			RequestInvariantAuditor.RequestAuditSession forgedPushSession =
					RequestInvariantAuditor.beginRequest(new StaticOnlyExemptHandler(), sandboxPlayer, dummyProtocol);
			RequestInvariantAuditor.markInvokerEntered(true);
			RequestInvariantAuditor.recordOutboundPacket(GUARD_TEST_PLAYER_ID,
					PbProtocol.RewardPush_55000501, 1,
					RewardPush_55000501.newBuilder().addRewards(gold100).build().toByteArray(), 0);
			ArchitectureInvariantError forgedPushErr = Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> RequestInvariantAuditor.endRequestAndVerify(forgedPushSession, null),
					"未入账直接发伪造 RewardPush 必须抛 REWARD_RESPONSE_EXCEEDS_LEDGER");
			Assertions.assertEquals(RequestInvariantAuditor.CODE_REWARD_EXCEEDS_LEDGER, forgedPushErr.getInvariantCode());

			// 9c) notify=true 发 RewardPush 同时把同一奖励填入 Response（双重通知）必须抛 REWARD_RESPONSE_EXCEEDS_LEDGER
			RequestInvariantAuditor.RequestAuditSession doubleNotifySession =
					RequestInvariantAuditor.beginRequest(new StaticOnlyExemptHandler(), sandboxPlayer, dummyProtocol);
			RequestInvariantAuditor.markInvokerEntered(true);
			RequestInvariantAuditor.recordCreditedRewards(GUARD_TEST_PLAYER_ID, List.of(gold100), OpType.Test, true);
			RequestInvariantAuditor.recordOutboundPacket(GUARD_TEST_PLAYER_ID,
					PbProtocol.RewardPush_55000501, 1,
					RewardPush_55000501.newBuilder().addRewards(gold100).build().toByteArray(), 0);
			RequestInvariantAuditor.recordOutboundPacket(GUARD_TEST_PLAYER_ID,
					PbProtocol.ItemUseResponse_0b000004, 1,
					ItemUseResponse_0b000004.newBuilder().addReward(gold100).build().toByteArray(), 0);
			ArchitectureInvariantError doubleNotifyErr = Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> RequestInvariantAuditor.endRequestAndVerify(doubleNotifySession, null),
					"RewardPush 与 Response 双重通知同一份奖励必须抛 REWARD_RESPONSE_EXCEEDS_LEDGER");
			Assertions.assertEquals(RequestInvariantAuditor.CODE_REWARD_EXCEEDS_LEDGER, doubleNotifyErr.getInvariantCode());

			// 9d) Installer 永久失败熔断与暂态退避绝不重复调用 probe（避免每次请求抢占全局锁风暴）
			Field instFlagField = ModuleMailboxGuardInstaller.class.getDeclaredField("instrumented");
			instFlagField.setAccessible(true);
			boolean prevInstrumented = instFlagField.getBoolean(null);
			try {
				instFlagField.setBoolean(null, false);
				ModuleMailboxGuardInstaller.resetAttachStateForTest();
				AtomicInteger permanentProbeCalls = new AtomicInteger(0);
				for (int i = 0; i < 5; i++) {
					Assertions.assertFalse(ModuleMailboxGuardInstaller.installIfEligibleWithProbe(() -> {
						permanentProbeCalls.incrementAndGet();
						return new ModuleMailboxGuardInstaller.AttachProbeResult(null, true);
					}));
				}
				Assertions.assertEquals(1, permanentProbeCalls.get(), "永久性 attach 失败必须立即熔断不再重试");

				ModuleMailboxGuardInstaller.resetAttachStateForTest();
				AtomicInteger transientProbeCalls = new AtomicInteger(0);
				for (int i = 0; i < 5; i++) {
					Assertions.assertFalse(ModuleMailboxGuardInstaller.installIfEligibleWithProbe(() -> {
						transientProbeCalls.incrementAndGet();
						return new ModuleMailboxGuardInstaller.AttachProbeResult(null, false);
					}));
				}
				Assertions.assertEquals(1, transientProbeCalls.get(), "暂态 attach 失败在退避冷却期内不得重复抢锁重试");
			} finally {
				ModuleMailboxGuardInstaller.resetAttachStateForTest();
				instFlagField.setBoolean(null, prevInstrumented);
			}

			// 9e) InlineSandboxProcessor#process(objectId, supplier, mapper) 的 mapper 回调必须处于实体作用域内
			cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit.InlineSandboxProcessor inlineProcessor =
					new cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit.InlineSandboxProcessor();
			MailboxExecutionScope.supplyUnbound(() -> {
				io.vertx.core.Future<Long> f = inlineProcessor.process(
						GUARD_TEST_PLAYER_ID,
						() -> MailboxExecutionScope.currentEntityId(),
						supplierEntityId -> {
							Assertions.assertEquals(GUARD_TEST_PLAYER_ID, supplierEntityId);
							return io.vertx.core.Future.succeededFuture(MailboxExecutionScope.currentEntityId());
						});
				Assertions.assertTrue(f.succeeded());
				Assertions.assertEquals(GUARD_TEST_PLAYER_ID, f.result(),
						"InlineSandboxProcessor 的 mapper 回调必须保留 MailboxExecutionScope 实体绑定");
				return null;
			});

			// 9f) Number 宽度归一化（Integer vs Long、-0.0 vs 0.0）与父类同名 private 字段保留
			Object intSnap = PersistenceAuditSnapshotter.toDeterministicSnapshot(Integer.valueOf(100), 1, new java.util.IdentityHashMap<>());
			Object longSnap = PersistenceAuditSnapshotter.toDeterministicSnapshot(Long.valueOf(100L), 1, new java.util.IdentityHashMap<>());
			Assertions.assertEquals(intSnap, longSnap, "整型值经快照归一化后 Integer(100) 与 Long(100L) 必须等价");
			Object negZeroSnap = PersistenceAuditSnapshotter.toDeterministicSnapshot(-0.0d, 1, new java.util.IdentityHashMap<>());
			Object posZeroSnap = PersistenceAuditSnapshotter.toDeterministicSnapshot(0.0d, 1, new java.util.IdentityHashMap<>());
			Assertions.assertEquals(negZeroSnap, posZeroSnap, "浮点 -0.0 与 +0.0 归一化后必须等价");

			Round6ShadowChild shadowChild = new Round6ShadowChild();
			@SuppressWarnings("unchecked")
			Map<String, Object> shadowSnap = (Map<String, Object>) PersistenceAuditSnapshotter.toDeterministicSnapshot(
					shadowChild, 1, new java.util.IdentityHashMap<>());
			Assertions.assertEquals(2L, shadowSnap.get("sameName"), "子类字段应保留原字段名");
			Assertions.assertEquals(1L, shadowSnap.get(Round6ShadowParent.class.getName() + "#sameName"),
					"被子类遮蔽的父类 private 字段必须以全限定类名#fieldName 保留防止跨包同名碰撞");

			// 9g) 独立分表关联 Mapper 接口的方法命名必须命中读写前缀白名单
			Class<?>[] standaloneMappers = {
					MailMapper.class,
					cn.game.games.net.data.mapper.FriendMapper.class,
					cn.game.games.net.data.mapper.FriendApplicationMapper.class,
					cn.game.games.net.data.mapper.GuildJoinMapper.class,
					cn.game.games.net.data.mapper.BattleLevelMapper.class
			};
			for (Class<?> mapper : standaloneMappers) {
				for (java.lang.reflect.Method method : mapper.getDeclaredMethods()) {
					if (method.isSynthetic() || method.isDefault()) {
						continue;
					}
					Assertions.assertTrue(RequestInvariantAuditor.isRecognizedDaoMethodName(method.getName()),
							"独立表 Mapper 方法名未命中读写前缀白名单: " + mapper.getSimpleName() + "#" + method.getName());
				}
			}

			// 10) 第七轮回归：supplyUnbound 清除 ACTIVE_EXEMPTION、饱和加法防溢出、AtomicInteger/BigDecimal/DoubleAdder 归一化、
			//     convertMap 键碰撞消歧、convertPojo 超限 _digest/_totalSize、递归运行时句柄识别与 discard 前缀
			MailboxExecutionScope.runWithExemption(ExemptionReason.INIT_AND_LOAD, () -> {
				MailboxExecutionScope.supplyUnbound(() -> {
					Assertions.assertNull(MailboxExecutionScope.currentEntityId(), "supplyUnbound 必须解除实体绑定");
					Assertions.assertNull(MailboxExecutionScope.currentExemption(),
							"supplyUnbound 必须同步清除外层 ACTIVE_EXEMPTION，防止与 INIT_AND_LOAD 组合放行越界写");
					return null;
				});
				Assertions.assertEquals(ExemptionReason.INIT_AND_LOAD, MailboxExecutionScope.currentExemption(),
						"退出 supplyUnbound 后必须恢复外层豁免");
			});

			Assertions.assertEquals(Long.MAX_VALUE,
					RewardLedgerNormalizer.saturatedSum(Long.MAX_VALUE - 5L, 100L),
					"大额奖励累加必须饱和至 Long.MAX_VALUE 而不溢出回绕为负数");

			Object atomicIntSnap = PersistenceAuditSnapshotter.toDeterministicSnapshot(new AtomicInteger(7), 1, new java.util.IdentityHashMap<>());
			Assertions.assertEquals(7L, atomicIntSnap, "AtomicInteger 快照应归一化为 Long 与普通整数对齐");
			DoubleAdder zeroAdder = new DoubleAdder();
			zeroAdder.add(-0.0d);
			Assertions.assertEquals(0.0d,
					PersistenceAuditSnapshotter.toDeterministicSnapshot(zeroAdder, 1, new java.util.IdentityHashMap<>()),
					"DoubleAdder 的 -0.0 应归一化为 +0.0");
			Object bd1 = PersistenceAuditSnapshotter.toDeterministicSnapshot(new java.math.BigDecimal("1.0"), 1, new java.util.IdentityHashMap<>());
			Object bd2 = PersistenceAuditSnapshotter.toDeterministicSnapshot(new java.math.BigDecimal("1.00"), 1, new java.util.IdentityHashMap<>());
			Assertions.assertEquals(bd1, bd2, "BigDecimal 尾随零归一化后必须等价");

			Map<Object, String> collisionKeys = new java.util.LinkedHashMap<>();
			collisionKeys.put(1, "intOne");
			collisionKeys.put(1L, "longOne");
			@SuppressWarnings("unchecked")
			Map<String, Object> disambiguated = (Map<String, Object>) PersistenceAuditSnapshotter.toDeterministicSnapshot(
					collisionKeys, 1, new java.util.IdentityHashMap<>());
			Assertions.assertEquals(2, disambiguated.size(), "格式化后冲突的 Map Key 必须消歧保留而非静默覆盖");

			Assertions.assertTrue(RequestInvariantAuditor.isRecognizedDaoMethodName("discardPlayer"),
					"PlayerDataMapper#discardPlayer 应命中写前缀白名单");
			Assertions.assertNull(PersistenceAuditSnapshotter.extractMainDomainSnapshot(new Round7NestedHandleModule())
					.get("nestedFutures"), "深层嵌套 Future 句柄应被递归识别并排除出主表 CBOR 域");

			// 11) 第八轮回归：Float/Double 归一化一致、碰撞 Map Key 顺序无关消歧、大 List/数组尾部流式摘要、
			//     热更新 captureCurrentBytecode 后守卫仍生效、以及安装期 transform 异常不得假阳性置位 instrumented=true
			Object floatSnap = PersistenceAuditSnapshotter.toDeterministicSnapshot(Float.valueOf(1.5f), 1, new java.util.IdentityHashMap<>());
			Object doubleSnap = PersistenceAuditSnapshotter.toDeterministicSnapshot(Double.valueOf(1.5d), 1, new java.util.IdentityHashMap<>());
			Assertions.assertEquals(doubleSnap, floatSnap, "Float 与 Double 快照应统一归一化为 Double");
			Object negZeroFloatSnap = PersistenceAuditSnapshotter.toDeterministicSnapshot(Float.valueOf(-0.0f), 1, new java.util.IdentityHashMap<>());
			Assertions.assertEquals(0.0d, negZeroFloatSnap, "Float -0.0f 应归一化为 +0.0d");

			// 冲突键不同插入顺序必须产生完全一致的快照映射
			Map<Object, String> collisionOrderA = new java.util.LinkedHashMap<>();
			collisionOrderA.put(1, "alpha");
			collisionOrderA.put(1L, "beta");
			Map<Object, String> collisionOrderB = new java.util.LinkedHashMap<>();
			collisionOrderB.put(1L, "beta");
			collisionOrderB.put(1, "alpha");
			Assertions.assertEquals(
					PersistenceAuditSnapshotter.toDeterministicSnapshot(collisionOrderA, 1, new java.util.IdentityHashMap<>()),
					PersistenceAuditSnapshotter.toDeterministicSnapshot(collisionOrderB, 1, new java.util.IdentityHashMap<>()),
					"冲突 Map Key 在不同底层迭代序下必须输出一致的消歧快照");

			// 超过 MAX_ELEMENTS 的有序 List/数组尾部元素变更必须被流式 FNV-1a 摘要检出
			List<Integer> bigListA = new ArrayList<>();
			List<Integer> bigListB = new ArrayList<>();
			for (int i = 0; i < PersistenceAuditSnapshotter.MAX_ELEMENTS + 50; i++) {
				bigListA.add(i);
				bigListB.add(i);
			}
			bigListB.set(PersistenceAuditSnapshotter.MAX_ELEMENTS + 49, 999999);
			Assertions.assertNotEquals(
					PersistenceAuditSnapshotter.toDeterministicSnapshot(bigListA, 1, new java.util.IdentityHashMap<>()),
					PersistenceAuditSnapshotter.toDeterministicSnapshot(bigListB, 1, new java.util.IdentityHashMap<>()),
					"超过 MAX_ELEMENTS 的 List 尾部变更必须通过流式 _digest 检出");

			Integer[] bigArrA = bigListA.toArray(new Integer[0]);
			Integer[] bigArrB = bigListB.toArray(new Integer[0]);
			Assertions.assertNotEquals(
					PersistenceAuditSnapshotter.toDeterministicSnapshot(bigArrA, 1, new java.util.IdentityHashMap<>()),
					PersistenceAuditSnapshotter.toDeterministicSnapshot(bigArrB, 1, new java.util.IdentityHashMap<>()),
					"超过 MAX_ELEMENTS 的数组尾部变更必须通过流式 _digest 检出");

			// 热更新抓取原始字节码后，GuardProbeModule 的跨线程 PUTFIELD 串行域守卫不得被剥离
			if (ModuleMailboxGuardInstaller.isBytecodeGuardInstrumented()) {
				Field predicateField = cn.game.core.hotupdate.HotUpdateInstrumentationBridge.class
						.getDeclaredField("postCaptureRetransformPredicate");
				predicateField.setAccessible(true);
				@SuppressWarnings("unchecked")
				java.util.function.Predicate<Class<?>> postCapturePredicate =
						(java.util.function.Predicate<Class<?>>) predicateField.get(null);
				Assertions.assertNotNull(postCapturePredicate, "字节码守卫激活后必须注册热更新原始字节码抓取恢复回调");
				Assertions.assertTrue(postCapturePredicate.test(GuardProbeModule.class),
						"GuardProbeModule 必须命中热更新抓包后的守卫重织判定");
				Assertions.assertFalse(postCapturePredicate.test(ModuleFieldAccessGuard.class),
						"生产守卫类本身不应触发热更新抓包后的守卫重织");
				Assertions.assertFalse(postCapturePredicate.test(BasePlayerModule.class),
						"BasePlayerModule 基类不应触发热更新抓包后的守卫重织");

				cn.game.core.hotupdate.HotUpdateInstrumentationBridge.ProbeResult hotProbe =
						cn.game.core.hotupdate.HotUpdateInstrumentationBridge.probeAgent();
				if (hotProbe.isPresent()) {
					byte[] rawProbeBytes = cn.game.core.hotupdate.HotUpdateInstrumentationBridge.getInstance()
							.captureCurrentBytecode(GuardProbeModule.class, GuardProbeModule.class.getClassLoader());
					Assertions.assertTrue(rawProbeBytes.length > 0, "captureCurrentBytecode 必须捕获到有效原始字节码");
					GuardProbeModule probeAfterCapture = new GuardProbeModule();
					probeAfterCapture.initDefault(sandboxPlayer);
					Assertions.assertThrows(ArchitectureInvariantError.class,
							() -> MailboxExecutionScope.supplyUnbound(() -> {
								probeAfterCapture.writeInt(777);
								return null;
							}),
							"热更新 captureCurrentBytecode 完成后必须立即恢复 GuardProbeModule 的串行域守卫");
				} else if (cn.game.core.guard.DynamicGuardAgentBridge.getInstrumentation() != null) {
					// 自挂载场景：完整模拟按类粒度全局 CAPTURING_RAW_BYTECODE_COUNTS 置位重转换 -> 其他类不受影响 -> 恢复标志并触发重织
					java.lang.instrument.Instrumentation dynInst = cn.game.core.guard.DynamicGuardAgentBridge.getInstrumentation();
					Field flagField = cn.game.core.hotupdate.HotUpdateInstrumentationBridge.class
							.getDeclaredField("CAPTURING_RAW_BYTECODE_COUNTS");
					flagField.setAccessible(true);
					@SuppressWarnings("unchecked")
					java.util.concurrent.ConcurrentHashMap<Class<?>, AtomicInteger> capturingCounts =
							(java.util.concurrent.ConcurrentHashMap<Class<?>, AtomicInteger>) flagField.get(null);
					AtomicInteger counter = new AtomicInteger(1);
					capturingCounts.put(GuardProbeModule.class, counter);
					try {
						Assertions.assertTrue(cn.game.core.hotupdate.HotUpdateInstrumentationBridge.isCapturingRawBytecode(GuardProbeModule.class),
								"目标类在抓取窗口内必须判定为 bypass");
						Assertions.assertFalse(cn.game.core.hotupdate.HotUpdateInstrumentationBridge.isCapturingRawBytecode(null),
								"首次类加载（classBeingRedefined=null）不得受抓包标记影响");
						Assertions.assertFalse(cn.game.core.hotupdate.HotUpdateInstrumentationBridge.isCapturingRawBytecode(ShopHandler.class),
								"其他无关类不得受目标类抓包标记影响");
						dynInst.retransformClasses(GuardProbeModule.class);
					} finally {
						capturingCounts.remove(GuardProbeModule.class, counter);
						if (postCapturePredicate.test(GuardProbeModule.class)) {
							dynInst.retransformClasses(GuardProbeModule.class);
						}
					}
					GuardProbeModule probeAfterCapture = new GuardProbeModule();
					probeAfterCapture.initDefault(sandboxPlayer);
					Assertions.assertThrows(ArchitectureInvariantError.class,
							() -> MailboxExecutionScope.supplyUnbound(() -> {
								probeAfterCapture.writeInt(777);
								return null;
							}),
							"模拟热更新抓取原始字节码并执行恢复回调后，GuardProbeModule 串行域守卫必须继续生效");
				} else {
					Assertions.fail("isBytecodeGuardInstrumented() 为 true 时必须能通过 HotUpdateInstrumentationBridge 或 DynamicGuardAgentBridge 验证抓包恢复闭环");
				}
			}

			// 安装期若转换器抛异常且真实织入数为 0，即使 retransformClasses 未抛异常也不得假阳性置位 instrumented=true
			Field instFlagForFailureTest = ModuleMailboxGuardInstaller.class.getDeclaredField("instrumented");
			instFlagForFailureTest.setAccessible(true);
			Field regTransField = ModuleMailboxGuardInstaller.class.getDeclaredField("registeredTransformer");
			regTransField.setAccessible(true);
			boolean savedInstFlag = instFlagForFailureTest.getBoolean(null);
			ModuleFieldAccessTransformer savedTransformer = (ModuleFieldAccessTransformer) regTransField.get(null);
			try {
				instFlagForFailureTest.setBoolean(null, false);
				regTransField.set(null, null);
				ModuleMailboxGuardInstaller.resetAttachStateForTest();
				AtomicInteger removedCount = new AtomicInteger(0);
				java.util.concurrent.atomic.AtomicReference<java.lang.instrument.ClassFileTransformer> capturedTrans =
						new java.util.concurrent.atomic.AtomicReference<>();
				java.lang.instrument.Instrumentation fakeInst = (java.lang.instrument.Instrumentation) java.lang.reflect.Proxy.newProxyInstance(
						java.lang.instrument.Instrumentation.class.getClassLoader(),
						new Class<?>[] { java.lang.instrument.Instrumentation.class },
						(proxy, method, args) -> switch (method.getName()) {
							case "isRetransformClassesSupported", "isModifiableClass" -> true;
							case "addTransformer" -> {
								capturedTrans.set((java.lang.instrument.ClassFileTransformer) args[0]);
								yield null;
							}
							case "removeTransformer" -> {
								removedCount.incrementAndGet();
								yield true;
							}
							case "getAllLoadedClasses" -> new Class<?>[] { GuardProbeModule.class };
							case "retransformClasses" -> {
								// 传入损坏字节码触发 ModuleFieldAccessTransformer 内部 catch 吞异常路径（不向 JVM 抛错）
								capturedTrans.get().transform(
										GuardProbeModule.class.getClassLoader(),
										GuardProbeModule.class.getName().replace('.', '/'),
										GuardProbeModule.class,
										null,
										new byte[] { 0x01, 0x02, 0x03 });
								yield null;
							}
							default -> null;
						});
				boolean installed = ModuleMailboxGuardInstaller.installIfEligibleWithProbe(
						() -> new ModuleMailboxGuardInstaller.AttachProbeResult(fakeInst, false));
				Assertions.assertFalse(installed, "安装期转换器异常且真实织入数为 0 时必须判定安装失败");
				Assertions.assertFalse(ModuleMailboxGuardInstaller.isBytecodeGuardInstrumented(),
						"安装失败后 isBytecodeGuardInstrumented() 必须为 false");
				Assertions.assertEquals(1, removedCount.get(), "安装失败后必须移除已注册转换器");
			} finally {
				instFlagForFailureTest.setBoolean(null, savedInstFlag);
				regTransField.set(null, savedTransformer);
				ModuleMailboxGuardInstaller.resetAttachStateForTest();
				if (savedInstFlag) {
					cn.game.core.hotupdate.HotUpdateInstrumentationBridge.setPostCaptureRetransformPredicate(
							clazz -> ModuleMailboxGuardInstaller.isBytecodeGuardInstrumented()
									&& clazz != null
									&& clazz != BasePlayerModule.class
									&& clazz.getName().startsWith("cn.game.games.")
									&& !ModuleFieldAccessTransformer.isProductionGuardClass(clazz.getName().replace('.', '/')));
				}
			}

			// 12) 第九轮回归：安装异常路径移除残留转换器、热更新重定义刷新 ClassMeta、
			//     未覆写 toString() 的自定义 POJO Map Key 确定性快照、尾部摘要类型 tag 防碰撞、业务体内 PlayerWriteGuard.begin 锁存
			Field instFlagR9 = ModuleMailboxGuardInstaller.class.getDeclaredField("instrumented");
			instFlagR9.setAccessible(true);
			Field regTransR9 = ModuleMailboxGuardInstaller.class.getDeclaredField("registeredTransformer");
			regTransR9.setAccessible(true);
			boolean savedInstR9 = instFlagR9.getBoolean(null);
			ModuleFieldAccessTransformer savedTransR9 = (ModuleFieldAccessTransformer) regTransR9.get(null);
			try {
				instFlagR9.setBoolean(null, false);
				regTransR9.set(null, null);
				ModuleMailboxGuardInstaller.resetAttachStateForTest();
				AtomicInteger removedOnThrow = new AtomicInteger(0);
				java.lang.instrument.Instrumentation throwingInst = (java.lang.instrument.Instrumentation) java.lang.reflect.Proxy.newProxyInstance(
						java.lang.instrument.Instrumentation.class.getClassLoader(),
						new Class<?>[] { java.lang.instrument.Instrumentation.class },
						(proxy, method, args) -> switch (method.getName()) {
							case "isRetransformClassesSupported" -> true;
							case "addTransformer" -> null;
							case "removeTransformer" -> {
								removedOnThrow.incrementAndGet();
								yield true;
							}
							case "getAllLoadedClasses" -> throw new IllegalStateException("simulated getAllLoadedClasses failure");
							default -> null;
						});
				Assertions.assertFalse(ModuleMailboxGuardInstaller.installIfEligibleWithProbe(
						() -> new ModuleMailboxGuardInstaller.AttachProbeResult(throwingInst, false)));
				Assertions.assertEquals(1, removedOnThrow.get(), "安装异常路径必须移除已注册转换器防泄漏");
				Assertions.assertNull(ModuleMailboxGuardInstaller.getRegisteredTransformer(),
						"安装异常路径必须清空 registeredTransformer");
			} finally {
				instFlagR9.setBoolean(null, savedInstR9);
				regTransR9.set(null, savedTransR9);
				ModuleMailboxGuardInstaller.resetAttachStateForTest();
				if (savedInstR9) {
					cn.game.core.hotupdate.HotUpdateInstrumentationBridge.setPostCaptureRetransformPredicate(
							clazz -> ModuleMailboxGuardInstaller.isBytecodeGuardInstrumented()
									&& clazz != null
									&& clazz != BasePlayerModule.class
									&& clazz.getName().startsWith("cn.game.games.")
									&& !ModuleFieldAccessTransformer.isProductionGuardClass(clazz.getName().replace('.', '/')));
				}
			}

			// 模拟 classBeingRedefined != null 热更新新增字段刷新元数据缓存
			String dynamicModName = "cn/game/games/net/game/module/sample/Round9RedefineModule";
			java.lang.classfile.ClassFile r9Cf = java.lang.classfile.ClassFile.of();
			byte[] v1Bytes = r9Cf.build(java.lang.constant.ClassDesc.of(dynamicModName.replace('/', '.')), cb -> {
				cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC);
				cb.withSuperclass(java.lang.constant.ClassDesc.of("cn.game.games.core.BasePlayerModule"));
				cb.withField("oldField", java.lang.constant.ClassDesc.ofDescriptor("I"), java.lang.classfile.ClassFile.ACC_PRIVATE);
			});
			byte[] v2Bytes = r9Cf.build(java.lang.constant.ClassDesc.of(dynamicModName.replace('/', '.')), cb -> {
				cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC);
				cb.withSuperclass(java.lang.constant.ClassDesc.of("cn.game.games.core.BasePlayerModule"));
				cb.withField("oldField", java.lang.constant.ClassDesc.ofDescriptor("I"), java.lang.classfile.ClassFile.ACC_PRIVATE);
				cb.withField("newField", java.lang.constant.ClassDesc.ofDescriptor("I"), java.lang.classfile.ClassFile.ACC_PRIVATE);
			});
			ModuleFieldAccessTransformer r9Transformer = new ModuleFieldAccessTransformer();
			ClassLoader r9Loader = new ClassLoader(RuntimeArchitectureGuardTest.class.getClassLoader()) {
			};
			r9Transformer.transform(r9Loader, dynamicModName, null, null, v1Bytes);
			Assertions.assertNull(r9Transformer.resolveDeclaringClass(r9Loader, dynamicModName, "newField", "I"),
					"v1 元数据缓存中不应存在 newField");
			// Round 26 P1-2: redefineClasses 提交前 transform 不得预覆写元数据缓存（防止回滚毒化）
			r9Transformer.transform(r9Loader, dynamicModName, GuardProbeModule.class, null, v2Bytes);
			Assertions.assertNull(r9Transformer.resolveDeclaringClass(r9Loader, dynamicModName, "newField", "I"),
					"redefineClasses 原子提交前 transform 不得覆写已有 ClassMeta 缓存");
			// 仅在 redefineClasses 原子提交成功回调 refreshMetaAfterCommit 后才刷新元数据缓存
			r9Transformer.refreshMetaAfterCommit(r9Loader, dynamicModName, v2Bytes);
			Assertions.assertEquals(dynamicModName,
					r9Transformer.resolveDeclaringClass(r9Loader, dynamicModName, "newField", "I"),
					"热更新原子提交后刷新 ClassMeta 必须识别新增字段");

			// 未覆写 toString() 的自定义 POJO Map Key 快照必须确定性（不依赖 identityHashCode）
			Map<Round9NoToStringKey, String> pojoKeyMapA = Map.of(new Round9NoToStringKey(10, "k"), "v");
			Map<Round9NoToStringKey, String> pojoKeyMapB = Map.of(new Round9NoToStringKey(10, "k"), "v");
			Assertions.assertEquals(
					PersistenceAuditSnapshotter.toDeterministicSnapshot(pojoKeyMapA, 1, new java.util.IdentityHashMap<>()),
					PersistenceAuditSnapshotter.toDeterministicSnapshot(pojoKeyMapB, 1, new java.util.IdentityHashMap<>()),
					"未覆写 toString() 的 POJO Map Key 经确定性快照转换后不得受 identityHashCode 影响");

			// 超过 MAX_ELEMENTS 的尾部摘要必须按类型 tag 区分 Boolean.TRUE / Integer(1) / Character('\u0001')
			List<Object> tailIntList = new ArrayList<>();
			List<Object> tailBoolList = new ArrayList<>();
			List<Object> tailCharList = new ArrayList<>();
			for (int i = 0; i < PersistenceAuditSnapshotter.MAX_ELEMENTS; i++) {
				tailIntList.add(i);
				tailBoolList.add(i);
				tailCharList.add(i);
			}
			tailIntList.add(1);
			tailBoolList.add(Boolean.TRUE);
			tailCharList.add('\u0001');
			Object snapTailInt = PersistenceAuditSnapshotter.toDeterministicSnapshot(tailIntList, 1, new java.util.IdentityHashMap<>());
			Object snapTailBool = PersistenceAuditSnapshotter.toDeterministicSnapshot(tailBoolList, 1, new java.util.IdentityHashMap<>());
			Object snapTailChar = PersistenceAuditSnapshotter.toDeterministicSnapshot(tailCharList, 1, new java.util.IdentityHashMap<>());
			Assertions.assertNotEquals(snapTailInt, snapTailBool, "尾部摘要必须区分 Integer(1) 与 Boolean.TRUE");
			Assertions.assertNotEquals(snapTailInt, snapTailChar, "尾部摘要必须区分 Integer(1) 与 Character('\\u0001')");

			// 绕过 super.checkExt 后在业务体内手动调 PlayerWriteGuard.begin(player) 也必须锁存 writeGuardEntered
			ShopHandler r9Handler = new ShopHandler();
			IProtocol<?> r9Proto = new ProtobufProtocol(
					PbProtocol.ShopItemListRequest_15000001, PlayerHeartbeatRequest_01000005.getDefaultInstance(), 9);
			RequestInvariantAuditor.RequestAuditSession r9Session = RequestInvariantAuditor.beginRequest(r9Handler, sandboxPlayer, r9Proto);
			Assertions.assertNotNull(r9Session);
			try {
				RequestInvariantAuditor.markInvokerEntered(false);
				Assertions.assertFalse(r9Session.isWriteGuardEntered());
				MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
					try (cn.game.games.net.game.helper.PlayerWriteGuard.Scope ignored =
							cn.game.games.net.game.helper.PlayerWriteGuard.begin(sandboxPlayer)) {
						Assertions.assertTrue(r9Session.isWriteGuardEntered(),
								"业务体内调用 PlayerWriteGuard.begin 必须同步锁存 writeGuardEntered");
					}
				});
			} finally {
				RequestInvariantAuditor.endRequestAndVerify(r9Session, null);
			}

			// 13) 第十轮回归：早启动期无关业务类转换异常不得误卸载守卫、hasAnyRewardInfoField 缓存一致性、
			//     多实体泛型独立表字段全覆盖
			Field instFlagR10 = ModuleMailboxGuardInstaller.class.getDeclaredField("instrumented");
			instFlagR10.setAccessible(true);
			Field regTransR10 = ModuleMailboxGuardInstaller.class.getDeclaredField("registeredTransformer");
			regTransR10.setAccessible(true);
			boolean savedInstR10 = instFlagR10.getBoolean(null);
			ModuleFieldAccessTransformer savedTransR10 = (ModuleFieldAccessTransformer) regTransR10.get(null);
			try {
				instFlagR10.setBoolean(null, false);
				regTransR10.set(null, null);
				ModuleMailboxGuardInstaller.resetAttachStateForTest();
				AtomicInteger removedOnOtherErr = new AtomicInteger(0);
				java.util.concurrent.atomic.AtomicReference<java.lang.instrument.ClassFileTransformer> capturedR10 =
						new java.util.concurrent.atomic.AtomicReference<>();
				java.lang.instrument.Instrumentation fakeInstR10 = (java.lang.instrument.Instrumentation) java.lang.reflect.Proxy.newProxyInstance(
						java.lang.instrument.Instrumentation.class.getClassLoader(),
						new Class<?>[] { java.lang.instrument.Instrumentation.class },
						(proxy, method, args) -> switch (method.getName()) {
							case "isRetransformClassesSupported", "isModifiableClass" -> true;
							case "addTransformer" -> {
								capturedR10.set((java.lang.instrument.ClassFileTransformer) args[0]);
								yield null;
							}
							case "removeTransformer" -> {
								removedOnOtherErr.incrementAndGet();
								yield true;
							}
							case "getAllLoadedClasses" -> new Class<?>[] { ShopHandler.class };
							case "retransformClasses" -> {
								// 模拟早启动期无关外部业务类（非 BasePlayerModule 子类）解析异常且 wovenCount==0
								capturedR10.get().transform(
										ShopHandler.class.getClassLoader(),
										ShopHandler.class.getName().replace('.', '/'),
										ShopHandler.class,
										null,
										new byte[] { 0x01, 0x02, 0x03 });
								yield null;
							}
							default -> null;
						});
				boolean installedR10 = ModuleMailboxGuardInstaller.installIfEligibleWithProbe(
						() -> new ModuleMailboxGuardInstaller.AttachProbeResult(fakeInstR10, false));
				Assertions.assertTrue(installedR10, "早启动期单个无关业务类解析异常不得误卸载整个字节码守卫");
				Assertions.assertEquals(0, removedOnOtherErr.get(), "无关类异常不应移除已注册转换器");
			} finally {
				instFlagR10.setBoolean(null, savedInstR10);
				regTransR10.set(null, savedTransR10);
				ModuleMailboxGuardInstaller.resetAttachStateForTest();
				if (savedInstR10) {
					cn.game.core.hotupdate.HotUpdateInstrumentationBridge.setPostCaptureRetransformPredicate(
							clazz -> ModuleMailboxGuardInstaller.isBytecodeGuardInstrumented()
									&& clazz != null
									&& clazz != BasePlayerModule.class
									&& clazz.getName().startsWith("cn.game.games.")
									&& !ModuleFieldAccessTransformer.isProductionGuardClass(clazz.getName().replace('.', '/')));
				}
			}

			// RewardLedgerNormalizer.hasAnyRewardInfoField 重复查询缓存结果一致且心跳无奖励字段
			com.google.protobuf.Descriptors.Descriptor hbDesc = PlayerHeartbeatRequest_01000005.getDescriptor();
			Assertions.assertFalse(RewardLedgerNormalizer.hasAnyRewardInfoField(hbDesc),
					"心跳协议不得包含 RewardInfo 字段");
			Assertions.assertFalse(RewardLedgerNormalizer.hasAnyRewardInfoField(hbDesc),
					"心跳协议缓存重复查询结果必须仍为 false");
			com.google.protobuf.Descriptors.Descriptor rewardPushDesc = cn.game.protocol.protobuf.RewardMsg.RewardPush_55000501.getDescriptor();
			Assertions.assertTrue(RewardLedgerNormalizer.hasAnyRewardInfoField(rewardPushDesc));
			Assertions.assertTrue(RewardLedgerNormalizer.hasAnyRewardInfoField(rewardPushDesc));

			// 多实体泛型独立表字段（Map<EntityA, EntityB>）必须同时被两个实体对应的 Mapper 接管
			Round10MultiEntityModule multiMod = new Round10MultiEntityModule();
			multiMod.initDefault(sandboxPlayer);
			Map<Class<?>, Map<String, Object>> multiStandalone = PersistenceAuditSnapshotter.extractStandaloneByMapper(multiMod);
			Assertions.assertTrue(multiStandalone.containsKey(MailMapper.class),
					"Map<PackagePrivateDbEntity, Round10SecondDbEntity> 必须注册到首个实体 Mapper");
			Assertions.assertTrue(multiStandalone.containsKey(cn.game.games.net.data.mapper.FriendMapper.class),
					"Map<PackagePrivateDbEntity, Round10SecondDbEntity> 必须同时注册到第二个实体 Mapper");
		} finally {
			SandboxExecutionGuard.releaseSandboxPlayer(sandboxPlayer);
		}
	}

	/** 第二种测试独立表实体（映射 FriendMapper，用于多实体泛型测试） */
	public static class Round10SecondDbEntity implements cn.game.games.cache.base.DbEntity {
		public Round10SecondDbEntity() {
		}

		@Override
		public Object primaryKey() {
			return 2L;
		}

		@Override
		public Class<?> getMapperClass() {
			return cn.game.games.net.data.mapper.FriendMapper.class;
		}
	}

	/** 多实体泛型独立表测试模块 */
	public static class Round10MultiEntityModule extends BasePlayerModule {
		private transient Map<PackagePrivateDbEntity, Round10SecondDbEntity> dualEntityMap =
				Map.of(new PackagePrivateDbEntity(), new Round10SecondDbEntity());

		public Round10MultiEntityModule() {
		}

		@Override
		public boolean alwaysStoreDataInStandaloneTable() {
			return true;
		}

		@Override
		protected Class<?>[] defaultDbMapperClass() {
			return new Class<?>[] { MailMapper.class, cn.game.games.net.data.mapper.FriendMapper.class };
		}

		@Override
		public void buildPlayerAllInfo(PlayerAllInfo.Builder builder) {
		}

		@Override
		public EventTypeEnum[] getEventTypes() {
			return null;
		}

		@Override
		public void handleEvent(PlayerEvent event) {
		}
	}

	/** 测试深层嵌套运行时异步句柄排除 */
	public static class Round7NestedHandleModule extends BasePlayerModule {
		private Map<Long, List<java.util.concurrent.Future<String>>> nestedFutures = new java.util.HashMap<>();

		public Round7NestedHandleModule() {
		}

		@Override
		public void buildPlayerAllInfo(PlayerAllInfo.Builder builder) {
		}

		@Override
		public EventTypeEnum[] getEventTypes() {
			return null;
		}

		@Override
		public void handleEvent(PlayerEvent event) {
		}
	}

	/** 未覆写 toString() 的自定义 POJO Map Key，用于验证确定性快照不受 identityHashCode 影响 */
	private static class Round9NoToStringKey {
		private final int id;
		private final String name;

		private Round9NoToStringKey(int id, String name) {
			this.id = id;
			this.name = name;
		}
	}

	/** 测试被子类遮蔽的父类 private 字段 */
	private static class Round6ShadowParent {
		private int sameName = 1;
	}

	/** 测试遮蔽父类同名 private 字段的子类 */
	private static class Round6ShadowChild extends Round6ShadowParent {
		private int sameName = 2;
	}

	/** 仅豁免静态单例规则的模块（仍必须接受运行时主表持久化审计） */
	@ArchitectureGuardExempt(rules = { "ARCH_STATELESS_SINGLETON" }, reason = "仅用于验证静态豁免不绕过运行时审计")
	public static class StaticOnlyExemptModule extends BasePlayerModule {
		@ArchitectureGuardExempt(rules = { "ARCH_STATELESS_SINGLETON" }, reason = "仅用于验证字段级静态豁免不绕过主表快照采集")
		private int trackedField = 1;

		public StaticOnlyExemptModule() {
		}

		@Override
		public void buildPlayerAllInfo(PlayerAllInfo.Builder builder) {
		}

		@Override
		public EventTypeEnum[] getEventTypes() {
			return null;
		}

		@Override
		public void handleEvent(PlayerEvent event) {
		}
	}

	/** 显式豁免运行时持久化审计的模块 */
	@ArchitectureGuardExempt(rules = { ArchitectureGuardExempt.RULE_RUNTIME_PERSISTENCE_AUDIT }, reason = "测试运行时持久化豁免规则精确匹配")
	public static class RuntimePersistenceExemptModule extends BasePlayerModule {
		public RuntimePersistenceExemptModule() {
		}

		@Override
		public void buildPlayerAllInfo(PlayerAllInfo.Builder builder) {
		}

		@Override
		public EventTypeEnum[] getEventTypes() {
			return null;
		}

		@Override
		public void handleEvent(PlayerEvent event) {
		}
	}

	/** 仅豁免静态单例规则的 Handler（不得绕过 RequestInvariantAuditor） */
	@ArchitectureGuardExempt(rules = { "ARCH_STATELESS_SINGLETON" }, reason = "仅用于验证静态豁免不绕过请求级运行时审计")
	public static class StaticOnlyExemptHandler extends GameBaseHandler {
		@Override
		protected void inititialize() {
		}

		@Override
		protected int getModule() {
			return 0x15;
		}
	}

	/** 显式豁免运行时请求审计的 Handler */
	@ArchitectureGuardExempt(rules = { ArchitectureGuardExempt.RULE_RUNTIME_REQUEST_AUDIT }, reason = "测试运行时请求总豁免规则精确匹配")
	public static class RuntimeRequestExemptHandler extends GameBaseHandler {
		@Override
		protected void inititialize() {
		}

		@Override
		protected int getModule() {
			return 0x15;
		}
	}

	/** 用于验证匿名内部类（Nestmate）写入外部模块 private 字段受守卫拦截的测试模块 */
	public static class NestedTargetModule extends BasePlayerModule {
		private int secret;
		int pkgField;

		public NestedTargetModule() {
		}

		void attachForTest(Player owner, long id) {
			this.player = owner;
			this.playerId = id;
			try {
				Field initialField = BasePlayerModule.class.getDeclaredField("initial");
				initialField.setAccessible(true);
				initialField.setBoolean(this, true);
			} catch (Exception e) {
				throw new IllegalStateException("初始化测试模块标记失败", e);
			}
		}

		void writeViaAnonymousRunnable(int value) {
			Runnable r = new Runnable() {
				@Override
				public void run() {
					NestedTargetModule.this.secret = value;
				}
			};
			r.run();
		}

		int readSecret() {
			return this.secret;
		}

		@Override
		public void buildPlayerAllInfo(PlayerAllInfo.Builder builder) {
		}

		@Override
		public EventTypeEnum[] getEventTypes() {
			return null;
		}

		@Override
		public void handleEvent(PlayerEvent event) {
		}
	}

	/** 提供合法无参构造（避免破坏 Player.<clinit> 全量模块扫描），仅在显式开关打开时触发 CBOR 序列化异常 */
	public static class ThrowingCborAuditModule extends BasePlayerModule {
		private int value = 1;
		private boolean failOnSerialize;

		public ThrowingCborAuditModule() {
		}

		void enableFailOnSerialize() {
			this.failOnSerialize = true;
		}

		@com.fasterxml.jackson.annotation.JsonProperty("boom")
		public String getBoom() {
			if (this.failOnSerialize) {
				throw new IllegalStateException("simulated CBOR serialization failure");
			}
			return "ok";
		}

		@com.fasterxml.jackson.annotation.JsonProperty("boom")
		public void setBoom(String ignored) {
		}

		@Override
		public void buildPlayerAllInfo(PlayerAllInfo.Builder builder) {
		}

		@Override
		public EventTypeEnum[] getEventTypes() {
			return null;
		}

		@Override
		public void handleEvent(PlayerEvent event) {
		}
	}

	/** 具备包私有无参构造器的测试独立表实体 */
	public static class PackagePrivateDbEntity implements cn.game.games.cache.base.DbEntity {
		PackagePrivateDbEntity() {
		}

		@Override
		public Object primaryKey() {
			return 1L;
		}

		@Override
		public Class<?> getMapperClass() {
			return MailMapper.class;
		}
	}

	/** 返回含重复与 null 元素 Mapper 数组的独立表测试模块 */
	public static class DupNullMapperStandaloneModule extends BasePlayerModule {
		private transient PackagePrivateDbEntity entity = new PackagePrivateDbEntity();
		private transient Map<Integer, List<PackagePrivateDbEntity>> nestedEntities = Map.of(1, List.of(new PackagePrivateDbEntity()));
		private transient PackagePrivateDbEntity[] entityArray = new PackagePrivateDbEntity[] { new PackagePrivateDbEntity() };

		public DupNullMapperStandaloneModule() {
		}

		@Override
		public boolean alwaysStoreDataInStandaloneTable() {
			return true;
		}

		@Override
		protected Class<?>[] defaultDbMapperClass() {
			return new Class<?>[] { MailMapper.class, MailMapper.class, null };
		}

		@Override
		public void buildPlayerAllInfo(PlayerAllInfo.Builder builder) {
		}

		@Override
		public EventTypeEnum[] getEventTypes() {
			return null;
		}

		@Override
		public void handleEvent(PlayerEvent event) {
		}
	}

	@Test
	void testRound11And12RuntimeRegressions() throws Exception {
		// 1) PlayerWriteGuard.begin(null) 明确抛出 NullPointerException（而非延迟到 getPlayerId）
		NullPointerException npe = Assertions.assertThrows(NullPointerException.class,
				() -> cn.game.games.net.game.helper.PlayerWriteGuard.begin(null));
		Assertions.assertEquals("player must not be null", npe.getMessage());

		// 2) formatTypedMapKey: 0x1.0p63 (9223372036854775808.0d) 不得与 Long.MAX_VALUE 碰撞
		java.lang.reflect.Method formatKey = PersistenceAuditSnapshotter.class.getDeclaredMethod(
				"formatTypedMapKey", Object.class, int.class, java.util.IdentityHashMap.class);
		formatKey.setAccessible(true);
		String longMaxKey = (String) formatKey.invoke(null, Long.MAX_VALUE, 1, new java.util.IdentityHashMap<>());
		String pow63Key = (String) formatKey.invoke(null, 0x1.0p63, 1, new java.util.IdentityHashMap<>());
		Assertions.assertNotEquals(longMaxKey, pow63Key, "0x1.0p63 不得饱和为 Long.MAX_VALUE 与之发生键碰撞");

		// 3) SnapshotFailure 字符串化包含递增唯一 seq，两次相同异常文本绝不相等
		Class<?> failureCls = Class.forName(PersistenceAuditSnapshotter.class.getName() + "$SnapshotFailure");
		java.lang.reflect.Constructor<?> failureCtor = failureCls.getDeclaredConstructor(String.class);
		failureCtor.setAccessible(true);
		Object f1 = failureCtor.newInstance("IllegalAccessException: boom");
		Object f2 = failureCtor.newInstance("IllegalAccessException: boom");
		Assertions.assertNotEquals(f1, f2);
		Assertions.assertNotEquals(String.valueOf(f1), String.valueOf(f2),
				"SnapshotFailure.toString() 必须携带唯一序号防止键/摘要碰撞");

		// 4) DynamicMessage 形态的 RewardInfo 必须被 RewardLedgerNormalizer 正确归一化
		RewardInfo rawInfo = RewardInfo.newBuilder()
				.setAsset(AssetInfo.newBuilder().setId(Asset.gold.ID).setCount(77).build())
				.build();
		com.google.protobuf.DynamicMessage dynMsg = com.google.protobuf.DynamicMessage.parseFrom(
				RewardInfo.getDescriptor(), rawInfo.toByteArray());
		Map<String, Long> dynLedger = RewardLedgerNormalizer.extractFromMessage(dynMsg, null);
		Assertions.assertEquals(1, dynLedger.size(), "DynamicMessage 形态 RewardInfo 必须入账");
		Assertions.assertEquals(77L, dynLedger.values().iterator().next());

		// 5) 非零 errorCode 结束时若存在伪造 RewardPush，仍须触发 REWARD_RESPONSE_EXCEEDS_LEDGER
		InProcessAcceptanceKit.ensureHandlerRegistered(0x15, ShopHandler::new);
		GameBaseHandler shopHandler = (GameBaseHandler) DispatcherImpl.getModuleHandlers().get(0x15);
		Player player = SandboxExecutionGuard.acquireSandboxPlayer(GUARD_TEST_PLAYER_ID + 11, 0x0b);
		try {
			IProtocol<?> bizProto = new ProtobufProtocol(PbProtocol.ItemUseRequest_0b000003,
					ItemUseRequest_0b000003.getDefaultInstance(), 11);
			RewardInfo forged = RewardInfo.newBuilder()
					.setAsset(AssetInfo.newBuilder().setId(Asset.gold.ID).setCount(50).build()).build();
			byte[] pushBytes = cn.game.protocol.protobuf.RewardMsg.RewardPush_55000501.newBuilder()
					.addRewards(forged).build().toByteArray();
			RequestInvariantAuditor.RequestAuditSession session =
					RequestInvariantAuditor.beginRequest(shopHandler, player, bizProto);
			RequestInvariantAuditor.markInvokerEntered(true);
			RequestInvariantAuditor.recordOutboundPacket(player.getPlayerId(), PbProtocol.RewardPush_55000501, 0, pushBytes, 0);
			RequestInvariantAuditor.recordOutboundPacket(player.getPlayerId(), PbProtocol.PlayerErrorPush_01000099, 0, new byte[0], 1001);
			ArchitectureInvariantError err = Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> RequestInvariantAuditor.endRequestAndVerify(session, null));
			Assertions.assertEquals(RequestInvariantAuditor.CODE_REWARD_EXCEEDS_LEDGER, err.getInvariantCode(),
					"非零 errorCode 请求中若已发送伪造 RewardPush，仍须触发超发告警");
		} finally {
			SandboxExecutionGuard.releaseSandboxPlayer(player);
		}

		// 6) ModuleFieldAccessTransformer 独立计数 moduleWovenCount / moduleSucceededCount / otherWovenCount（真实转换验证）
		ModuleFieldAccessTransformer tx = new ModuleFieldAccessTransformer();
		tx.beginInstallTracking();
		try {
			String probeInternal = GuardProbeModule.class.getName().replace('.', '/');
			try (java.io.InputStream in = GuardProbeModule.class.getClassLoader().getResourceAsStream(probeInternal + ".class")) {
				Assertions.assertNotNull(in);
				byte[] probeBytes = in.readAllBytes();
				Assertions.assertNotNull(tx.transform(
						GuardProbeModule.class.getClassLoader(), probeInternal, null, null, probeBytes));
			}
			Assertions.assertEquals(1, tx.getInstallModuleWovenCount());
			Assertions.assertEquals(1, tx.getInstallModuleSucceededCount());
			Assertions.assertEquals(0, tx.getInstallOtherWovenCount());
		} finally {
			tx.endInstallTracking();
		}

		// 7) Round 13: MailboxExecutionScope.runWithEntity(0) 同步清除 ACTIVE_EXEMPTION，防止与 INIT_AND_LOAD 组合越界写
		MailboxExecutionScope.runWithExemption(ExemptionReason.INIT_AND_LOAD, () -> {
			MailboxExecutionScope.runWithEntity(0L, () -> {
				Assertions.assertNull(MailboxExecutionScope.currentEntityId(), "runWithEntity(0) 必须解除实体绑定");
				Assertions.assertNull(MailboxExecutionScope.currentExemption(), "runWithEntity(0) 必须同步清除外层框架豁免");
			});
			Assertions.assertEquals(ExemptionReason.INIT_AND_LOAD, MailboxExecutionScope.currentExemption(),
					"退出 runWithEntity(0) 后外层框架豁免必须恢复");
		});

		// 8) Round 13: batchSelect* 不得被误判为独立表写库操作
		InProcessAcceptanceKit.ensureHandlerRegistered(0x15, ShopHandler::new);
		GameBaseHandler shopHandler2 = (GameBaseHandler) DispatcherImpl.getModuleHandlers().get(0x15);
		Player player2 = SandboxExecutionGuard.acquireSandboxPlayer(GUARD_TEST_PLAYER_ID + 12, 0x0b);
		try {
			IProtocol<?> bizProto2 = new ProtobufProtocol(PbProtocol.ItemUseRequest_0b000003,
					ItemUseRequest_0b000003.getDefaultInstance(), 12);
			RequestInvariantAuditor.RequestAuditSession s =
					RequestInvariantAuditor.beginRequest(shopHandler2, player2, bizProto2);
			RequestInvariantAuditor.markInvokerEntered(true);
			java.lang.reflect.Field rwField = RequestInvariantAuditor.RequestAuditSession.class
					.getDeclaredField("recordedWriteMappers");
			rwField.setAccessible(true);
			@SuppressWarnings("unchecked")
			Set<Class<?>> recordedWrites = (Set<Class<?>>) rwField.get(s);
			RequestInvariantAuditor.recordDaoOperation(MailMapper.class, "batchSelectByIds", List.of(1L));
			Assertions.assertFalse(recordedWrites.contains(MailMapper.class),
					"batchSelect* 属只读查询，不得写入 recordedWriteMappers");
			RequestInvariantAuditor.recordDaoOperation(MailMapper.class, "batchUpdateStatus", List.of(1L));
			Assertions.assertTrue(recordedWrites.contains(MailMapper.class),
					"batchUpdate* 必须正确写入 recordedWriteMappers");
			RequestInvariantAuditor.endRequestAndVerify(s, null);

			// 9) Round 13: errorCode != 0 回包夹带伪造 RewardInfo 仍须触发 REWARD_RESPONSE_EXCEEDS_LEDGER
			RequestInvariantAuditor.RequestAuditSession sErr =
					RequestInvariantAuditor.beginRequest(shopHandler2, player2, bizProto2);
			RequestInvariantAuditor.markInvokerEntered(true);
			byte[] badErrResp = ItemUseResponse_0b000004.newBuilder()
					.addReward(RewardInfo.newBuilder()
							.setAsset(AssetInfo.newBuilder().setId(Asset.gold.ID).setCount(99).build()).build())
					.build().toByteArray();
			RequestInvariantAuditor.recordOutboundPacket(player2.getPlayerId(),
					PbProtocol.ItemUseResponse_0b000004, 12, badErrResp, 1002);
			ArchitectureInvariantError errReward = Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> RequestInvariantAuditor.endRequestAndVerify(sErr, null));
			Assertions.assertEquals(RequestInvariantAuditor.CODE_REWARD_EXCEEDS_LEDGER, errReward.getInvariantCode(),
					"非零 errorCode 回包若异常夹带 RewardInfo，仍须触发超发告警");
		} finally {
			SandboxExecutionGuard.releaseSandboxPlayer(player2);
		}

		// 10) Round 14 #8b: 6 个标量 int32 奖励 ID（head/heroSkin/headPortrait/figure/title/chatBox）为负数时须触发 negativeHandler
		List<String> negKeys = new ArrayList<>();
		RewardInfo negScalars = RewardInfo.newBuilder()
				.setHead(-1).setHeroSkin(-2).setHeadPortrait(-3)
				.setFigure(-4).setTitle(-5).setChatBox(-6)
				.build();
		RewardLedgerNormalizer.extractFromMessage(negScalars, (k, v) -> negKeys.add(k + "=" + v));
		Assertions.assertEquals(List.of("HEAD:-1=-1", "HERO_SKIN:-2=-2", "HEAD_PORTRAIT:-3=-3",
				"FIGURE:-4=-4", "TITLE:-5=-5", "CHAT_BOX:-6=-6"), negKeys,
				"全部 6 个标量 int32 奖励 ID 为负数时必须回调 negativeHandler");

		// 11) Round 15: P1-6 runWithEntity(>0) 必须同步清除外层框架豁免，退出后恢复
		MailboxExecutionScope.runWithExemption(ExemptionReason.INIT_AND_LOAD, () -> {
			MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID + 13, () ->
					Assertions.assertNull(MailboxExecutionScope.currentExemption(),
							"runWithEntity(>0) 必须清除外层框架豁免防止污染业务写检查"));
			Assertions.assertEquals(ExemptionReason.INIT_AND_LOAD, MailboxExecutionScope.currentExemption(),
					"退出 runWithEntity(>0) 后外层框架豁免必须恢复");
		});

		// 12) Round 15: P1-9 SandboxExecutionGuard 与审计器共享只读前缀，searchSummaryFuzzy 等查询不被误判为写旁路
		Assertions.assertFalse(SandboxExecutionGuard.shouldBypassDaoMethod("searchSummaryFuzzy", GUARD_TEST_PLAYER_ID + 13),
				"searchSummaryFuzzy 属只读查询，不得被沙盒误判为写操作旁路");
		Assertions.assertFalse(SandboxExecutionGuard.shouldBypassDaoMethod("queryRecentLogs", GUARD_TEST_PLAYER_ID + 13),
				"query* 属只读查询，不得被沙盒误判为写操作旁路");

		// 13) Round 15: P1-1 thrown != null 且已入账时仍须触发 FAILED_REQUEST_PARTIAL_CREDIT
		Player player3 = SandboxExecutionGuard.acquireSandboxPlayer(GUARD_TEST_PLAYER_ID + 14, 0x0b);
		try {
			IProtocol<?> bizProto3 = new ProtobufProtocol(PbProtocol.ItemUseRequest_0b000003,
					ItemUseRequest_0b000003.getDefaultInstance(), 14);
			RequestInvariantAuditor.RequestAuditSession sThrown =
					RequestInvariantAuditor.beginRequest(shopHandler2, player3, bizProto3);
			RequestInvariantAuditor.markInvokerEntered(true);
			RewardInfo credited = RewardInfo.newBuilder()
					.setAsset(AssetInfo.newBuilder().setId(Asset.gold.ID).setCount(10).build()).build();
			RequestInvariantAuditor.recordCreditedRewards(player3.getPlayerId(), List.of(credited), OpType.None, false);
			ArchitectureInvariantError partialErr = Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> RequestInvariantAuditor.endRequestAndVerify(sThrown, new RuntimeException("boom")));
			Assertions.assertEquals(RequestInvariantAuditor.CODE_FAILED_REQUEST_PARTIAL_CREDIT, partialErr.getInvariantCode(),
					"Handler 抛异常但前半段已入账时必须触发 FAILED_REQUEST_PARTIAL_CREDIT");

			// 14) Round 15: P2-7 双方均超过 Long.MAX_VALUE 时仍须靠 BigInteger 精确检测出真实超发
			RequestInvariantAuditor.RequestAuditSession sOverflow =
					RequestInvariantAuditor.beginRequest(shopHandler2, player3, bizProto3);
			RequestInvariantAuditor.markInvokerEntered(true);
			RewardInfo bigHalf = RewardInfo.newBuilder()
					.setAsset(AssetInfo.newBuilder().setId(Asset.gold.ID).setCount(Long.MAX_VALUE - 5L).build()).build();
			RewardInfo smallCred = RewardInfo.newBuilder()
					.setAsset(AssetInfo.newBuilder().setId(Asset.gold.ID).setCount(10L).build()).build();
			RewardInfo bigPush = RewardInfo.newBuilder()
					.setAsset(AssetInfo.newBuilder().setId(Asset.gold.ID).setCount(20L).build()).build();
			RequestInvariantAuditor.recordCreditedRewards(player3.getPlayerId(), List.of(bigHalf, smallCred), OpType.None, false);
			byte[] push1 = cn.game.protocol.protobuf.RewardMsg.RewardPush_55000501.newBuilder().addRewards(bigHalf).build().toByteArray();
			byte[] push2 = cn.game.protocol.protobuf.RewardMsg.RewardPush_55000501.newBuilder().addRewards(bigPush).build().toByteArray();
			RequestInvariantAuditor.recordOutboundPacket(player3.getPlayerId(), PbProtocol.RewardPush_55000501, 0, push1, 0);
			RequestInvariantAuditor.recordOutboundPacket(player3.getPlayerId(), PbProtocol.RewardPush_55000501, 0, push2, 0);
			ArchitectureInvariantError overflowErr = Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> RequestInvariantAuditor.endRequestAndVerify(sOverflow, null));
			Assertions.assertEquals(RequestInvariantAuditor.CODE_REWARD_EXCEEDS_LEDGER, overflowErr.getInvariantCode(),
					"入账与出站同时饱和 Long.MAX_VALUE 时仍须精确检测真实超发");
		} finally {
			SandboxExecutionGuard.releaseSandboxPlayer(player3);
		}

		// 15) Round 15: P1-7 值类型不再折叠为 <opaque:...> & OPT-2 原始数组快速通道确定性快照
		Object durA = PersistenceAuditSnapshotter.toDeterministicSnapshot(
				java.time.Duration.ofSeconds(10), 0, new java.util.IdentityHashMap<>());
		Object durB = PersistenceAuditSnapshotter.toDeterministicSnapshot(
				java.time.Duration.ofSeconds(20), 0, new java.util.IdentityHashMap<>());
		Assertions.assertNotEquals(durA, durB, "Duration 快照不得折叠为同一 <opaque>");
		java.util.BitSet bs = new java.util.BitSet();
		bs.set(3);
		Assertions.assertFalse(String.valueOf(PersistenceAuditSnapshotter.toDeterministicSnapshot(
				bs, 0, new java.util.IdentityHashMap<>())).contains("<opaque:"),
				"BitSet 快照不得折叠为 <opaque>");
		int[] bigIntArr = new int[260];
		bigIntArr[250] = 42;
		int[] bigIntArr2 = bigIntArr.clone();
		bigIntArr2[250] = 99;
		Assertions.assertNotEquals(
				PersistenceAuditSnapshotter.toDeterministicSnapshot(bigIntArr, 0, new java.util.IdentityHashMap<>()),
				PersistenceAuditSnapshotter.toDeterministicSnapshot(bigIntArr2, 0, new java.util.IdentityHashMap<>()),
				"原始数组超过 MAX_ELEMENTS 的尾部变更必须通过确定性摘要检出");

		// 16) Round 16: P1-05 executeSql 写口径统一；P2-12 int[]/byte[] 归一化 Long；P2-13 异构 Set 稳定排序；P2-14 ByteString 叶子处理
		Assertions.assertTrue(RequestInvariantAuditor.isKnownWriteDaoMethod("executeSql"),
				"executeSql 在 DataFixManager 用于 DDL 写入，必须纳入写方法口径");
		@SuppressWarnings("unchecked")
		List<Object> intArrSnap = (List<Object>) PersistenceAuditSnapshotter.toDeterministicSnapshot(
				new int[] { 1, 2 }, 0, new java.util.IdentityHashMap<>());
		Assertions.assertEquals(List.of(1L, 2L), intArrSnap,
				"int[] 快速通道元素必须归一化为 Long 以对齐 CBOR 反序列化后的 ArrayList->Long");
		@SuppressWarnings("unchecked")
		List<Object> byteArrSnap = (List<Object>) PersistenceAuditSnapshotter.toDeterministicSnapshot(
				new byte[] { 3, 4 }, 0, new java.util.IdentityHashMap<>());
		Assertions.assertEquals(List.of(3L, 4L), byteArrSnap,
				"byte[] 快速通道元素必须归一化为 Long");
		java.util.Set<Object> heteroA = new java.util.LinkedHashSet<>(List.of(1L, "1"));
		java.util.Set<Object> heteroB = new java.util.LinkedHashSet<>(List.of("1", 1L));
		Assertions.assertEquals(
				PersistenceAuditSnapshotter.toDeterministicSnapshot(heteroA, 0, new java.util.IdentityHashMap<>()),
				PersistenceAuditSnapshotter.toDeterministicSnapshot(heteroB, 0, new java.util.IdentityHashMap<>()),
				"异构 Set(1L 与 \"1\") 必须按类型前缀稳定排序消除桶序差异");
		Object bsSnap = PersistenceAuditSnapshotter.toDeterministicSnapshot(
				com.google.protobuf.ByteString.copyFromUtf8("abc"), 0, new java.util.IdentityHashMap<>());
		Assertions.assertTrue(String.valueOf(bsSnap).startsWith("ByteString:"),
				"ByteString 必须作为不可变字节叶子节点处理避免惰性 hash 字段误报");

		// 17) Round 18: MailboxExecutionScope 运行期切至 PRODUCTION 若有残留绑定必须干净解绑；
		//     formatTypedSetKey 同值异类区分；mixObjectDigest 尾部 ByteString；SandboxExecutionGuard 未知 DAO 方法 Fail-Safe 旁路
		MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID + 15, () -> {
			RunMode prevMode = ServerContext.getInstance().getRunMode();
			try {
				switchRunMode(RunMode.PRODUCTION);
				MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID + 99, () ->
						Assertions.assertNull(MailboxExecutionScope.currentEntityId(),
								"运行期切回 PRODUCTION 后若外层有残留绑定必须干净解绑而非写入新 entityId"));
			} finally {
				switchRunMode(prevMode);
			}
		});
		java.util.Set<Object> numA = new java.util.LinkedHashSet<>(List.of(1L, java.math.BigDecimal.ONE));
		java.util.Set<Object> numB = new java.util.LinkedHashSet<>(List.of(java.math.BigDecimal.ONE, 1L));
		Assertions.assertEquals(
				PersistenceAuditSnapshotter.toDeterministicSnapshot(numA, 0, new java.util.IdentityHashMap<>()),
				PersistenceAuditSnapshotter.toDeterministicSnapshot(numB, 0, new java.util.IdentityHashMap<>()),
				"异构 Set(Long(1) 与 BigDecimal(1)) 必须按数值子类型名稳定排序");
		List<Object> tailBsA = new ArrayList<>();
		List<Object> tailBsB = new ArrayList<>();
		for (int i = 0; i < 205; i++) {
			tailBsA.add("x" + i);
			tailBsB.add("x" + i);
		}
		tailBsA.add(com.google.protobuf.ByteString.copyFromUtf8("alpha"));
		tailBsB.add(com.google.protobuf.ByteString.copyFromUtf8("beta"));
		Assertions.assertNotEquals(
				PersistenceAuditSnapshotter.toDeterministicSnapshot(tailBsA, 0, new java.util.IdentityHashMap<>()),
				PersistenceAuditSnapshotter.toDeterministicSnapshot(tailBsB, 0, new java.util.IdentityHashMap<>()),
				"超过 MAX_ELEMENTS 尾部的 ByteString 变更必须通过 mixObjectDigest 检出");
		Assertions.assertTrue(SandboxExecutionGuard.shouldBypassDaoMethod("customUnknownOp", GUARD_TEST_PLAYER_ID + 15),
				"未识别 DAO 方法在沙盒内必须维持 Fail-Safe 旁路防误写生产库");
		java.util.concurrent.atomic.AtomicReference<Object> selfCycle = new java.util.concurrent.atomic.AtomicReference<>();
		selfCycle.set(selfCycle);
		Assertions.assertEquals("<circular:AtomicReference>",
				PersistenceAuditSnapshotter.toDeterministicSnapshot(selfCycle, 0, new java.util.IdentityHashMap<>()),
				"AtomicReference 自环必须直接命中 <circular:AtomicReference>");

		// 18) Round 18 & 19: shouldBind 外层残留解绑、runWithExemption(null) 清除外层豁免、Mapper 作用域公会旁路防跨表误拦、
		//     跨实体作用域获取/释放沙盒玩家、unnotifiedDirectLedger BigInteger 溢出防漏填、@JsonIgnore(false)、
		//     callWithInheritedSession 关闭会话隔离、GameClient.needProcess PRESSURE 跳过与 Transformer 幂等防双重插桩
		{
			RunMode prevMode = ServerContext.getInstance().getRunMode();
			try {
				switchRunMode(RunMode.PRODUCTION);
				Assertions.assertFalse(MailboxExecutionScope.shouldBind(), "稳态 PRODUCTION 无残留绑定时 shouldBind 必须返回 false");
			} finally {
				switchRunMode(prevMode);
			}
			MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID + 16, () -> {
				RunMode innerPrev = ServerContext.getInstance().getRunMode();
				try {
					switchRunMode(RunMode.PRODUCTION);
					Assertions.assertTrue(MailboxExecutionScope.shouldBind(),
							"运行期切回 PRODUCTION 且存在残留绑定时 shouldBind 必须返回 true 以驱动外层入口解绑");
				} finally {
					switchRunMode(innerPrev);
				}
			});
			MailboxExecutionScope.runWithExemption(ExemptionReason.INIT_AND_LOAD, () -> {
				Assertions.assertEquals(ExemptionReason.INIT_AND_LOAD, MailboxExecutionScope.currentExemption());
				MailboxExecutionScope.runWithExemption(null, () ->
						Assertions.assertNull(MailboxExecutionScope.currentExemption(),
								"runWithExemption(null) 必须显式清除外层框架豁免而非静默继承"));
			});
		}

		// I-1: 沙盒公会 ID 仅在公会 Mapper 下匹配，非公会 Mapper 不得跨表误旁路；释放沙盒玩家后自动清理
		{
			long r19Pid = GUARD_TEST_PLAYER_ID + 17;
			long r19GuildId = 776655443L;
			cn.game.games.cache.entity.GuildJoin gj = new cn.game.games.cache.entity.GuildJoin();
			gj.setPlayerId(r19Pid);
			gj.setGuildId(r19GuildId);
			Assertions.assertTrue(SandboxExecutionGuard.shouldBypassDaoMethod(
					cn.game.games.net.data.mapper.GuildJoinMapper.class, "insert", gj));
			// 沙盒公会仅通过建会路径 recordSandboxGuild 登记，避免 GuildJoin 反向毒化真实公会 ID
			SandboxExecutionGuard.recordSandboxGuild(r19Pid, r19GuildId);
			Assertions.assertTrue(SandboxExecutionGuard.shouldBypassDaoMethod(
					cn.game.games.net.data.mapper.GuildDataMapper.class, "deleteByPrimaryKey", r19GuildId),
					"公会 Mapper 必须按沙盒公会 ID 旁路");
			Assertions.assertFalse(SandboxExecutionGuard.shouldBypassDaoMethod(
					cn.game.games.net.data.mapper.MailMapper.class, "deleteByPrimaryKey", r19GuildId),
					"非公会 Mapper 数值主键恰好等于沙盒公会 ID 时不得跨表误旁路");
			Player r19Sandbox = SandboxExecutionGuard.acquireSandboxPlayer(r19Pid, 0x15);
			try {
				// I-2: 在其他玩家邮箱作用域内获取/释放沙盒玩家 B 必须正确重绑定而不触发跨实体误报
				MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID + 999, () -> {
					Player reacquired = SandboxExecutionGuard.acquireSandboxPlayer(r19Pid, 0x15);
					Assertions.assertEquals(r19Pid, reacquired.getPlayerId());
					SandboxExecutionGuard.releaseSandboxPlayer(reacquired);
				});
			} finally {
				SandboxExecutionGuard.releaseSandboxPlayer(r19Sandbox);
			}
			Assertions.assertFalse(SandboxExecutionGuard.shouldBypassDaoMethod(
					cn.game.games.net.data.mapper.GuildDataMapper.class, "deleteByPrimaryKey", r19GuildId),
					"释放沙盒玩家后其关联的 SANDBOX_GUILD_IDS 必须被回收清理");
		}

		// I-3: unnotifiedDirectLedger 与 responseRewardLedger 突破 Long.MAX_VALUE 时仍须检出 REWARD_RESPONSE_OMITTED
		{
			Player overflowPlayer = SandboxExecutionGuard.acquireSandboxPlayer(GUARD_TEST_PLAYER_ID + 18, 0x15);
			try {
				IProtocol<?> dummyProto = new ProtobufProtocol(
						PbProtocol.ShopItemListRequest_15000001, PlayerHeartbeatRequest_01000005.getDefaultInstance(), 1);
				RequestInvariantAuditor.RequestAuditSession s =
						RequestInvariantAuditor.beginRequest(new StaticOnlyExemptHandler(), overflowPlayer, dummyProto);
				RequestInvariantAuditor.markInvokerEntered(true);
				RewardInfo big1 = RewardInfo.newBuilder()
						.setAsset(AssetInfo.newBuilder().setId(1).setCount(Long.MAX_VALUE).build()).build();
				RewardInfo big2 = RewardInfo.newBuilder()
						.setAsset(AssetInfo.newBuilder().setId(1).setCount(10L).build()).build();
				RequestInvariantAuditor.recordCreditedRewards(overflowPlayer.getPlayerId(), List.of(big1, big2), OpType.None, false);
				ItemUseResponse_0b000004 resp = ItemUseResponse_0b000004.newBuilder()
						.addReward(big1)
						.build();
				RequestInvariantAuditor.recordOutboundPacket(
						overflowPlayer.getPlayerId(), PbProtocol.ItemUseResponse_0b000004, 1, resp.toByteArray(), 0);
				ArchitectureInvariantError omitErr = Assertions.assertThrows(ArchitectureInvariantError.class,
						() -> RequestInvariantAuditor.endRequestAndVerify(s, null),
						"入账 Long.MAX_VALUE+10 仅回包 Long.MAX_VALUE 必须通过精确 BigInteger 检出 REWARD_RESPONSE_OMITTED");
				Assertions.assertEquals(RequestInvariantAuditor.CODE_REWARD_OMITTED, omitErr.getInvariantCode());
			} finally {
				SandboxExecutionGuard.releaseSandboxPlayer(overflowPlayer);
			}
		}

		// I-5: @JsonIgnore(false) 不应被快照器误忽略
		{
			class JsonIgnoreFalsePojo {
				@com.fasterxml.jackson.annotation.JsonIgnore(false)
				final int kept = 42;
				@com.fasterxml.jackson.annotation.JsonIgnore(true)
				final int skipped = 99;
			}
			Object snap = PersistenceAuditSnapshotter.toDeterministicSnapshot(
					new JsonIgnoreFalsePojo(), 1, new java.util.IdentityHashMap<>());
			@SuppressWarnings("unchecked")
			Map<String, Object> snapMap = (Map<String, Object>) snap;
			Assertions.assertEquals(42L, snapMap.get("kept"), "@JsonIgnore(false) 字段必须保留采集");
			Assertions.assertFalse(snapMap.containsKey("skipped"), "@JsonIgnore(true) 字段必须忽略");
		}

		// Round 18: callWithInheritedSession 遇已关闭会话须隔离并还原线程原有活跃会话；GameClient.needProcess 在 PRESSURE 跳过 ACTIVE_CAPTURE
		{
			Player p18 = SandboxExecutionGuard.acquireSandboxPlayer(GUARD_TEST_PLAYER_ID + 19, 0x15);
			try {
				IProtocol<?> dummyProto = new ProtobufProtocol(
						PbProtocol.ShopItemListRequest_15000001, PlayerHeartbeatRequest_01000005.getDefaultInstance(), 1);
				RequestInvariantAuditor.RequestAuditSession closedSession =
						RequestInvariantAuditor.beginRequest(new StaticOnlyExemptHandler(), p18, dummyProto);
				RequestInvariantAuditor.endRequestAndVerify(closedSession, null);
				RequestInvariantAuditor.RequestAuditSession activeSession =
						RequestInvariantAuditor.beginRequest(new StaticOnlyExemptHandler(), p18, dummyProto);
				try {
					RequestInvariantAuditor.RequestAuditSession seenInside =
							RequestInvariantAuditor.callWithInheritedSession(closedSession, RequestInvariantAuditor::currentSession);
					Assertions.assertNull(seenInside, "inherited 已关闭时 callWithInheritedSession 内不得透传当前线程的无关会话");
					Assertions.assertSame(activeSession, RequestInvariantAuditor.currentSession(),
							"callWithInheritedSession 退出后必须还原线程原有 ACTIVE_SESSION");
				} finally {
					RequestInvariantAuditor.endRequestAndVerify(activeSession, null);
				}
				RunMode prevMode = ServerContext.getInstance().getRunMode();
				cn.game.games.net.game.gm.proto.ProtocolCaptureSession capture =
						new cn.game.games.net.game.gm.proto.ProtocolCaptureSession(p18.getPlayerId(), p18.getGameClient(), false);
				cn.game.games.net.client.GameClient.beginThreadLocalCapture(capture);
				try {
					p18.getGameClient().packetMaxCountPerSecond = 100;
					p18.getGameClient().firstPacketTime = cn.game.util.DateUtil.currentTimeMillis();
					IProtocol<?> hbProto = new ProtobufProtocol(
							PbProtocol.PlayerHeartbeatRequest_01000005, PlayerHeartbeatRequest_01000005.getDefaultInstance(), 1);
					Assertions.assertTrue(p18.getGameClient().needProcess(hbProto),
							"TEST 模式下 ACTIVE_CAPTURE 应放行模拟协议");
					switchRunMode(RunMode.PRESSURE);
					Assertions.assertFalse(p18.getGameClient().needProcess(hbProto),
							"PRESSURE 模式下 GameClient.needProcess 必须跳过 ACTIVE_CAPTURE 走常规限流");
				} finally {
					cn.game.games.net.client.GameClient.endThreadLocalCapture();
					switchRunMode(prevMode);
				}
			} finally {
				SandboxExecutionGuard.releaseSandboxPlayer(p18);
			}
		}

		// R-5: SchedulerService 在非生产态不得吞掉 ArchitectureInvariantError（含包装在 RuntimeException 内）
		{
			java.util.concurrent.ScheduledFuture<?> fut = cn.game.core.task.SchedulerService.getInstance().scheduleTask(
					() -> {
						throw new RuntimeException(new ArchitectureInvariantError("SCHEDULER_INVARIANT_TEST", GUARD_TEST_PLAYER_ID, "test"));
					}, 0, java.util.concurrent.TimeUnit.MILLISECONDS);
			java.util.concurrent.ExecutionException execEx = Assertions.assertThrows(
					java.util.concurrent.ExecutionException.class,
					() -> fut.get(5, java.util.concurrent.TimeUnit.SECONDS),
					"SchedulerService 在 TEST 模式下必须将 ArchitectureInvariantError 暴露给 Future.get()");
			Assertions.assertNotNull(ArchitectureInvariantError.findInChain(execEx),
					"ExecutionException 异常链必须保留原始 ArchitectureInvariantError");
		}

		// Transformer 幂等防双重插桩验证：对已织入字节码再次 transform 不得重复插入 beforeWrite/beforeRead
		{
			ModuleFieldAccessTransformer idempTransformer = new ModuleFieldAccessTransformer();
			String internalName = GuardProbeModule.class.getName().replace('.', '/');
			byte[] rawBytes;
			try (java.io.InputStream in = GuardProbeModule.class.getClassLoader().getResourceAsStream(internalName + ".class")) {
				Assertions.assertNotNull(in);
				rawBytes = in.readAllBytes();
			}
			byte[] wovenOnce = idempTransformer.transform(
					GuardProbeModule.class.getClassLoader(), internalName, null, null, rawBytes);
			Assertions.assertNotNull(wovenOnce, "首次转换 GuardProbeModule 必须产出织入字节码");
			byte[] wovenTwice = idempTransformer.transform(
					GuardProbeModule.class.getClassLoader(), internalName, null, null, wovenOnce);
			Assertions.assertNull(wovenTwice, "对已织入字节码重复调用 transform 必须幂等跳过返回 null");
		}

		// 19) Round 20 & 21 回归验证：
		//     a) PointRewardModule.addReward 重复索引返回 repeat_request（assertNotNull 防假绿）
		//     b) HotUpdateInstrumentationBridge 在 UnmodifiableClassException 前置失败时不触发二次冗余重转换
		//     c) SandboxExecutionGuard 支持 UnionApplicationMapper、UnionApplication 实体、Object[] 与超 64 元素批量解包
		//     d) PersistenceAuditSnapshotter 克隆 Calendar 无副作用并展开 TimeZone/ZoneId/Locale/Currency，不可访问字段输出 FQN 哨兵
		//     e) SimpleCacheManager.join 与 DAO.executeSync 透传 ArchitectureInvariantError；GameClient 嵌套捕获保存/恢复
		//     f) CostProvisioner/ConditionSatisfier 跨实体作用域重绑定；ModuleFieldAccessTransformer 标签边界重置幂等状态机
		{
			Player p20 = SandboxExecutionGuard.acquireSandboxPlayer(GUARD_TEST_PLAYER_ID + 20, 0x15);
			try {
				cn.game.games.net.game.module.player.pointreward.PointRewardModule prm =
						p20.getModule(cn.game.games.net.game.module.player.pointreward.PointRewardModule.class);
				Assertions.assertNotNull(prm, "沙盒玩家必须已加载 PointRewardModule（禁止静默跳过断言）");
				cn.game.games.core.ResultObject<?> dupRes = prm.addReward(
						cn.game.games.net.game.module.player.pointreward.PointRewardType.DAY_CHALLENGE, 0, 100L, true, 0, 0);
				Assertions.assertEquals(cn.game.protocol.manual.ErrorMsgEnum.repeat_request.getId(), dupRes.getErrorCode(),
						"PointRewardModule.addReward 传入重复索引 [0, 0] 必须保留 repeat_request 错误码");

				// UnionApplication 实体识别、UnionApplicationMapper 数值公会 ID 旁路、List/Object[] 与超 64 元素尾部批量解包
				long unionGuildId = 665544332L;
				cn.game.games.cache.entity.UnionApplication ua = new cn.game.games.cache.entity.UnionApplication();
				ua.setPlayerId(p20.getPlayerId());
				ua.setUnionId(unionGuildId);
				Assertions.assertTrue(SandboxExecutionGuard.shouldBypassDaoMethod(
						cn.game.games.net.data.mapper.UnionApplicationMapper.class, "insert", ua),
						"UnionApplication 沙盒实体写库必须被 SandboxExecutionGuard 识别旁路");
				// 沙盒公会仅通过建会路径 recordSandboxGuild 登记，避免 UnionApplication 反向毒化真实公会 ID
				SandboxExecutionGuard.recordSandboxGuild(p20.getPlayerId(), unionGuildId);
				Assertions.assertTrue(SandboxExecutionGuard.shouldBypassDaoMethod(
						cn.game.games.net.data.mapper.UnionApplicationMapper.class, "deleteByPrimaryKey", unionGuildId),
						"UnionApplicationMapper 必须纳入公会维度 Mapper 匹配沙盒公会 ID");
				List<Object> largeBatch = new ArrayList<>();
				for (int i = 0; i < 80; i++) {
					largeBatch.add(1000L + i);
				}
				largeBatch.add(ua);
				Assertions.assertTrue(SandboxExecutionGuard.shouldBypassDaoMethod(
						cn.game.games.net.data.mapper.UnionApplicationMapper.class, "insertBatch", largeBatch),
						"超过 64 条的批量列表尾部沙盒实体不得被截断漏写真实库");
				Assertions.assertTrue(SandboxExecutionGuard.shouldBypassDaoMethod(
						cn.game.games.net.data.mapper.UnionApplicationMapper.class, "insertBatch", (Object) new Object[] { 1001L, ua }),
						"Object[] 批量写参数必须递归识别沙盒实体并旁路");

				// CostProvisioner / ConditionSatisfier 在其他玩家邮箱作用域内操作沙盒玩家 B 必须重绑定不触发跨实体违背
				MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID + 998, () -> {
					cn.game.games.net.game.gm.acceptance.CostProvisioner.provisionCostArray(p20, new int[] { 200001, 10 }, 1);
					cn.game.games.net.game.gm.acceptance.ConditionSatisfier.satisfyAllFunctionsAndBaseLevel(p20, 100, 14, 100);
				});
			} finally {
				SandboxExecutionGuard.releaseSandboxPlayer(p20);
			}

			// HotUpdateInstrumentationBridge: 模拟 UnmodifiableClassException 前置失败时不得执行第二次 retransformClasses
			java.util.concurrent.atomic.AtomicInteger retransformCalls = new java.util.concurrent.atomic.AtomicInteger(0);
			java.lang.instrument.Instrumentation mockInst = (java.lang.instrument.Instrumentation) java.lang.reflect.Proxy.newProxyInstance(
					java.lang.instrument.Instrumentation.class.getClassLoader(),
					new Class<?>[] { java.lang.instrument.Instrumentation.class },
					(proxy, method, args) -> {
						String m = method.getName();
						if ("isRetransformClassesSupported".equals(m)
								|| "isModifiableClass".equals(m)
								|| "removeTransformer".equals(m)) {
							return Boolean.TRUE;
						}
						if ("retransformClasses".equals(m)) {
							retransformCalls.incrementAndGet();
							throw new java.lang.instrument.UnmodifiableClassException("mock unmodifiable");
						}
						return null;
					});
			java.lang.reflect.Method captureHelper = cn.game.core.hotupdate.HotUpdateInstrumentationBridge.class.getDeclaredMethod(
					"captureCurrentBytecodeWithInstrumentation",
					java.lang.instrument.Instrumentation.class, Class.class, ClassLoader.class);
			captureHelper.setAccessible(true);
			java.lang.reflect.InvocationTargetException ite = Assertions.assertThrows(
					java.lang.reflect.InvocationTargetException.class,
					() -> captureHelper.invoke(null, mockInst, GuardProbeModule.class, GuardProbeModule.class.getClassLoader()));
			Assertions.assertInstanceOf(java.lang.instrument.UnmodifiableClassException.class, ite.getCause());
			Assertions.assertEquals(1, retransformCalls.get(),
					"首次 retransformClasses 抛出 UnmodifiableClassException 未进入回调时，finally 不得再次冗余调用 retransformClasses");

			// PersistenceAuditSnapshotter: Calendar 无副作用克隆 + TimeZone / ZoneId / Locale / Currency 值语义展开 + FQN 不可访问哨兵
			java.util.Calendar cal1 = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"));
			cal1.clear();
			cal1.set(java.util.Calendar.YEAR, 2026);
			java.util.Calendar cal2 = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"));
			cal2.setTimeInMillis(1_700_000_005_000L);
			Object cal1Snap = PersistenceAuditSnapshotter.toDeterministicSnapshot(cal1, 1, new java.util.IdentityHashMap<>());
			Assertions.assertFalse(cal1.isSet(java.util.Calendar.MONTH),
					"提取 Calendar 快照不得对未完成计算的活对象隐式触发 complete() 篡改 MONTH 状态");
			Assertions.assertNotEquals(
					cal1Snap,
					PersistenceAuditSnapshotter.toDeterministicSnapshot(cal2, 1, new java.util.IdentityHashMap<>()),
					"Calendar 不同时间戳必须产出不同确定性快照而非折叠为 <opaque:GregorianCalendar>");
			Assertions.assertNotEquals(
					PersistenceAuditSnapshotter.toDeterministicSnapshot(java.util.TimeZone.getTimeZone("UTC"), 1, new java.util.IdentityHashMap<>()),
					PersistenceAuditSnapshotter.toDeterministicSnapshot(java.util.TimeZone.getTimeZone("Asia/Shanghai"), 1, new java.util.IdentityHashMap<>()),
					"TimeZone 变更必须可检出");
			Assertions.assertNotEquals(
					PersistenceAuditSnapshotter.toDeterministicSnapshot(java.time.ZoneId.of("UTC"), 1, new java.util.IdentityHashMap<>()),
					PersistenceAuditSnapshotter.toDeterministicSnapshot(java.time.ZoneId.of("Asia/Shanghai"), 1, new java.util.IdentityHashMap<>()),
					"ZoneId 变更必须可检出");
			Assertions.assertNotEquals(
					PersistenceAuditSnapshotter.toDeterministicSnapshot(java.util.Locale.US, 1, new java.util.IdentityHashMap<>()),
					PersistenceAuditSnapshotter.toDeterministicSnapshot(java.util.Locale.CHINA, 1, new java.util.IdentityHashMap<>()),
					"Locale 变更必须可检出");
			Assertions.assertNotEquals(
					PersistenceAuditSnapshotter.toDeterministicSnapshot(java.util.Currency.getInstance("USD"), 1, new java.util.IdentityHashMap<>()),
					PersistenceAuditSnapshotter.toDeterministicSnapshot(java.util.Currency.getInstance("CNY"), 1, new java.util.IdentityHashMap<>()),
					"Currency 变更必须可检出");
			java.lang.reflect.Method sentinelMethod = PersistenceAuditSnapshotter.class.getDeclaredMethod(
					"formatInaccessibleSentinel", Class.class, String.class);
			sentinelMethod.setAccessible(true);
			Assertions.assertEquals("<inaccessible:java.lang.String#value>",
					sentinelMethod.invoke(null, String.class, "value"),
					"不可访问字段哨兵必须使用全限定类名避免跨包同名类碰撞");

			// SimpleCacheManager 同步加载 & DAO.executeSync 必须原样透传 ArchitectureInvariantError
			Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> cn.game.core.cache.SimpleCacheManager.getInstance().get(
							cn.game.core.cache.CacheDataType.GUILD_SIMPLE_INFO,
							"guard-invariant-key-" + GUARD_TEST_PLAYER_ID,
							k -> {
								throw new ArchitectureInvariantError("CACHE_LOAD_INVARIANT", GUARD_TEST_PLAYER_ID, "test");
							}),
					"SimpleCacheManager 同步加载必须原样透传 ArchitectureInvariantError");
			Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> cn.game.games.util.DAO.executeSync(() -> {
						throw new RuntimeException(new ArchitectureInvariantError("DAO_SYNC_INVARIANT", GUARD_TEST_PLAYER_ID, "test"));
					}),
					"DAO.executeSync(Callable) 必须直接解包重抛 ArchitectureInvariantError");

			// GameClient.pushThreadLocalCapture / popThreadLocalCapture 必须支持嵌套还原外层会话
			cn.game.games.net.game.gm.proto.ProtocolCaptureSession outerCap =
					new cn.game.games.net.game.gm.proto.ProtocolCaptureSession(GUARD_TEST_PLAYER_ID, null, false);
			cn.game.games.net.game.gm.proto.ProtocolCaptureSession innerCap =
					new cn.game.games.net.game.gm.proto.ProtocolCaptureSession(GUARD_TEST_PLAYER_ID + 1, null, false);
			cn.game.games.net.game.gm.proto.ProtocolCaptureSession origCap = cn.game.games.net.client.GameClient.pushThreadLocalCapture(outerCap);
			try {
				cn.game.games.net.game.gm.proto.ProtocolCaptureSession prevInner = cn.game.games.net.client.GameClient.pushThreadLocalCapture(innerCap);
				try {
					Assertions.assertSame(innerCap, cn.game.games.net.client.GameClient.ACTIVE_CAPTURE.get());
				} finally {
					cn.game.games.net.client.GameClient.popThreadLocalCapture(prevInner);
				}
				Assertions.assertSame(outerCap, cn.game.games.net.client.GameClient.ACTIVE_CAPTURE.get(),
						"内层退出后必须完整还原外层 ACTIVE_CAPTURE");
			} finally {
				cn.game.games.net.client.GameClient.popThreadLocalCapture(origCap);
			}
			Assertions.assertNull(cn.game.games.net.client.GameClient.ACTIVE_CAPTURE.get());

			// Round 22: SandboxExecutionGuard 识别 GameActivity 沙盒战区与 UID 旁路、深层容器与环路保护、显式沙盒公会登记/注销
			cn.game.games.cache.entity.GameActivity sandboxAct = new cn.game.games.cache.entity.GameActivity();
			sandboxAct.setId(880000123L);
			sandboxAct.setServerId("group_9999");
			cn.game.games.cache.entity.GameActivity prodAct = new cn.game.games.cache.entity.GameActivity();
			prodAct.setId(880000124L);
			prodAct.setServerId("group_1");
			try {
				Assertions.assertTrue(SandboxExecutionGuard.shouldBypassDaoMethod(
								cn.game.games.net.data.mapper.GameActivityMapper.class, "insertOrUpdate", sandboxAct),
						"沙盒跨服活动 scopeKey=group_9999 必须被 DAO 旁路");
				Assertions.assertTrue(SandboxExecutionGuard.shouldBypassDaoMethod(
								cn.game.games.net.data.mapper.GameActivityMapper.class, "deleteByPrimaryKey", 880000123L),
						"已登记的沙盒活动 UID 按 deleteByPrimaryKey 删除必须被旁路");
				Assertions.assertFalse(SandboxExecutionGuard.shouldBypassDaoMethod(
								cn.game.games.net.data.mapper.GameActivityMapper.class, "insertOrUpdate", prodAct),
						"真实战区 group_1 活动不得被沙盒旁路误拦");
				Assertions.assertFalse(SandboxExecutionGuard.shouldBypassDaoMethod(
								cn.game.games.net.data.mapper.MailMapper.class, "deleteByPrimaryKey", 880000123L),
						"非 ActivityMapper 不得因沙盒活动 UID 发生跨表主键碰撞误拦");
			} finally {
				SandboxExecutionGuard.unregisterSandboxActivityUid(880000123L);
			}
			// 深层嵌套（depth=4）与自引用环路容器不溢出且可检出沙盒实体
			List<Object> deep1 = new ArrayList<>();
			List<Object> deep2 = new ArrayList<>();
			List<Object> deep3 = new ArrayList<>();
			List<Object> deep4 = new ArrayList<>();
			deep4.add(GUARD_TEST_PLAYER_ID);
			deep3.add(deep4);
			deep2.add(deep3);
			deep1.add(deep2);
			Assertions.assertTrue(SandboxExecutionGuard.shouldBypassDaoMethod((Class<?>) null, "insertBatch", deep1),
					"超过 depth=2 的嵌套容器内沙盒实体必须仍可被识别");
			List<Object> cyclicList = new ArrayList<>();
			cyclicList.add(cyclicList);
			Assertions.assertFalse(SandboxExecutionGuard.shouldBypassDaoMethod((Class<?>) null, "insertBatch", cyclicList),
					"自引用环路容器不得导致 StackOverflowError");
			// 显式登记与注销沙盒公会 ID
			SandboxExecutionGuard.recordSandboxGuild(GUARD_TEST_PLAYER_ID, 7700123L);
			try {
				Assertions.assertTrue(SandboxExecutionGuard.isSandboxGuildId(7700123L));
			} finally {
				SandboxExecutionGuard.unregisterSandboxGuild(7700123L);
			}
			Assertions.assertFalse(SandboxExecutionGuard.isSandboxGuildId(7700123L));

			// DAO.executeSync(Callable<T>) 泛型修复与沙盒静音旁路
			String syncVal = cn.game.games.util.DAO.executeSync(() -> "r22-ok");
			Assertions.assertEquals("r22-ok", syncVal, "DAO.executeSync(Callable) 必须正常返回泛型值");
			boolean prevMutedR22 = SandboxExecutionGuard.isSandboxThreadMuted();
			SandboxExecutionGuard.setSandboxThreadMuted(true);
			try {
				String mutedVal = cn.game.games.util.DAO.executeSync(() -> "should-not-run");
				Assertions.assertNull(mutedVal, "沙盒静音上下文下 DAO.executeSync(Callable) 必须旁路返回 null");
			} finally {
				SandboxExecutionGuard.setSandboxThreadMuted(prevMutedR22);
			}

			// PersistenceAuditSnapshotter: convertMap 截断摘要与 tie-breaker 使用带类型标签键防 Long(1)/"1" 与 null/"null" 碰撞；Vert.x JsonObject/JsonArray 展开
			Map<Integer, Object> mapWithLong = new java.util.LinkedHashMap<>();
			Map<Integer, Object> mapWithString = new java.util.LinkedHashMap<>();
			for (int i = 0; i < 205; i++) {
				mapWithLong.put(i, i == 204 ? Long.valueOf(1L) : "v" + i);
				mapWithString.put(i, i == 204 ? "1" : "v" + i);
			}
			Assertions.assertNotEquals(
					PersistenceAuditSnapshotter.toDeterministicSnapshot(mapWithLong, 1, new java.util.IdentityHashMap<>()),
					PersistenceAuditSnapshotter.toDeterministicSnapshot(mapWithString, 1, new java.util.IdentityHashMap<>()),
					"convertMap 截断尾部 Long(1) 与 \"1\" 必须产出不同 _digest");
			io.vertx.core.json.JsonObject jo1 = new io.vertx.core.json.JsonObject().put("k", 1);
			io.vertx.core.json.JsonObject jo2 = new io.vertx.core.json.JsonObject().put("k", 2);
			Assertions.assertNotEquals(
					PersistenceAuditSnapshotter.toDeterministicSnapshot(jo1, 1, new java.util.IdentityHashMap<>()),
					PersistenceAuditSnapshotter.toDeterministicSnapshot(jo2, 1, new java.util.IdentityHashMap<>()),
					"Vert.x JsonObject 内部变更必须可检出，不得折叠为恒定 <opaque:JsonObject>");
			io.vertx.core.json.JsonArray ja1 = new io.vertx.core.json.JsonArray().add("a");
			io.vertx.core.json.JsonArray ja2 = new io.vertx.core.json.JsonArray().add("b");
			Assertions.assertNotEquals(
					PersistenceAuditSnapshotter.toDeterministicSnapshot(ja1, 1, new java.util.IdentityHashMap<>()),
					PersistenceAuditSnapshotter.toDeterministicSnapshot(ja2, 1, new java.util.IdentityHashMap<>()),
					"Vert.x JsonArray 内部变更必须可检出，不得折叠为恒定 <opaque:JsonArray>");

			// HotUpdateInstrumentationBridge: 恢复重转换失败重试 1 次后登记 FAILED_RECOVERY_CLASSES 可观测
			cn.game.core.hotupdate.HotUpdateInstrumentationBridge.clearFailedRecoveryClassesForTest();
			java.util.function.Predicate<Class<?>> prevPred = null;
			try {
				Field predField = cn.game.core.hotupdate.HotUpdateInstrumentationBridge.class
						.getDeclaredField("postCaptureRetransformPredicate");
				predField.setAccessible(true);
				@SuppressWarnings("unchecked")
				java.util.function.Predicate<Class<?>> savedPred = (java.util.function.Predicate<Class<?>>) predField.get(null);
				prevPred = savedPred;
				cn.game.core.hotupdate.HotUpdateInstrumentationBridge.setPostCaptureRetransformPredicate(c -> true);
				AtomicInteger recoveryCalls = new AtomicInteger(0);
				java.util.concurrent.atomic.AtomicReference<java.lang.instrument.ClassFileTransformer> addedTransformer =
						new java.util.concurrent.atomic.AtomicReference<>();
				java.lang.instrument.Instrumentation failRecoveryInst = (java.lang.instrument.Instrumentation) java.lang.reflect.Proxy.newProxyInstance(
						java.lang.instrument.Instrumentation.class.getClassLoader(),
						new Class<?>[] { java.lang.instrument.Instrumentation.class },
						(proxy, method, args) -> {
							String mName = method.getName();
							if ("isRetransformClassesSupported".equals(mName)
									|| "isModifiableClass".equals(mName)
									|| "removeTransformer".equals(mName)) {
								return Boolean.TRUE;
							}
							if ("addTransformer".equals(mName) && args != null && args.length > 0) {
								addedTransformer.set((java.lang.instrument.ClassFileTransformer) args[0]);
								return null;
							}
							if ("retransformClasses".equals(mName)) {
								int callNo = recoveryCalls.incrementAndGet();
								if (callNo == 1) {
									// 首次调用为抓包：触发回调返回非空字节码
									addedTransformer.get().transform(
											GuardProbeModule.class.getClassLoader(),
											GuardProbeModule.class.getName().replace('.', '/'),
											GuardProbeModule.class,
											null,
											new byte[] { 1, 2, 3, 4 });
									return null;
								}
								throw new java.lang.instrument.UnmodifiableClassException("mock-recovery-fail-" + callNo);
							}
							return null;
						});
				byte[] captured = (byte[]) captureHelper.invoke(
						null, failRecoveryInst, GuardProbeModule.class, GuardProbeModule.class.getClassLoader());
				Assertions.assertEquals(4, captured.length);
				Assertions.assertEquals(3, recoveryCalls.get(),
						"抓包后恢复重转换失败必须重试 1 次（总计 1 次抓包 + 2 次恢复尝试）");
				Assertions.assertTrue(
						cn.game.core.hotupdate.HotUpdateInstrumentationBridge.getFailedRecoveryClasses()
								.contains(GuardProbeModule.class.getName()),
						"连续恢复失败的类名必须登记至 getFailedRecoveryClasses() 供健康检查诊断");

				// Round 23 P1-#1: 模拟 ModuleFieldAccessTransformer 吞异常返回 null 时，恢复 retransformClasses 与 redefineClasses 均不得误判成功
				cn.game.core.hotupdate.HotUpdateInstrumentationBridge.clearFailedRecoveryClassesForTest();
				AtomicInteger silentFailCalls = new AtomicInteger(0);
				java.util.concurrent.atomic.AtomicReference<java.lang.instrument.ClassFileTransformer> silentAdded =
						new java.util.concurrent.atomic.AtomicReference<>();
				java.lang.instrument.Instrumentation silentFailInst = (java.lang.instrument.Instrumentation) java.lang.reflect.Proxy.newProxyInstance(
						java.lang.instrument.Instrumentation.class.getClassLoader(),
						new Class<?>[] { java.lang.instrument.Instrumentation.class },
						(proxy, method, args) -> {
							String mName = method.getName();
							if ("isRetransformClassesSupported".equals(mName)
									|| "isRedefineClassesSupported".equals(mName)
									|| "isModifiableClass".equals(mName)
									|| "removeTransformer".equals(mName)) {
								return Boolean.TRUE;
							}
							if ("addTransformer".equals(mName) && args != null && args.length > 0) {
								silentAdded.set((java.lang.instrument.ClassFileTransformer) args[0]);
								return null;
							}
							if ("retransformClasses".equals(mName)) {
								int callNo = silentFailCalls.incrementAndGet();
								if (callNo == 1) {
									silentAdded.get().transform(
											GuardProbeModule.class.getClassLoader(),
											GuardProbeModule.class.getName().replace('.', '/'),
											GuardProbeModule.class,
											null,
											new byte[] { 9, 8, 7, 6 });
									return null;
								}
								// 恢复重转换正常返回（未抛异常），但守卫转换器内部吞异常并上报了失败
								cn.game.core.hotupdate.HotUpdateInstrumentationBridge.reportGuardTransformFailure(
										GuardProbeModule.class.getName().replace('.', '/'));
								return null;
							}
							if ("redefineClasses".equals(mName)) {
								cn.game.core.hotupdate.HotUpdateInstrumentationBridge.reportGuardTransformFailure(
										GuardProbeModule.class.getName().replace('.', '/'));
								return null;
							}
							return null;
						});
				captureHelper.invoke(null, silentFailInst, GuardProbeModule.class, GuardProbeModule.class.getClassLoader());
				Assertions.assertEquals(3, silentFailCalls.get(),
						"守卫转换器吞异常返回 null 时恢复重转换也必须重试 1 次（1 次抓包 + 2 次恢复）");
				Assertions.assertTrue(
						cn.game.core.hotupdate.HotUpdateInstrumentationBridge.getFailedRecoveryClasses()
								.contains(GuardProbeModule.class.getName()),
						"守卫转换器吞异常返回 null 时不得误判恢复成功，必须登记至 getFailedRecoveryClasses()");

				cn.game.core.hotupdate.HotUpdateInstrumentationBridge.clearFailedRecoveryClassesForTest();
				java.lang.reflect.Method redefineHelper = cn.game.core.hotupdate.HotUpdateInstrumentationBridge.class.getDeclaredMethod(
						"redefineClassesWithInstrumentation",
						java.lang.instrument.Instrumentation.class,
						java.lang.instrument.ClassDefinition[].class);
				redefineHelper.setAccessible(true);
				redefineHelper.invoke(null, silentFailInst,
						new java.lang.instrument.ClassDefinition[] {
								new java.lang.instrument.ClassDefinition(GuardProbeModule.class, new byte[] { 1 })
						});
				Assertions.assertTrue(
						cn.game.core.hotupdate.HotUpdateInstrumentationBridge.getFailedRecoveryClasses()
								.contains(GuardProbeModule.class.getName()),
						"redefineClasses 期间守卫转换器吞异常返回 null 时也必须登记至 getFailedRecoveryClasses()");
			} finally {
				cn.game.core.hotupdate.HotUpdateInstrumentationBridge.setPostCaptureRetransformPredicate(prevPred);
				cn.game.core.hotupdate.HotUpdateInstrumentationBridge.clearFailedRecoveryClassesForTest();
			}

			// Round 23: SandboxExecutionGuard 混合 DbEntity 批 fail-fast、多参 SQL 兼容、真实同名"沙盒"公会不误杀与反向清理
			cn.game.games.cache.entity.PlayerData sandboxPd = new cn.game.games.cache.entity.PlayerData();
			sandboxPd.setPlayerId(GUARD_TEST_PLAYER_ID);
			cn.game.games.cache.entity.PlayerData realPd = new cn.game.games.cache.entity.PlayerData();
			realPd.setPlayerId(10001L);
			Assertions.assertThrows(IllegalStateException.class,
					() -> SandboxExecutionGuard.shouldBypassDaoMethod(
							cn.game.games.net.data.mapper.PlayerDataMapper.class,
							"insertBatch",
							java.util.List.of(sandboxPd, realPd)),
					"单次批量写混入沙盒与真实 DbEntity 时必须 fail-fast 抛异常而非静默丢弃真实玩家数据");
			Assertions.assertTrue(
					SandboxExecutionGuard.shouldBypassDaoMethod(
							cn.game.games.net.data.mapper.FriendMapper.class,
							"updateFriendGifted",
							GUARD_TEST_PLAYER_ID, 10001L, Boolean.TRUE),
					"多参单条 SQL 写调用 (sandboxPid, realFriendId, true) 必须正常旁路，不得误判为混合批");
			cn.game.games.cache.entity.GuildData realGuildNamedSandbox = new cn.game.games.cache.entity.GuildData();
			realGuildNamedSandbox.setId(6600123L);
			realGuildNamedSandbox.setName("沙盒帝国");
			Assertions.assertFalse(
					SandboxExecutionGuard.shouldBypassDaoMethod(
							cn.game.games.net.data.mapper.GuildDataMapper.class, "insert", realGuildNamedSandbox),
					"非沙盒玩家作用域下的真实公会即使命名为\"沙盒*\"也不得被误拦截写入");
			Assertions.assertFalse(SandboxExecutionGuard.isSandboxGuildId(6600123L),
					"真实公会不得被误写入 SANDBOX_GUILD_IDS");
			SandboxExecutionGuard.recordSandboxGuild(GUARD_TEST_PLAYER_ID, 6600124L);
			SandboxExecutionGuard.unregisterSandboxGuild(6600124L);
			Field playerGuildsField = SandboxExecutionGuard.class.getDeclaredField("SANDBOX_PLAYER_GUILDS");
			playerGuildsField.setAccessible(true);
			@SuppressWarnings("unchecked")
			Map<Long, java.util.Set<Long>> playerGuildsMap = (Map<Long, java.util.Set<Long>>) playerGuildsField.get(null);
			Assertions.assertTrue(
					playerGuildsMap.get(GUARD_TEST_PLAYER_ID) == null
							|| !playerGuildsMap.get(GUARD_TEST_PLAYER_ID).contains(6600124L),
					"unregisterSandboxGuild 必须同步清理 SANDBOX_PLAYER_GUILDS 残留 ID");

			// Round 23 P2-#6: List 截断尾部（>200）中的 Map 与 Vert.x JsonObject 必须按递归类型标签混合摘要，区分 Long(1) 与 "1"
			List<Object> tailListLong = new ArrayList<>();
			List<Object> tailListString = new ArrayList<>();
			List<Object> tailJsonLong = new ArrayList<>();
			List<Object> tailJsonString = new ArrayList<>();
			for (int i = 0; i < 205; i++) {
				if (i == 204) {
					tailListLong.add(java.util.Map.of("k", Long.valueOf(1L)));
					tailListString.add(java.util.Map.of("k", "1"));
					tailJsonLong.add(new io.vertx.core.json.JsonObject().put("k", 1L));
					tailJsonString.add(new io.vertx.core.json.JsonObject().put("k", "1"));
				} else {
					tailListLong.add(i);
					tailListString.add(i);
					tailJsonLong.add(i);
					tailJsonString.add(i);
				}
			}
			Assertions.assertNotEquals(
					PersistenceAuditSnapshotter.toDeterministicSnapshot(tailListLong, 1, new java.util.IdentityHashMap<>()),
					PersistenceAuditSnapshotter.toDeterministicSnapshot(tailListString, 1, new java.util.IdentityHashMap<>()),
					"List 截断尾部 Map 中的 Long(1) 与 \"1\" 必须产出不同 _digest");
			Assertions.assertNotEquals(
					PersistenceAuditSnapshotter.toDeterministicSnapshot(tailJsonLong, 1, new java.util.IdentityHashMap<>()),
					PersistenceAuditSnapshotter.toDeterministicSnapshot(tailJsonString, 1, new java.util.IdentityHashMap<>()),
					"List 截断尾部 JsonObject 中的 Long(1) 与 \"1\" 必须产出不同 _digest");

			// Round 23 P2-#5: ServerContext.runDynamicAttachSync 在探针未检测到代理时必须标记 ATTACH_FAILED 而非 AGENTMAIN_ACTIVE
			if (!cn.game.core.hotupdate.HotUpdateInstrumentationBridge.probeAgent().isPresent()) {
				try {
					cn.game.core.hotupdate.HotUpdateRuntimeState.resetStatusForTest();
					cn.game.core.hotupdate.HotUpdateRuntimeState.AttachStatus attachStatus =
							ServerContext.getInstance().runDynamicAttachSync(
									() -> "/fake/noop-agent.jar",
									(pid, path) -> {
										// no-op 模拟附加未生效
									});
					Assertions.assertEquals(
							cn.game.core.hotupdate.HotUpdateRuntimeState.AttachStatus.ATTACH_FAILED,
							attachStatus,
							"syncAfterDynamicAttach 返回 false 时必须标记 ATTACH_FAILED 而非误报 AGENTMAIN_ACTIVE");
				} finally {
					cn.game.core.hotupdate.HotUpdateRuntimeState.resetStatusForTest();
				}
			}

			// Round 24: FriendApplication / Friend 沙盒识别、混合 List<Long> fail-fast、Map.keySet() 识别、MyBatis 参数 Map 防误报
			cn.game.games.cache.entity.FriendApplication sandboxFa =
					cn.game.games.cache.entity.FriendApplication.valueOf(10001L, GUARD_TEST_PLAYER_ID, "s1");
			cn.game.games.cache.entity.FriendApplication realFa =
					cn.game.games.cache.entity.FriendApplication.valueOf(10001L, 10002L, "s1");
			Assertions.assertTrue(SandboxExecutionGuard.shouldBypassDaoMethod(
							cn.game.games.net.data.mapper.FriendApplicationMapper.class, "insert", sandboxFa),
					"沙盒玩家发起的 FriendApplication 实体必须被 DAO 旁路");
			Assertions.assertFalse(SandboxExecutionGuard.shouldBypassDaoMethod(
							cn.game.games.net.data.mapper.FriendApplicationMapper.class, "insert", realFa),
					"双方均为真实玩家的 FriendApplication 不得被误拦截");
			cn.game.games.cache.entity.Friend sandboxFr = new cn.game.games.cache.entity.Friend();
			sandboxFr.setPlayerId(10001L);
			sandboxFr.setFriendId(GUARD_TEST_PLAYER_ID);
			Assertions.assertTrue(SandboxExecutionGuard.shouldBypassDaoMethod(
							cn.game.games.net.data.mapper.FriendMapper.class, "updateByPrimaryKey", sandboxFr),
					"任一侧为沙盒玩家的 Friend 实体必须被 DAO 旁路");
			Assertions.assertThrows(IllegalStateException.class,
					() -> SandboxExecutionGuard.shouldBypassDaoMethod(
							cn.game.games.net.data.mapper.PlayerDataMapper.class,
							"deleteBatch",
							java.util.List.of(GUARD_TEST_PLAYER_ID, 10001L)),
					"混合沙盒与真实玩家 ID 的 List<Long> 批量写必须 fail-fast 抛异常而非静默丢弃真实 ID");
			Assertions.assertTrue(SandboxExecutionGuard.shouldBypassDaoMethod(
							cn.game.games.net.data.mapper.PlayerDataMapper.class,
							"updateByMap",
							java.util.Map.of(GUARD_TEST_PLAYER_ID, "v")),
					"Map.keySet() 包含沙盒玩家 ID 时必须被识别并旁路");
			Assertions.assertTrue(SandboxExecutionGuard.shouldBypassDaoMethod(
							cn.game.games.net.data.mapper.PlayerDataMapper.class,
							"updateByMap",
							java.util.Map.of("playerId", GUARD_TEST_PLAYER_ID, "count", 5)),
					"MyBatis 参数 Map（含沙盒 playerId 与普通整数 count）必须正常旁路，不得误报混合批");

			// Round 24 P2-#4 & P3: 真实 ModuleFieldAccessTransformer.transform 损坏字节码主 catch 与 getRunMode 异常 catch 均须上报
			ModuleFieldAccessTransformer realTransformer = new ModuleFieldAccessTransformer();
			Field activeTransformFailuresField = cn.game.core.hotupdate.HotUpdateInstrumentationBridge.class
					.getDeclaredField("ACTIVE_TRANSFORM_FAILURES");
			activeTransformFailuresField.setAccessible(true);
			@SuppressWarnings("unchecked")
			ThreadLocal<java.util.Set<String>> activeFailuresTl =
					(ThreadLocal<java.util.Set<String>>) activeTransformFailuresField.get(null);
			java.util.Set<String> capturedTransformFailures = new java.util.HashSet<>();
			activeFailuresTl.set(capturedTransformFailures);
			try {
				String probeInternal = GuardProbeModule.class.getName().replace('.', '/');
				Assertions.assertNull(realTransformer.transform(
						GuardProbeModule.class.getClassLoader(),
						probeInternal,
						GuardProbeModule.class,
						null,
						new byte[] { 1, 2, 3, 4 }));
				Assertions.assertTrue(capturedTransformFailures.contains(GuardProbeModule.class.getName()),
						"真实 ModuleFieldAccessTransformer 解析损坏字节码进入 catch 后必须上报 reportGuardTransformFailure");
			} finally {
				activeFailuresTl.remove();
			}

			// Round 24 P2-#11 & P3: mixDigest 长度前缀防 ("a","b") vs "a|b" 碰撞，Object[] 头部 >200 截断区分 Long(1) 与 "1"
			java.lang.reflect.Method mixDigestMethod = PersistenceAuditSnapshotter.class
					.getDeclaredMethod("mixDigest", long.class, String.class);
			mixDigestMethod.setAccessible(true);
			long initHash = 1469598103934665603L;
			long hTwo = (long) mixDigestMethod.invoke(null,
					(long) mixDigestMethod.invoke(null, initHash, "a"), "b");
			long hOne = (long) mixDigestMethod.invoke(null, initHash, "a|b");
			Assertions.assertNotEquals(hTwo, hOne,
					"mixDigest 长度前缀编码后 (\"a\",\"b\") 与 \"a|b\" 严禁产生相同哈希碰撞");
			Object[] arrLongHead = new Object[205];
			Object[] arrStrHead = new Object[205];
			for (int i = 0; i < 205; i++) {
				arrLongHead[i] = (i == 0) ? Long.valueOf(1L) : ("x" + i);
				arrStrHead[i] = (i == 0) ? "1" : ("x" + i);
			}
			Object arrLongSnap = PersistenceAuditSnapshotter.toDeterministicSnapshot(arrLongHead, 1, new java.util.IdentityHashMap<>());
			Object arrStrSnap = PersistenceAuditSnapshotter.toDeterministicSnapshot(arrStrHead, 1, new java.util.IdentityHashMap<>());
			@SuppressWarnings("unchecked")
			Map<?, ?> arrLongMeta = (Map<?, ?>) ((List<?>) arrLongSnap).get(((List<?>) arrLongSnap).size() - 1);
			@SuppressWarnings("unchecked")
			Map<?, ?> arrStrMeta = (Map<?, ?>) ((List<?>) arrStrSnap).get(((List<?>) arrStrSnap).size() - 1);
			Assertions.assertNotEquals(arrLongMeta.get("_digest"), arrStrMeta.get("_digest"),
					"Object[] 截断头部 Long(1) 与 \"1\" 必须产出不同 _digest");

			// Round 24 P2-#12: RewardLedgerNormalizer 拦截 ASSET / ITEM 负 ID
			List<String> negIdRecords = new ArrayList<>();
			RewardInfo negAssetInfo = RewardInfo.newBuilder()
					.setAsset(cn.game.protocol.protobuf.BaseMsg.AssetInfo.newBuilder().setId(-1).setCount(10))
					.build();
			RewardInfo negItemInfo = RewardInfo.newBuilder()
					.setItem(cn.game.protocol.protobuf.BaseMsg.ItemInfo.newBuilder().setId(-2).setCount(5))
					.build();
			RewardLedgerNormalizer.accumulateWithExact(
					java.util.List.of(negAssetInfo, negItemInfo),
					new java.util.LinkedHashMap<String, Long>(),
					new java.util.LinkedHashMap<String, java.math.BigInteger>(),
					(k, v) -> negIdRecords.add(k + "=" + v));
			Assertions.assertTrue(negIdRecords.contains("ASSET:-1=-1") && negIdRecords.contains("ITEM:-2=-2"),
					"ASSET/ITEM 负 ID 必须触发 negativeHandler 违规回调，实际=" + negIdRecords);

			// Round 25 P1-1: GuildJoin / UnionApplication 严禁将真实公会 ID 反向毒化进 SANDBOX_GUILD_IDS
			long realGuildId = 888_123_456L;
			cn.game.games.cache.entity.GuildJoin sandboxJoinRealGuild = new cn.game.games.cache.entity.GuildJoin();
			sandboxJoinRealGuild.setPlayerId(GUARD_TEST_PLAYER_ID);
			sandboxJoinRealGuild.setGuildId(realGuildId);
			Assertions.assertTrue(SandboxExecutionGuard.shouldBypassDaoMethod(
							cn.game.games.net.data.mapper.GuildJoinMapper.class, "insert", sandboxJoinRealGuild),
					"沙盒玩家自身 GuildJoin 记录仍须被 DAO 旁路");
			Assertions.assertFalse(SandboxExecutionGuard.isSandboxGuildId(realGuildId),
					"GuildJoin 旁路严禁将真实公会 ID 反向登记进 SANDBOX_GUILD_IDS");
			cn.game.games.cache.entity.UnionApplication sandboxApplyRealGuild = new cn.game.games.cache.entity.UnionApplication();
			sandboxApplyRealGuild.setPlayerId(GUARD_TEST_PLAYER_ID);
			sandboxApplyRealGuild.setUnionId(realGuildId);
			Assertions.assertTrue(SandboxExecutionGuard.shouldBypassDaoMethod(
							cn.game.games.net.data.mapper.UnionApplicationMapper.class, "insert", sandboxApplyRealGuild),
					"沙盒玩家自身 UnionApplication 记录仍须被 DAO 旁路");
			Assertions.assertFalse(SandboxExecutionGuard.isSandboxGuildId(realGuildId),
					"UnionApplication 旁路严禁将真实公会 ID 反向登记进 SANDBOX_GUILD_IDS");

			// Round 25 P1-2: RankService.batchUpdateScore 对沙盒静音上下文及纯沙盒玩家集合必须直接旁路（不触发 Redis 访问）
			cn.game.games.net.game.module.rank.RankService.getInstance().batchUpdateScore(
					"s1", cn.game.protocol.generated.enume.RankType.Guild, java.util.List.of(GUARD_TEST_PLAYER_ID), 100L);
			SandboxExecutionGuard.setSandboxThreadMuted(true);
			try {
				cn.game.games.net.game.module.rank.RankService.getInstance().batchUpdateScore(
						"s1", cn.game.protocol.generated.enume.RankType.Guild, java.util.List.of(10001L), 100L);
			} finally {
				SandboxExecutionGuard.setSandboxThreadMuted(false);
			}

			// Round 25 P2-5: 显式 Long[] 与全 Long 键 Map 混合沙盒+真实 ID 须 fail-fast，同时保留 Object[] 复合主键兼容
			Assertions.assertThrows(IllegalStateException.class,
					() -> SandboxExecutionGuard.shouldBypassDaoMethod(
							cn.game.games.net.data.mapper.PlayerDataMapper.class,
							"deleteBatch",
							(Object) new Long[] { GUARD_TEST_PLAYER_ID, 10001L }),
					"混合沙盒与真实 ID 的 Long[] 数组必须 fail-fast");
			Assertions.assertThrows(IllegalStateException.class,
					() -> SandboxExecutionGuard.shouldBypassDaoMethod(
							cn.game.games.net.data.mapper.PlayerDataMapper.class,
							"updateBatch",
							java.util.Map.of(GUARD_TEST_PLAYER_ID, 1, 10001L, 2)),
					"混合沙盒与真实 ID 的 Map<Long, ?> 必须 fail-fast");
			Assertions.assertTrue(SandboxExecutionGuard.shouldBypassDaoMethod(
							cn.game.games.net.data.mapper.FriendMapper.class,
							"deleteByPrimaryKey",
							(Object) new Object[] { GUARD_TEST_PLAYER_ID, 10001L }),
					"Object[] 复合主键 {sandboxPid, realFriendId} 必须正常旁路不得误报混合批");

			// Round 25 P2-1: redefineClassesWithInstrumentation 遇守卫静默失败时应自动重试一次 retransformClasses，重试成功即恢复
			{
				java.util.concurrent.atomic.AtomicInteger retransformRetryCalls = new java.util.concurrent.atomic.AtomicInteger();
				java.lang.reflect.Method redefineWithInst = cn.game.core.hotupdate.HotUpdateInstrumentationBridge.class
						.getDeclaredMethod("redefineClassesWithInstrumentation",
								java.lang.instrument.Instrumentation.class,
								java.lang.instrument.ClassDefinition[].class);
				redefineWithInst.setAccessible(true);
				java.lang.instrument.Instrumentation retryRecoverInst = (java.lang.instrument.Instrumentation) java.lang.reflect.Proxy.newProxyInstance(
						java.lang.instrument.Instrumentation.class.getClassLoader(),
						new Class<?>[] { java.lang.instrument.Instrumentation.class },
						(proxy, method, args) -> {
							String mName = method.getName();
							if ("redefineClasses".equals(mName)) {
								cn.game.core.hotupdate.HotUpdateInstrumentationBridge.reportGuardTransformFailure(
										GuardProbeModule.class.getName().replace('.', '/'));
								return null;
							}
							if ("isRetransformClassesSupported".equals(mName) || "isModifiableClass".equals(mName)) {
								return Boolean.TRUE;
							}
							if ("retransformClasses".equals(mName)) {
								retransformRetryCalls.incrementAndGet();
								return null;
							}
							return null;
						});
				redefineWithInst.invoke(null, retryRecoverInst,
						new java.lang.instrument.ClassDefinition[] {
								new java.lang.instrument.ClassDefinition(GuardProbeModule.class, new byte[] { 1 }) });
				Assertions.assertEquals(1, retransformRetryCalls.get(),
						"redefineClasses 守卫静默失败后必须触发 1 次 retransformClasses 恢复重试");
				Assertions.assertFalse(cn.game.core.hotupdate.HotUpdateInstrumentationBridge.getFailedRecoveryClasses()
								.contains(GuardProbeModule.class.getName()),
						"redefineClasses 恢复重试成功后必须清除 FAILED_RECOVERY_CLASSES 登记");
			}

			// Round 25 P2-2: formatTypedSetKey 长度前缀防 List/Map 嵌套结构碰撞，Set 截断摘要走 mixCanonicalDigest
			java.lang.reflect.Method formatSetKeyMethod = PersistenceAuditSnapshotter.class
					.getDeclaredMethod("formatTypedSetKey", Object.class);
			formatSetKeyMethod.setAccessible(true);
			String keyListSingle = (String) formatSetKeyMethod.invoke(null, java.util.List.of("a,S:b"));
			String keyListPair = (String) formatSetKeyMethod.invoke(null, java.util.List.of("a", "b"));
			Assertions.assertNotEquals(keyListSingle, keyListPair,
					"formatTypedSetKey 必须通过长度前缀区分 List.of(\"a,S:b\") 与 List.of(\"a\",\"b\")");
			Map<String, Object> mapSingle = new java.util.LinkedHashMap<>();
			mapSingle.put("S:a", "b;S:S:c=>S:d");
			Map<String, Object> mapPair = new java.util.LinkedHashMap<>();
			mapPair.put("S:a", "b");
			mapPair.put("S:c", "d");
			Assertions.assertNotEquals(
					formatSetKeyMethod.invoke(null, mapSingle),
					formatSetKeyMethod.invoke(null, mapPair),
					"formatTypedSetKey 必须通过长度前缀区分含分隔符的 Map 键值");

			// Round 25 P2-4: CrossWorldBossActivity#handleAcceptanceReset 严禁沙盒玩家重置真实战区 group_1
			cn.game.games.net.cross.activity.impl.CrossWorldBossActivity realScopeBoss =
					new cn.game.games.net.cross.activity.impl.CrossWorldBossActivity();
			Field scopeKeyField = cn.game.games.net.cross.activity.CrossActivityBase.class.getDeclaredField("scopeKey");
			scopeKeyField.setAccessible(true);
			scopeKeyField.set(realScopeBoss, "group_1");
			java.lang.reflect.Method handleResetMethod = cn.game.games.net.cross.activity.impl.CrossWorldBossActivity.class
					.getDeclaredMethod("handleAcceptanceReset", long.class, String.class);
			handleResetMethod.setAccessible(true);
			cn.game.games.net.cross.activity.dto.CrossActivityActionResult realScopeResetRes =
					(cn.game.games.net.cross.activity.dto.CrossActivityActionResult) handleResetMethod.invoke(
							realScopeBoss, GUARD_TEST_PLAYER_ID, "{\"mode\":\"reset_sandbox_boss\"}");
			Assertions.assertFalse(realScopeResetRes.isSuccess(),
					"即使调用方为沙盒玩家，handleAcceptanceReset 也严禁放行对非沙盒战区 group_1 的重置");

			// Round 26 P1-1: AbstractProcessor.process() 不得吞没 ArchitectureInvariantError（含包装异常）
			cn.game.core.net.process.AbstractProcessor probeProcessor = new cn.game.core.net.process.AbstractProcessor() {
			};
			Field dispField = cn.game.core.net.process.AbstractProcessor.class.getDeclaredField("dispatcher");
			dispField.setAccessible(true);
			dispField.set(probeProcessor, new cn.game.core.net.socket.controller.Dispatcher() {
				@Override
				public void put(int module, cn.game.core.net.socket.handler.Handler handler) {
				}

				@Override
				public void dispatch(cn.game.core.net.client.NetClient client, cn.game.core.net.protocol.IProtocol<?> protocol) {
					throw new RuntimeException("wrapped",
							new ArchitectureInvariantError("MAILBOX_WRITE_VIOLATION", GUARD_TEST_PLAYER_ID, "probe"));
				}
			});
			Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> probeProcessor.process(null, null),
					"AbstractProcessor.process 必须透传重抛 ArchitectureInvariantError，禁止吞没为成功");

			// Round 26 P1-4 & P3-6: RankService 6 个排行写入方法与 batchUpdateScoreAsync 沙盒短路（离线无 Redis 不 NPE）
			cn.game.games.net.game.module.rank.RankService rankSvc = cn.game.games.net.game.module.rank.RankService.getInstance();
			Assertions.assertEquals(0.0, rankSvc.updateMaxValueAsync(
					"s1", cn.game.protocol.generated.enume.RankType.Guild, GUARD_TEST_PLAYER_ID, 123.0).join());
			Assertions.assertEquals(0.0, rankSvc.updateMaxValueAsyncRScript(
					"s1", cn.game.protocol.generated.enume.RankType.Guild, GUARD_TEST_PLAYER_ID, 123.0).toCompletableFuture().join());
			Assertions.assertEquals(0L, rankSvc.onRealScoreChangedUpdateSum(
					"s1", GUARD_TEST_PLAYER_ID, cn.game.protocol.generated.enume.RankType.Guild,
					cn.game.protocol.generated.enume.RankType.Guild, 50L));
			Assertions.assertEquals(0L, rankSvc.onRealScoreChangedUpdateSumAsync(
					"s1", GUARD_TEST_PLAYER_ID, cn.game.protocol.generated.enume.RankType.Guild,
					cn.game.protocol.generated.enume.RankType.Guild, 50L).toCompletableFuture().join());
			Assertions.assertEquals(0L, rankSvc.onHistScoreChangedUpdateSum(
					"s1", GUARD_TEST_PLAYER_ID, cn.game.protocol.generated.enume.RankType.Guild,
					cn.game.protocol.generated.enume.RankType.Guild, 50L));
			rankSvc.batchUpdateRealScoreAndSum(
					"s1", cn.game.protocol.generated.enume.RankType.Guild,
					cn.game.protocol.generated.enume.RankType.Guild,
					java.util.Map.of(GUARD_TEST_PLAYER_ID, 99L));
			Assertions.assertNull(rankSvc.batchUpdateScoreAsync(
					"s1", cn.game.protocol.generated.enume.RankType.Guild,
					java.util.List.of(GUARD_TEST_PLAYER_ID), 10L),
					"离线无 Redis 时纯沙盒 batchUpdateScoreAsync 必须提前短截避免 NPE");

			// Round 26 P1-5: ChatHelper.marquee 在沙盒静默上下文下直接短路
			SandboxExecutionGuard.setSandboxThreadMuted(true);
			try {
				cn.game.games.net.game.module.chat.ChatHelper.marquee("沙盒测试跑马灯", "s1");
			} finally {
				SandboxExecutionGuard.setSandboxThreadMuted(false);
			}

			// Round 26 P1-6: GuildService.prepareBargainForAcceptance 拒绝非沙盒公会与生产模式
			cn.game.games.net.cross.guild.service.GuildServiceInterface guildSvc =
					cn.game.games.net.cross.guild.service.GuildService.getInstance();
			cn.game.core.exception.LogicException nonSandboxBargainEx = Assertions.assertThrows(
					cn.game.core.exception.LogicException.class,
					() -> guildSvc.prepareBargainForAcceptance(888_999_111L, 1, 0),
					"prepareBargainForAcceptance 必须拒绝非沙盒公会 ID");
			Assertions.assertEquals(cn.game.protocol.manual.ErrorMsgEnum.illegal_request.ID, nonSandboxBargainEx.getErrorCode());

			// Round 26 P2-6, P3-2, P3-3: ByteBuffer 快照无副作用且区分内容/位置、BigDecimal toPlainString 一致、Optional.empty 区分 null
			java.nio.ByteBuffer bb1 = java.nio.ByteBuffer.wrap(new byte[] { 1, 2, 3, 4 });
			java.nio.ByteBuffer bb2 = java.nio.ByteBuffer.wrap(new byte[] { 1, 2, 3, 5 });
			Object bbSnap1 = PersistenceAuditSnapshotter.toDeterministicSnapshot(bb1, 1, new java.util.IdentityHashMap<>());
			Object bbSnap2 = PersistenceAuditSnapshotter.toDeterministicSnapshot(bb2, 1, new java.util.IdentityHashMap<>());
			Assertions.assertEquals(0, bb1.position(), "ByteBuffer 快照严禁改变原 position");
			Assertions.assertEquals(4, bb1.limit(), "ByteBuffer 快照严禁改变原 limit");
			Assertions.assertNotEquals(bbSnap1, bbSnap2, "不同内容的 ByteBuffer 必须产出不同快照而非 <opaque>");
			Assertions.assertFalse(String.valueOf(bbSnap1).startsWith("<opaque:"), "ByteBuffer 不得坍缩为 <opaque>");

			Assertions.assertEquals(
					formatSetKeyMethod.invoke(null, new java.math.BigDecimal("100")),
					formatSetKeyMethod.invoke(null, new java.math.BigDecimal("1E+2")),
					"BigDecimal(\"100\") 与 BigDecimal(\"1E+2\") 的 formatTypedSetKey 必须统一为 toPlainString");
			Object optEmptySnap = PersistenceAuditSnapshotter.toDeterministicSnapshot(
					java.util.Optional.empty(), 1, new java.util.IdentityHashMap<>());
			Assertions.assertNotNull(optEmptySnap, "Optional.empty() 必须与 null 区分");
			Assertions.assertNotEquals("<optional:empty>", optEmptySnap,
					"Optional.empty() 哨兵不得与字面量字符串 \"<optional:empty>\" 碰撞");
			Assertions.assertEquals(optEmptySnap,
					PersistenceAuditSnapshotter.toDeterministicSnapshot(java.util.Optional.empty(), 1, new java.util.IdentityHashMap<>()),
					"Optional.empty() 快照必须稳定一致");

			// Round 26 P3-7: AcceptanceContext.executeMatrixRow 在 SUT_ACT 连续 3 次触发 ArchitectureInvariantError 必须熔断
			cn.game.games.net.game.gm.acceptance.AcceptanceContext matrixCtx =
					new cn.game.games.net.game.gm.acceptance.AcceptanceContext(
							null, cn.game.games.net.game.gm.acceptance.AcceptanceRunMode.MATRIX_SCAN,
							null, 100, java.util.List.of("B1"));
			for (int row = 0; row < 3; row++) {
				final int rowIdx = row;
				matrixCtx.executeMatrixRow("MATRIX:r26#" + rowIdx, "DummyTable", rowIdx, "B1",
						() -> {},
						() -> {
							throw new ArchitectureInvariantError("MAILBOX_WRITE_VIOLATION", GUARD_TEST_PLAYER_ID, "r26-" + rowIdx);
						},
						res -> {});
			}
			Assertions.assertTrue(matrixCtx.isCircuitBroken(),
					"SUT_ACT 阶段连续 3 次触发 ArchitectureInvariantError 必须触发矩阵扫描熔断器");

			// Round 27 P1-4/P1-5/P1-6: GuildHelper、PlayerNameManager、RankService 删榜/结算沙盒短路（离线无 Redis/Vertx 不 NPE）
			cn.game.games.net.cross.guild.GuildHelper.broadcastNotifyMsgToPlayer(
					RewardInfo.getDefaultInstance(), 1, java.util.List.of(GUARD_TEST_PLAYER_ID));
			cn.game.games.net.cross.guild.GuildHelper.sendMsgToPlayer(
					GUARD_TEST_PLAYER_ID, RewardInfo.getDefaultInstance());
			cn.game.games.net.game.manager.PlayerNameManager nameMgr =
					cn.game.games.net.game.manager.PlayerNameManager.getInstance();
			Assertions.assertNull(nameMgr.saveName2IdSync("沙盒名", GUARD_TEST_PLAYER_ID));
			Assertions.assertNull(nameMgr.saveName2Id("沙盒名", GUARD_TEST_PLAYER_ID));
			Assertions.assertFalse(rankSvc.removeRankAsync(
					cn.game.protocol.generated.enume.RankType.Guild, "s1", GUARD_TEST_PLAYER_ID).toCompletableFuture().join());
			rankSvc.removeRankAsync(GUARD_TEST_PLAYER_ID);
			SandboxExecutionGuard.setSandboxThreadMuted(true);
			try {
				Assertions.assertTrue(nameMgr.tryCreateUser("沙盒静音名"));
				Assertions.assertEquals(0L, nameMgr.removeName("沙盒静音名"));
				rankSvc.removeRank(cn.game.protocol.generated.enume.RankType.Guild);
				rankSvc.removeRankAsync(cn.game.protocol.generated.enume.RankType.Guild).join();
				rankSvc.rewardGm(1);
				rankSvc.setNpcToRankTest("s1").toCompletableFuture().join();
			} finally {
				SandboxExecutionGuard.setSandboxThreadMuted(false);
			}

			// Round 27 P2-5: postRedefineCommitHook 抛异常时仍必须执行守卫恢复重试
			{
				java.util.concurrent.atomic.AtomicInteger hookFailRetryCalls = new java.util.concurrent.atomic.AtomicInteger();
				java.lang.reflect.Method redefineWithInst = cn.game.core.hotupdate.HotUpdateInstrumentationBridge.class
						.getDeclaredMethod("redefineClassesWithInstrumentation",
								java.lang.instrument.Instrumentation.class,
								java.lang.instrument.ClassDefinition[].class);
				redefineWithInst.setAccessible(true);
				java.lang.instrument.Instrumentation hookTestInst = (java.lang.instrument.Instrumentation) java.lang.reflect.Proxy.newProxyInstance(
						java.lang.instrument.Instrumentation.class.getClassLoader(),
						new Class<?>[] { java.lang.instrument.Instrumentation.class },
						(proxy, method, args) -> {
							String mName = method.getName();
							if ("redefineClasses".equals(mName)) {
								cn.game.core.hotupdate.HotUpdateInstrumentationBridge.reportGuardTransformFailure(
										GuardProbeModule.class.getName().replace('.', '/'));
								return null;
							}
							if ("isRetransformClassesSupported".equals(mName) || "isModifiableClass".equals(mName)) {
								return Boolean.TRUE;
							}
							if ("retransformClasses".equals(mName)) {
								hookFailRetryCalls.incrementAndGet();
								return null;
							}
							return null;
						});
				cn.game.core.hotupdate.HotUpdateInstrumentationBridge.setPostRedefineCommitHook(defs -> {
					throw new IllegalStateException("simulated commit hook failure");
				});
				try {
					redefineWithInst.invoke(null, hookTestInst,
							new java.lang.instrument.ClassDefinition[] {
									new java.lang.instrument.ClassDefinition(GuardProbeModule.class, new byte[] { 1 }) });
					Assertions.assertEquals(1, hookFailRetryCalls.get(),
							"postRedefineCommitHook 抛异常不得阻断守卫恢复 retransformClasses 重试");
				} finally {
					cn.game.core.hotupdate.HotUpdateInstrumentationBridge.setPostRedefineCommitHook(null);
				}
			}

			// Round 27 P2-7 & P3: 大 int[] 与 ArrayList<Long> 摘要完全一致、无序 Collection 排序确定、ByteBuffer 多形态、RewardLedger 实体负 ID
			int[] r27BigIntArr = new int[205];
			List<Long> r27BigLongList = new ArrayList<>(205);
			for (int i = 0; i < 205; i++) {
				r27BigIntArr[i] = i * 3;
				r27BigLongList.add((long) (i * 3));
			}
			Assertions.assertEquals(
					PersistenceAuditSnapshotter.toDeterministicSnapshot(r27BigIntArr, 1, new java.util.IdentityHashMap<>()),
					PersistenceAuditSnapshotter.toDeterministicSnapshot(r27BigLongList, 1, new java.util.IdentityHashMap<>()),
					"超过 MAX_ELEMENTS 的 int[] 与 CBOR 往返后的 ArrayList<Long> 必须产出完全一致的快照与 _digest");
			java.util.PriorityQueue<Integer> pqA = new java.util.PriorityQueue<>(java.util.List.of(3, 1, 2));
			java.util.PriorityQueue<Integer> pqB = new java.util.PriorityQueue<>(java.util.List.of(2, 3, 1));
			Assertions.assertEquals(
					PersistenceAuditSnapshotter.toDeterministicSnapshot(pqA, 1, new java.util.IdentityHashMap<>()),
					PersistenceAuditSnapshotter.toDeterministicSnapshot(pqB, 1, new java.util.IdentityHashMap<>()),
					"PriorityQueue 等无序集合按确定性排序后不得因堆/桶迭代顺序产生假差异");
			java.nio.ByteBuffer directBb = java.nio.ByteBuffer.allocateDirect(4);
			directBb.put(new byte[] { 9, 8, 7, 6 }).flip();
			java.nio.ByteBuffer roSlice = directBb.asReadOnlyBuffer().position(1).slice();
			Assertions.assertNotEquals(
					PersistenceAuditSnapshotter.toDeterministicSnapshot(directBb, 1, new java.util.IdentityHashMap<>()),
					PersistenceAuditSnapshotter.toDeterministicSnapshot(roSlice, 1, new java.util.IdentityHashMap<>()),
					"Direct / ReadOnly / Sliced ByteBuffer 必须正确区分且保持原 position 不变");
			Assertions.assertEquals(0, directBb.position());
			java.util.concurrent.atomic.DoubleAdder zeroDoubleAdder = new java.util.concurrent.atomic.DoubleAdder();
			java.lang.reflect.Method formatMapKeyMethod = PersistenceAuditSnapshotter.class
					.getDeclaredMethod("formatTypedMapKey", Object.class, int.class, java.util.IdentityHashMap.class);
			formatMapKeyMethod.setAccessible(true);
			Assertions.assertEquals("N:0",
					formatMapKeyMethod.invoke(null, zeroDoubleAdder, 1, new java.util.IdentityHashMap<>()),
					"DoubleAdder(0.0) 作为 Map Key 必须归一化为 N:0");
			List<String> negEntityRecords = new ArrayList<>();
			RewardInfo negRoleInfo = RewardInfo.newBuilder()
					.setRole(cn.game.protocol.protobuf.BaseMsg.HeroInfo.newBuilder().setConfigId(-7))
					.build();
			RewardLedgerNormalizer.accumulateWithExact(
					java.util.List.of(negRoleInfo),
					new java.util.LinkedHashMap<String, Long>(),
					new java.util.LinkedHashMap<String, java.math.BigInteger>(),
					(k, v) -> negEntityRecords.add(k + "=" + v));
			Assertions.assertTrue(negEntityRecords.contains("ROLE:-7=-7"),
					"嵌套实体奖励负 configId 必须触发 negativeHandler 回调，实际=" + negEntityRecords);
		}
	}

	/**
	 * 验证失败请求（抛 LogicException 或返回非零错误码）下的半途扣费（FAILED_REQUEST_PARTIAL_DEBIT）、
	 * 半途内存/独立表脏改（FAILED_REQUEST_PARTIAL_MUTATION）拦截，以及合法幂等跨天自愈基准刷新与防作弊边界。
	 */
	@Test
	public void testFailedRequestPartialDebitPartialMutationAndIdempotentResetBaseline() {
		Assertions.assertTrue(ModuleMailboxGuardInstaller.installIfEligible());
		InProcessAcceptanceKit.ensureHandlerRegistered(0x15, ShopHandler::new);
		GameBaseHandler shopHandler = (GameBaseHandler) DispatcherImpl.getModuleHandlers().get(0x15);
		IProtocol<?> dummyProto = new ProtobufProtocol(PbProtocol.ShopItemBuyRequest_15000003,
				ShopItemBuyRequest_15000003.getDefaultInstance(), 99);

		Player player = SandboxExecutionGuard.acquireSandboxPlayer(GUARD_TEST_PLAYER_ID, 0x15);
		try {
			// 预充充足金币供扣费测试
			MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
				SandboxResetter.resetModules(player, "shop", "currency", "mail");
				PlayerHelper.addResources(player, Asset.gold.ID, 1000, OpType.GM, false);
			});

			// 场景 1：先通过 PlayerHelper.delResources 真实扣费，再抛业务失败 -> 必触发 FAILED_REQUEST_PARTIAL_DEBIT
			ArchitectureInvariantError debitErr = Assertions.assertThrows(ArchitectureInvariantError.class, () -> {
				MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
					try (PlayerWriteGuard.Scope ignored = PlayerWriteGuard.begin(player)) {
						RequestInvariantAuditor.RequestAuditSession s = RequestInvariantAuditor.beginRequest(shopHandler, player, dummyProto);
						RequestInvariantAuditor.markInvokerEntered(true);
						Throwable thrown = null;
						try {
							PlayerHelper.delResources(player, Asset.gold.ID, 50, OpType.GM, false);
							throw new LogicException(ErrorMsgEnum.config_data_not_found.getId());
						} catch (Throwable t) {
							thrown = t;
							log.warn("测试预期捕获半途扣费后业务异常 playerId={}", GUARD_TEST_PLAYER_ID, t);
							throw t;
						} finally {
							RequestInvariantAuditor.endRequestAndVerify(s, thrown);
						}
					}
				});
			});
			Assertions.assertEquals(RequestInvariantAuditor.CODE_FAILED_REQUEST_PARTIAL_DEBIT, debitErr.getInvariantCode());

			// 场景 2：防作弊校验 —— 已发生扣费后企图调用 refreshBaselineAfterIdempotentReset 洗白基准，仍必抛 FAILED_REQUEST_PARTIAL_DEBIT
			ArchitectureInvariantError cheatErr = Assertions.assertThrows(ArchitectureInvariantError.class, () -> {
				MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
					try (PlayerWriteGuard.Scope ignored = PlayerWriteGuard.begin(player)) {
						RequestInvariantAuditor.RequestAuditSession s = RequestInvariantAuditor.beginRequest(shopHandler, player, dummyProto);
						RequestInvariantAuditor.markInvokerEntered(true);
						Throwable thrown = null;
						try {
							PlayerHelper.delResources(player, Asset.gold.ID, 10, OpType.GM, false);
							RequestInvariantAuditor.refreshBaselineAfterIdempotentReset(player);
							throw new LogicException(ErrorMsgEnum.illegal_request.getId());
						} catch (Throwable t) {
							thrown = t;
							log.warn("测试预期捕获防洗白扣费异常 playerId={}", GUARD_TEST_PLAYER_ID, t);
							throw t;
						} finally {
							RequestInvariantAuditor.endRequestAndVerify(s, thrown);
						}
					}
				});
			});
			Assertions.assertEquals(RequestInvariantAuditor.CODE_FAILED_REQUEST_PARTIAL_DEBIT, cheatErr.getInvariantCode());

			// 场景 3：未扣费但先改脏了主表模块常驻内存字段，随后返回非零错误码 -> 必触发 FAILED_REQUEST_PARTIAL_MUTATION (MAIN_MEMORY)
			ArchitectureInvariantError mainMutErr = Assertions.assertThrows(ArchitectureInvariantError.class, () -> {
				MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
					try (PlayerWriteGuard.Scope ignored = PlayerWriteGuard.begin(player)) {
						RequestInvariantAuditor.RequestAuditSession s = RequestInvariantAuditor.beginRequest(shopHandler, player, dummyProto);
						RequestInvariantAuditor.markInvokerEntered(true);
						player.getShopModule().setFreeOpenBoxCount(player.getShopModule().getFreeOpenBoxCount() + 1);
						RequestInvariantAuditor.recordOutboundPacket(GUARD_TEST_PLAYER_ID,
								PbProtocol.ShopItemBuyResponse_15000004, 99, new byte[0],
								ErrorMsgEnum.shop_item_buy_count_max.getId());
						RequestInvariantAuditor.endRequestAndVerify(s, null);
					}
				});
			});
			Assertions.assertEquals(RequestInvariantAuditor.CODE_FAILED_REQUEST_PARTIAL_MUTATION, mainMutErr.getInvariantCode());
			Assertions.assertTrue(mainMutErr.getMessage().contains("MAIN_MEMORY"),
					"主表脏改消息应标识 MAIN_MEMORY: " + mainMutErr.getMessage());

			// 场景 4：未扣费但先触发了独立表 DAO 写操作，随后抛业务异常 -> 必触发 FAILED_REQUEST_PARTIAL_MUTATION (STANDALONE_DAO_WRITE)
			ArchitectureInvariantError daoMutErr = Assertions.assertThrows(ArchitectureInvariantError.class, () -> {
				MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
					try (PlayerWriteGuard.Scope ignored = PlayerWriteGuard.begin(player)) {
						RequestInvariantAuditor.RequestAuditSession s = RequestInvariantAuditor.beginRequest(shopHandler, player, dummyProto);
						RequestInvariantAuditor.markInvokerEntered(true);
						Throwable thrown = null;
						try {
							RequestInvariantAuditor.recordDaoOperation(MailMapper.class, "deleteByPrimaryKey", 1L);
							throw new LogicException(ErrorMsgEnum.illegal_request.getId());
						} catch (Throwable t) {
							thrown = t;
							log.warn("测试预期捕获独立表半途 DAO 写异常 playerId={}", GUARD_TEST_PLAYER_ID, t);
							throw t;
						} finally {
							RequestInvariantAuditor.endRequestAndVerify(s, thrown);
						}
					}
				});
			});
			Assertions.assertEquals(RequestInvariantAuditor.CODE_FAILED_REQUEST_PARTIAL_MUTATION, daoMutErr.getInvariantCode());
			Assertions.assertTrue(daoMutErr.getMessage().contains("STANDALONE_DAO_WRITE"),
					"独立表 DAO 脏写应标识 STANDALONE_DAO_WRITE: " + daoMutErr.getMessage());

			// 场景 5：合法写入口幂等周期懒重置（runIdempotentLazyReset）后再因余额不足抛 LogicException -> 零误报正常放行
			Assertions.assertDoesNotThrow(() -> {
				MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
					try (PlayerWriteGuard.Scope ignored = PlayerWriteGuard.begin(player)) {
						RequestInvariantAuditor.RequestAuditSession s = RequestInvariantAuditor.beginRequest(shopHandler, player, dummyProto);
						RequestInvariantAuditor.markInvokerEntered(true);
						Throwable thrown = null;
						try {
							RequestInvariantAuditor.runIdempotentLazyReset(player, () -> player.getShopModule().setFreeOpenBoxCount(0));
							throw new LogicException(ErrorMsgEnum.resource_not_enough.getId());
						} catch (LogicException le) {
							thrown = le;
							log.warn("测试预期捕获幂等重置后余额不足异常 playerId={}", GUARD_TEST_PLAYER_ID, le);
						} finally {
							RequestInvariantAuditor.endRequestAndVerify(s, thrown);
						}
					}
				});
			}, "合法幂等周期懒重置后因余额不足返回业务错误不得误报半途脏改");

			// 场景 6：防借重置洗白已脏模块 —— 若 ShopModule 在调用 runIdempotentLazyReset 前已被提前改脏，绝不允许借重置洗白基线
			ArchitectureInvariantError launderErr = Assertions.assertThrows(ArchitectureInvariantError.class, () -> {
				MailboxExecutionScope.runWithEntity(GUARD_TEST_PLAYER_ID, () -> {
					try (PlayerWriteGuard.Scope ignored = PlayerWriteGuard.begin(player)) {
						RequestInvariantAuditor.RequestAuditSession s = RequestInvariantAuditor.beginRequest(shopHandler, player, dummyProto);
						RequestInvariantAuditor.markInvokerEntered(true);
						Throwable thrown = null;
						try {
							player.getShopModule().setFreeOpenBoxCount(player.getShopModule().getFreeOpenBoxCount() + 5);
							RequestInvariantAuditor.runIdempotentLazyReset(player, () -> {
								// 企图在脏改之后借空重置或跨模块重置洗白 ShopModule 基线
							});
							throw new LogicException(ErrorMsgEnum.illegal_request.getId());
						} catch (LogicException le) {
							thrown = le;
							log.warn("测试预期捕获防洗白脏模块业务异常 playerId={}", GUARD_TEST_PLAYER_ID, le);
						} finally {
							RequestInvariantAuditor.endRequestAndVerify(s, thrown);
						}
					}
				});
			});
			Assertions.assertEquals(RequestInvariantAuditor.CODE_FAILED_REQUEST_PARTIAL_MUTATION, launderErr.getInvariantCode());
		} finally {
			SandboxExecutionGuard.releaseSandboxPlayer(player);
		}
	}
}
