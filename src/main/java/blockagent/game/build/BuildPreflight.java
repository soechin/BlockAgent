package blockagent.game.build;

import blockagent.game.act.FillCommands;
import blockagent.game.scan.BuildTarget;


import blockagent.game.scan.BlockDrops;
import blockagent.game.scan.BuildSite;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.scan.AreaInspection;
import blockagent.game.tools.Tools;
import blockagent.game.world.Creative;
import blockagent.game.world.RuleGuard;
import blockagent.mcp.Args;
import blockagent.core.result.Kv;
import blockagent.core.result.ToolResult;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;

/** Reads the current world and inventory for both preview and construction. */
public final class BuildPreflight {
	private static final Comparator<BlockPos> BUILD_ORDER = Comparator.<BlockPos>comparingInt(BlockPos::getY)
		.thenComparingInt(BlockPos::getZ).thenComparingInt(BlockPos::getX);
	/** 挖和拆由上往下，免得站的地方先被挖空，屋頂也不會懸著。 */
	private static final Comparator<BlockPos> DIG_ORDER = Comparator.<BlockPos>comparingInt(BlockPos::getY).reversed()
		.thenComparingInt(BlockPos::getZ).thenComparingInt(BlockPos::getX);
	public static final BuildTarget AIR = new BuildTarget(Blocks.AIR.defaultBlockState(), Set.of());
	/** 阻擋原因：舊版本在這格的方塊還在，帳本卻不是自己的(所有權不見了，或是別人放的)，認不出能不能拆。 */
	public static final String NOT_OWN = "not_own";
	/** 阻擋原因：舊版本的這格先前自己挖下去了，伺服器還沒回答，客戶端看到的空氣只是預測。 */
	public static final String UNCONFIRMED = "unconfirmed";
	/** 阻擋原因：別人放的方塊(不在帳本、不是天然的)。 */
	public static final String OTHERS = "others_block";
	/** 阻擋原因：自己另外正式放的方塊(不是這份設計、也不是走路墊腳的)。 */
	public static final String OWN_BUILD = "own_build";

	public record Design(Map<BlockPos, BuildTarget> cells, AreaInspection.Region bounds, Item material, Set<BlockPos> reserved,
				  boolean clearNatural) {
		public Design(Map<BlockPos, BuildTarget> cells, AreaInspection.Region bounds, Item material, Set<BlockPos> reserved) {
			this(cells, bounds, material, reserved, material == null);
		}

		public boolean blueprint() {
			return material == null;
		}
	}

	public enum State {
		EXISTING("existing"), BUILDABLE("buildable"), DIG("dig"), DEMOLISH("demolish"),
		OCCUPIED("occupied"), UNSUPPORTED("unsupported"), UNLOADED("unloaded"), OUTSIDE("outside");

		final String label;

		State(String label) {
			this.label = label;
		}
	}

	public record Cell(BlockPos pos, BlockState current, State state, String reason) {
		/** 預檢的阻擋明細：{@code x,y,z block=<現場> why=<原因>}。 */
		String description() {
			return Fmt.pos(pos) + " block=" + (current == null ? "unknown" : shortState(current)) + " why=" + reason;
		}

		/** 開工訊息裡的略過清單用：{@code x,y,z:<狀態>}。 */
		String brief() {
			return Fmt.pos(pos) + ":" + state.label;
		}
	}

