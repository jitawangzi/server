package cn.game.login.net.remote;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import cn.game.core.id.IdUtil;
import cn.game.login.cache.entity.User;
import cn.game.login.cache.entity.UserServer;
import cn.game.login.mapper.UserMapper;
import cn.game.login.mapper.UserServerMapper;
import cn.game.util.DateUtil;
import cn.game.util.SpringContextLoader;

@Component
public class LoginServerImpl implements LoginServerInterface {
	private static final Logger log = LoggerFactory.getLogger(LoginServerImpl.class);
	@Autowired
	private UserMapper userMapper;
	@Autowired
	private UserServerMapper userServerMapper;

	@Override
	public boolean isAvailable() {
		return false;
	}

	@Override
	public long getUid(String passportSessionId) {
		log.info("get uid");
		return 2;
	}

	@Override
	public long getUidByName(String name) {
		UserMapper mapper = SpringContextLoader.getContext().getBean(UserMapper.class);

		User user = new User();
		user.setUserType((byte) 1);
		user.setUsername(name);
		user.setChannelCode("A");
		user.setPass("");
		user.setCreateDate(DateUtil.nowDateStr());
		user.setCreateTime(DateUtil.nowTimeStr());
		user.setIsGm(false);
		user.setLoginDate(DateUtil.nowDateStr());
		user.setLoginTime(DateUtil.nowTimeStr());
		user.setDeviceUid("");
		mapper.insert(user);

		return user.getId();
	}

	@Override
	public boolean updateUserServer(String serverId, long userId, long playerId, String name, int level) {
		UserServer userServer = new UserServer();
		userServer.setId(IdUtil.getId());
		userServer.setPlayerId(playerId);
		userServer.setServerId(serverId);
		userServer.setUserId(userId);
		userServer.setPlayerName(name);
		userServer.setPlayerLevel(level);
		userServer.setUpdatedAt(DateUtil.nowDateObj());

		userServerMapper.insertOrUpdate(userServer);
		return true;
	}
}
