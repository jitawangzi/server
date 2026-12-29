package cn.game.games.net.game.module.draw;

import java.util.AbstractMap.SimpleEntry;
import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Component;

import cn.game.core.net.client.NetClient;
import cn.game.games.cache.entity.Player;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.log.GameLogger;
import cn.game.games.net.game.handler.GameBaseHandler;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.module.shop.monthcard.MonthCardModule;
import cn.game.protocol.generated.config.DrawConfig;
import cn.game.protocol.generated.config.GlobalConst;
import cn.game.protocol.generated.config.ItemConfig;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.enume.InitialUI;
import cn.game.protocol.generated.manager.DrawManager;
import cn.game.protocol.generated.manager.HeroManager;
import cn.game.protocol.generated.manager.ItemManager;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.DrawMsg.DrawHeroInfoRequest_37000011;
import cn.game.protocol.protobuf.DrawMsg.DrawHeroInfoResponse_37000012;
import cn.game.protocol.protobuf.DrawMsg.DrawHeroRecruitRequest_37000015;
import cn.game.protocol.protobuf.DrawMsg.DrawHeroRecruitResponse_37000016;
import cn.game.protocol.protobuf.DrawMsg.DrawHeroRefreshRequest_37000013;
import cn.game.protocol.protobuf.DrawMsg.DrawHeroRefreshResponse_37000014;
import cn.game.protocol.protobuf.DrawMsg.DrawHeroWishRequest_37000005;
import cn.game.protocol.protobuf.DrawMsg.DrawHeroWishResponse_37000006;
import cn.game.protocol.protobuf.DrawMsg.DrawListRequest_37000001;
import cn.game.protocol.protobuf.DrawMsg.DrawListResponse_37000002;
import cn.game.protocol.protobuf.DrawMsg.DrawRequest_37000003;
import cn.game.protocol.protobuf.DrawMsg.DrawResponse_37000004;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import cn.game.util.DateUtil;
import cn.game.util.GameUtil;

@Component
public class DrawHandler extends GameBaseHandler {

    @Override
    protected int getModule() {
        return 0x37;
    }

    @Override
    protected void inititialize() {
        putInvoker(PbProtocol.DrawListRequest_37000001, this::page);
        putInvoker(PbProtocol.DrawRequest_37000003, this::draw);
        putInvoker(PbProtocol.DrawHeroWishRequest_37000005, this::heroWish);
        putInvoker(PbProtocol.DrawHeroInfoRequest_37000011, this::heroInfo);
        putInvoker(PbProtocol.DrawHeroRefreshRequest_37000013, this::heroRefresh);
        putInvoker(PbProtocol.DrawHeroRecruitRequest_37000015, this::heroRecruit);
    }

    private void page(NetClient client, Object message) {
        DrawListRequest_37000001 req = (DrawListRequest_37000001) message;
        DrawListResponse_37000002.Builder resp = DrawListResponse_37000002.newBuilder();
        Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
        if (!player.isFuncOpen(InitialUI.PleaseGod)) {
            client.sendProtocol(resp.build(), ErrorMsgEnum.func_not_open.getId());
            return;
        }
        if (DrawManager.instance().getNullable(req.getId()) == null) {
            client.sendProtocol(resp.build(), ErrorMsgEnum.request_parameter_error.getId());
            return;
        }
        DrawModule drawModule = player.getModule(DrawModule.class);
        resp.setDraw(drawModule.buildDrawInfo(req.getId()));
        client.sendProtocol(resp.build());
    }