	/**
	 * @param targets 要放(或指令模式要換成)的格子。生存模式不含門，也不含只要挖空的格子。
	 * @param digs    生存模式要先挖掉的格子(由上往下)，值是開工時看到的方塊；指令模式同樣列出，只用來計數。
	 * @param demolish digs 裡面屬於「拆掉自己蓋的舊設計」的格子。
	 * @param doors   最後用一般放置裝上的門(下半格)。
	 * @param scaffoldKept 已經和設計相符、帳本還記成自己尋路墊腳的格子：開工後改記成正式放置({@link #keepScaffold})。
	 */
	/** @param fromClearing 清場挖下來一定掉、這次要用的料，已經從 {@code missing} 扣掉(見 {@code clearingDrops}) */
	public record Check(boolean commands, Map<BlockPos, BuildTarget> targets, Map<BlockPos, BlockState> previous,
				 List<BlockPos> plants, List<Cell> blockers, Map<Integer, EnumMap<State, Integer>> layers,
				 int existing, Map<Item, Integer> missing, Map<Item, Integer> fromClearing, Map<BlockPos, BlockState> digs,
				 Set<BlockPos> demolish, Map<BlockPos, BuildTarget> doors, Set<BlockPos> scaffoldKept) {
		/** 開工後把和設計相符的自家墊腳改記成正式放置，之後尋路不會把蓋好的格子當墊腳拆掉。 */
		public void keepScaffold(blockagent.game.world.OwnershipTracker tracker) {
			for (BlockPos pos : scaffoldKept) tracker.keepAsFormal(pos);
		}

		/** 缺料清單 {@code id:數量,...}。 */
		public String missingList() {
			return counts(missing);
		}

		/** 算進來的清場掉落 {@code from_clearing=id:數量,...}；沒有時是空字串。 */
		public String fromClearingNote() {
			return fromClearing.isEmpty() ? "" : "from_clearing=" + counts(fromClearing);
		}

		private static String counts(Map<Item, Integer> items) {
			Map<String, Integer> m = new LinkedHashMap<>();
			items.forEach((item, amount) -> m.put(Inv.id(item), amount));
			return Kv.counts(m);
		}

		/** 要放的方塊格數(不含只挖空的格子)，門另計。 */
		public int placements() {
			int n = 0;
			for (BuildTarget target : targets.values()) if (!target.state().isAir()) n++;
			return n;
		}

		/** 生存模式開工前要清掉的所有格子：花草加上 digs，由上往下。 */
		public Map<BlockPos, BlockState> clearing() {
			Map<BlockPos, BlockState> all = new TreeMap<>(DIG_ORDER);
			all.putAll(digs);
			for (BlockPos pos : plants) all.put(pos, previous.get(pos));
			return all;
		}

		/** 會動到的格子數：要放的、要挖或拆的、要裝門的，同一格只算一次(只挖不放的格子也算)。 */
		public int workCells() {
			Set<BlockPos> cells = new HashSet<>(targets.keySet());
			cells.addAll(digs.keySet());
			cells.addAll(doors.keySet());
			cells.addAll(plants);
			return cells.size();
		}

		public boolean nothingToDo() {
			return targets.isEmpty() && digs.isEmpty() && doors.isEmpty();
		}

		/** 會做的事 {@code place=N dig=N demolish=N doors=N}，沒有的項目省略。 */
		public String work() {
			Kv kv = Kv.of().put("place", placements());
			int natural = digs.size() - demolish.size();
			kv.putIf(natural > 0, "dig", natural).putIf(!demolish.isEmpty(), "demolish", demolish.size())
				.putIf(!doors.isEmpty(), "doors", doors.size());
			return kv.toString();
		}

		/** 略過的格子 {@code skipped=N skipped_at=x,y,z:occupied;...}；沒有略過時是空字串。 */
		public String skipped(int limit) {
			if (blockers.isEmpty()) return "";
			return "skipped=" + blockers.size() + " skipped_at="
				+ String.join(";", blockers.stream().limit(limit).map(Cell::brief).toList())
				+ (blockers.size() > limit ? ";..." : "");
		}

		/**
		 * dry_run 的預檢結果(唯讀)。label 是開頭的鍵值，例如 {@code design=wall}。
		 * 各高度的施工條件一行一層，阻擋明細每頁最多 32 格。
		 */
		public ToolResult preview(String label, int offset) {
			StringBuilder text = new StringBuilder(Kv.of("DRY_RUN").raw(label).put("method", commands ? "commands" : "nav")
				.put("existing", existing).put("buildable", workCells()).put("blocked", blockers.size()).toString());
			text.append("\n").append(Kv.of("work").raw(work()).putIf(!plants.isEmpty(), "plants_first", plants.size()));
			for (var layer : layers.entrySet()) {
				Kv kv = Kv.of("layer").put("y", layer.getKey());
				for (State state : State.values()) {
					if (!layer.getValue().containsKey(state)
						&& (state == State.OUTSIDE || state == State.DIG || state == State.DEMOLISH)) continue;
					kv.put(state.label, layer.getValue().getOrDefault(state, 0));
				}
				text.append("\n").append(kv);
			}
			text.append("\nmissing=").append(missingList());
			if (!fromClearing.isEmpty()) text.append(" ").append(fromClearingNote());
			int end = Math.min(offset + AreaInspection.PAGE_SIZE, blockers.size());
			for (int i = offset; i < end; i++) text.append("\n- ").append(blockers.get(i).description());
			if (end < blockers.size()) text.append("\nnext_offset=").append(end);
			return ToolResult.ok(text.toString());
		}
	}

