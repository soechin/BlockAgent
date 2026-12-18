package blockagent.core.nav;

import blockagent.core.world.DoorwayPolicy;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 尋路失敗傾印與離線重播(純邏輯，不引用 Minecraft 類別)。
 * 將搜尋讀過的格子、規則、起訖、可用材料、節點預算、目標版本、短暫實體阻擋成本與預期結果序列化成 JSON，
 * {@code core} 的單元測試可直接載入重跑並比對結果與展開數。
 */
public final class SearchDump {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	public record Snapshot(
		long goalVersion,
		int startX, int startY, int startZ,
		Goal goal,
		PathRules rules,
		int availableScaffold,
		SearchConfig config,
		RecordedGrid grid,
		String expectedStatus,
		int expectedExpanded
	) {
		/** 直接用同一份輸入重跑尋路器，供離線重播比對。 */
		public SearchResult replay() {
			return RouteSearch.find(grid, startX, startY, startZ, goal, rules, availableScaffold, config);
		}
	}

	/** 傾印自帶的離線網格(世界高度範圍外是空的，範圍內未記錄的格子一律視為 {@link Cell#UNLOADED})。 */
	public static final class RecordedGrid implements NavGrid {
		private final Map<Long, CellEntry> entries = new HashMap<>();
		private final Set<String> ironSwitches = new java.util.HashSet<>();
		private final Set<Long> pressurePlates = new java.util.HashSet<>();
		private final Set<Long> noPartialStop = new java.util.HashSet<>();
		private final Set<List<Integer>> breathBlocked = new java.util.HashSet<>();
		private int worldMinY = Integer.MIN_VALUE;
		private int worldMaxY = Integer.MAX_VALUE;

		public record CellEntry(int x, int y, int z, Cell cell, boolean canBreak, boolean canPlace,
								double dangerMultiplier, double transientPenalty, double breakPenalty) {
		}

		public void put(int x, int y, int z, Cell cell, boolean canBreak, boolean canPlace,
						double dangerMultiplier, double transientPenalty) {
			put(x, y, z, cell, canBreak, canPlace, dangerMultiplier, transientPenalty, NavCosts.BREAK_PENALTY_TICKS);
		}

		/** {@code breakPenalty}：挖掉這一格另外加的成本({@link NavGrid#breakPenaltyTicks})。 */
		public void put(int x, int y, int z, Cell cell, boolean canBreak, boolean canPlace,
						double dangerMultiplier, double transientPenalty, double breakPenalty) {
			entries.put(Goal.key(x, y, z), new CellEntry(x, y, z, cell, canBreak, canPlace, dangerMultiplier, transientPenalty, breakPenalty));
		}

		/** 世界的高度範圍(含兩端)；範圍外的格子確定是空的，不能挖也不能放。 */
		public void worldHeight(int minY, int maxY) {
			worldMinY = minY;
			worldMaxY = maxY;
		}

		private boolean outsideWorld(int y) {
			return y < worldMinY || y > worldMaxY;
		}

		public void addIronSwitch(int fx, int fy, int fz, int dx, int dy, int dz) {
			ironSwitches.add(fx + "," + fy + "," + fz + "->" + dx + "," + dy + "," + dz);
		}

		public void addPressurePlate(int x, int y, int z) {
			pressurePlates.add(Goal.key(x, y, z));
		}

		/** 部分路徑不准停在這一格。 */
		public void forbidPartialStop(int x, int y, int z) {
			noPartialStop.add(Goal.key(x, y, z));
		}

		/** 從 a 走到 b 會穿過禁入的龍息雲。沒記下的移動視為不穿過，所以只有重播同一次搜尋時才準。 */
		public void addBreathBlocked(int ax, int ay, int az, int bx, int by, int bz) {
			breathBlocked.add(List.of(ax, ay, az, bx, by, bz));
		}

		public Map<Long, CellEntry> entries() {
			return entries;
		}

		@Override
		public Cell cell(int x, int y, int z) {
			if (outsideWorld(y)) return Cell.AIR_INDOOR;
			CellEntry e = entries.get(Goal.key(x, y, z));
			return e == null ? Cell.UNLOADED : e.cell();
		}

		@Override
		public boolean canBreak(int x, int y, int z) {
			CellEntry e = entries.get(Goal.key(x, y, z));
			return e != null && e.canBreak();
		}

