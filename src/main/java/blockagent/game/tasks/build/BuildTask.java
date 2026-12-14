package blockagent.game.tasks.build;


import blockagent.core.OwnershipLedger;
import blockagent.game.step.Kit;
import blockagent.game.world.TaskPolicy;
import blockagent.game.world.WorkSite;
import blockagent.core.result.Outcome;
import blockagent.game.step.RemoveScaffold;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.step.WalkTo;
import blockagent.game.step.Step;
import blockagent.game.act.BreakBlock;
import blockagent.game.nav.Goals;
import blockagent.game.nav.Nav;
import blockagent.core.nav.PathRules;
import java.util.function.Predicate;
import blockagent.game.scan.Reach;
import blockagent.game.tasks.Task;
import blockagent.core.world.BlueprintPlanner;
import blockagent.core.StuckPolicy;
import blockagent.game.scan.BuildTarget;
import blockagent.game.world.Creative;
import blockagent.game.Inv;
import blockagent.game.world.OwnershipTracker.Confirmation;
import blockagent.game.world.RuleGuard;
import blockagent.core.result.ErrorCode;
import blockagent.game.scan.Sense;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * 蓋牆或藍圖(統一由 {@link BlueprintPlacer} 逐格施工，僅以 Baritone 負責點對點尋路移動)。
 * 開始蓋之前，先由上往下清掉擋在位置上的天然花草、藍圖要換掉的天然方塊與舊設計(每一格等伺服器回送才算清掉)，生存模式挖完撿起掉落物；
 * 施工期間(生存與創造)記錄所有自家墊腳方塊，完工、失敗或逾時前由上往下拆掉，最後裝門。
 */
public final class BuildTask extends Task {
	private final String what;
	private final BlockPos origin;
	private final int sx, sy, sz;
	private final Map<BlockPos, BuildTarget> targets; // 絕對座標，依 (y,x,z) 排序；挖不掉的格子會移除(僅在 client thread 讀寫)
	private final Set<BlockPos> protectedCells;
	/** 藍圖裡要保持空著(不能墊鷹架)的格子。 */
	private final Set<BlockPos> forbiddenScaffolds = new HashSet<>();
	/** 設計裡要擺方塊或裝門的格子，不准拿來墊腳。 */
	private final Set<BlockPos> plannedCells = new HashSet<>();
	private final Set<BlockPos> reserved;
	/** 預留的門口裡，開工時已經有方塊佔著的格子。 */
	private Set<BlockPos> occupiedDoorways = Set.of();
	/** 給守門員與導航讀的施工標記；上面幾個集合有變動就由 {@link #publishSite} 整份換新。 */
	private WorkSite site = WorkSite.NONE;
	private ClientLevel level;
	/** 開始蓋之前要清掉的格子(由上往下)，值是開工時看到的方塊。 */
	private final Deque<Map.Entry<BlockPos, BlockState>> clearQueue;
	private final Set<BlockPos> clearPending;
	private final Set<BlockPos> demolish;
	private final DoorPlacer doors;
	private final BlueprintPlacer placer;
	private final List<String> notCleared = new ArrayList<>();
	/** 挖下去了(客戶端預測挖掉)、等伺服器回送的清除目標；被打斷後回來接著等同一下，不看客戶端那一格。 */
	private final Map<BlockPos, CompletableFuture<Confirmation>> clearBreaks = new HashMap<>();
	private int dug;
	private boolean dugSolid;
	private int demolished;
	private boolean collected;
	private Runnable onComplete;
	private String verb = "built";
	/** 這次任務(與同世界接手自上輪中斷任務)在目標外墊腳放下的自家方塊。 */
	private final Set<BlockPos> scaffold = new LinkedHashSet<>();
	private final RemoveScaffold removal;
	/** 蓋的部分全部做完了(之後只剩拆鷹架)。 */
	private boolean built;
	/** 蓋的部分為什麼停下(失敗或逾時)；null 表示沒有失敗。拆完鷹架才回報。 */
	private Outcome end;
	private boolean timedOut;
	private String resultText = "";

	/** 生存模式挖完之後，最多花 15 秒撿掉落物。 */
	static final int COLLECT_TICKS = 15 * 20;
	/** 撿掉落物時每秒重新挑一次最近的那個(掉落物會滾動、被別人撿走)。 */
	private static final int COLLECT_RETARGET_TICKS = 20;