	private BuildPreflight() {
	}

	/** 方塊狀態的原版寫法，省略 minecraft:。 */
	public static String shortState(BlockState state) {
		String s = BlockStateParser.serialize(state);
		return s.startsWith("minecraft:") ? s.substring(10) : s;
	}

	public static Design wall(Args args) {
		BlockPos from = Tools.corner(args, "from"), to = Tools.corner(args, "to");
		int height = args.integer("height", 1, 1, 16);
		if (from.getX() != to.getX() && from.getZ() != to.getZ()) {
			throw new Args.BadArgument("a wall must be straight: from and to need the same x or the same z");
		}
		int y = Math.min(from.getY(), to.getY());
		var region = AreaInspection.Region.between(from.atY(y), to.atY(addHeight(y, height - 1)));
		region.volume();
		Item material = Tools.parseItem(args.str("material"));
		BuildTarget target = uniform(material);
		Map<BlockPos, BuildTarget> cells = new LinkedHashMap<>();
		for (BlockPos pos : region.positions()) cells.put(pos.immutable(), target);
		return new Design(cells, region, material, Set.of(), args.bool("clear_natural", true));
	}

	private static int addHeight(int y, int height) {
		if ((long) y + height > Integer.MAX_VALUE) throw new Args.BadArgument("height exceeds the coordinate range");
		return y + height;
	}

	private static BuildTarget uniform(Item material) {
		if (!(material instanceof BlockItem item)) throw new Args.BadArgument(Inv.id(material) + " is not a block");
		return new BuildTarget(item.getBlock().defaultBlockState(), Set.of());
	}

	static boolean isDoor(BuildTarget target) {
		return target.state().getBlock() instanceof DoorBlock;
	}

	public static boolean isLowerDoor(BuildTarget target) {
		return isDoor(target) && target.state().getValue(DoorBlock.HALF) == DoubleBlockHalf.LOWER;
	}

	/** 這份藍圖的舊版本在這格蓋的、而且是自己放的方塊。舊版本可能有好幾版，符合其中一版就算。 */
	private static boolean ownOldDesign(RuleGuard guard, Level level, BlockPos pos, BlockState current, List<BuildTarget> old) {
		return matchesOld(current, old) && guard.isOwned(pos) && current.getDestroySpeed(level, pos) >= 0
			&& guard.canBreak(level, pos).allowed();
	}

	/** 這格現在的方塊和舊版本其中一版在這格的方塊相符(不管是誰放的)。 */
	private static boolean matchesOld(BlockState current, List<BuildTarget> old) {
		if (old == null) return false;
		for (BuildTarget target : old) if (!target.state().isAir() && target.matches(current)) return true;
		return false;
	}

	/** 走路時自己墊腳留下、帳本還記著的方塊：清場時和天然方塊一樣挖掉(施工範圍裡的尋路墊腳不留，goto 不自己收回)。 */
	private static boolean clearableScaffold(RuleGuard guard, Level level, BlockPos pos, BlockState current) {
		return guard.isPathScaffold(pos.getX(), pos.getY(), pos.getZ(), current) && current.getDestroySpeed(level, pos) >= 0
			&& guard.canBreak(level, pos).allowed();
	}

