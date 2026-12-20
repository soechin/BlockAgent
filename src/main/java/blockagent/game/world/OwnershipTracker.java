package blockagent.game.world;


import blockagent.core.EventQueue;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import blockagent.game.Fmt;
import blockagent.core.Event;
import blockagent.core.OwnershipLedger;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * 把自己放的方塊記進所有權帳本。由 Mixin 和事件呼叫。
 * 掉落物撿到就是自己的，這裡只把物品事件轉給狩獵任務。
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

	/** 最近一次自己放出方塊的那一下：哪一格、客戶端預測放出什麼、哪個 tick。 */
	private record Attempt(BlockPos pos, Block block, long tick) {
	}

	private record AckWait(ClientLevel level, int sequence, long sentTick, CompletableFuture<Boolean> result) {
	}

	/** 帳本的鍵：維度加位置(C2)。 */
	private record Key(String dim, long pos) {
	}

	private final OwnershipLedger ledger;
	private final RuleGuard guard;
	private final LongSupplier tick;
	private final EventQueue events;
	private final Supplier<WorldEvents> taskEvents;
	private final Consumer<BlockPos> otherPlaced;
	private final Consumer<String> failureLog;
	/** 不分任務、一直都在的訂閱(反射用)；任務自己的訂閱跟著任務走。 */
	private final WorldEvents standing = new WorldEvents();
	private final Map<Key, Long> selfCaused = new HashMap<>();
	private final Map<BlockPos, Placement> placements = new HashMap<>();
	// 放置等到期限伺服器都沒回報的格子：客戶端的預測還留在畫面上，收到這一格的伺服器狀態才知道真假
	private final Set<BlockPos> unanswered = new HashSet<>();
	// 自己挖掉(客戶端預測)、還沒收到這一格伺服器狀態的格子：客戶端看到的是預測，原版的預測也一直留到伺服器的 ack 才結算。
	// 跨任務都留著(只在這裡記)，給之後的預檢分辨預測與實況；收到伺服器狀態或換世界才移除
	private final Set<BlockPos> unansweredBreaks = new HashSet<>();
	// 旁聽點擊格的第一筆更新，不佔用放置確認，也不影響所有權。
	private final Map<BlockPos, Placement> uses = new HashMap<>();
	private Attempt lastAttempt;
	private final List<AckWait> ackWaits = new ArrayList<>();
	private final Map<BlockPos, CommandChange> commandChanges = new HashMap<>();
	private boolean nextPathScaffold;
	private boolean wasDead;
	/** 死掉的那一 tick；等死亡訊息最多 10 tick 再送 died 事件。 */
	private long deathTick = -1;
	private BlockPos deathPos;
	/** 死的那一 tick 讀到的 keepInventory；讀不到(連線到別人的伺服器)是 null。 */
	private Boolean deathKeptInventory;
	private volatile String deathMessage;

	/**
	 * @param tick        現在是第幾 tick
	 * @param taskEvents  目前任務訂閱的世界事件
	 * @param otherPlaced 別人在某一格放了方塊時通知
	 * @param failureLog 右鍵失敗時記錄確認時序
	 */
	public OwnershipTracker(OwnershipLedger ledger, RuleGuard guard, LongSupplier tick, EventQueue events, Supplier<WorldEvents> taskEvents,
			Consumer<BlockPos> otherPlaced, Consumer<String> failureLog) {
		this.ledger = ledger;
		this.guard = guard;
		this.tick = tick;
		this.events = events;
		this.taskEvents = taskEvents;
		this.otherPlaced = otherPlaced;
		this.failureLog = failureLog;
	}

	/** 不分任務、一直都在的訂閱。 */
	public WorldEvents standing() {
		return standing;
	}

	private long now() {
		return tick.getAsLong();
	}

	/** 只記失敗的那一下；送出前遭拒不捏造封包時間，沒有回報也不當成確認。 */
	public void logFailure(String action, BlockPos pos, blockagent.core.result.Outcome outcome, long sent, Confirmation reply) {
		String timing = reply == null ? "confirm_sent=" + (sent < 0 ? "none" : sent) + " confirm_recv=none"
			: reply.logNote(null, null);
		failureLog.accept(action + " pos=" + Fmt.pos(pos) + " " + timing + " finished=" + now()
			+ " kind=" + outcome.kind() + " code=" + outcome.code() + " reason=" + outcome.reason());
	}

	/** 與伺服器回報配對的客戶端 tick。 */
	public long actionTick() {
		return now();
	}

	// ---- 方塊 ----

	/** useItemOn 成功放置方塊之後(不管是誰按的，都是同一個玩家)。門、床、高植物的另一格一起記。 */
	public void onPlaceAttempt(BlockPos pos, BlockState expected) {
		onPlaceAttempt(pos, expected, false);
	}

	/** 標記下一次緊接送出的放置動作是否為尋路順手墊腳(由 {@code PlaceBlock} 在點擊前後成對設清)。 */
	public void markNextPathScaffold(boolean pathScaffold) {
		this.nextPathScaffold = pathScaffold;
	}

	/** 目前送出的這一下放置是否由尋路墊腳發起。 */
	public boolean isPlacingPathScaffold() {
		return nextPathScaffold;
	}

	/** 同上，並記錄是否為尋路順手墊腳放置。 */
	public void onPlaceAttempt(BlockPos pos, BlockState expected, boolean pathScaffold) {
		String dim = RuleGuard.currentDim();
		expect(dim, pos, expected, pathScaffold);
		lastAttempt = new Attempt(pos.immutable(), expected.getBlock(), now());
		BlockPos second = RuleGuard.companionCell(expected, pos);
		if (second != null) expect(dim, second, expected, pathScaffold);
		taskEvents.get().selfPlaced(pos.immutable(), expected);
	}

	private void expect(String dim, BlockPos pos, BlockState expected, boolean pathScaffold) {
		finishPending(pos, "overwritten");
		ledger.expectPlacement(dim, pos.asLong(), RuleGuard.blockId(expected), now(), pathScaffold);
	}

	public boolean placementPending(BlockPos pos) {
		Placement pending = placements.get(pos);
		return pending != null && !pending.result().isDone();
	}

	/** 這一格還在等伺服器回報的放置；沒有就是 null。給被打斷後重來的動作接回先前送出的那一下。 */
	public CompletableFuture<Confirmation> pendingPlacement(BlockPos pos) {
		Placement pending = placements.get(pos);
		return pending == null || pending.result().isDone() ? null : pending.result();
	}

	/** 這一格先前的放置等到期限都沒有回報，之後也還沒收到伺服器的狀態：客戶端看到的仍是沒人確認的預測。 */
	public boolean placementUnanswered(BlockPos pos) {
		return unanswered.contains(pos);
	}

	/** 這一格先前自己挖掉(客戶端預測)，伺服器到現在都還沒回這一格：客戶端看到的空氣不一定是真的。 */
	public boolean breakUnanswered(BlockPos pos) {
		return unansweredBreaks.contains(pos);
	}

	/** 一般放置同樣等伺服器回報目標格，再將實際結果與確認時序送回工具呼叫。 */
	public CompletableFuture<Confirmation> confirmPlacement(ClientLevel level, BlockPos pos, Block expected) {
		finishPending(pos, "overwritten");
		var result = new CompletableFuture<Confirmation>();
		placements.put(pos.immutable(), new Placement(level, now(), expected, result));
		return result;
	}

	/**
	 * 這個 tick 剛按下去的右鍵如果在 {@code pos} 放出了方塊，等伺服器回報這一格是不是客戶端預測的那種方塊；
	 * 那一下沒有在這一格放出東西(例如打開了旁邊的容器)回傳 null。
	 */
	public CompletableFuture<Confirmation> confirmAttempt(ClientLevel level, BlockPos pos) {
		Attempt a = lastAttempt;
		if (a == null || a.tick() != now() || !a.pos().equals(pos)) return null;
		return confirmPlacement(level, pos, a.block());
	}

	public CompletableFuture<Confirmation> observeUse(ClientLevel level, BlockPos pos) {
		var result = new CompletableFuture<Confirmation>();
		Placement old = uses.put(pos.immutable(), new Placement(level, now(), null, result));
		if (old != null) old.result().complete(new Confirmation(null, old.sentTick(), now(), "overwritten"));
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
		if (guard.isOwned(level, pos, before)) {
			ledger.expectPlacement(RuleGuard.dim(level), pos.asLong(), RuleGuard.blockId(after), now());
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
		unanswered.remove(pos);
		unansweredBreaks.remove(pos);
		String dim = RuleGuard.dim(level);
		Placement use = uses.remove(pos);
		if (use != null) {
			boolean valid = use.level() == level && OwnershipLedger.withinConfirmationWindow(use.sentTick(), now());
			use.result().complete(new Confirmation(valid ? state : null, use.sentTick(), now(), valid ? "updated" : "expired"));
		}
		CommandChange command = commandChanges.get(pos);
		if (command != null && command.level() == level && now() <= command.deadline() && command.matches().test(state)) {
			commandChanges.remove(pos);
			if (state.isAir()) ledger.onSelfBroke(dim, pos.asLong());
			else markOwned(pos, state);
			command.confirmed().accept(pos);
			return;
		}
		long p = pos.asLong();
		Long t = selfCaused.get(new Key(dim, p));
		boolean self = t != null && now() - t <= 40;
		String blockId = RuleGuard.blockId(state);
		// 自己種的藤蔓掛果、竹筍長成竹子：同一株，仍是自己的
		boolean grew = blockagent.core.world.CropTable.samePlant(ledger.ownedBlockId(dim, p), blockId);
		boolean confirmed = ledger.onBlockUpdate(dim, p, blockId, state.isAir(), now(), self || grew);
		if (!confirmed && !self && !grew && !state.isAir()) otherPlaced.accept(pos);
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
		unansweredBreaks.add(pos.immutable());
		selfCaused.put(new Key(dim, p), now());
		ledger.onSelfBroke(dim, p);
		taskEvents.get().selfBroke(pos, before);
	}

	/** 這一格自己的尋路墊腳要留下來當正式放置(見 {@link OwnershipLedger#keepAsFormal})；不是墊腳回 false。 */
	public boolean keepAsFormal(BlockPos pos) {
		return ledger.keepAsFormal(RuleGuard.currentDim(), pos.asLong());
	}

	/** 自己標記為擁有(例如自己把天然泥土鋤成耕地)。 */
	public void markOwned(BlockPos pos, BlockState state) {
		String dim = RuleGuard.currentDim();
		long p = pos.asLong();
		ledger.expectPlacement(dim, p, RuleGuard.blockId(state), now());
		ledger.onBlockUpdate(dim, p, RuleGuard.blockId(state), state.isAir(), now(), true);
	}

	// ---- 掉落物(撿到就是自己的) ----

	public void onEntityLoad(Entity e) {
		if (e instanceof ItemEntity item) {
			taskEvents.get().itemSpawned(item);
			standing.itemSpawned(item);
		}
	}

	/** 伺服器告訴我們有人撿起了物品(ClientboundTakeItemEntityPacket，實體還沒被移除)。 */
	public void onTakeItem(int itemEntityId, int playerId, int amount) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.player == null || mc.level == null || playerId != mc.player.getId()) return;
		if (!(mc.level.getEntity(itemEntityId) instanceof ItemEntity ie) || ie.getItem().isEmpty()) return; // 經驗球等
		int n = Math.max(1, amount);
		taskEvents.get().itemPickedUp(ie, n);
		standing.itemPickedUp(ie, n);
	}

	/** ClientboundPlayerCombatKillPacket：自己的死亡訊息，例如「Steve was shot by Skeleton」。 */
	public void onDeathMessage(String message) {
		deathMessage = message;
	}

	// ---- tick ----

	/** 換世界時清掉上個世界留下的暫存狀態，免得把舊世界的 died 事件帶過來。 */
	public void reset() {
		long t = now();
		unanswered.clear();
		unansweredBreaks.clear();
		selfCaused.clear();
		placements.values().forEach(p -> p.result().complete(new Confirmation(null, p.sentTick(), t, "reset")));
		placements.clear();
		uses.values().forEach(p -> p.result().complete(new Confirmation(null, p.sentTick(), t, "reset")));
		uses.clear();
		ackWaits.forEach(w -> w.result().complete(false));
		ackWaits.clear();
		commandChanges.clear();
		wasDead = false;
		deathTick = -1;
		deathPos = null;
		deathKeptInventory = null;
		deathMessage = null;
	}

	public void tick(Minecraft mc) {
		long t = now();
		ledger.expireTick(t);
		selfCaused.values().removeIf(v -> t - v > 40);
		placements.forEach((pos, p) -> {
			if (p.level() == mc.level && p.expected() != null && !OwnershipLedger.withinConfirmationWindow(p.sentTick(), t)) unanswered.add(pos);
		});
		expire(placements, mc.level, t);
		expire(uses, mc.level, t);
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
			deathKeptInventory = keepsInventory(mc);
		}
		wasDead = dead;
		if (deathTick >= 0 && (deathMessage != null || t - deathTick >= 10)) {
			var kv = blockagent.core.result.Kv.of().put("pos", Fmt.pos(deathPos));
			if (deathMessage != null && !deathMessage.isBlank()) kv.quoted("cause", deathMessage);
			events.add("died", Event.Level.URGENT, kv + " | " + droppedNote(deathKeptInventory));
			deathTick = -1;
			deathKeptInventory = null;
			deathMessage = null;
		}
	}

	/**
	 * 這個世界死了會不會掉東西：只有整合伺服器(單人、自己開的區網)讀得到遊戲規則，連到別人的伺服器時客戶端拿不到，回傳 null。
	 * 原版(javap 26.3)：{@code Player.dropEquipment} 在 {@code GameRules.KEEP_INVENTORY} 關著時才 {@code inventory.dropAll()}，
	 * {@code getBaseExperienceReward} 開著時不掉經驗，{@code ServerPlayer.restoreFrom} 開著時把背包與經驗帶到重生後的玩家；
	 * {@code ServerLevel.getGameRules} 讀的是 {@code MinecraftServer.getGameRules}。規則表歸伺服器執行緒，這裡在 client thread 讀一個值：
	 * 只有剛好同時被 {@code /gamerule} 改掉時會讀到舊值，代價是這一則事件說錯。
	 */
	private static Boolean keepsInventory(Minecraft mc) {
		IntegratedServer server = mc.getSingleplayerServer();
		return server == null ? null : server.getGameRules().get(GameRules.KEEP_INVENTORY);
	}

	/** died 事件說東西在哪：照 keepInventory 說掉在死亡地點或留在身上，不知道時照實說。 */
	private static String droppedNote(Boolean keptInventory) {
		if (keptInventory == null) return "items dropped there unless the server keeps inventory (keepInventory unknown); check inventory after respawn";
		return keptInventory ? "inventory and xp kept (keepInventory on); nothing dropped" : "items were dropped there";
	}

	private static void expire(Map<BlockPos, Placement> pending, ClientLevel level, long t) {
		var it = pending.values().iterator();
		while (it.hasNext()) {
			Placement p = it.next();
			if (p.level() != level || !OwnershipLedger.withinConfirmationWindow(p.sentTick(), t)) {
				it.remove();
				p.result().complete(new Confirmation(null, p.sentTick(), t, p.level() == level ? "timeout" : "reset"));
			}
		}
	}
}
