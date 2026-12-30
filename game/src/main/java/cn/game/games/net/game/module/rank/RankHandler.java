package cn.game.games.net.game.module.rank;

import org.springframework.stereotype.Component;

import cn.game.core.net.client.NetClient;
import cn.game.games.cache.entity.Player;
import cn.game.games.net.game.handler.GameBaseHandler;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.protocol.generated.enume.RankType;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.RankMsg.RankInfo;
import cn.game.protocol.protobuf.RankMsg.RankListRequest_35000001;
import cn.game.protocol.protobuf.RankMsg.RankListResponse_35000002;

@Component
public class RankHandler extends GameBaseHandler {

	@Override
	protected int getModule() {
		return 0x35;
	}

	@Override
	protected void inititialize() {
		putInvoker(PbProtocol.RankListRequest_35000001, this::list);
	}

	private void list(NetClient client, Object message) {
		RankListRequest_35000001 req = (RankListRequest_35000001) message;
		int type = req.getType();
		int page = req.getPage();
		int pageSize = req.getPageSize();

		RankListResponse_35000002 defaultInstance = RankListResponse_35000002.getDefaultInstance();
		RankType rankType = RankType.getNullable(type);
		if (rankType == null || page < 1 || pageSize <= 0 || pageSize > 100) {
			client.sendProtocol(defaultInstance, ErrorMsgEnum.request_parameter_error.ID);
			return;
		}
		long endOffset = (long) (page - 1) * pageSize + pageSize - 1L;
		if (endOffset > Integer.MAX_VALUE) {
			client.sendProtocol(defaultInstance, ErrorMsgEnum.request_parameter_error.ID);
			return;
		}
		RankListResponse_35000002.Builder resp = RankListResponse_35000002.newBuilder();
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		RankInfo rankInfo = RankHelper.getRankInfo(player, rankType, page, pageSize);
		resp.setRankInfo(rankInfo);
		client.sendProtocol(resp.build());
	}
}