	/**
	 * 擋在設計格上、清場不動的方塊為什麼不動，讓 AI 分得出是誰的：{@link #OTHERS} 別人放的，{@link #OWN_BUILD} 自己另外蓋的
	 * (正式放置，不是墊腳)，{@code own_scaffold} 自己走路墊腳的、{@code natural} 天然方塊，這兩種只在這次不清場({@code clear_natural=false})
	 * 時留著，{@code protected} 規矩不准拆(門框、任務保留的格子、挖不動的)。設計要放方塊時另附 {@code want=}。
	 */
	private static String blockedReason(RuleGuard guard, Level level, BlockPos pos, BlockState current, BuildTarget target) {
		boolean own = guard.isOwned(level, pos, current);
		boolean natural = guard.isNatural(current);
		String reason;
		if (!own && !natural) reason = OTHERS;
		else if (!guard.canBreak(level, pos).allowed() || current.getDestroySpeed(level, pos) < 0) reason = "protected";
		else if (own) reason = guard.isPathScaffold(pos.getX(), pos.getY(), pos.getZ(), current) ? "own_scaffold" : OWN_BUILD;
		else reason = "natural";
		return target.state().isAir() ? reason : reason + " want=" + shortState(target.state());
	}

	public static Check inspect(RuleGuard guard, Minecraft mc, Design design) {
		return inspect(guard, mc, design, Map.of(), _ -> false);
	}

	/**
	 * 逐格比對設計和現場。{@code before} 是這份藍圖還沒施工完成的舊版本，每格列出各版的目標(沒有舊版本就是空的)。
	 * 只在舊版本有、這一版沒有的格子，自己蓋的舊方塊也要拆掉；這種格子沒載入(看不到)、先前自己挖下去伺服器還沒回答
	 * ({@code unanswered}，看到的是預測)，或方塊和舊版相符卻不是自己的(認不出來)時列為阻擋，
	 * 呼叫端才不會把舊版本當成處理完了(拆除時刪紀錄、續建時把舊版本從紀錄拿掉)。
	 */
	public static Check inspect(RuleGuard guard, Minecraft mc, Design design, Map<BlockPos, List<BuildTarget>> before,
								Predicate<BlockPos> unanswered) {
		boolean commands = FillCommands.available(mc) && commandMaterials(mc, design);
		Check check = inspect(guard, mc, design, before, unanswered, commands);
		// 指令會蓋掉有方塊實體的格子(例如舊版藍圖自己放的箱子)時，整個改用一般施工，保留原版的掉落與方塊實體處理
		if (commands && check.targets().keySet().stream().anyMatch(p -> {
			BlockState prev = check.previous().get(p);
			return prev != null && prev.hasBlockEntity();
		})) {
			return inspect(guard, mc, design, before, unanswered, false);
		}
		return check;
	}

	/** 設計裡的方塊都能用指令放嗎：都在創造物品欄裡(不是管理員方塊)。有方塊實體的方塊用指令放出來是空的，可以放。 */
	private static boolean commandMaterials(Minecraft mc, Design design) {
		Set<net.minecraft.world.level.block.Block> blocks = new HashSet<>();
		for (BuildTarget target : design.cells().values()) {
			BlockState st = target.state();
			if (st.isAir() || !blocks.add(st.getBlock())) continue;
			if (!Creative.inCreativeTabs(mc, st.getBlock().asItem())) return false;
		}
		return true;
	}

