package blockagent.game.tasks;

import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalComposite;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.schematic.ISchematic;
import blockagent.core.BlueprintPlanner;
import blockagent.core.BlueprintPlanner.Coord;
import blockagent.core.StuckPolicy;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.BuildTarget;
import blockagent.game.Creative;
import blockagent.game.HazardScan;
import blockagent.game.Inv;
import blockagent.game.RuleGuard;
import blockagent.mcp.ErrorCode;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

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

/**
 * 蓋牆或藍圖(Baritone BuilderProcess + 精準逐格施工器 {@link BlueprintPlacer})。
 * 純方形粗體層交給 Baritone 由下往上填空氣與可替換方塊；帶有朝向/倒置/半磚等指定屬性的格或高處屋簷/邊角由 {@link BlueprintPlacer} 處理。
 * 開始蓋之前，先由上往下清掉擋在位置上的天然花草(S4.4b)、藍圖要換掉的天然方塊與舊設計(S4.8c)，生存模式挖完撿起掉落物；
 * 施工期間(生存與創造)記錄所有自家墊腳方塊，完工、失敗或逾時前由上往下拆掉，最後裝門(S4.8a)。
 */
public final class BuildTask extends Task {
	private final String what;
	private final BlockPos origin;
	private final int sx, sy, sz;
	private final Map<BlockPos, BuildTarget> targets; // 絕對座標，依 (y,x,z) 排序；挖不掉的格子會移除(僅在 client thread 讀寫)
	/** Baritone 尋路與建造背景執行緒會讀：交給 BuilderProcess 的不可變純方塊目標快照(排除需精準朝向格，R87)。 */
	private volatile Map<BlockPos, BuildTarget> schematicTargets = Map.of();
	/** Baritone 尋路與放置執行緒會讀(建構後不可變)：設計裡每種目標方塊明確要求比對的屬性集合(R38)。 */
	private final Map<Block, Set<Property<?>>> requiredProperties;
	private final Set<BlockPos> protectedCells;
	/** Baritone 尋路執行緒會讀：藍圖裡要保持空著(不能墊鷹架)的格子(P3-H3，不碰 LinkedHashMap targets)。 */
	private final Set<BlockPos> forbiddenScaffolds = java.util.concurrent.ConcurrentHashMap.newKeySet();
	/** Baritone 一般尋路執行緒會讀：設計裡要擺方塊或裝門的格子，施工外不准拿來墊腳(R92)。 */
	private final Set<BlockPos> plannedCells = java.util.concurrent.ConcurrentHashMap.newKeySet();
	private final Set<BlockPos> reserved;
	/** Baritone 的尋路執行緒也會讀(M14)。 */
	private volatile Set<BlockPos> occupiedDoorways = Set.of();
	private BlockPos diggingScaffold;
	private ClientLevel level;
	/** 開始蓋之前要清掉的格子(由上往下)，值是開工時看到的方塊。 */
	private final Deque<Map.Entry<BlockPos, BlockState>> clearQueue;
	private final Set<BlockPos> clearPending;
	private final Set<BlockPos> demolish;
	private final DoorPlacer doors;
	private final BlueprintPlacer placer;
	private final List<String> notCleared = new ArrayList<>();
	private BlockPos digging;
	private int digTicks;
	private int dug;
	private boolean dugSolid;
	private int demolished;
	private int collectTicks = -1;
	private Runnable onComplete;
	private String verb = "built";
	private int idleTicks;
	private int clearWait;
	private boolean building;
	private int baritoneLimitY = Integer.MAX_VALUE;
	private int baritoneCutoffY = Integer.MAX_VALUE;
	private long baritoneProgressTick;
	private int lastPlaced = -1;
	private long workStallSince;

	/** 這次任務(與同世界接手自上輪中斷任務)在目標外墊腳放下的自家方塊(R88)。 */
	private final Set<BlockPos> scaffold = new LinkedHashSet<>();
	private final Set<BlockPos> cleanSkipped = new HashSet<>();
	private boolean cleaning;
	private boolean timeoutCleanStarted;
	private long cleanStart;
	private long cleanLastProgress;
	private int cleanWait;
	private int scaffoldRemoved;
	private final List<String> scaffoldLeft = new ArrayList<>();
	private BlockPos cleanTarget;
	private int cleanIdle;
	/** 蓋完或失敗之後、拆完鷹架才送出的結果(errorCode 為 null 表示完成)。 */
	private ErrorCode endCode;
	private String endText;
	private String endHint;

	static final int SCAFFOLD_COUNT = 64;
	/** 一格最多挖 30 秒(黑曜石這類空手挖不動的方塊就放棄)。 */
	static final int DIG_TICKS = 30 * 20;
	/** 生存模式挖完之後，最多花 15 秒撿掉落物。 */
	static final int COLLECT_TICKS = 15 * 20;
	private static final int CLEAN_FALL_SETTLE_TICKS = 20;
	private static final int MAX_CLEAN_REACH_GOALS = 24;

