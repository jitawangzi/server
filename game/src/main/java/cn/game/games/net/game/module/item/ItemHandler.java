package cn.game.games.net.game.module.item;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import cn.game.core.net.client.NetClient;
import cn.game.games.cache.entity.Player;
import cn.game.games.net.game.handler.GameBaseHandler;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.protocol.generated.config.ItemConfig;
import cn.game.protocol.generated.enume.EntryEffectEnum;
import cn.game.protocol.generated.manager.ItemManager;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.ItemMsg;
import cn.game.protocol.protobuf.ItemMsg.ItemSellRequest_0b000007;
import cn.game.protocol.protobuf.ItemMsg.ItemSellResponse_0b000008;
import cn.game.protocol.protobuf.ItemMsg.ItemUseInfo;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import cn.game.util.GameUtil;
import cn.game.util.Rnd;

/**
 * 道具处理器
 */
@Component
public class ItemHandler extends GameBaseHandler {

    @Override
    protected int getModule() {
        return 0x0b;
    }

    @Override
    protected void inititialize() {
        putInvoker(PbProtocol.ItemUseRequest_0b000003, this::use);
        putInvoker(PbProtocol.ItemSellRequest_0b000007, this::sell);
    }

    protected void use(NetClient client, Object message) {
        ItemMsg.ItemUseRequest_0b000003 req = (ItemMsg.ItemUseRequest_0b000003) message;
        ItemMsg.ItemUseResponse_0b000004.Builder resp = ItemMsg.ItemUseResponse_0b000004.newBuilder();
        List<ItemUseInfo> itemUseList = req.getItemUseList();
        Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());

        if (itemUseList.isEmpty()) {
            client.sendProtocol(resp, ErrorMsgEnum.request_parameter_error.getId());
            return;
        }

        // 第一阶段：只读全量校验配置、使用类型、参数边界并聚合重复 ID 总消耗，杜绝半提交与先扣后报错销毁道具
        List<ItemConfig> resolvedConfigs = new ArrayList<>(itemUseList.size());
        List<ItemUse> resolvedUses = new ArrayList<>(itemUseList.size());
        Map<Integer, Long> totalRequiredCounts = new HashMap<>();

        for (ItemUseInfo itemUseInfo : itemUseList) {
            int id = itemUseInfo.getId();
            int count = itemUseInfo.getCount();
            int param = itemUseInfo.getParam();
            if (count <= 0) {
                player.fail(ErrorMsgEnum.request_parameter_error);
            }
            player.checkClientRequestCount(count);
            ItemConfig item = ItemManager.instance().getNullable(id);
            if (item == null) {
                client.sendProtocol(resp, ErrorMsgEnum.config_data_not_found.getId());
                return;
            }
            ItemUse itemUse = ItemUse.valueOf(item.ItemType);
            if (itemUse == null) {
                client.sendProtocol(resp, ErrorMsgEnum.request_parameter_error.getId());
                return;
            }
            itemUse.validateParams(player, item, count, param);
            long aggregated = totalRequiredCounts.getOrDefault(id, 0L) + count;
            totalRequiredCounts.put(id, aggregated);
            resolvedConfigs.add(item);
            resolvedUses.add(itemUse);
        }

        for (Map.Entry<Integer, Long> entry : totalRequiredCounts.entrySet()) {
            if (player.getItemModule().getCount(entry.getKey()) < entry.getValue()) {
                client.sendProtocol(resp, ErrorMsgEnum.resource_not_enough.getId());
                return;
            }
        }

        // 第二阶段：全部前置条件已原子满足，按序扣道具并发放奖励
        for (int i = 0; i < itemUseList.size(); i++) {
            ItemUseInfo itemUseInfo = itemUseList.get(i);
            int id = itemUseInfo.getId();
            int count = itemUseInfo.getCount();
            int param = itemUseInfo.getParam();
            ItemConfig item = resolvedConfigs.get(i);
            ItemUse itemUse = resolvedUses.get(i);
            if (item.ItemType == 13) {
                // 手操卡有概率不消耗
                int entryEffectValue = player.getAttrModule().getEntryEffectValue(EntryEffectEnum.ReleaseFree);
                if (!Rnd.hit(entryEffectValue)) {
                    PlayerHelper.delResources(player, id, count, OpType.ItemOpen);
                }
            } else {
                PlayerHelper.delResources(player, id, count, OpType.ItemOpen);
            }
            List<RewardInfo> rewards = itemUse.use(player, id, count, param);
            resp.addAllReward(rewards);
        }
        client.sendProtocol(resp);
    }

    private void sell(NetClient client, Object message) {
        ItemSellRequest_0b000007 req = (ItemSellRequest_0b000007) message;
        List<Integer> idList = req.getIdList();
        List<Integer> countList = req.getCountList();
        ItemSellResponse_0b000008 defaultInstance = ItemSellResponse_0b000008.getDefaultInstance();
        Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());

        // 扣道具前统一完成列表长度、数量上下界、配置存在性、可分解性与乘法溢出校验，防止非法请求先扣货币或不可卖道具
        ItemConfig[] itemConfigs = preValidateSellBatch(player, idList, countList);
        if (itemConfigs == null) {
            client.sendProtocol(defaultInstance, ErrorMsgEnum.config_data_not_found.getId());
            return;
        }

        int[] transformIdAndCount = GameUtil.transformIdAndCount(idList, countList);
        PlayerHelper.delResources(player, transformIdAndCount, OpType.ItemSell);

        List<RewardInfo> rewards = new ArrayList<>();
        for (int i = 0; i < idList.size(); i++) {
            ItemConfig item = itemConfigs[i];
            int count = countList.get(i);
            List<RewardInfo> resources = PlayerHelper.addResources(player, item.Decompose[0], item.Decompose[1] * count, OpType.ItemSell);
            rewards.addAll(resources);
        }

        ItemSellResponse_0b000008.Builder resp = ItemSellResponse_0b000008.newBuilder();
        resp.addAllReward(rewards);

        client.sendProtocol(resp.build());
    }

    /**
     * 只读预检批量出售参数与分解配置；任一道具不存在于 {@link ItemManager} 时返回 {@code null} 以交由主入口回传配置缺失错误码。
     */
    private ItemConfig[] preValidateSellBatch(Player player, List<Integer> idList, List<Integer> countList) {
        if (idList.isEmpty() || idList.size() != countList.size()) {
            player.fail(ErrorMsgEnum.request_parameter_error);
        }
        ItemConfig[] configs = new ItemConfig[idList.size()];
        for (int i = 0; i < idList.size(); i++) {
            int count = countList.get(i);
            if (count <= 0) {
                player.fail(ErrorMsgEnum.request_parameter_error);
            }
            player.checkClientRequestCount(count);
            ItemConfig item = ItemManager.instance().getNullable(idList.get(i));
            if (item == null) {
                return null;
            }
            if (item.Decompose == null || item.Decompose.length != 2 || item.Decompose[0] <= 0 || item.Decompose[1] <= 0) {
                player.fail(ErrorMsgEnum.request_parameter_error);
            }
            long totalReward = (long) item.Decompose[1] * (long) count;
            if (totalReward <= 0L || totalReward > Integer.MAX_VALUE) {
                player.fail(ErrorMsgEnum.request_parameter_error);
            }
            configs[i] = item;
        }
        return configs;
    }
}
