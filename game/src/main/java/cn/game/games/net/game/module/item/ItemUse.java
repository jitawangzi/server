package cn.game.games.net.game.module.item;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import cn.game.games.cache.entity.Player;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.protocol.generated.config.ItemConfig;
import cn.game.protocol.generated.manager.ItemManager;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import cn.game.util.IndexedEnum;
import cn.game.util.IndexedEnumUtil;
import cn.game.util.Rnd;

public enum ItemUse implements IndexedEnum {
	HeroChoose(4) {
		@Override
		public void validateParams(Player player, ItemConfig itemConfig, int num, int param) {
			if (itemConfig.Para1 == null || param < 0 || param >= itemConfig.Para1.length) {
				player.fail(ErrorMsgEnum.request_parameter_error);
			}
			int[] option = itemConfig.Para1[param];
			if (option == null || option.length < 2 || option[0] <= 0 || option[1] <= 0) {
				player.fail(ErrorMsgEnum.request_parameter_error);
			}
			long totalCount = (long) option[1] * (long) num;
			if (totalCount <= 0L || totalCount > Integer.MAX_VALUE) {
				player.fail(ErrorMsgEnum.request_parameter_error);
			}
		}

		@Override
		public List<RewardInfo> use(Player player, int id, int num, int param) {
			ItemConfig itemConfig = ItemManager.instance().get(id);
			validateParams(player, itemConfig, num, param);
			int itemId = itemConfig.Para1[param][0];
			int itemCount = Math.multiplyExact(itemConfig.Para1[param][1], num);
			return PlayerHelper.addResources(player, itemId, itemCount, OpType.ItemChoose);
		}
	},
	RandomItem(7) {
		@Override
		public void validateParams(Player player, ItemConfig itemConfig, int num, int param) {
			if (itemConfig.Para == null || itemConfig.Para.length == 0) {
				player.fail(ErrorMsgEnum.request_parameter_error);
			}
		}

		@Override
		public List<RewardInfo> use(Player player, int id, int num, int param) {
			ItemConfig itemConfig = ItemManager.instance().get(id);
			validateParams(player, itemConfig, num, param);
			List<RewardInfo> retInfos = new ArrayList<>();
			for (int i = 0; i < num; i++) {
				int itemId = Rnd.randomInt(itemConfig.Para);
				List<RewardInfo> resources = PlayerHelper.addResources(player, itemId, 1, OpType.ItemOpen);
				retInfos.addAll(resources);
			}
			return retInfos;
		}
	},
	ShouCaoKa(13) {
		@Override
		public List<RewardInfo> use(Player player, int id, int num, int param) {
			return Collections.EMPTY_LIST;
		}
	};

	private final int index;

	private ItemUse(int index) {
		this.index = index;
	}

	@Override
	public int getIndex() {
		return index;
	}

	/**
	 * 扣道具前只读校验使用参数与乘法溢出，防止先扣道具后因越界参数或溢出中断导致资产静默销毁。
	 *
	 * @param player     目标玩家
	 * @param itemConfig 道具配置
	 * @param num        使用数量（已校验为正数）
	 * @param param      客户端透传参数
	 */
	public void validateParams(Player player, ItemConfig itemConfig, int num, int param) {
	}

	public abstract List<RewardInfo> use(Player player, int id, int num, int param);

	public static final List<ItemUse> lists = IndexedEnumUtil.toIndexes(ItemUse.values());

	public static ItemUse valueOf(int index) {
		return IndexedEnumUtil.valueOf(lists, index);
	}

}