		@Override
		public boolean canPlace(int x, int y, int z) {
			CellEntry e = entries.get(Goal.key(x, y, z));
			return e != null && e.canPlace();
		}

		@Override
		public double dangerMultiplier(int x, int y, int z) {
			CellEntry e = entries.get(Goal.key(x, y, z));
			return e == null ? 1.0 : e.dangerMultiplier();
		}

		@Override
		public boolean partialStopAllowed(int x, int y, int z) {
			return !noPartialStop.contains(Goal.key(x, y, z));
		}

		@Override
		public boolean breathBlocked(int ax, int ay, int az, int bx, int by, int bz) {
			return !breathBlocked.isEmpty() && breathBlocked.contains(List.of(ax, ay, az, bx, by, bz));
		}

		@Override
		public double transientPenalty(int x, int y, int z) {
			CellEntry e = entries.get(Goal.key(x, y, z));
			return e == null ? 0.0 : e.transientPenalty();
		}

		@Override
		public double breakPenaltyTicks(int x, int y, int z) {
			CellEntry e = entries.get(Goal.key(x, y, z));
			return e == null ? NavCosts.BREAK_PENALTY_TICKS : e.breakPenalty();
		}

		@Override
		public boolean hasIronDoorSwitch(int fromX, int fromY, int fromZ, int doorX, int doorY, int doorZ) {
			return ironSwitches.contains(fromX + "," + fromY + "," + fromZ + "->" + doorX + "," + doorY + "," + doorZ);
		}

		@Override
		public boolean hasPressurePlate(int x, int y, int z) {
			return pressurePlates.contains(Goal.key(x, y, z));
		}
	}

	private SearchDump() {
	}

	/** 把一次搜尋的輸入與預期結果序列化成 JSON。 */
	public static String toJson(Snapshot s) {
		Map<String, Object> root = new LinkedHashMap<>();
		root.put("goalVersion", s.goalVersion());
		root.put("start", List.of(s.startX(), s.startY(), s.startZ()));
		root.put("goal", encodeGoal(s.goal()));
		root.put("rules", encodeRules(s.rules()));
		root.put("availableScaffold", s.availableScaffold());
		root.put("config", encodeConfig(s.config()));
		if (s.expectedStatus() != null) root.put("expectedStatus", s.expectedStatus());
		if (s.expectedExpanded() >= 0) root.put("expectedExpanded", s.expectedExpanded());

		List<Map<String, Object>> cells = new ArrayList<>();
		s.grid().entries().values().stream()
			.sorted((a, b) -> {
				int c = Integer.compare(a.x(), b.x());
				if (c != 0) return c;
				c = Integer.compare(a.y(), b.y());
				return c != 0 ? c : Integer.compare(a.z(), b.z());
			})
			.forEach(e -> cells.add(encodeEntry(e)));
		root.put("cells", cells);
		if (s.grid().worldMinY != Integer.MIN_VALUE || s.grid().worldMaxY != Integer.MAX_VALUE) {
			root.put("worldHeight", List.of(s.grid().worldMinY, s.grid().worldMaxY));
		}
		if (!s.grid().ironSwitches.isEmpty()) root.put("ironSwitches", s.grid().ironSwitches.stream().sorted().toList());
		if (!s.grid().pressurePlates.isEmpty()) {
			List<List<Integer>> plates = new ArrayList<>();
			for (long k : s.grid().pressurePlates) {
				plates.add(decodeKey(k));
			}
			root.put("pressurePlates", plates);
		}
		if (!s.grid().noPartialStop.isEmpty()) {
			List<List<Integer>> stops = new ArrayList<>();
			for (long k : s.grid().noPartialStop) stops.add(decodeKey(k));
			stops.sort(SearchDump::compareInts);
			root.put("noPartialStop", stops);
		}
		if (!s.grid().breathBlocked.isEmpty()) {
			root.put("breathBlocked", s.grid().breathBlocked.stream().sorted(SearchDump::compareInts).toList());
		}
		return GSON.toJson(root) + "\n";
	}