	private static Check inspect(RuleGuard guard, Minecraft mc, Design design, Map<BlockPos, List<BuildTarget>> before,
								 Predicate<BlockPos> unanswered, boolean commands) {
		var level = mc.level;
		Map<BlockPos, BuildTarget> targets = new LinkedHashMap<>();
		Map<BlockPos, BlockState> previous = new LinkedHashMap<>();
		Map<BlockPos, Cell> issues = new LinkedHashMap<>();
		List<BlockPos> plants = new ArrayList<>();
		Map<Integer, EnumMap<State, Integer>> layers = new TreeMap<>();
		Map<BlockPos, BlockState> digs = new TreeMap<>(DIG_ORDER);
		Set<BlockPos> demolish = new HashSet<>();
		Map<BlockPos, BuildTarget> doors = new LinkedHashMap<>();
		Set<BlockPos> all = new TreeSet<>(BUILD_ORDER);
		all.addAll(design.cells().keySet());
		all.addAll(before.keySet());
		var positions = List.copyOf(all);
		int existing = 0;
		Set<BlockPos> scaffoldKept = new HashSet<>();
		for (BlockPos pos : positions) {
			var target = design.cells().get(pos);
			boolean valid = level.isInWorldBounds(pos) && level.getWorldBorder().isWithinBounds(pos);
			if (target == null) {
				// 只在上一版出現的格子：自己蓋的舊方塊拆掉；看不到的、相符卻認不出是自己的列為阻擋；其他的不管
				if (!valid) continue;
				if (!AreaInspection.loaded(level, pos)) {
					issues.put(pos, new Cell(pos, null, State.UNLOADED, State.UNLOADED.label));
					continue;
				}
				BlockState current = level.getBlockState(pos);
				if (unanswered.test(pos)) {
					issues.put(pos, new Cell(pos, current, State.OCCUPIED, UNCONFIRMED));
					continue;
				}
				if (ownOldDesign(guard, level, pos, current, before.get(pos))) {
					digs.put(pos, current);
					demolish.add(pos);
					previous.put(pos, current);
					if (commands) targets.put(pos, AIR);
				} else if (matchesOld(current, before.get(pos))) {
					issues.put(pos, new Cell(pos, current, State.OCCUPIED, guard.isOwned(pos) ? "protected" : NOT_OWN));
				}
				continue;
			}
			if (!valid) {
				issues.put(pos, new Cell(pos, null, State.OUTSIDE, State.OUTSIDE.label));
				continue;
			}
			if (!AreaInspection.loaded(level, pos)) {
				issues.put(pos, new Cell(pos, null, State.UNLOADED, State.UNLOADED.label));
				continue;
			}
			BlockState current = level.getBlockState(pos);
			if (target.matches(current)) {
				count(layers, pos, State.EXISTING);
				existing++;
				if (!current.isAir() && guard.isPathScaffold(pos.getX(), pos.getY(), pos.getZ(), current)) scaffoldKept.add(pos);
				continue;
			}
			// 藍圖與允許清場的直線牆(clear_natural=true)共用同一套花草與天然方塊清場規則
			boolean blueprint = design.blueprint();
			boolean door = isDoor(target);
			boolean plant = guard.clearablePlant(level, pos, current);
			boolean open = current.isAir() || current.canBeReplaced() || plant;
			if (open) {
				if (target.state().isAir()) { // 要空著：空氣、可替換方塊和花草都不用動
					count(layers, pos, State.EXISTING);
					existing++;
					continue;
				}
				var verdict = plant && !commands ? RuleGuard.Verdict.ALLOW : guard.canPlaceInto(level, pos);
				if (!verdict.allowed()) {
					issues.put(pos, new Cell(pos, current, State.OCCUPIED, "protected"));
					continue;
				}
				previous.put(pos, current);
				if (door) {
					// 門的兩格都要先清空，下半格最後用一般放置裝上。水、雪片這類可替換的方塊放門時會直接蓋掉，
					// 不能當花草去挖
					if (!current.isAir()) {
						if (commands) targets.put(pos, AIR);
						else if (plant) plants.add(pos);
					}
					if (isLowerDoor(target)) doors.put(pos, target);
				} else {
					targets.put(pos, target);
					if (plant && !commands) plants.add(pos);
				}
				continue;
			}
			boolean natural = design.clearNatural() && guard.clearableNatural(level, pos, current);
			boolean old = blueprint && !natural && ownOldDesign(guard, level, pos, current, before.get(pos));
			boolean scaffold = design.clearNatural() && !natural && !old && clearableScaffold(guard, level, pos, current);
			if (!natural && !old && !scaffold) {
				issues.put(pos, new Cell(pos, current, State.OCCUPIED, blockedReason(guard, level, pos, current, target)));
				continue;
			}
			digs.put(pos, current);
			if (old) demolish.add(pos);
			previous.put(pos, current);
			if (door) {
				if (commands) targets.put(pos, AIR);
				if (isLowerDoor(target)) doors.put(pos, target);
			} else if (!target.state().isAir() || commands) {
				targets.put(pos, target);
			}
		}
		if (!commands) {
			Set<BlockPos> fill = new HashSet<>();
			targets.forEach((pos, target) -> {
				if (!target.state().isAir()) fill.add(pos);
			});
			var floating = BuildSite.floating(level, fill, digs.keySet());
			for (BlockPos pos : floating) {
				targets.remove(pos);
				digs.remove(pos);
				demolish.remove(pos);
				issues.put(pos, new Cell(pos, previous.remove(pos), State.UNSUPPORTED, State.UNSUPPORTED.label));
			}
			plants.removeIf(floating::contains);
		}
		for (BlockPos pos : digs.keySet()) count(layers, pos, demolish.contains(pos) ? State.DEMOLISH : State.DIG);
		for (BlockPos pos : targets.keySet()) if (!digs.containsKey(pos)) count(layers, pos, State.BUILDABLE);
		for (BlockPos pos : doors.keySet()) if (!digs.containsKey(pos)) count(layers, pos, State.BUILDABLE);
		var blockers = positions.stream().filter(issues::containsKey).map(issues::get).toList();
		blockers.forEach(cell -> count(layers, cell.pos(), cell.state()));
		Map<Item, Integer> missing = new LinkedHashMap<>();
		Map<Item, Integer> fromClearing = new LinkedHashMap<>();
		if (!commands) {
			Map<Item, Integer> required = new LinkedHashMap<>();
			for (BuildTarget target : targets.values()) {
				if (target.state().isAir()) continue;
				Item item = design.blueprint() ? target.state().getBlock().asItem() : design.material();
				required.merge(item, 1, Integer::sum);
			}
			for (BuildTarget door : doors.values()) required.merge(door.state().getBlock().asItem(), 1, Integer::sum);
			// 創造模式放方塊不會用掉，每種有 1 個就夠(牆、房子、藍圖都一樣)；挖了也不掉東西
			boolean onePerType = Creative.isCreative(mc);
			Map<Item, Integer> drops = onePerType ? Map.of() : clearingDrops(mc.player, digs);
			required.forEach((item, amount) -> {
				int need = (onePerType ? 1 : amount) - Inv.count(mc.player, item);
				int dug = Math.min(Math.max(need, 0), drops.getOrDefault(item, 0));
				if (dug > 0) fromClearing.put(item, dug);
				if (need - dug > 0) missing.put(item, need - dug);
			});
		}
		return new Check(commands, targets, previous, plants, blockers, layers, existing, missing, fromClearing, digs, demolish, doors,
			scaffoldKept);
	}

