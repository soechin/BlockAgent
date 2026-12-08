package blockagent.game.world;


import blockagent.game.Agent;
import blockagent.game.Fmt;
import blockagent.core.Event;
import blockagent.core.OwnershipLedger;
import blockagent.game.tasks.combat.HuntTask;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * 把自己放的方塊記進所有權帳本(docs/SPEC.md S7.4)。由 Mixin 和事件呼叫。
 * 掉落物撿到就是自己的(S7.6)，這裡只把物品事件轉給狩獵任務。
 */
public final class OwnershipTracker {
	/** 方塊放置或切換的伺服器確認結果，保留發送與收到 tick 供事後重建延遲或覆蓋。 */
	public record Confirmation(BlockState state, long sentTick, long receivedTick, String outcome) {
		public String logNote(String overrideOutcome, BlockState expected) {
			String out = overrideOutcome == null ? outcome : overrideOutcome;
			StringBuilder sb = new StringBuilder();
			sb.append("confirm_sent=").append(sentTick)
				.append(" confirm_recv=").append(receivedTick)
				.append(" confirm_outcome=").append(out);
			if (state != null) sb.append(" confirm_state=").append(RuleGuard.shortId(state));
			if (expected != null) sb.append(" expected=").append(RuleGuard.shortId(expected));
			return sb.toString();
		}
	}

	private record CommandChange(ClientLevel level, Predicate<BlockState> matches, long deadline, Consumer<BlockPos> confirmed) {
	}

	private record Placement(ClientLevel level, long sentTick, Block expected, CompletableFuture<Confirmation> result) {
	}

	private record AckWait(ClientLevel level, int sequence, long sentTick, CompletableFuture<Boolean> result) {
	}

	/** 帳本的鍵：維度加位置(C2)。 */
	private record Key(String dim, long pos) {
	}

	private final Agent agent;
	private final Map<Key, Long> selfCaused = new HashMap<>();
	private final Map<BlockPos, Placement> placements = new HashMap<>();
	private final List<AckWait> ackWaits = new ArrayList<>();
	private final Map<BlockPos, CommandChange> commandChanges = new HashMap<>();
	private boolean wasDead;
	/** 死掉的那一 tick；等死亡訊息最多 10 tick 再送 died 事件。 */
	private long deathTick = -1;
	private BlockPos deathPos;
	private volatile String deathMessage;

	public OwnershipTracker(Agent agent) {
		this.agent = agent;
	}

	private long now() {
		return agent.tick();
	}

	// ---- 方塊 ----

	/** useItemOn 成功放置方塊之後(不管是誰按的，都是同一個玩家)。門、床、高植物的另一格一起記(H3)。 */
	public void onPlaceAttempt(BlockPos pos, BlockState expected) {
		onPlaceAttempt(pos, expected, false);
	}

	/** 同上，並記錄是否為 Baritone 尋路順手墊腳放置。 */
	public void onPlaceAttempt(BlockPos pos, BlockState expected, boolean pathScaffold) {
		String dim = RuleGuard.currentDim();
		expect(dim, pos, expected, pathScaffold);
		BlockPos second = RuleGuard.companionCell(expected, pos);
		if (second != null) expect(dim, second, expected, pathScaffold);
		agent.tasks.onSelfPlaced(pos.immutable(), expected);
	}

	private void expect(String dim, BlockPos pos, BlockState expected, boolean pathScaffold) {
		finishPending(pos, "overwritten");
		agent.ledger.expectPlacement(dim, pos.asLong(), RuleGuard.blockId(expected), now(), pathScaffold);
	}

	public boolean placementPending(BlockPos pos) {
		Placement pending = placements.get(pos);
		return pending != null && !pending.result().isDone();
	}

	/** 一般放置同樣等伺服器回報目標格，再將實際結果與確認時序送回工具呼叫。 */
	public CompletableFuture<Confirmation> confirmPlacement(ClientLevel level, BlockPos pos, Block expected) {
		finishPending(pos, "overwritten");
		var result = new CompletableFuture<Confirmation>();
		placements.put(pos.immutable(), new Placement(level, now(), expected, result));
		return result;
	}

	public CompletableFuture<Confirmation> confirmBlockUpdate(ClientLevel level, BlockPos pos) {
		return confirmPlacement(level, pos, null);
	}