	public static Snapshot fromJson(String json) {
		JsonObject o = JsonParser.parseString(json).getAsJsonObject();
		long version = o.get("goalVersion").getAsLong();
		JsonArray st = o.getAsJsonArray("start");
		int sx = st.get(0).getAsInt(), sy = st.get(1).getAsInt(), sz = st.get(2).getAsInt();
		Goal goal = decodeGoal(o.getAsJsonObject("goal"));
		PathRules rules = decodeRules(o.getAsJsonObject("rules"));
		int scaffold = o.get("availableScaffold").getAsInt();
		SearchConfig cfg = decodeConfig(o.getAsJsonObject("config"), version);
		String expStatus = o.has("expectedStatus") ? o.get("expectedStatus").getAsString() : null;
		int expExpanded = o.has("expectedExpanded") ? o.get("expectedExpanded").getAsInt() : -1;

		RecordedGrid grid = new RecordedGrid();
		for (JsonElement el : o.getAsJsonArray("cells")) {
			decodeEntry(el.getAsJsonObject(), grid);
		}
		if (o.has("worldHeight")) {
			JsonArray h = o.getAsJsonArray("worldHeight");
			grid.worldHeight(h.get(0).getAsInt(), h.get(1).getAsInt());
		}
		if (o.has("ironSwitches")) {
			for (JsonElement el : o.getAsJsonArray("ironSwitches")) {
				String[] parts = el.getAsString().split("->");
				String[] f = parts[0].split(",");
				String[] d = parts[1].split(",");
				grid.addIronSwitch(Integer.parseInt(f[0]), Integer.parseInt(f[1]), Integer.parseInt(f[2]),
					Integer.parseInt(d[0]), Integer.parseInt(d[1]), Integer.parseInt(d[2]));
			}
		}
		if (o.has("pressurePlates")) {
			for (JsonElement el : o.getAsJsonArray("pressurePlates")) {
				JsonArray p = el.getAsJsonArray();
				grid.addPressurePlate(p.get(0).getAsInt(), p.get(1).getAsInt(), p.get(2).getAsInt());
			}
		}
		if (o.has("noPartialStop")) {
			for (JsonElement el : o.getAsJsonArray("noPartialStop")) {
				JsonArray p = el.getAsJsonArray();
				grid.forbidPartialStop(p.get(0).getAsInt(), p.get(1).getAsInt(), p.get(2).getAsInt());
			}
		}
		if (o.has("breathBlocked")) {
			for (JsonElement el : o.getAsJsonArray("breathBlocked")) {
				JsonArray e = el.getAsJsonArray();
				grid.addBreathBlocked(e.get(0).getAsInt(), e.get(1).getAsInt(), e.get(2).getAsInt(),
					e.get(3).getAsInt(), e.get(4).getAsInt(), e.get(5).getAsInt());
			}
		}
		return new Snapshot(version, sx, sy, sz, goal, rules, scaffold, cfg, grid, expStatus, expExpanded);
	}

	/** {@link Goal#key} 的反解。 */
	private static List<Integer> decodeKey(long k) {
		return List.of((int) (k >> 38), (int) (k << 52 >> 52), (int) (k << 26 >> 38));
	}

	private static int compareInts(List<Integer> a, List<Integer> b) {
		for (int i = 0; i < a.size(); i++) {
			int c = Integer.compare(a.get(i), b.get(i));
			if (c != 0) return c;
		}
		return 0;
	}

	private static Map<String, Object> encodeGoal(Goal goal) {
		Map<String, Object> m = new LinkedHashMap<>();
		switch (goal) {
			case Goal.Block b -> {
				m.put("type", "block");
				m.put("x", b.x());
				m.put("y", b.y());
				m.put("z", b.z());
			}
			case Goal.Near n -> {
				m.put("type", "near");
				m.put("x", n.x());
				m.put("y", n.y());
				m.put("z", n.z());
				m.put("range", n.range());
			}
			case Goal.Beside b -> {
				m.put("type", "beside");
				m.put("x", b.x());
				m.put("y", b.y());
				m.put("z", b.z());
			}
			case Goal.Column c -> {
				m.put("type", "column");
				m.put("x", c.x());
				m.put("z", c.z());
			}
			case Goal.NearColumn nc -> {
				m.put("type", "near_column");
				m.put("x", nc.x());
				m.put("z", nc.z());
				m.put("range", nc.range());
			}
			case Goal.Away a -> {
				m.put("type", "away");
				m.put("distance", a.distance());
				m.put("from", a.from().stream().map(sp -> List.of(sp.x(), sp.z())).toList());
			}
			case Goal.Landing l -> {
				m.put("type", "landing");
				m.put("x", l.x());
				m.put("z", l.z());
				m.put("range", l.range());
				m.put("layerY", l.layerY());
				m.put("cells", l.cells().stream().sorted().toList());
			}
			case Goal.Ahead a -> {
				m.put("type", "ahead");
				m.put("from", List.of(a.fromX(), a.fromZ()));
				m.put("to", List.of(a.toX(), a.toZ()));
				m.put("reach", a.reach());
				m.put("halfWidth", a.halfWidth());
				m.put("baseY", a.baseY());
				if (a.toY() != null) m.put("toY", a.toY());
				m.put("heightSlack", a.heightSlack());
			}
			case Goal.AnyOf any -> {
				m.put("type", "any_of");
				m.put("goals", any.goals().stream().map(SearchDump::encodeGoal).toList());
			}
			case Goal.Within w -> {
				// 範圍 lambda 無法通用序列化，只留內部目標(若需傾印 Within 可由上層展開成 Landing)
				m.put("type", "within");
				m.put("goal", encodeGoal(w.goal()));
			}
		}
		return m;
	}

