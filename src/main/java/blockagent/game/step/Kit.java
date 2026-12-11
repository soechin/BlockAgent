package blockagent.game.step;

import blockagent.Config;
import blockagent.game.world.Carryover;
import java.util.function.BooleanSupplier;
import blockagent.core.EventQueue;
import blockagent.core.body.Channel;
import blockagent.core.body.Claims;
import blockagent.game.ActionLog;
import blockagent.game.act.ArcheryLog;
import blockagent.game.act.Attack;
import blockagent.game.act.Body;
import blockagent.game.act.FillCommands;
import blockagent.game.act.Hands;
import blockagent.game.act.Occupancy;
import blockagent.game.nav.Nav;
import blockagent.game.nav.Walks;
import blockagent.game.scan.BlazeWatch;
import blockagent.game.scan.BurnEdges;
import blockagent.game.scan.DangerZones;
import blockagent.game.scan.Observation;
import blockagent.game.scan.SwingWatch;
import blockagent.game.world.OwnershipTracker;
import blockagent.game.world.RuleGuard;
import net.minecraft.client.Minecraft;

import java.util.Set;
import java.util.function.LongSupplier;

/**
 * 做事用的那一組底座：身體的出口、導航、規矩與紀錄。任務、戰鬥與反射拿到的是這一份，
 * 拿不到任務排程、反射仲裁、工具、MCP 與畫面。
 */
public final class Kit {
	private final LongSupplier tick;
	private final BooleanSupplier userLooking;
	public final Config config;
	/** 身體的通道(移動、視角、手)現在讓給誰。 */
	public final Claims claims;
	public final Body body;
	public final Hands hands;
	/** 不可打斷的動作宣告的佔用。 */
	public final Occupancy busy;
	public final Attack attack;
	public final ArcheryLog archery;
	public final FillCommands fills;
	public final Nav nav;
	public final Walks walks;
	public final RuleGuard guard;
	public final OwnershipTracker tracker;
	public final ActionLog log;
	public final EventQueue events;
	public final Observation observation;
	/** 尋路要繞開的怪物範圍。 */
	public final DangerZones danger;
	public final BurnEdges burnEdges;
	public final BlazeWatch blazeWatch;
	public final SwingWatch swingWatch;
	/** 這個世界裡任務之間留下來的東西。 */
	public final Carryover carry;

	/**
	 * @param tick        現在是第幾 tick
	 * @param userLooking 使用者正在動視角(接手的徵兆)
	 */
	public Kit(LongSupplier tick, Config config, Claims claims, Body body, Hands hands, Occupancy busy, Attack attack, ArcheryLog archery, FillCommands fills,
			Nav nav, Walks walks, RuleGuard guard, OwnershipTracker tracker, ActionLog log, EventQueue events, Observation observation,
			DangerZones danger, BurnEdges burnEdges, BlazeWatch blazeWatch, SwingWatch swingWatch, Carryover carry, BooleanSupplier userLooking) {
		this.tick = tick;
		this.config = config;
		this.carry = carry;
		this.userLooking = userLooking;
		this.claims = claims;
		this.body = body;
		this.hands = hands;
		this.busy = busy;
		this.attack = attack;
		this.archery = archery;
		this.fills = fills;
		this.nav = nav;
		this.walks = walks;
		this.guard = guard;
		this.tracker = tracker;
		this.log = log;
		this.events = events;
		this.observation = observation;
		this.danger = danger;
		this.burnEdges = burnEdges;
		this.blazeWatch = blazeWatch;
		this.swingWatch = swingWatch;
	}

	public long tick() {
		return tick.getAsLong();
	}

	/** 使用者正在動視角(接手的徵兆)。 */
	public boolean userLooking() {
		return userLooking.getAsBoolean();
	}

	/** 換人接手：收掉這些通道上還按著的東西(腳含導航的目標與移動鍵，手是使用鍵)。 */
	public void handOver(Minecraft mc, Set<Channel> channels) {
		if (channels.contains(Channel.MOVE)) {
			walks.release();
			body.handOver(mc);
		}
		if (channels.contains(Channel.HANDS)) hands.handOver(mc);
	}
}
