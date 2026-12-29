package cn.game.games.core.guard.host;

import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import cn.game.protocol.generated.config.GlobalConst;
import cn.game.util.DateUtil;
import io.agentsop.zerobug.arch.ArchViolation;
import io.agentsop.zerobug.arch.ConfigurableBytecodeGuardScanner;
import io.agentsop.zerobug.arch.GuardRuleId;
import io.agentsop.zerobug.core.QualityInvariantError;
import io.agentsop.zerobug.dst.ActorEvictionCollisionHarness;
import io.agentsop.zerobug.dst.DeterministicEventScheduler;
import io.agentsop.zerobug.dst.ExhaustiveFaultCampaign;
import io.agentsop.zerobug.spi.ActorScopeSpi;
import io.agentsop.zerobug.spi.ClockAndRngSpi;
import io.agentsop.zerobug.spi.DomainBytecodeSemantics;
import io.agentsop.zerobug.spi.InjectedCutPointFaultException;
import io.agentsop.zerobug.spi.PersistenceAndFaultSpi;
import io.agentsop.zerobug.spi.SwarmConfigSpi;
import io.agentsop.zerobug.stateful.SwarmConfigMutator;

/**
 * S8 跨项目独立组件库 {@code io.agentsop:zero-bug-game-kit} 与本服薄适配器的端到端桥接验收测试。
 * 验证宿主 4 大 SPI 适配器原生实现 {@code io.agentsop.zerobug.spi.*}、{@code host-semantics.json}
 * 驱动配置化字节码扫描器以及 Swarm / 穷举故障 / Actor 驱逐引擎在本服测试进程内零冲突运行。
 */
public class ZeroBugKitHostBridgeTest {

	/** 供配置化字节码守卫负例校准使用的违规类（直接调用原生系统时钟） */
	static final class SampleForbiddenClockCaller {
		long rawNow() {
			return System.currentTimeMillis();
		}
	}

	@Test
	void testHostAdaptersImplementZeroBugKitSpiNatively() {
		ClockAndRngSpi clockSpi = new HostClockAndRngAdapter();
		ActorScopeSpi actorSpi = new HostActorScopeAdapter();
		SwarmConfigSpi swarmSpi = new HostSwarmConfigAdapter();
		PersistenceAndFaultSpi faultSpi = new HostPersistenceAndFaultAdapter();

		Assertions.assertNotNull(clockSpi);
		Assertions.assertNotNull(actorSpi);
		Assertions.assertNotNull(swarmSpi);
		Assertions.assertNotNull(faultSpi);

		// 验证时钟 SPI 固定锚点与清理往返生效
		long anchor = 1_780_000_000_000L;
		clockSpi.setFixedTimeMillis(anchor);
		try {
			Assertions.assertEquals(anchor, clockSpi.nowMillis());
			clockSpi.advanceMillis(1500L);
			Assertions.assertEquals(anchor + 1500L, clockSpi.nowMillis());
		} finally {
			clockSpi.clearFixedTime();
		}
	}

	@Test
	void testHostSemanticsJsonDrivesConfigurableBytecodeGuardScanner() throws Exception {
		DomainBytecodeSemantics semantics;
		try (InputStream is = getClass().getResourceAsStream("/host-semantics.json")) {
			Assertions.assertNotNull(is, "game/src/test/resources/host-semantics.json 必须存在");
			semantics = DomainBytecodeSemantics.loadFromStream(is);
		}
		Assertions.assertEquals("party-game-server", semantics.hostProject());
		Assertions.assertEquals("cn/game/games/core/BasePlayerModule", semantics.playerModuleBaseInternalName());

		ConfigurableBytecodeGuardScanner scanner = new ConfigurableBytecodeGuardScanner(semantics);

		// DateUtil 位于 allowedClockOwnerPackages 白名单内，扫描必须为 0 违规
		byte[] dateUtilBytes = readClassBytes(DateUtil.class);
		Assertions.assertTrue(scanner.scanSingleClass(dateUtilBytes).isEmpty(),
				"DateUtil 属于合法时钟白名单，不应产生违规");

		// 非白名单业务类直接调用 System.currentTimeMillis() 必须被配置化扫描器精准捕获
		DomainBytecodeSemantics strictSemantics = new DomainBytecodeSemantics(
				semantics.schemaVersion(),
				semantics.hostProject(),
				semantics.scanModules(),
				semantics.exemptAnnotationDescriptor(),
				semantics.playerModuleBaseInternalName(),
				semantics.standaloneEntityInterfaceInternalNames(),
				semantics.handlerBaseInternalNames(),
				semantics.costDeductMethodMatchers(),
				semantics.rewardGrantMethodMatchers(),
				semantics.guardFailMethodMatchers(),
				semantics.persistenceAndResetMethodMatchers(),
				semantics.forbiddenClockCalls(),
				semantics.forbiddenWildThreadCalls(),
				List.of("cn/game/util/DateUtil"),
				semantics.allowedThreadOwnerPackages());
		ConfigurableBytecodeGuardScanner strictScanner = new ConfigurableBytecodeGuardScanner(strictSemantics);
		List<ArchViolation> violations = strictScanner.scanSingleClass(readClassBytes(SampleForbiddenClockCaller.class));
		Assertions.assertTrue(violations.stream().anyMatch(v -> v.ruleId() == GuardRuleId.FORBIDDEN_RAW_CLOCK),
				"非白名单类直接调用 System.currentTimeMillis() 必须被 FORBIDDEN_RAW_CLOCK 拦截");
	}