	private static Goal decodeGoal(JsonObject o) {
		return switch (o.get("type").getAsString()) {
			case "block" -> new Goal.Block(o.get("x").getAsInt(), o.get("y").getAsInt(), o.get("z").getAsInt());
			case "near" -> new Goal.Near(o.get("x").getAsInt(), o.get("y").getAsInt(), o.get("z").getAsInt(), o.get("range").getAsInt());
			case "beside" -> new Goal.Beside(o.get("x").getAsInt(), o.get("y").getAsInt(), o.get("z").getAsInt());
			case "column" -> new Goal.Column(o.get("x").getAsInt(), o.get("z").getAsInt());
			case "near_column" -> new Goal.NearColumn(o.get("x").getAsInt(), o.get("z").getAsInt(), o.get("range").getAsInt());
			case "away" -> {
				List<Goal.Spot> from = new ArrayList<>();
				for (JsonElement el : o.getAsJsonArray("from")) {
					JsonArray a = el.getAsJsonArray();
					from.add(new Goal.Spot(a.get(0).getAsInt(), a.get(1).getAsInt()));
				}
				yield new Goal.Away(from, o.get("distance").getAsDouble());
			}
			case "landing" -> {
				Set<Long> cells = new java.util.HashSet<>();
				for (JsonElement el : o.getAsJsonArray("cells")) cells.add(el.getAsLong());
				yield new Goal.Landing(o.get("x").getAsInt(), o.get("z").getAsInt(), o.get("range").getAsInt(), o.get("layerY").getAsInt(), cells);
			}
			case "ahead" -> {
				JsonArray from = o.getAsJsonArray("from"), to = o.getAsJsonArray("to");
				Integer toY = o.has("toY") ? o.get("toY").getAsInt() : null;
				yield new Goal.Ahead(from.get(0).getAsInt(), from.get(1).getAsInt(), to.get(0).getAsInt(), to.get(1).getAsInt(),
					o.get("reach").getAsDouble(), o.get("halfWidth").getAsDouble(), o.get("baseY").getAsDouble(), toY, o.get("heightSlack").getAsInt());
			}
			case "any_of" -> {
				List<Goal> parts = new ArrayList<>();
				for (JsonElement el : o.getAsJsonArray("goals")) parts.add(decodeGoal(el.getAsJsonObject()));
				yield new Goal.AnyOf(parts);
			}
			case "within" -> decodeGoal(o.getAsJsonObject("goal"));
			default -> throw new IllegalArgumentException("未知目標類型：" + o.get("type"));
		};
	}