    private void draw(NetClient client, Object message) {
        DrawRequest_37000003 req = (DrawRequest_37000003) message;
        DrawResponse_37000004.Builder resp = DrawResponse_37000004.newBuilder();
        long playerId = client.getPlayerId();
        int id = req.getId();
        DrawConfig drawConfig = DrawManager.instance().getNullable(id);
        if (drawConfig == null) {
            client.sendProtocol(resp.build(), ErrorMsgEnum.request_parameter_error.getId());
            return;
        }
        Player player = PlayerManager.getInstance().getPlayer(playerId);
        if (!player.isFuncOpen(InitialUI.getNullable(drawConfig.OpenLevel))) {
            client.sendProtocol(resp.build(), ErrorMsgEnum.func_not_open.getId());
            return;
        }
        // 非特例卡池若未配置有效随机掉落表，前置拦截，禁止扣费后异常吞资产
        if (id != 2 && id != 201 && id != 301 && drawConfig.DrawRandomId <= 0) {
            client.sendProtocol(resp.build(), ErrorMsgEnum.request_parameter_error.getId());
            return;
        }
        int countReq = req.getCount();
        if (countReq < 0) {
            client.sendProtocol(resp.build(), ErrorMsgEnum.request_parameter_error.getId());
            return;
        }
        DrawModule drawModule = player.getModule(DrawModule.class);
        boolean ten = req.getTen();
        boolean freeOnce = req.getFreeOnce();
        int drawCount = countReq > 0 ? countReq : ten ? 10 : 1;
        if (drawCount > GlobalConst.SpecialOfferGiftPackRaffle) {
            drawCount = GlobalConst.SpecialOfferGiftPackRaffle;
        }
        player.checkClientRequestCount(drawCount);

        List<SimpleEntry<Integer, Integer>> costEntries = new ArrayList<>();
        if (freeOnce) {
            // 免费单抽仅允许单次抽取，且必须卡池配置了免费次数并满足当日限额与冷却
            if (ten || drawCount != 1 || drawConfig.DrawAdvNum <= 0) {
                client.sendProtocol(resp.build(), ErrorMsgEnum.request_parameter_error.getId());
                return;
            }
            if (drawModule.getFreeDrawCount().getValue(id) >= drawConfig.DrawAdvNum) {
                client.sendProtocol(resp.build(), ErrorMsgEnum.request_parameter_error.getId());
                return;
            }
            if (drawConfig.DrawAdvNum == 1 && drawModule.getNextFreeTime(id) > 0) {
                client.sendProtocol(resp.build(), ErrorMsgEnum.request_parameter_error.getId());
                return;
            }
        } else {
            if (drawConfig.DrawConsumeId == null || drawConfig.DrawConsumeId.length < 2 || drawConfig.DrawConsumeId[1] <= 0) {
                client.sendProtocol(resp.build(), ErrorMsgEnum.request_parameter_error.getId());
                return;
            }
            int costItemId = drawConfig.DrawConsumeId[0];
            long costItemCountLong = (long) drawConfig.DrawConsumeId[1] * drawCount;
            if (costItemCountLong <= 0L || costItemCountLong > Integer.MAX_VALUE) {
                client.sendProtocol(resp.build(), ErrorMsgEnum.request_parameter_error.getId());
                return;
            }
            int costItemCount = (int) costItemCountLong;
            long ownedRaw = player.getGoodsModule(costItemId).getCount(costItemId);
            int count = ownedRaw > costItemCount ? costItemCount : (int) Math.max(0L, ownedRaw);
            if (count > 0) {
                costEntries.add(new SimpleEntry<>(costItemId, count));
            }
            if (count < costItemCount) {
                boolean useAnother = false;
                for (int[] consume : GlobalConst.GachaConsume) {
                    if (consume[0] == costItemId) {
                        long altCostLong = (long) consume[2] * (costItemCount - count);
                        if (altCostLong <= 0L || altCostLong > Integer.MAX_VALUE) {
                            client.sendProtocol(resp.build(), ErrorMsgEnum.request_parameter_error.getId());
                            return;
                        }
                        costEntries.add(new SimpleEntry<>(consume[1], (int) altCostLong));
                        useAnother = true;
                        break;
                    }
                }
                if (!useAnother) {
                    client.sendProtocol(resp.build(), ErrorMsgEnum.resource_not_enough.getId());
                    return;
                }
            }
            if (!PlayerHelper.isEnough(player, costEntries)) {
                client.sendProtocol(resp.build(), ErrorMsgEnum.resource_not_enough.getId());
                return;
            }
        }

        if (freeOnce) {
            player.fireAndHandleEvent(EventTypeEnum.WatchAds);
        } else {
            PlayerHelper.delResources(player, costEntries, OpType.Draw);
        }
        List<List<RewardInfo>> allRewards = drawModule.draw(id, drawCount, freeOnce);
        for (int i = 0; i < drawCount; i++) {
            player.fireAndHandleEvent(EventTypeEnum.Draw, 1, id);
        }
        resp.addAllRewards(allRewards.get(0));
        resp.addAllHeros(allRewards.get(1));
        resp.setDraw(drawModule.buildDrawInfo(id));
        client.sendProtocol(resp.build());
    }