	/** 牆：依 clear_natural 清掉阻擋的花草與天然方塊。 */
	public BuildTask(Kit kit, String name, String what, BlockPos min, BlockPos max, Set<BlockPos> targets, Block material,
					 Map<BlockPos, BlockState> clear, Set<BlockPos> reserved) {
		this(kit, name, what, min, max, BuildTarget.uniform(targets, material), clear, Set.of(), Map.of(), Set.of(), reserved);
	}

	/**
	 * 藍圖。{@code clear} 是要清掉的格子(花草、天然方塊和自己蓋的舊設計，由上往下)，{@code demolish} 是其中屬於舊設計的；
	 * {@code doors} 最後一扇一扇裝上；{@code protectedCells} 是設計裡的格子，Baritone 不能拆也不能拿來墊腳。
	 */
	public BuildTask(Kit kit, String name, String what, BlockPos min, BlockPos max, Map<BlockPos, BuildTarget> targets,
					 Map<BlockPos, BlockState> clear, Set<BlockPos> demolish, Map<BlockPos, BuildTarget> doors,
					 Set<BlockPos> protectedCells) {
		this(kit, name, what, min, max, targets, clear, protectedCells, doors, demolish, Set.of());
	}

	private BuildTask(Kit kit, String name, String what, BlockPos min, BlockPos max, Map<BlockPos, BuildTarget> targets,
					  Map<BlockPos, BlockState> clear, Set<BlockPos> protectedCells, Map<BlockPos, BuildTarget> doors,
					  Set<BlockPos> demolish, Set<BlockPos> reserved) {
		super(kit, name);
		events.whenSelfPlaced((pos, _) -> onSelfPlaced(pos));
		events.whenSelfBroke((pos, _) -> onSelfBroke(pos));
		this.what = what;
		this.origin = min;
		this.sx = max.getX() - min.getX() + 1;
		this.sy = max.getY() - min.getY() + 1;
		this.sz = max.getZ() - min.getZ() + 1;
		this.targets = new LinkedHashMap<>();
		targets.entrySet().stream()
			.sorted(Comparator.<Map.Entry<BlockPos, BuildTarget>>comparingInt(e -> e.getKey().getY())
				.thenComparingInt(e -> e.getKey().getX())
				.thenComparingInt(e -> e.getKey().getZ()))
			.forEach(e -> this.targets.put(e.getKey(), e.getValue()));
		this.protectedCells = Set.copyOf(protectedCells);
		for (BlockPos p : this.protectedCells) {
			BuildTarget t = this.targets.get(p);
			if (t == null || t.state().isAir()) this.forbiddenScaffolds.add(p);
		}
		this.plannedCells.addAll(this.targets.keySet());
		this.plannedCells.addAll(doors.keySet());
		this.reserved = Set.copyOf(reserved);
		this.clearQueue = new ArrayDeque<>(clear.entrySet());
		this.clearPending = new HashSet<>(clear.keySet());
		this.demolish = Set.copyOf(demolish);
		this.doors = new DoorPlacer(kit, doors);
		this.placer = new BlueprintPlacer(kit, this.targets, this.forbiddenScaffolds, this.reserved, this.doors);
		this.removal = new RemoveScaffold(this, kit, events, scaffold, this::markProgress);
		publishSite();
	}

	/**
	 * 把施工標記整份換新：不准拆的是設計裡的格子與被佔的門口(還沒清掉的格子就是要挖的，不保護)；
	 * 不准墊腳的是門口、藍圖預留的空位，以及設計裡要擺方塊或裝門的格子。
	 */
	private void publishSite() {
		Set<BlockPos> kept = new HashSet<>(protectedCells);
		kept.addAll(occupiedDoorways);
		kept.removeAll(clearPending);
		Set<BlockPos> noScaffold = new HashSet<>(occupiedDoorways);
		noScaffold.addAll(forbiddenScaffolds);
		noScaffold.addAll(plannedCells);
		site = new WorkSite(kept, "kept by the current build (doorway or existing block)", clearPending, Set.of(), noScaffold);
	}

	/**
	 * 完成時的說法(例如「拆好了」)，以及全部做完、沒有略過任何格子時要做的事(例如刪掉藍圖紀錄)。
	 * 有格子沒清掉(含伺服器放回、沒確認)時不做，回報 {@code result=unfinished}。
	 */
	public BuildTask onComplete(String verb, Runnable action) {
		this.verb = verb;
		this.onComplete = action;
		return this;
	}

