package cn.game.games.core.guard.arch;

/**
 * 静态字节码架构门禁规则标识枚举。
 */
public enum GuardRuleId {
	/** 禁止直接调用的系统时钟、裸随机、标准输出、私建线程或业务层 CompletableFuture 回调 */
	ARCH_FORBIDDEN_API,
	/** 全局单例处理器/管理器/服务不得持有可变非 final 实例字段 */
	ARCH_STATELESS_SINGLETON,
	/** 业务服不得直接引用跨服包下的有状态组件或本地单例管理器 */
	ARCH_CROSS_BOUNDARY,
	/** 持久化模块无参构造、DbEntity 有效 Mapper 绑定与独立表字段隔离约束 */
	ARCH_PERSISTENCE_WIRING,
	/** 生产业务代码不得引用 GM 调度器、测试助手或双轨验收引擎 */
	ARCH_PROD_TEST_ISOLATION
}