	/** 擋在蓋建位置上、可以先清掉的方塊：天然、沒有流體，一碰就碎(花、草、蘑菇…)或可替換的薄層(如一層雪)，而且規矩允許挖。 */
	public static boolean clearablePlant(Agent agent, Level level, BlockPos p, BlockState st) {
		float speed = st.getDestroySpeed(level, p);
		return !st.isAir() && st.getFluidState().isEmpty() && speed >= 0f
			&& (speed == 0f || st.canBeReplaced())
			&& agent.guard.isNatural(st) && agent.guard.canBreak(level, p).allowed();
	}

	static Item throwawayInHotbar(LocalPlayer p) {
		return Inv.hotbarOrOffhand(p, Bari.throwawayItems());
	}

	static Item scaffoldItem() {
		List<Item> ok = Bari.throwawayItems();
		return ok.contains(Items.DIRT) || ok.isEmpty() ? Items.DIRT : ok.getFirst();
	}

	/** 事前檢查用的說明(只讀狀態)：創造模式要怎麼準備鷹架；不是創造模式回傳 null。 */
	public static String scaffoldPlan(Minecraft mc) {
		if (!Creative.isCreative(mc)) return null;
		Item have = throwawayInHotbar(mc.player);
		if (have != null) return "scaffold=" + Inv.id(have) + " note=\"scaffold from hotbar, removed afterwards\"";
		for (int i = 0; i < 9; i++) {
			if (mc.player.getInventory().getItem(i).isEmpty()) {
				return "scaffold=" + Inv.id(scaffoldItem()) + ":" + SCAFFOLD_COUNT + " note=\"taken from creative inventory, removed afterwards\"";
			}
		}
		return "scaffold=none note=\"hotbar full; high cells may be unreachable\"";
	}

	/**
	 * 懸空的格子(S4.4c)：跟現有的方塊連不起來，Baritone 找不到可以貼著放的面。
	 * 從「旁邊有實心方塊」的格子開始，沿著要填的格子往外擴散，擴散不到的就是懸空。
	 */
	public static Set<BlockPos> floating(Level level, Set<BlockPos> fill) {
		return floating(level, fill, Set.of());
	}

	/** {@code clearing} 是開工前會挖空的格子，不能拿來當支撐。 */
	public static Set<BlockPos> floating(Level level, Set<BlockPos> fill, Set<BlockPos> clearing) {
		Deque<BlockPos> q = new ArrayDeque<>();
		Set<BlockPos> ok = new HashSet<>();
		for (BlockPos p : fill) {
			for (Direction d : Direction.values()) {
				BlockPos n = p.relative(d);
				if (fill.contains(n) || clearing.contains(n)) continue;
				BlockState st = level.getBlockState(n);
				if (!st.isAir() && !st.canBeReplaced()) {
					ok.add(p);
					q.add(p);
					break;
				}
			}
		}
		while (!q.isEmpty()) {
			BlockPos p = q.poll();
			for (Direction d : Direction.values()) {
				BlockPos n = p.relative(d);
				if (fill.contains(n) && ok.add(n)) q.add(n);
			}
		}
		Set<BlockPos> out = new LinkedHashSet<>(fill);
		out.removeAll(ok);
		return out;
	}

	/** 牆：依 clear_natural 清掉阻擋的花草與天然方塊。 */
	public BuildTask(Agent agent, String name, String what, BlockPos min, BlockPos max, Set<BlockPos> targets, Block material,
					 Map<BlockPos, BlockState> clear, Set<BlockPos> reserved) {
		this(agent, name, what, min, max, BuildTarget.uniform(targets, material), clear, Set.of(), Map.of(), Set.of(), reserved);
	}

	/**
	 * 藍圖(S4.8c)。{@code clear} 是要清掉的格子(花草、天然方塊和自己蓋的舊設計，由上往下)，{@code demolish} 是其中屬於舊設計的；
	 * {@code doors} 最後一扇一扇裝上；{@code protectedCells} 是設計裡的格子，Baritone 不能拆也不能拿來墊腳。
	 */
	public BuildTask(Agent agent, String name, String what, BlockPos min, BlockPos max, Map<BlockPos, BuildTarget> targets,
					 Map<BlockPos, BlockState> clear, Set<BlockPos> demolish, Map<BlockPos, BuildTarget> doors,
					 Set<BlockPos> protectedCells) {
		this(agent, name, what, min, max, targets, clear, protectedCells, doors, demolish, Set.of());
	}

