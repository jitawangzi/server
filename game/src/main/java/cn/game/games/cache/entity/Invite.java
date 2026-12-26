package cn.game.games.cache.entity;

import cn.game.games.cache.base.DbEntity;
import java.io.Serializable;

public class Invite implements Serializable, DbEntity {

	/**
	 * @mbg.generated
	 */
	private long id;
	/**
	 * 邀请者的角色id
	 * @mbg.generated
	 */
	private long playerId;
	/**
	 * 被邀请者玩家id
	 * @mbg.generated
	 */
	private long dstPid;
	/**
	 * @mbg.generated
	 */
	private static final long serialVersionUID = 1L;

	/**
	 * @mbg.generated
	 */
	public long getId() {
		return id;
	}

	/**
	 * @mbg.generated
	 */
	public void setId(long id) {
		this.id = id;
	}

	/**
	 * @mbg.generated
	 */
	public long getPlayerId() {
		return playerId;
	}

	/**
	 * @mbg.generated
	 */
	public void setPlayerId(long playerId) {
		this.playerId = playerId;
	}

	/**
	 * @mbg.generated
	 */
	public long getDstPid() {
		return dstPid;
	}

	/**
	 * @mbg.generated
	 */
	public void setDstPid(long dstPid) {
		this.dstPid = dstPid;
	}

	/**
	 * @mbg.generated
	 */
	@Override
	public Class<?> getMapperClass() {
		return cn.game.games.net.data.mapper.InviteMapper.class;
	}

	/**
	 * @mbg.generated
	 */
	@Override
	public Object primaryKey() {
		return id;
	}

	@Override
	public long ownerId() {
		return playerId;
	}
}