	/**
	 * 清場(挖天然方塊、拆舊版本與墊腳)一定掉的物品：每格用 {@code BuildTask} 清場時會拿的工具
	 * ({@code BreakBlock.equipBestTool} 挑的 {@link Inv#findDefaultMiningTool}，沒有就空手)，照原版掉落表的保底數量({@link BlockDrops#guaranteed})。
	 * 清場後 {@code BuildTask} 先撿掉落物再開始放，所以這些可以算進材料；看運氣才掉的不算。
	 */
	private static Map<Item, Integer> clearingDrops(Player player, Map<BlockPos, BlockState> digs) {
		Map<Item, Integer> out = new LinkedHashMap<>();
		for (BlockState state : digs.values()) {
			int slot = Inv.findDefaultMiningTool(player, state, Inv.MAIN_SIZE);
			ItemStack tool = slot < 0 ? ItemStack.EMPTY : Inv.stackAt(player, slot);
			BlockDrops.guaranteed(state, tool).forEach((item, n) -> out.merge(item, n, Integer::sum));
		}
		return out;
	}

	private static void count(Map<Integer, EnumMap<State, Integer>> layers, BlockPos pos, State state) {
		layers.computeIfAbsent(pos.getY(), ignored -> new EnumMap<>(State.class)).merge(state, 1, Integer::sum);
	}
}