	/** 等伺服器回傳指定預測序列號的 ack(同 tick 的方塊與背包同步皆已到達，逾時或換世界回傳 false)。 */
	public CompletableFuture<Boolean> confirmBlockChangedAck(ClientLevel level, int sequence) {
		var result = new CompletableFuture<Boolean>();
		ackWaits.add(new AckWait(level, sequence, now(), result));
		return result;
	}

	/** 收到伺服器的 ClientboundBlockChangedAckPacket。 */
	public void onBlockChangedAck(ClientLevel level, int sequence) {
		if (level != Minecraft.getInstance().level) return;
		var it = ackWaits.iterator();
		while (it.hasNext()) {
			AckWait w = it.next();
			if (w.level() == level && sequence >= w.sequence()) {
				it.remove();
				w.result().complete(true);
			}
		}
	}

	private void finishPending(BlockPos pos, String outcome) {
		Placement p = placements.remove(pos);
		if (p != null) p.result().complete(new Confirmation(null, p.sentTick(), now(), outcome));
	}

	/** 記住自己對既有方塊的轉換，只接受伺服器回傳的預期種類。 */
	public void expectOwnedChange(ClientLevel level, BlockPos pos, BlockState before, BlockState after) {
		if (agent.guard.isOwned(level, pos, before)) {
			agent.ledger.expectPlacement(RuleGuard.dim(level), pos.asLong(), RuleGuard.blockId(after), now());
		}
	}

	/** 已送出指令的格子也等伺服器更新才變更所有權。 */
	public void expectCommandChange(ClientLevel level, BlockPos pos, Block material, long deadline, Consumer<BlockPos> confirmed) {
		expectCommandChange(level, pos, state -> state.is(material), deadline, confirmed);
	}

	public void expectCommandChange(ClientLevel level, BlockPos pos, Predicate<BlockState> matches, long deadline, Consumer<BlockPos> confirmed) {
		commandChanges.put(pos, new CommandChange(level, matches, deadline, confirmed));
	}

	/** 收到伺服器確認的方塊狀態。 */
	public void onServerBlockState(ClientLevel level, BlockPos pos, BlockState state) {
		if (level != Minecraft.getInstance().level) return;
		String dim = RuleGuard.dim(level);
		CommandChange command = commandChanges.get(pos);
		if (command != null && command.level() == level && now() <= command.deadline() && command.matches().test(state)) {
			commandChanges.remove(pos);
			if (state.isAir()) agent.ledger.onSelfBroke(dim, pos.asLong());
			else markOwned(pos, state);
			command.confirmed().accept(pos);
			return;
		}
		long p = pos.asLong();
		Long t = selfCaused.get(new Key(dim, p));
		boolean self = t != null && now() - t <= 40;
		String blockId = RuleGuard.blockId(state);
		// 自己種的藤蔓掛果、竹筍長成竹子：同一株，仍是自己的
		boolean grew = blockagent.game.tasks.gather.HarvestTask.samePlant(agent.ledger.ownedBlockId(dim, p), blockId);
		boolean confirmed = agent.ledger.onBlockUpdate(dim, p, blockId, state.isAir(), now(), self || grew);
		if (!confirmed && !self && !grew && !state.isAir()) agent.observation.onOtherPlaced(pos);
		Placement placement = placements.get(pos);
		if (placement != null && placement.level() == level) {
			if (!OwnershipLedger.withinConfirmationWindow(placement.sentTick(), now())) {
				finishPending(pos, "timeout");
			} else {
				placements.remove(pos);
				boolean matching = placement.expected() == null || state.is(placement.expected());
				boolean accepted = matching && (placement.expected() == null || confirmed);
				placement.result().complete(new Confirmation(matching && !accepted ? null : state,
					placement.sentTick(), now(), accepted ? "updated" : "mismatch"));
			}
		}
	}

	/** 自己挖掉一格(客戶端預測成功)。 */
	public void onSelfBroke(BlockPos pos, BlockState before) {
		String dim = RuleGuard.currentDim();
		long p = pos.asLong();
		finishPending(pos, "overwritten");
		selfCaused.put(new Key(dim, p), now());
		agent.ledger.onSelfBroke(dim, p);
		agent.tasks.onSelfBroke(pos, before);
	}