    private void heroWish(NetClient client, Object message) {
        DrawHeroWishRequest_37000005 req = (DrawHeroWishRequest_37000005) message;
        int heroId = req.getHeroId();
        DrawHeroWishResponse_37000006 defaultInstance = DrawHeroWishResponse_37000006.getDefaultInstance();
        Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
        if (!player.isFuncOpen(InitialUI.PleaseGod)) {
            client.sendProtocol(defaultInstance, ErrorMsgEnum.func_not_open.getId());
            return;
        }
        boolean battlePass = player.getBattleModule().isBattlePass(GlobalConst.OrientationFree);
        MonthCardModule monthCardModule = player.getModule(MonthCardModule.class);
        if ((monthCardModule.getMonthCard(1) == null || monthCardModule.getMonthCard(2) == null) && !battlePass) {
            client.sendProtocol(defaultInstance, ErrorMsgEnum.condition_check_error.ID);
            return;
        }
        if (!GameUtil.contains(GlobalConst.DirectionalDraw, heroId) || HeroManager.instance().getNullable(heroId) == null) {
            client.sendProtocol(defaultInstance, ErrorMsgEnum.request_parameter_error.ID);
            return;
        }
        DrawModule drawModule = player.getModule(DrawModule.class);
        drawModule.setWishHeroId(heroId);
        client.sendProtocol(defaultInstance);
    }

    private void heroInfo(NetClient client, Object message) {
        DrawHeroInfoRequest_37000011 req = (DrawHeroInfoRequest_37000011) message;
        DrawHeroInfoResponse_37000012 defaultInstance = DrawHeroInfoResponse_37000012.getDefaultInstance();
        Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
        if (!player.isFuncOpen(InitialUI.PleaseGod)) {
            client.sendProtocol(defaultInstance, ErrorMsgEnum.func_not_open.getId());
            return;
        }
        DrawModule drawModule = player.getModule(DrawModule.class);
        HeroRecruit heroRecruit = drawModule.getHeroRecruit();
        heroRecruit.setPlayer(player);
        DrawHeroInfoResponse_37000012.Builder resp = DrawHeroInfoResponse_37000012.newBuilder();
        if (heroRecruit.checkRefresh()) {
            heroRecruit.refresh();
        }
        resp.setDrawHeroInfo(heroRecruit.buildDrawHeroInfo());
        client.sendProtocol(resp.build());
    }

    private void heroRefresh(NetClient client, Object message) {
        DrawHeroRefreshRequest_37000013 req = (DrawHeroRefreshRequest_37000013) message;
        DrawHeroRefreshResponse_37000014 defaultInstance = DrawHeroRefreshResponse_37000014.getDefaultInstance();
        Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
        if (!player.isFuncOpen(InitialUI.PleaseGod)) {
            client.sendProtocol(defaultInstance, ErrorMsgEnum.func_not_open.getId());
            return;
        }
        int clientGold = req.getGold();
        if (clientGold < 0) {
            client.sendProtocol(defaultInstance, ErrorMsgEnum.request_parameter_error.getId());
            return;
        }
        DrawModule drawModule = player.getModule(DrawModule.class);
        HeroRecruit heroRecruit = drawModule.getHeroRecruit();
        heroRecruit.setPlayer(player);
        if (!heroRecruit.isRecruited()) {
            // 新手未刷新固定池按满冷却计费，已进入冷却计时的池子仅在剩余秒数 > 0 时按向上取整分钟扣钻
            int remainSeconds = heroRecruit.notRefresh()
                    ? GlobalConst.GachaRefreshTime
                    : GlobalConst.GachaRefreshTime - (DateUtil.currentTimeSeconds() - heroRecruit.getHeroRefreshTime());
            if (remainSeconds > 0) {
                int minute = (remainSeconds - 1) / 60 + 1;
                if (clientGold < minute) {
                    client.sendProtocol(defaultInstance, ErrorMsgEnum.draw_refresh_gold.getId());
                    return;
                }
                PlayerHelper.delResources(player, Asset.diamond.ID, minute, OpType.DrawHeroRefresh);
            }
        }
        heroRecruit.refresh();

        DrawHeroRefreshResponse_37000014.Builder resp = DrawHeroRefreshResponse_37000014.newBuilder();
        resp.setDrawHeroInfo(heroRecruit.buildDrawHeroInfo());
        client.sendProtocol(resp.build());
    }