	@Test
	void testZeroBugKitSwarmMutatorBridgedToHostSwarmAdapter() {
		HostSwarmConfigAdapter hostAdapter = new HostSwarmConfigAdapter();
		SwarmConfigMutator kitMutator = new SwarmConfigMutator(hostAdapter);
		int beforeBoxAdvert = GlobalConst.BoxAdvertNum;

		kitMutator.runWithMinimalLimits(20260808L, Map.of(HostSwarmConfigAdapter.KEY_BOX_ADVERT_NUM, 2), () -> {
			Assertions.assertEquals(2, GlobalConst.BoxAdvertNum, "Swarm 作用域内 GlobalConst.BoxAdvertNum 应压缩为 2");
		});

		Assertions.assertEquals(beforeBoxAdvert, GlobalConst.BoxAdvertNum, "Swarm 退出后必须无损恢复 GlobalConst.BoxAdvertNum");
	}

	@Test
	void testZeroBugKitExhaustiveFaultAndActorEvictionOnHost() {
		// 1. 桥接 HostPersistenceAndFaultAdapter 至 zero-bug-game-kit ExhaustiveFaultCampaign
		HostPersistenceAndFaultAdapter hostFaultAdapter = new HostPersistenceAndFaultAdapter();
		PersistenceAndFaultSpi bridgingSpi = new PersistenceAndFaultSpi() {
			@Override
			public byte[] encodeSnapshot(long entityId) {
				return hostFaultAdapter.encodeSnapshot(entityId);
			}

			@Override
			public void decodeAndVerifySnapshot(long entityId, byte[] rawBytes) {
				hostFaultAdapter.decodeAndVerifySnapshot(entityId, rawBytes);
			}

			@Override
			public int recordFaultCutPoints(Runnable scenario) {
				return hostFaultAdapter.recordFaultCutPoints(scenario);
			}

			@Override
			public void runWithFaultAt(int cutPointIndex, String faultKind, Runnable scenario) {
				try {
					hostFaultAdapter.runWithFaultAt(cutPointIndex, faultKind, scenario);
				} catch (Throwable t) {
					HostPersistenceAndFaultAdapter.InjectedCutPointFaultException hostEx =
							HostPersistenceAndFaultAdapter.findInjectedFaultInChain(t);
					if (hostEx != null) {
						throw new InjectedCutPointFaultException(
								hostEx.cutPointIndex(), hostEx.cutPointLabel(), hostEx.faultKind());
					}
					throw t;
				}
			}

			@Override
			public List<String> lastRecordedCutPointLabels() {
				return hostFaultAdapter.lastRecordedCutPointLabels();
			}
		};

		ExhaustiveFaultCampaign kitCampaign = new ExhaustiveFaultCampaign(bridgingSpi);
		long[] sender = new long[1];
		long[] receiver = new long[1];
		Set<String> applied = new java.util.LinkedHashSet<>();

		Runnable idempotentFlow = () -> {
			HostPersistenceAndFaultAdapter.executeAtCutPoint("DEBIT", () -> {
				if (applied.add("DEBIT")) {
					sender[0] -= 50L;
				}
			});
			HostPersistenceAndFaultAdapter.executeAtCutPoint("CREDIT", () -> {
				if (applied.add("CREDIT")) {
					receiver[0] += 50L;
				}
			});
		};

		ExhaustiveFaultCampaign.CampaignSummary summary = kitCampaign.runExhaustive(
				888L, 1L, HostPersistenceAndFaultAdapter.FAULT_COMMITTED_BUT_TIMEOUT,
				pass -> {
					sender[0] = 200L;
					receiver[0] = 200L;
					applied.clear();
				},
				idempotentFlow,
				idempotentFlow,
				() -> {
					Assertions.assertEquals(400L, sender[0] + receiver[0]);
					Assertions.assertEquals(150L, sender[0]);
					Assertions.assertEquals(250L, receiver[0]);
				});
		Assertions.assertEquals(2, summary.totalCutPoints());
		Assertions.assertEquals(2, summary.executedPasses());

		// 2. 验证 zero-bug-game-kit ActorEvictionCollisionHarness 跨节点驱逐对撞正反例
		ActorEvictionCollisionHarness harness = new ActorEvictionCollisionHarness();
		DeterministicEventScheduler schedSafe = new DeterministicEventScheduler(7001L, 1_780_000_000_000L);
		ActorEvictionCollisionHarness.EvictionCollisionResult ok =
				harness.runEvictionInFlightCollision(schedSafe, 900001L, 500L, 100L, 50L, true);
		Assertions.assertEquals(550L, ok.actualPersistedGold());

		DeterministicEventScheduler schedUnsafe = new DeterministicEventScheduler(7002L, 1_780_000_000_000L);
		QualityInvariantError err = Assertions.assertThrows(QualityInvariantError.class, () ->
				harness.runEvictionInFlightCollision(schedUnsafe, 900001L, 500L, 100L, 50L, false));
		Assertions.assertEquals(ActorEvictionCollisionHarness.CODE_ACTOR_EVICTION_INFLIGHT_CORRUPTION,
				err.getInvariantCode());
	}

	private static byte[] readClassBytes(Class<?> clazz) throws Exception {
		String resource = "/" + clazz.getName().replace('.', '/') + ".class";
		try (InputStream is = clazz.getResourceAsStream(resource)) {
			Assertions.assertNotNull(is, "找不到类字节码资源: " + resource);
			return is.readAllBytes();
		}
	}
}