	private int placed(Minecraft mc) {
		if (mc.level != level || level == null) return 0;
		int n = 0;
		for (var entry : targets.entrySet()) if (entry.getValue().matches(level.getBlockState(entry.getKey()))) n++;
		return n;
	}

	private Set<Item> staged = Set.of();

	/** 這一層正要蓋的建材與快捷列上的墊腳方塊留在快捷列。 */
	private Predicate<ItemStack> hotbarKeep() {
		Minecraft mc = Minecraft.getInstance();
		Item scaffold = mc.player == null ? null : Inv.hotbarOrOffhand(mc.player, Nav.SCAFFOLD_ITEMS);
		return s -> staged.contains(s.getItem()) || s.getItem() == scaffold;
	}

	/** 依最低尚未完成的一層準備快捷列，保留一格給鷹架。 */
	private void stageMaterials(Minecraft mc, boolean prepareScaffold) {
		if (targets.isEmpty() || mc.player.containerMenu != mc.player.inventoryMenu
			|| !mc.player.inventoryMenu.getCarried().isEmpty()) return;
		Set<Item> wanted = new LinkedHashSet<>();
		Set<Item> unavailable = new HashSet<>();
		int layer = Integer.MAX_VALUE;
		for (var entry : targets.entrySet()) {
			BlockPos pos = entry.getKey();
			if (pos.getY() > layer) break;
			// 草、雪層這類可替換的格子也還沒蓋(原本只看空氣)
			BlockState cur = level.getBlockState(pos);
			if (entry.getValue().matches(cur) || !(cur.isAir() || cur.canBeReplaced())) continue;
			Item item = entry.getValue().state().getBlock().asItem();
			if (wanted.contains(item) || unavailable.contains(item)) continue;
			if (Inv.find(mc.player, stack -> stack.is(item)) < 0) {
				unavailable.add(item);
				continue;
			}
			layer = pos.getY();
			wanted.add(item);
			if (wanted.size() == 8) break;
		}
		staged = Set.copyOf(wanted);
		if (prepareScaffold && !Creative.isCreative(mc)) kit.hands.stageScaffold(mc, _ -> false);
		for (Item item : wanted) kit.hands.stage(mc, stack -> stack.is(item));
	}

	/** 這次建造設計本身要放置的目標格(含門)，供 client thread 分辨正式建造與尋路墊腳。 */
	private boolean isPlannedCell(BlockPos pos) {
		return targets.containsKey(pos) || doors.covers(pos);
	}

	public boolean isBlueprint() {
		return !protectedCells.isEmpty();
	}

	private boolean permitsPlacement(Level level, BlockPos pos, Item item) {
		if (occupiedDoorways.contains(pos)) return false;
		BlockState cur = level.getBlockState(pos);
		boolean open = cur.isAir() || cur.canBeReplaced();
		if (doors.covers(pos)) return doors.allows(pos, item) && open;
		BuildTarget target = targets.get(pos);
		if (target != null) return target.state().getBlock().asItem() == item && open;
		return !protectedCells.contains(pos);
	}

	@Override
	protected TaskPolicy.Builder declare() {
		return super.declare().stuck(StuckPolicy.Category.WORK).onFoot().path(this::pathRules).site(() -> site)
			.breaksAnything().mayPlace(this::permitsPlacement).planned(this::isPlannedCell).hotbarKeep(this::hotbarKeep);
	}

	@Override
	public String describe() {
		return (targets.isEmpty() && doors.isEmpty() ? "拆" : "蓋") + what;
	}

	@Override
	public Progress hudProgress() {
		if (targets.isEmpty() && doors.isEmpty()) return new Progress(dug + demolished, dug + demolished + clearQueue.size());
		Minecraft mc = Minecraft.getInstance();
		return new Progress(mc.level == null ? 0 : placed(mc), targets.size());
	}

	@Override
	public String progress() {
		Minecraft mc = Minecraft.getInstance();
		String s = "blocks=" + (mc.level == null ? 0 : placed(mc)) + "/" + targets.size();
		if (dug + demolished > 0 || !clearQueue.isEmpty()) {
			s += " cleared=" + (dug + demolished) + (clearQueue.isEmpty() ? "" : " to_clear=" + clearQueue.size());
		}
		if (doors.placed() > 0) s += " doors=" + doors.placed();
		if (removal.active()) s += " state=removing_scaffold";
		else if (!scaffold.isEmpty()) s += " scaffold_left=" + scaffold.size();
		return s;
	}