	private BuildTask(Agent agent, String name, String what, BlockPos min, BlockPos max, Map<BlockPos, BuildTarget> targets,
					  Map<BlockPos, BlockState> clear, Set<BlockPos> protectedCells, Map<BlockPos, BuildTarget> doors,
					  Set<BlockPos> demolish, Set<BlockPos> reserved) {
		super(agent, name);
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
		Map<Block, Set<Property<?>>> req = new HashMap<>();
		for (BuildTarget target : this.targets.values()) {
			if (target.state().isAir()) continue;
			req.computeIfAbsent(target.state().getBlock(), _ -> new HashSet<>()).addAll(target.properties());
		}
		Map<Block, Set<Property<?>>> frozen = new HashMap<>();
		req.forEach((block, props) -> frozen.put(block, Set.copyOf(props)));
		this.requiredProperties = Map.copyOf(frozen);
		this.protectedCells = Set.copyOf(protectedCells);
		for (BlockPos p : this.protectedCells) {
			BuildTarget t = this.targets.get(p);
			if (t == null || t.state().isAir()) this.forbiddenScaffolds.add(p);
		}
		this.plannedCells.addAll(this.targets.keySet());
		this.plannedCells.addAll(doors.keySet());
		this.reserved = Set.copyOf(reserved);
		this.clearQueue = new ArrayDeque<>(clear.entrySet());
		this.clearPending = java.util.concurrent.ConcurrentHashMap.newKeySet();
		this.clearPending.addAll(clear.keySet());
		this.demolish = Set.copyOf(demolish);
		this.doors = new DoorPlacer(agent, doors);
		this.placer = new BlueprintPlacer(agent, this.targets, this.forbiddenScaffolds, this.reserved, this.doors);
	}

	/** 完成時的說法(例如「拆好了」)，以及全部做完、沒有略過任何格子時要做的事(例如刪掉藍圖紀錄)。 */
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