	/** 自己標記為擁有(例如自己把天然泥土鋤成耕地)。 */
	public void markOwned(BlockPos pos, BlockState state) {
		String dim = RuleGuard.currentDim();
		long p = pos.asLong();
		agent.ledger.expectPlacement(dim, p, RuleGuard.blockId(state), now());
		agent.ledger.onBlockUpdate(dim, p, RuleGuard.blockId(state), state.isAir(), now(), true);
	}

	// ---- 掉落物(S7.6：撿到就是自己的) ----

	public void onEntityLoad(Entity e) {
		if (e instanceof ItemEntity item) {
			if (agent.tasks.current() instanceof HuntTask hunt) hunt.onItemSpawn(item);
			if (agent.tasks.current() instanceof blockagent.game.tasks.entity.BarterTask barter) barter.onItemSpawn(item);
			if (agent.tasks.current() instanceof blockagent.game.tasks.entity.LivestockTask livestock) livestock.onItemSpawn(item);
			if (agent.tasks.current() instanceof blockagent.game.tasks.entity.UseEntityTask use) use.onItemSpawn(item);
			agent.reflexes.onItemSpawn(item);
		}
	}

	/** 伺服器告訴我們有人撿起了物品(ClientboundTakeItemEntityPacket，實體還沒被移除)。 */
	public void onTakeItem(int itemEntityId, int playerId, int amount) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.player == null || mc.level == null || playerId != mc.player.getId()) return;
		if (!(mc.level.getEntity(itemEntityId) instanceof ItemEntity ie) || ie.getItem().isEmpty()) return; // 經驗球等
		int n = Math.max(1, amount);
		if (agent.tasks.current() instanceof HuntTask hunt) hunt.onItemPickedUp(ie, n);
		if (agent.tasks.current() instanceof blockagent.game.tasks.entity.BarterTask barter) barter.onItemPickedUp(ie, n);
		if (agent.tasks.current() instanceof blockagent.game.tasks.entity.LivestockTask livestock) livestock.onItemPickedUp(ie, n);
		if (agent.tasks.current() instanceof blockagent.game.tasks.entity.UseEntityTask use) use.onItemPickedUp(ie, n);
		agent.reflexes.onItemPickedUp(ie, n);
	}

	/** ClientboundPlayerCombatKillPacket：自己的死亡訊息，例如「Steve was shot by Skeleton」。 */
	public void onDeathMessage(String message) {
		deathMessage = message;
	}

	// ---- tick ----

	/** 換世界時清掉上個世界留下的暫存狀態，免得把舊世界的 died 事件帶過來(M5)。 */
	public void reset() {
		long t = now();
		selfCaused.clear();
		placements.values().forEach(p -> p.result().complete(new Confirmation(null, p.sentTick(), t, "reset")));
		placements.clear();
		ackWaits.forEach(w -> w.result().complete(false));
		ackWaits.clear();
		commandChanges.clear();
		wasDead = false;
		deathTick = -1;
		deathPos = null;
		deathMessage = null;
	}

	public void tick(Minecraft mc) {
		long t = now();
		agent.ledger.expireTick(t);
		selfCaused.values().removeIf(v -> t - v > 40);
		var it = placements.values().iterator();
		while (it.hasNext()) {
			Placement p = it.next();
			if (p.level() != mc.level || !OwnershipLedger.withinConfirmationWindow(p.sentTick(), t)) {
				it.remove();
				p.result().complete(new Confirmation(null, p.sentTick(), t, p.level() == mc.level ? "timeout" : "reset"));
			}
		}
		var ackIt = ackWaits.iterator();
		while (ackIt.hasNext()) {
			AckWait w = ackIt.next();
			if (w.level() != mc.level || !OwnershipLedger.withinConfirmationWindow(w.sentTick(), t)) {
				ackIt.remove();
				w.result().complete(false);
			}
		}
		commandChanges.values().removeIf(p -> p.level() != mc.level || t > p.deadline());

		boolean dead = mc.player.isDeadOrDying();
		if (dead && !wasDead) {
			deathTick = t;
			deathPos = mc.player.blockPosition();
		}
		wasDead = dead;
		if (deathTick >= 0 && (deathMessage != null || t - deathTick >= 10)) {
			var kv = blockagent.mcp.Kv.of().put("pos", Fmt.pos(deathPos));
			if (deathMessage != null && !deathMessage.isBlank()) kv.quoted("cause", deathMessage);
			agent.events.add("died", Event.Level.URGENT, kv + " | items were dropped there");
			deathTick = -1;
			deathMessage = null;
		}
	}
}