    private void heroRecruit(NetClient client, Object message) {
        DrawHeroRecruitRequest_37000015 req = (DrawHeroRecruitRequest_37000015) message;
        int multiple = req.getMultiple();
        DrawHeroRecruitResponse_37000016 defaultInstance = DrawHeroRecruitResponse_37000016.getDefaultInstance();
        Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
        if (!player.isFuncOpen(InitialUI.PleaseGod)) {
            client.sendProtocol(defaultInstance, ErrorMsgEnum.func_not_open.getId());
            return;
        }
        if (multiple <= 0 || multiple > 3) {
            client.sendProtocol(defaultInstance, ErrorMsgEnum.request_parameter_error.getId());
            return;
        }
        DrawModule drawModule = player.getModule(DrawModule.class);
        HeroRecruit heroRecruit = drawModule.getHeroRecruit();
        heroRecruit.setPlayer(player);
        // 校验多倍招募前置解锁条件，严禁未满 GachaTripleTime 越权开多倍
        if (multiple > 1 && heroRecruit.getRecruitCount() < GlobalConst.GachaTripleTime) {
            client.sendProtocol(defaultInstance, ErrorMsgEnum.condition_check_error.getId());
            return;
        }
        if (heroRecruit.getDrawHeroInPoolList().isEmpty()) {
            heroRecruit.initHeros();
        }
        List<Integer> recruitedPosList = heroRecruit.getRecruitedPosList();
        if (recruitedPosList.size() >= heroRecruit.getDrawHeroInPoolList().size()
                || recruitedPosList.size() >= GlobalConst.GachaConsume1.length) {
            heroRecruit.refresh();
            recruitedPosList = heroRecruit.getRecruitedPosList();
        }

        int times = recruitedPosList.size();
        int[] cost = GlobalConst.GachaConsume1[times];
        if (multiple > 1) {
            cost = GameUtil.arrayMultiple(cost, multiple);
        }
        // 先校验并扣除消耗，再变更招募倍数、偏好计数与池状态，确保扣费失败零脏写
        if (!PlayerHelper.isEnough(player, cost)) {
            client.sendProtocol(defaultInstance, ErrorMsgEnum.resource_not_enough.getId());
            return;
        }

        int pos;
        boolean recordHeroCount = false;
        // 仅新手首次且完全未招募时必中 pos=1；同一首次池后续抽取走未抽槽位随机，杜绝无限重抽 pos=1
        if (heroRecruit.notRefresh() && !heroRecruit.isRecruited()
                && heroRecruit.getDrawHeroInPoolList().size() > 1
                && heroRecruit.getDrawHeroInPoolList().get(1).getIsDraw() == 0) {
            pos = 1;
        } else {
            DrawHeroInPool picked = heroRecruit.pickRandomUndrawn();
            pos = picked.getPosition();
            recordHeroCount = true;
        }

        PlayerHelper.delResources(player, cost, OpType.DrawHero);

        heroRecruit.setMultiple(multiple);
        DrawHeroInPool item = heroRecruit.getDrawHeroInPoolList().get(pos);
        int id = item.getItemId();
        int count = Math.multiplyExact(item.getItemCount(), multiple);
        if (recordHeroCount) {
            heroRecruit.addDrawHeroCount(id);
        }

        DrawHeroRecruitResponse_37000016.Builder resp = DrawHeroRecruitResponse_37000016.newBuilder();
        List<RewardInfo> resources = PlayerHelper.addResources(player, id, count, OpType.DrawHero);
        resp.addAllItems(resources);
        heroRecruit.setIsDraw(pos);
        heroRecruit.setRecruitCount(heroRecruit.getRecruitCount() + 1);
        ItemConfig itemConfig1 = ItemManager.instance().get(id);
        if (itemConfig1.Quality >= GlobalConst.HeroRecruitQualityReflux) {
            heroRecruit.setNoHighQualityRecruitCount(0);
        } else {
            heroRecruit.setNoHighQualityRecruitCount(heroRecruit.getNoHighQualityRecruitCount() + 1);
        }

        boolean needRefresh = true;
        if (heroRecruit.getRecruitedPosList().size() < 3) {
            for (int i = 0; i < heroRecruit.getDrawHeroInPoolList().size(); i++) {
                DrawHeroInPool drawHeroInPool = heroRecruit.getDrawHeroInPoolList().get(i);
                if (drawHeroInPool.getIsDraw() == 0) {
                    ItemConfig itemConfig = ItemManager.instance().get(drawHeroInPool.getItemId());
                    if (itemConfig.Quality >= 4) {
                        needRefresh = false;
                        break;
                    }
                }
            }
        }
        if (needRefresh) {
            heroRecruit.refresh();
        }

        player.fireAndHandleEvent(EventTypeEnum.HeroRecruit);
        resp.setDrawHeroInfo(heroRecruit.buildDrawHeroInfo());
        client.sendProtocol(resp.build());
        GameLogger.recruit(player, id, count, multiple, cost[0], cost[1]);
    }
}