	@Override
	protected void start(Minecraft mc) {
		level = mc.level;
		occupiedDoorways = reserved.stream().filter(pos -> !level.getBlockState(pos).isAir())
			.collect(java.util.stream.Collectors.toUnmodifiableSet());
		publishSite();
		if (Creative.isCreative(mc)) Creative.stageScaffold(mc, Nav.SCAFFOLD_ITEMS);
		String dim = level.dimension().identifier().toString();
		for (BlockPos old : kit.carry.takeScaffolds(dim)) {
			if (!targets.containsKey(old) && !doors.covers(old)) scaffold.add(old);
		}
		stageMaterials(mc, true);
	}

	/** 自己挖掉一格清除目標(客戶端預測，尋路順手挖的也算)：等那一格的伺服器回送。拆鷹架期間由 {@link RemoveScaffold} 自己登記。 */
	private void onSelfBroke(BlockPos pos) {
		if (level == null || removal.active() || !clearPending.contains(pos)) return;
		BlockPos cell = pos.immutable();
		clearBreaks.put(cell, kit.tracker.confirmBlockUpdate(level, cell));
	}

	private void onSelfPlaced(BlockPos pos) {
		if (!removal.active() && !targets.containsKey(pos) && !doors.covers(pos)
			&& (!occupiedDoorways.contains(pos) || reserved.contains(pos))) {
			scaffold.add(pos);
		}
	}

	/**
	 * 清場 → 撿掉落物 → 逐格施工 → 裝門；不論成敗(含逾時)最後都把鷹架拆掉才回報。
	 * 被打斷後回來：已經做完的段落照世界當下的樣子很快略過，接著做。
	 */
	@Override
	protected Step flow(Minecraft mc) {
		Step place = Steps.progressing(StuckPolicy.Category.WORK.ticks(), this::placed, 0, placer.steps(this),
			m -> Outcome.unmet(ErrorCode.PATH_BLOCKED, "no new block placed for " + (StuckPolicy.Category.WORK.ticks() / 20)
				+ " s (leaves, terrain or standing spot in the way; clear nearby obstacles or move, then call again); " + remaining(m)));
		Step build = Steps.seq(Steps.loop(this::nextClear), Steps.defer(this::collect), place, doors.steps(this), Steps.run(_ -> built = true));
		Step work = Steps.mapFailure(Steps.until(_ -> timedOut, build), o -> {
			end = o;
			return Outcome.OK;
		});
		Step all = Steps.seq(Steps.defer(() -> built || end != null ? null : work), removal.steps(), Steps.defer(() -> Steps.result(conclude())));
		return Steps.guard(m -> m.level == level ? Outcome.OK : Outcome.changed(ErrorCode.INTERRUPTED, "dimension changed"), all);
	}

	@Override
	protected String result(Minecraft mc) {
		return resultText;
	}

	/**
	 * 先清掉擋在位置上的方塊，由上往下：花草一下就打掉，天然方塊和自己蓋的舊設計用最快的工具挖。
	 * 挖之前再確認一次還是開工時看到的那種方塊(被別人換掉就不動)；走不到、挖不動、被規矩擋下的記下原因，那一格就不蓋了。
	 * 挖下去只是客戶端的預測：等那一格的伺服器回送才算清掉，伺服器放回或期限內沒有回送都記成沒清掉。
	 */
	private Step nextClear() {
		while (!clearQueue.isEmpty()) {
			var entry = clearQueue.peekFirst();
			BlockPos p = entry.getKey();
			BlockState seen = entry.getValue();
			CompletableFuture<Confirmation> reply = clearBreaks.get(p);
			if (reply != null) {
				// 所有權追蹤到期會以逾時結算，這裡等它
				if (!reply.isDone()) return Wait.until(_ -> reply.isDone()).atMost(OwnershipLedger.CONFIRM_TICKS + 1);
				clearBreaks.remove(p);
				settleClear(p, seen, reply.join());
				continue;
			}
			BlockState st = level.getBlockState(p);
			if (st.isAir() || st.canBeReplaced() && !kit.guard.clearablePlant(level, p, st)) {
				// 不是自己挖掉的(自己消失或被別人挖走)：不用清了，也不算自己清掉的
				dropClear(null);
				continue;
			}
			if (st.getBlock() != seen.getBlock()) {
				dropClear("now_" + RuleGuard.shortId(st));
				continue;
			}
			Step walk = WalkTo.toward(this, Goals.near(p, 2), p, m -> Reach.canReach(m.player, p), _ -> cannotClear("unreachable"));
			// 挖掉後下一輪等那一格的回送再結算
			Step dig = Steps.mapFailure(Steps.perform(new BreakBlock(kit.hands, p)),
				o -> cannotClear(o.kind() == Outcome.Kind.TIMEOUT ? "too_hard" : "rule"));
			Step one = Steps.seq(walk, dig);
			// 走過去的途中被換成別種方塊就不動它
			Step same = Steps.guard(_ -> {
				BlockState now = level.getBlockState(p);
				return now.isAir() || now.getBlock() == seen.getBlock() ? Outcome.OK : cannotClear("now_" + RuleGuard.shortId(now));
			}, one);
			return Steps.mapFailure(same, o -> {
				if (o.kind() != Outcome.Kind.CHANGED) return o;
				dropClear(o.reason());
				return Outcome.OK;
			});
		}
		return null;
	}