	/** 依最低尚未完成的一層準備快捷列，保留一格給鷹架。使用玩家背包的交換操作。 */
	private void stageMaterials(Minecraft mc, boolean prepareScaffold) {
		if (targets.isEmpty() || mc.player.containerMenu != mc.player.inventoryMenu
			|| !mc.player.inventoryMenu.getCarried().isEmpty()) return;
		var inv = mc.player.getInventory();
		Set<Item> wanted = new LinkedHashSet<>();
		Set<Item> unavailable = new HashSet<>();
		int layer = Integer.MAX_VALUE;
		for (var entry : targets.entrySet()) {
			BlockPos pos = entry.getKey();
			if (pos.getY() > layer) break;
			// 草、雪層這類可替換的格子也還沒蓋(M14：原本只看空氣)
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
		if (prepareScaffold && !Creative.isCreative(mc)) {
			Bari.preparePathing(s -> wanted.contains(s.getItem()));
		}
		for (Item item : wanted) {
			int source = Inv.find(mc.player, stack -> stack.is(item));
			if (source < 9) continue;
			Item scaffoldItem = throwawayInHotbar(mc.player);
			boolean[] occupied = new boolean[9];
			boolean[] damageable = new boolean[9];
			boolean[] protectedSlot = new boolean[9];
			for (int slot = 0; slot < 9; slot++) {
				ItemStack cur = inv.getItem(slot);
				occupied[slot] = !cur.isEmpty();
				damageable[slot] = occupied[slot] && cur.isDamageableItem();
				Item old = cur.getItem();
				protectedSlot[slot] = wanted.contains(old) || old == scaffoldItem;
			}
			int slot = Inv.chooseHotbarSwapSlot(occupied, damageable, protectedSlot, -1);
			if (slot >= 0) {
				Inv.click(mc, mc.player.inventoryMenu, Inv.menuSlot(source), slot, ContainerInput.SWAP);
			}
		}
	}

	public boolean protects(int x, int y, int z) {
		if (protectedCells.isEmpty() && occupiedDoorways.isEmpty()) return false;
		var pos = new BlockPos(x, y, z);
		// 還沒清掉的格子就是要挖的，不保護(Baritone 規劃執行緒也會讀，所以 clearPending 是執行緒安全的集合)
		if (clearPending.contains(pos)) return false;
		return protectedCells.contains(pos) || occupiedDoorways.contains(pos);
	}

	/** Baritone 尋路執行緒會讀：這格是不是本次施工正要清除的目標格(R5)。 */
	public boolean isClearing(int x, int y, int z) {
		return !clearPending.isEmpty() && clearPending.contains(new BlockPos(x, y, z));
	}

	/** 這次建造設計本身要放置的目標格(含門)，供 client thread 分辨正式建造與尋路墊腳。 */
	public boolean isPlannedCell(BlockPos pos) {
		return targets.containsKey(pos) || doors.covers(pos);
	}

	public boolean reserves(int x, int y, int z) {
		return !occupiedDoorways.isEmpty() && occupiedDoorways.contains(new BlockPos(x, y, z));
	}

	/**
	 * Baritone 不能拿來墊腳的格子：門口，以及藍圖設計裡要空著的格子(M14)。設計裡要放方塊的格子交給 Baritone 的
	 * 建造流程自己判斷(放對的方塊就是在蓋)，放錯的東西守門員會擋下。
	 * Baritone 尋路執行緒會呼叫此方法，因此只讀執行緒安全的 {@link #occupiedDoorways} 與 {@link #forbiddenScaffolds}(P3-H3)。
	 */
	public boolean forbidsScaffold(int x, int y, int z) {
		return forbidsScaffold(x, y, z, true);
	}

	/** 一般尋路({@code builderContext=false})連要擺方塊的目標格也不能墊腳，避免塞進泥土(R92)。 */
	public boolean forbidsScaffold(int x, int y, int z, boolean builderContext) {
		if (reserves(x, y, z)) return true;
		if (forbiddenScaffolds.isEmpty() && (builderContext || plannedCells.isEmpty())) return false;
		var pos = new BlockPos(x, y, z);
		return forbiddenScaffolds.contains(pos) || (!builderContext && plannedCells.contains(pos));
	}

	public boolean isBlueprint() {
		return !protectedCells.isEmpty();
	}

	/**
	 * Baritone 尋路與放置執行緒會讀(只讀不可變 {@link #requiredProperties})：
	 * 目標方塊只比對設計明確指定的屬性，容許柵欄、玻璃片、石牆、樓梯等隨鄰接自動更新的屬性(R38)。
	 * 非本次目標方塊回傳 {@code null}，交回 Baritone 原生比對。
	 */
	public Boolean sameTargetState(BlockState a, BlockState b) {
		if (a == null || b == null) return null;
		Set<Property<?>> props = requiredProperties.get(b.getBlock());
		if (props == null) return null;
		if (!a.is(b.getBlock())) return false;
		for (Property<?> p : props) {
			if (!a.getValue(p).equals(b.getValue(p))) return false;
		}
		return true;
	}

	public boolean permitsPlacement(Level level, BlockPos pos, Item item) {
		if (occupiedDoorways.contains(pos)) return false;
		BlockState cur = level.getBlockState(pos);
		boolean open = cur.isAir() || cur.canBeReplaced();
		if (doors.covers(pos)) return doors.allows(pos, item) && open;
		BuildTarget target = targets.get(pos);
		if (target != null) return target.state().getBlock().asItem() == item && open;
		return !protectedCells.contains(pos);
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
		if (cleaning) s += " state=removing_scaffold";
		else if (!scaffold.isEmpty()) s += " scaffold_left=" + scaffold.size();
		return s;
	}

	@Override
	public boolean moves() {
		return true;
	}

	@Override
	public StuckPolicy.Category stuckCategory() {
		return StuckPolicy.Category.WORK;
	}

	/**
	 * 只將純方塊(無指定方向/半磚等屬性)且低於 {@code limitY} 的目標交給 Baritone 的不可變快照(R87)。
	 * 背景尋路執行緒只讀此不可變 Map，絕不直接讀寫 client thread 的 {@link #targets}。
	 */
	private void rebuildSchematicTargets(int limitY) {
		Map<BlockPos, BuildTarget> next = new HashMap<>();
		for (var entry : targets.entrySet()) {
			BlockPos p = entry.getKey();
			BuildTarget t = entry.getValue();
			if (p.getY() < limitY && t.properties().isEmpty()) {
				next.put(p, t);
			}
		}
		this.schematicTargets = Map.copyOf(next);
	}

	private ISchematic schematic() {
		return new ISchematic() {
			@Override
			public boolean inSchematic(int x, int y, int z, BlockState current) {
				BuildTarget target = schematicTargets.get(origin.offset(x, y, z));
				return target != null && (protectedCells.isEmpty() || current == null || current.isAir() || current.canBeReplaced() || target.matches(current));
			}

			@Override
			public BlockState desiredState(int x, int y, int z, BlockState current, List<BlockState> approxPlaceable) {
				BuildTarget target = schematicTargets.get(origin.offset(x, y, z));
				return target == null || target.matches(current) ? current : target.state();
			}

			@Override
			public int widthX() {
				return sx;
			}

			@Override
			public int heightY() {
				return sy;
			}

			@Override
			public int lengthZ() {
				return sz;
			}
		};
	}

	private void startBuilder(Minecraft mc, int limitY) {
		building = true;
		baritoneLimitY = limitY;
		baritoneProgressTick = agent.tick();
		idleTicks = 0;
		rebuildSchematicTargets(limitY);
		Bari.applySettings();
		stageMaterials(mc, true);
		Bari.b().getBuilderProcess().build("blockagent-" + name, schematic(), origin);
	}

	private void stopBuilder(Minecraft mc) {
		building = false;
		Bari.stopAll();
		Bari.applySettings();
		Moves.releaseMovement(mc);
	}

	@Override
	protected void start(Minecraft mc) {
		level = mc.level;
		workStallSince = agent.tick();
		baritoneProgressTick = agent.tick();
		occupiedDoorways = reserved.stream().filter(pos -> !level.getBlockState(pos).isAir())
			.collect(java.util.stream.Collectors.toUnmodifiableSet());
		if (Creative.isCreative(mc) && throwawayInHotbar(mc.player) == null) {
			Creative.takeIntoHotbar(mc, scaffoldItem(), SCAFFOLD_COUNT);
		}
		String dim = level.dimension().identifier().toString();
		for (BlockPos old : agent.takeBuildScaffolds(dim)) {
			if (!targets.containsKey(old) && !doors.covers(old)) scaffold.add(old);
		}
		stageMaterials(mc, true);
	}

	@Override
	public void onSelfPlaced(BlockPos pos, BlockState state) {
		if (!cleaning && !targets.containsKey(pos) && !doors.covers(pos)
			&& (!occupiedDoorways.contains(pos) || reserved.contains(pos))) {
			scaffold.add(pos);
		}
	}

	/**
	 * 先清掉擋在位置上的方塊，由上往下：花草一下就打掉，天然方塊和自己蓋的舊設計用最快的工具挖。
	 * 挖之前再確認一次還是開工時看到的那種方塊(被別人換掉就不動)。
	 */
	private void clearTick(Minecraft mc) {
		var entry = clearQueue.peekFirst();
		BlockPos p = entry.getKey();
		BlockState st = mc.level.getBlockState(p);
		if (st.isAir() || st.canBeReplaced() && !clearablePlant(agent, mc.level, p, st)) { // 挖掉了(或自己消失)
			if (st.isAir() && digging != null) {
				if (demolish.contains(p)) demolished++;
				else {
					dug++;
					if (!clearablePlant(agent, mc.level, p, entry.getValue())) dugSolid = true;
				}
			}
			nextClear(mc, null);
			markProgress();
			return;
		}
		if (st.getBlock() != entry.getValue().getBlock()) {
			nextClear(mc, "now_" + RuleGuard.shortId(st));
			return;
		}
		if (Moves.canReach(mc.player, p)) {
			if (Bari.busy()) Bari.stopAll();
			var face = Moves.faceToward(mc.player, p);
			Moves.lookAt(mc.player, Moves.hit(p, face).getLocation());
			boolean acted;
			if (p.equals(digging)) {
				acted = mc.gameMode.continueDestroyBlock(p, face);
			} else {
				BreakTask.equipBestTool(mc, st);
				acted = mc.gameMode.startDestroyBlock(p, face);
				if (acted) digging = p;
			}
			// continueDestroyBlock 回 false 表示重新開始挖也被擋下了：不要乾等 30 秒(M14)
			if (!acted) {
				nextClear(mc, "rule");
				return;
			}
			mc.player.swing(net.minecraft.world.InteractionHand.MAIN_HAND, net.minecraft.world.item.component.SwingAnimation.DEFAULT, true);
			if (++digTicks > DIG_TICKS) nextClear(mc, "too_hard");
			return;
		}
		stopDigging(mc);
		if (clearWait++ == 0) path(new GoalNear(p, 2));
		else if (!Bari.busy() && clearWait > 60) nextClear(mc, "unreachable");
	}

	private void nextClear(Minecraft mc, String failure) {
		var entry = clearQueue.pollFirst();
		if (entry == null) return;
		if (failure != null) {
			notCleared.add(blockagent.game.Fmt.pos(entry.getKey()) + ":" + failure);
			// 挖不掉的格子就不蓋了，免得 Baritone 一直等那一格；同時同步給尋路執行緒的禁墊腳集合
			targets.remove(entry.getKey());
			plannedCells.remove(entry.getKey());
			if (protectedCells.contains(entry.getKey())) forbiddenScaffolds.add(entry.getKey());
		}
		clearPending.remove(entry.getKey());
		stopDigging(mc);
		clearWait = 0;
		digTicks = 0;
	}

	private void stopDigging(Minecraft mc) {
		if (digging != null && mc.gameMode != null) mc.gameMode.stopDestroyBlock();
		digging = null;
	}

	/** 生存模式挖完撿起附近的掉落物，最多 COLLECT_TICKS。 */
	private boolean collectTick(Minecraft mc) {
		if (collectTicks < 0) {
			if (Creative.isCreative(mc) || dug + demolished == 0) return true;
			collectTicks = 0;
		}
		if (collectTicks++ > COLLECT_TICKS) return true;
		var area = new net.minecraft.world.phys.AABB(net.minecraft.world.phys.Vec3.atLowerCornerOf(origin),
			net.minecraft.world.phys.Vec3.atLowerCornerOf(origin.offset(sx, sy, sz))).inflate(4);
		var items = mc.level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class, area);
		if (items.isEmpty()) return true;
		if (collectTicks % 20 == 1) {
			var player = mc.player;
			var closest = items.stream().min(Comparator.comparingDouble(e -> e.distanceToSqr(player))).orElseThrow();
			path(new baritone.api.pathing.goals.GoalBlock(closest.blockPosition()));
		}
		return false;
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

	/** 蓋完或失敗：有鷹架就先拆，拆完才真的結束。 */
	private void finish(ErrorCode code, String text) {
		finish(code, text, null);
	}

	private void finish(ErrorCode code, String text, String hint) {
		endCode = code;
		endText = text;
		endHint = hint;
		if (building) {
			building = false;
			Bari.stopAll();
		}
		placer.releaseControls(Minecraft.getInstance());
		if (scaffold.isEmpty()) {
			Bari.applySettings();
			end();
			return;
		}
		Bari.stopAll();
		cleaning = true;
		cleanStart = agent.tick();
		cleanLastProgress = agent.tick();
		cleanWait = 0;
		cleanTarget = null;
		cleanIdle = 0;
		cleanSkipped.clear();
		Bari.applySettings();
		markProgress();
	}

	private void end() {
		String note = "";
		if (scaffoldRemoved > 0) note += " scaffold_removed=" + scaffoldRemoved;
		if (!scaffoldLeft.isEmpty()) {
			note += " scaffold_left=" + String.join(";", scaffoldLeft.subList(0, Math.min(6, scaffoldLeft.size())))
				+ (scaffoldLeft.size() > 6 ? ";...+" + (scaffoldLeft.size() - 6) : "") + " hint=\"break_block them\"";
		}
		Minecraft mc = Minecraft.getInstance();
		boolean missing = endCode == null && mc.level != null && placed(mc) < targets.size();
		if (missing) {
			// 拆鷹架的過程中少了目標格(不應該發生，但發生了要老實說)
			note += " missing_now=true " + remaining(mc);
		}
		// 少了格子就不算完成，不執行完成後的動作(例如刪掉藍圖紀錄，M14)
		if (endCode == null && !missing && onComplete != null && notCleared.isEmpty() && doors.failed().isEmpty()) onComplete.run();
		if (endCode == null) done((endText + note).strip());
		else if (endHint != null) fail(endCode, endText + note, endHint);
		else fail(endCode, endText + note);
	}

	/** 還是自己墊的鷹架(或剛放下正等伺服器確認)嗎；已被拆掉或換掉才移出名單。 */
	private boolean retainScaffold(Minecraft mc, BlockPos p) {
		BlockState st = mc.level.getBlockState(p);
		return BlueprintPlanner.shouldRetainScaffold(
			st.isAir() || st.canBeReplaced(),
			agent.guard.isOwned(mc.level, p, st),
			agent.guard.canBreak(mc.level, p).allowed(),
			agent.guard.isPendingPlacement(mc.level, p));
	}

	private boolean isBreakableScaffoldNow(Minecraft mc, BlockPos p) {
		BlockState st = mc.level.getBlockState(p);
		return !st.isAir() && agent.guard.isOwned(mc.level, p, st) && agent.guard.canBreak(mc.level, p).allowed();
	}

	/** 由上往下拆：優先從伸手可及且正上方已清空的最高格開始拆；踩腳下那格拆掉後等落地站穩再續拆。 */
	private void cleanTick(Minecraft mc) {
		LocalPlayer p = mc.player;
		int before = scaffold.size();
		scaffold.removeIf(b -> !retainScaffold(mc, b));
		int removed = before - scaffold.size();
		if (removed > 0) {
			scaffoldRemoved += removed;
			cleanLastProgress = agent.tick();
			markProgress();
			cleanWait = CLEAN_FALL_SETTLE_TICKS;
		}
		if (scaffold.isEmpty()
			|| agent.tick() - cleanStart > BlueprintPlanner.CLEAN_MAX_TICKS
			|| agent.tick() - cleanLastProgress > BlueprintPlanner.CLEAN_IDLE_TIMEOUT_TICKS) {
			stopScaffoldDig(mc);
			for (BlockPos b : scaffold) {
				if (isBreakableScaffoldNow(mc, b)) scaffoldLeft.add(blockagent.game.Fmt.pos(b));
			}
			scaffold.clear();
			cleaning = false;
			Bari.applySettings();
			Bari.stopAll();
			end();
			return;
		}
		// 剛拆掉腳下鷹架還在下墜時先等站穩再挖或尋路，避免空中挖礦速度剩五分之一且尋路起點懸空
		if (cleanWait > 0) {
			if (p.onGround() || p.isInWater() || p.getAbilities().flying) cleanWait = 0;
			else {
				cleanWait--;
				return;
			}
		}
		List<Coord> activeCoords = new ArrayList<>();
		for (BlockPos b : scaffold) {
			if (isBreakableScaffoldNow(mc, b)) activeCoords.add(new Coord(b.getX(), b.getY(), b.getZ()));
		}
		if (activeCoords.isEmpty()) return; // 剩餘皆在等伺服器放置確認

		Set<Coord> skippedCoords = new HashSet<>();
		for (BlockPos b : cleanSkipped) skippedCoords.add(new Coord(b.getX(), b.getY(), b.getZ()));
		Coord nextCoord = BlueprintPlanner.pickNextCleanupTarget(
			activeCoords,
			new Coord(p.getBlockX(), p.getBlockY(), p.getBlockZ()),
			c -> Moves.canReach(p, new BlockPos(c.x(), c.y(), c.z())),
			skippedCoords);
		if (nextCoord == null) return;
		BlockPos top = new BlockPos(nextCoord.x(), nextCoord.y(), nextCoord.z());

		if (Moves.canReach(p, top)) {
			cleanSkipped.remove(top);
			if (Bari.busy()) Bari.stopAll();
			Direction face = Moves.faceToward(p, top);
			Moves.lookAt(p, Moves.hit(top, face).getLocation());
			if (top.equals(diggingScaffold)) {
				mc.gameMode.continueDestroyBlock(top, face);
			} else {
				stopScaffoldDig(mc);
				BlockState state = mc.level.getBlockState(top);
				BreakTask.equipBestTool(mc, state);
				agent.log.log(blockagent.game.ActionLog.Source.ai, "scaffold_break", top.toShortString() + " " + RuleGuard.shortId(state));
				if (mc.gameMode.startDestroyBlock(top, face)) diggingScaffold = top;
			}
			cleanTarget = null;
			cleanIdle = 0;
			return;
		}
		stopScaffoldDig(mc);
		if (!top.equals(cleanTarget)) {
			cleanTarget = top;
			cleanWait = 0;
			path(reachScaffoldGoal(mc.level, top, p));
			cleanIdle = 0;
			return;
		}
		if (!Bari.busy() && ++cleanIdle > BlueprintPlanner.CLEAN_STALL_TICKS) {
			cleanSkipped.add(top);
			cleanTarget = null;
			cleanIdle = 0;
			// 所有剩餘可拆鷹架都已試過並略過時，收尾列為未能拆除
			if (cleanSkipped.size() >= activeCoords.size()) {
				for (Coord c : activeCoords) {
					BlockPos b = new BlockPos(c.x(), c.y(), c.z());
					agent.log.log(blockagent.game.ActionLog.Source.ai, "scaffold_skip", b.toShortString() + " 搆不到；站在 "
						+ String.format("%.2f, %.2f, %.2f", p.getX(), p.getY(), p.getZ()));
					scaffoldLeft.add(blockagent.game.Fmt.pos(b));
					scaffold.remove(b);
				}
			}
		}
	}

	private static Goal reachScaffoldGoal(Level level, BlockPos target, LocalPlayer p) {
		double reach = p.blockInteractionRange();
		double safeReach = Math.max(1.0, reach - BlueprintPlanner.REACH_MARGIN);
		List<BlockPos> spots = new ArrayList<>();
		int r = BlueprintPlanner.MAX_STAND_SEARCH_RADIUS;
		for (BlockPos q : BlockPos.betweenClosed(target.offset(-r, -5, -r), target.offset(r, 2, r))) {
			if (HazardScan.standable(level, q)
				&& BlueprintPlanner.withinReach(q.getX(), q.getY(), q.getZ(), target.getX(), target.getY(), target.getZ(),
				BlueprintPlanner.EYE_HEIGHT_STANDING, safeReach)) {
				spots.add(q.immutable());
			}
		}
		if (spots.isEmpty()) return new GoalNear(target, 3);
		spots.sort(Comparator.comparingDouble(q -> q.distToCenterSqr(p.position())));
		Goal[] goals = spots.stream().limit(MAX_CLEAN_REACH_GOALS).map(GoalBlock::new).toArray(Goal[]::new);
		return goals.length == 1 ? goals[0] : new GoalComposite(goals);
	}

	private void stopScaffoldDig(Minecraft mc) {
		if (diggingScaffold != null && mc.gameMode != null) mc.gameMode.stopDestroyBlock();
		diggingScaffold = null;
	}

	@Override
	protected void tick(Minecraft mc) {
		if (mc.level != level) {
			fail(ErrorCode.INTERRUPTED, "dimension changed");
			return;
		}
		if (cleaning) {
			cleanTick(mc);
			return;
		}
		if (!clearQueue.isEmpty()) {
			clearTick(mc);
			return;
		}
		if (!collectTick(mc)) return;
		int n = placed(mc);
		if (n > lastPlaced) {
			if (lastPlaced >= 0) markProgress();
			lastPlaced = n;
			workStallSince = agent.tick();
			baritoneProgressTick = agent.tick();
			idleTicks = 0;
		}
		if (n >= targets.size()) {
			if (building) stopBuilder(mc);
			placer.releaseControls(mc);
			if (!doors.tick(mc, this::path)) return;
			finish(null, "result=" + verb + summary());
			return;
		}
		int minExactY = placer.lowestExactY(level);
		int minPlainY = placer.lowestPlainY(level);
		if (BlueprintPlanner.shouldUseBaritone(minPlainY, minExactY, baritoneCutoffY) && !placer.isBusy()) {
			int limitY = Math.min(minExactY, baritoneCutoffY);
			if (!building || limitY != baritoneLimitY) {
				startBuilder(mc, limitY);
			} else if (agent.tick() % 5 == 0) {
				stageMaterials(mc, false);
			}
			boolean active = Bari.b().getBuilderProcess().isActive();
			if (!active) idleTicks++;
			else idleTicks = 0;
			if (BlueprintPlanner.shouldHandoffToDirect(agent.tick() - baritoneProgressTick, active, idleTicks)) {
				stopBuilder(mc);
				baritoneCutoffY = Math.min(baritoneCutoffY, minPlainY);
				markProgress();
			}
		} else {
			if (building) stopBuilder(mc);
			if (!placer.tick(mc, this)) {
				var stop = placer.checkStalled(mc);
				if (stop != null) finish(stop.code(), stop.message(), stop.hint());
				else finish(ErrorCode.PATH_BLOCKED, "remaining cells could not be placed; " + remaining(mc));
				return;
			}
		}
		if (StuckPolicy.isStalled(StuckPolicy.Category.WORK, agent.tick() - workStallSince)) {
			finish(ErrorCode.PATH_BLOCKED, "no new block placed for " + (StuckPolicy.Category.WORK.ticks() / 20) + " s (leaves, terrain or standing spot in the way; "
				+ "clear nearby obstacles or move, then call again); " + remaining(mc));
		}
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

	@Override
	protected boolean beforeTimeout(Minecraft mc) {
		if (!cleaning && !scaffold.isEmpty() && !timeoutCleanStarted) {
			timeoutCleanStarted = true;
			placer.releaseControls(mc);
			long origSeconds = timeoutTicks / 20;
			timeoutTicks += BlueprintPlanner.CLEAN_MAX_TICKS;
			finish(ErrorCode.TIMEOUT, "task exceeded " + origSeconds + " s");
			return true;
		}
		return false;
	}

	@Override
	protected void onStop(Minecraft mc) {
		placer.releaseControls(mc);
		stopDigging(mc);
		stopScaffoldDig(mc);
		Bari.stopAll();
		Bari.b().getBuilderProcess().onLostControl();
		if (!scaffold.isEmpty() && mc.level != null) {
			agent.rememberBuildScaffolds(mc.level.dimension().identifier().toString(), scaffold);
		}
	}

	/**
	 * 蓋建期間一層一層由下往上蓋；拆鷹架期間不准 Baritone 挖或放(創造模式同時放寬墜落高度以便從高處走下來)；
	 * {@link BlueprintPlacer} 先走現成站位時禁止亂放方塊，確定需要搭柱時才開 {@code allowPlace}。
	 */
	@Override
	public void adjustBaritone(baritone.api.Settings s) {
		if (building) {
			s.buildInLayers.value = true;
			s.layerOrder.value = false;
		} else if (cleaning) {
			s.allowPlace.value = false;
			s.allowBreak.value = false;
			if (Creative.isCreative(Minecraft.getInstance())) {
				s.maxFallHeightNoWater.value = Math.max(s.maxFallHeightNoWater.value, 64);
			}
		} else if (placer.isBusy() && !placer.usesScaffoldPath()) {
			s.allowPlace.value = false;
		}
	}

	@Override
	protected void onShiftTimers(long pausedTicks) {
		workStallSince += pausedTicks;
		baritoneProgressTick += pausedTicks;
		if (cleaning) {
			cleanStart += pausedTicks;
			cleanLastProgress += pausedTicks;
		}
	}

	@Override
	protected void onResume(Minecraft mc) {
		workStallSince = agent.tick();
		baritoneProgressTick = agent.tick();
		if (cleaning) {
			cleanTarget = null; // 重新規劃路線
		} else if (building) {
			startBuilder(mc, baritoneLimitY);
		} else if (placer.isBusy()) {
			placer.onResume(mc);
		} else {
			clearWait = 0;
			super.onResume(mc);
		}
	}
}