	private static Map<String, Object> encodeRules(PathRules r) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("breaks", r.breaks());
		m.put("places", r.places());
		m.put("sprints", r.sprints());
		m.put("maxFall", r.maxFall());
		m.put("cheapScaffold", r.cheapScaffold());
		m.put("portals", r.portals());
		m.put("approach", r.approach());
		m.put("builds", r.builds());
		m.put("padsStart", r.padsStart());
		return m;
	}

	private static PathRules decodeRules(JsonObject o) {
		return new PathRules(
			o.get("breaks").getAsBoolean(),
			o.get("places").getAsBoolean(),
			o.get("sprints").getAsBoolean(),
			o.get("maxFall").getAsInt(),
			o.get("cheapScaffold").getAsBoolean(),
			o.get("portals").getAsBoolean(),
			o.get("approach").getAsBoolean(),
			// 關不關門只影響執行器，搜尋用不到，傾印不記
			PathRules.FREE.closesDoors(),
			o.has("builds") && o.get("builds").getAsBoolean(),
			o.has("padsStart") && o.get("padsStart").getAsBoolean());
	}

	private static Map<String, Object> encodeConfig(SearchConfig c) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("totalNodeBudget", c.totalNodeBudget());
		m.put("perTickNodeQuota", c.perTickNodeQuota());
		m.put("phase1DetourMultiplier", c.phase1DetourMultiplier());
		m.put("phase1DetourSlackTicks", c.phase1DetourSlackTicks());
		m.put("phase1DetourCapEnabled", c.phase1DetourCapEnabled());
		m.put("localShapingRequiresOpenSky", c.localShapingRequiresOpenSky());
		m.put("maxCandidatesPerCell", c.maxCandidatesPerCell());
		m.put("allowBudgetPartial", c.allowBudgetPartial());
		m.put("allowBoundaryPartial", c.allowBoundaryPartial());
		m.put("enableDiagnosticRelaxation", c.enableDiagnosticRelaxation());
		m.put("enabledDrivers", c.enabledDrivers().stream().map(Enum::name).sorted().toList());
		m.put("returnNodeBudget", c.returnNodeBudget());
		SearchConfig.Arrival a = c.arrival();
		if (a != null) m.put("arrival", List.of(a.fromX(), a.fromY(), a.fromZ(), a.toX(), a.toY(), a.toZ(), a.dug()));
		return m;
	}

	private static SearchConfig decodeConfig(JsonObject o, long version) {
		EnumSet<MoveKind> drivers = EnumSet.noneOf(MoveKind.class);
		for (JsonElement el : o.getAsJsonArray("enabledDrivers")) {
			drivers.add(MoveKind.valueOf(el.getAsString()));
		}
		return new SearchConfig(
			o.get("totalNodeBudget").getAsInt(),
			o.get("perTickNodeQuota").getAsInt(),
			o.get("phase1DetourMultiplier").getAsDouble(),
			o.get("phase1DetourSlackTicks").getAsDouble(),
			o.get("phase1DetourCapEnabled").getAsBoolean(),
			o.get("localShapingRequiresOpenSky").getAsBoolean(),
			o.get("maxCandidatesPerCell").getAsInt(),
			o.get("allowBudgetPartial").getAsBoolean(),
			o.get("allowBoundaryPartial").getAsBoolean(),
			o.get("enableDiagnosticRelaxation").getAsBoolean(),
			drivers,
			version,
			o.get("returnNodeBudget").getAsInt(),
			decodeArrival(o));
	}

	private static SearchConfig.Arrival decodeArrival(JsonObject o) {
		if (!o.has("arrival")) return null;
		JsonArray a = o.getAsJsonArray("arrival");
		return new SearchConfig.Arrival(a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt(), a.get(3).getAsInt(), a.get(4).getAsInt(),
			a.get(5).getAsInt(), a.get(6).getAsBoolean());
	}

	private static Map<String, Object> encodeEntry(RecordedGrid.CellEntry e) {
		Cell c = e.cell();
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("p", List.of(e.x(), e.y(), e.z()));
		if (c.state() != Cell.StateKind.KNOWN) m.put("state", c.state().name());
		if (c.minY() != 0.0) m.put("minY", c.minY());
		if (c.maxY() != 0.0) m.put("maxY", c.maxY());
		if (!c.boxes().isEmpty()) {
			List<List<Double>> bs = new ArrayList<>();
			for (Box3 b : c.boxes()) bs.add(List.of(b.minX(), b.minY(), b.minZ(), b.maxX(), b.maxY(), b.maxZ()));
			m.put("boxes", bs);
		}
		if (c.solidSupport()) m.put("solid", true);
		if (c.passable()) m.put("pass", true);
		if (c.replaceable()) m.put("repl", true);
		if (c.fluid() != Cell.FluidKind.NONE) m.put("fluid", c.fluid().name());
		if (c.climb() != Cell.ClimbKind.NONE) m.put("climb", c.climb().name());
		if (c.door() != Cell.DoorKind.NONE) {
			m.put("door", c.door().name());
			if (c.doorFacing() != null) m.put("doorFacing", c.doorFacing().name());
			if (c.doorRightHinge()) m.put("doorRightHinge", true);
			if (c.doorOpen()) m.put("doorOpen", true);
			if (c.doorPowered()) m.put("doorPowered", true);
		}
		if (c.hazard() != Cell.HazardKind.NONE) m.put("hazard", c.hazard().name());
		if (c.fallingBlock()) m.put("falling", true);
		if (c.breakable()) m.put("brk", true);
		if (!c.openSky()) m.put("sky", false);
		if (Double.isFinite(c.breakTicks())) m.put("bt", c.breakTicks());
		if (e.canBreak()) m.put("cb", true);
		if (e.canPlace()) m.put("cp", true);
		if (e.dangerMultiplier() != 1.0) m.put("dm", e.dangerMultiplier());
		if (e.transientPenalty() != 0.0) m.put("tp", e.transientPenalty());
		if (e.breakPenalty() != NavCosts.BREAK_PENALTY_TICKS) m.put("bp", e.breakPenalty());
		return m;
	}

	private static void decodeEntry(JsonObject o, RecordedGrid grid) {
		JsonArray p = o.getAsJsonArray("p");
		int x = p.get(0).getAsInt(), y = p.get(1).getAsInt(), z = p.get(2).getAsInt();
		Cell.StateKind st = o.has("state") ? Cell.StateKind.valueOf(o.get("state").getAsString()) : Cell.StateKind.KNOWN;
		double minY = o.has("minY") ? o.get("minY").getAsDouble() : 0.0;
		double maxY = o.has("maxY") ? o.get("maxY").getAsDouble() : 0.0;
		List<Box3> boxes = new ArrayList<>();
		if (o.has("boxes")) {
			for (JsonElement el : o.getAsJsonArray("boxes")) {
				JsonArray a = el.getAsJsonArray();
				boxes.add(new Box3(a.get(0).getAsDouble(), a.get(1).getAsDouble(), a.get(2).getAsDouble(),
					a.get(3).getAsDouble(), a.get(4).getAsDouble(), a.get(5).getAsDouble()));
			}
		}
		boolean solid = o.has("solid") && o.get("solid").getAsBoolean();
		boolean pass = o.has("pass") && o.get("pass").getAsBoolean();
		boolean repl = o.has("repl") && o.get("repl").getAsBoolean();
		Cell.FluidKind fluid = o.has("fluid") ? Cell.FluidKind.valueOf(o.get("fluid").getAsString()) : Cell.FluidKind.NONE;
		Cell.ClimbKind climb = o.has("climb") ? Cell.ClimbKind.valueOf(o.get("climb").getAsString()) : Cell.ClimbKind.NONE;
		Cell.DoorKind door = o.has("door") ? Cell.DoorKind.valueOf(o.get("door").getAsString()) : Cell.DoorKind.NONE;
		DoorwayPolicy.Dir doorFacing = o.has("doorFacing") ? DoorwayPolicy.Dir.valueOf(o.get("doorFacing").getAsString()) : null;
		boolean doorRight = o.has("doorRightHinge") && o.get("doorRightHinge").getAsBoolean();
		boolean doorOpen = o.has("doorOpen") && o.get("doorOpen").getAsBoolean();
		boolean doorPowered = o.has("doorPowered") && o.get("doorPowered").getAsBoolean();
		Cell.HazardKind hazard = o.has("hazard") ? Cell.HazardKind.valueOf(o.get("hazard").getAsString()) : Cell.HazardKind.NONE;
		boolean falling = o.has("falling") && o.get("falling").getAsBoolean();
		boolean brk = o.has("brk") && o.get("brk").getAsBoolean();
		boolean sky = !o.has("sky") || o.get("sky").getAsBoolean();
		double bt = o.has("bt") ? o.get("bt").getAsDouble() : Double.POSITIVE_INFINITY;
		Cell cell = new Cell(st, minY, maxY, boxes, solid, pass, repl, fluid, climb, door,
			doorFacing, doorRight, doorOpen, doorPowered, hazard, falling, brk, sky, bt);
		boolean cb = o.has("cb") && o.get("cb").getAsBoolean();
		boolean cp = o.has("cp") && o.get("cp").getAsBoolean();
		double dm = o.has("dm") ? o.get("dm").getAsDouble() : 1.0;
		double tp = o.has("tp") ? o.get("tp").getAsDouble() : 0.0;
		double bp = o.has("bp") ? o.get("bp").getAsDouble() : NavCosts.BREAK_PENALTY_TICKS;
		grid.put(x, y, z, cell, cb, cp, dm, tp, bp);
	}
}