	/** 那一格的伺服器回送到了(或到期)：換成別的方塊才算清掉；還是開工時那種方塊是伺服器放回來了，沒有回送是沒確認。 */
	private void settleClear(BlockPos p, BlockState seen, Confirmation reply) {
		if (reply.state() == null) {
			dropClear("unconfirmed");
		} else if (reply.state().is(seen.getBlock())) {
			dropClear("server_refused");
		} else {
			cleared(p, seen);
			dropClear(null);
		}
	}

	private static Outcome cannotClear(String reason) {
		return Outcome.changed(ErrorCode.PATH_BLOCKED, reason);
	}

	private void cleared(BlockPos p, BlockState seen) {
		if (demolish.contains(p)) demolished++;
		else {
			dug++;
			if (!kit.guard.clearablePlant(level, p, seen)) dugSolid = true;
		}
		markProgress();
	}

	/** 這一格清除目標處理完了；{@code failure} 不是 null 表示沒清掉。 */
	private void dropClear(String failure) {
		var entry = clearQueue.pollFirst();
		if (entry == null) return;
		if (failure != null) {
			notCleared.add(blockagent.game.Fmt.pos(entry.getKey()) + ":" + failure);
			// 挖不掉的格子就不蓋了，免得一直等那一格；設計裡的格子仍然不准墊腳
			targets.remove(entry.getKey());
			plannedCells.remove(entry.getKey());
			if (protectedCells.contains(entry.getKey())) forbiddenScaffolds.add(entry.getKey());
		}
		clearPending.remove(entry.getKey());
		publishSite();
	}

	/** 生存模式挖完撿起附近的掉落物，最多 {@link #COLLECT_TICKS}。 */
	private Step collect() {
		Minecraft mc = Minecraft.getInstance();
		if (collected || Creative.isCreative(mc) || dug + demolished == 0) return null;
		var area = new net.minecraft.world.phys.AABB(net.minecraft.world.phys.Vec3.atLowerCornerOf(origin),
			net.minecraft.world.phys.Vec3.atLowerCornerOf(origin.offset(sx, sy, sz))).inflate(4);
		Step all = Steps.loop(() -> {
			Minecraft m = Minecraft.getInstance();
			var items = Sense.now(m).in(net.minecraft.world.entity.item.ItemEntity.class, area, _ -> true);
			if (items.isEmpty()) return null;
			var closest = items.stream().min(Comparator.comparingDouble(e -> e.distanceToSqr(m.player))).orElseThrow();
			BlockPos at = closest.blockPosition();
			Step walk = WalkTo.toward(this, Goals.at(at), at, _ -> !closest.isAlive(), _ -> Outcome.OK);
			return Steps.within(COLLECT_RETARGET_TICKS, walk, _ -> Outcome.OK);
		});
		return Steps.seq(Steps.within(COLLECT_TICKS, all, _ -> Outcome.OK), Steps.run(_ -> collected = true));
	}

	private String remaining(Minecraft mc) {
		List<String> left = new ArrayList<>();
		for (var entry : targets.entrySet()) {
			BlockPos p = entry.getKey();
			BlockState st = mc.level.getBlockState(p);
			if (entry.getValue().matches(st)) continue;
			String why = placer.failureNote(p);
			// 被別人(或別的東西)佔掉或明確失敗原因的格子直接寫出來，AI 才知道問題所在
			String suffix = !st.isAir() && !st.canBeReplaced() ? ":has_" + RuleGuard.shortId(st) : why == null ? "" : ":" + why;
			left.add(blockagent.game.Fmt.pos(p) + suffix);
		}
		return "left=" + left.size() + " at=" + String.join(";", left.subList(0, Math.min(6, left.size()))) + (left.size() > 6 ? ";..." : "");
	}

	/** 鷹架拆完了：彙整結果。全部蓋好、沒有略過任何格子才執行完成後的動作(例如刪掉藍圖紀錄)。 */
	private Outcome conclude() {
		Minecraft mc = Minecraft.getInstance();
		String note = "";
		if (removal.removed() > 0) note += " scaffold_removed=" + removal.removed();
		List<String> left = removal.left().stream().map(blockagent.game.Fmt::pos).toList();
		if (!left.isEmpty()) {
			note += " scaffold_left=" + String.join(";", left.subList(0, Math.min(6, left.size())))
				+ (left.size() > 6 ? ";...+" + (left.size() - 6) : "") + " hint=\"break_block them\"";
		}
		if (end != null) return new Outcome(end.kind(), end.code(), end.reason() + note, end.hint());
		boolean missing = placed(mc) < targets.size();
		boolean finished = !missing && notCleared.isEmpty() && doors.failed().isEmpty();
		// 拆鷹架的過程中少了目標格(不應該發生，但發生了要老實說)
		if (missing) note += " missing_now=true " + remaining(mc);
		else if (finished && onComplete != null) onComplete.run();
		// 完成後的動作沒做(例如拆除被伺服器擋下、紀錄留著)時不用完成的說法
		resultText = ("result=" + (finished || onComplete == null ? verb : "unfinished") + summary() + note).strip();
		return Outcome.OK;
	}

	/** 「 dug=N demolished=N doors=N not_cleared=... doors_failed=...」(前面有空白，沒有東西時是空字串)。 */
	private String summary() {
		String s = "";
		if (dug > 0) s += (isBlueprint() || targets.isEmpty() || dugSolid ? " dug=" : " plants_cleared=") + dug;
		if (demolished > 0) s += " demolished=" + demolished;
		if (doors.placed() > 0) s += " doors=" + doors.placed();
		if (!notCleared.isEmpty()) s += " not_cleared=" + String.join(";", notCleared);
		if (!doors.failed().isEmpty()) s += " doors_failed=" + String.join(";", doors.failed());
		return s;
	}

	/** 逾時前還有鷹架沒拆：停下施工，多給 {@link BlueprintPlanner#CLEAN_MAX_TICKS} 把鷹架拆掉再回報逾時。 */
	@Override
	protected boolean beforeTimeout(Minecraft mc) {
		if (timedOut || removal.active() || scaffold.isEmpty()) return false;
		timedOut = true;
		if (end == null) end = Outcome.timeout(ErrorCode.TIMEOUT, "task exceeded " + timeoutTicks / 20 + " s");
		timeoutTicks += BlueprintPlanner.CLEAN_MAX_TICKS;
		return true;
	}

	/** 任務結束時沒拆完的鷹架記下來，下一個建造任務接手；只是被反射暫停時不記，回來自己接著拆。 */
	@Override
	protected void tidy(Minecraft mc) {
		super.tidy(mc);
		if (!running() && !scaffold.isEmpty() && mc.level != null) {
			kit.carry.rememberScaffolds(mc.level.dimension().identifier().toString(), scaffold);
		}
	}

	/**
	 * 拆鷹架期間不准導航挖或放(創造模式同時放寬墜落高度以便從高處走下來)；
	 * {@link BlueprintPlacer} 先走現成站位時禁止亂放方塊，確定需要搭柱時才准放。
	 */
	private PathRules pathRules() {
		if (removal.active()) {
			PathRules rules = PathRules.FREE.walkOnly();
			return Creative.isCreative(Minecraft.getInstance()) ? rules.fallUpTo(Creative.SAFE_FALL) : rules;
		}
		return PathRules.FREE.places(placer.pathMayPlace());
	}
}
