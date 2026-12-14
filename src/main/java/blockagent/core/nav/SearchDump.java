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
 * 將格子視窗、規則、起訖、可用材料、節點預算、目標版本、短暫實體阻擋成本與預期結果序列化成 JSON，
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
			return Pathfinder.find(grid, startX, startY, startZ, goal, rules, availableScaffold, config);
		}
	}

	/** 傾印自帶的離線網格(未記錄的格子一律視為 {@link Cell#UNLOADED})。 */
	public static final class RecordedGrid implements NavGrid {
		private final Map<Long, CellEntry> entries = new HashMap<>();
		private final Set<String> ironSwitches = new java.util.HashSet<>();
		private final Set<Long> pressurePlates = new java.util.HashSet<>();

		public record CellEntry(int x, int y, int z, Cell cell, boolean canBreak, boolean canPlace,
								double dangerMultiplier, double transientPenalty) {
		}

		public void put(int x, int y, int z, Cell cell, boolean canBreak, boolean canPlace,
						double dangerMultiplier, double transientPenalty) {
			entries.put(Goal.key(x, y, z), new CellEntry(x, y, z, cell, canBreak, canPlace, dangerMultiplier, transientPenalty));
		}

		public void addIronSwitch(int fx, int fy, int fz, int dx, int dy, int dz) {
			ironSwitches.add(fx + "," + fy + "," + fz + "->" + dx + "," + dy + "," + dz);
		}

		public void addPressurePlate(int x, int y, int z) {
			pressurePlates.add(Goal.key(x, y, z));
		}

		public Map<Long, CellEntry> entries() {
			return entries;
		}

		@Override
		public Cell cell(int x, int y, int z) {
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
		public double transientPenalty(int x, int y, int z) {
			CellEntry e = entries.get(Goal.key(x, y, z));
			return e == null ? 0.0 : e.transientPenalty();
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

	/** 擷取盒狀範圍內的網格並序列化為 JSON。 */
	public static String dumpBox(NavGrid grid, int minX, int minY, int minZ, int maxX, int maxY, int maxZ,
								 int startX, int startY, int startZ, Goal goal, PathRules rules,
								 int availableScaffold, SearchConfig config, SearchResult result) {
		RecordedGrid rec = new RecordedGrid();
		for (int x = minX; x <= maxX; x++) {
			for (int y = minY; y <= maxY; y++) {
				for (int z = minZ; z <= maxZ; z++) {
					Cell c = grid.cell(x, y, z);
					if (c.isUnloaded()) continue;
					rec.put(x, y, z, c, grid.canBreak(x, y, z), grid.canPlace(x, y, z),
						grid.dangerMultiplier(x, y, z), grid.transientPenalty(x, y, z));
					if (grid.hasPressurePlate(x, y, z)) rec.addPressurePlate(x, y, z);
					if (c.door() == Cell.DoorKind.IRON_DOOR) {
						for (int[] d : ActionRules.CARDINALS) {
							int fx = x + d[0], fz = z + d[1];
							if (grid.hasIronDoorSwitch(fx, y, fz, x, y, z)) rec.addIronSwitch(fx, y, fz, x, y, z);
						}
					}
				}
			}
		}
		return toJson(new Snapshot(config.goalVersion(), startX, startY, startZ, goal, rules,
			availableScaffold, config, rec,
			result == null ? null : result.status().name(),
			result == null ? -1 : result.stats().expandedNodes()));
	}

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
		if (!s.grid().ironSwitches.isEmpty()) root.put("ironSwitches", s.grid().ironSwitches.stream().sorted().toList());
		if (!s.grid().pressurePlates.isEmpty()) {
			List<List<Integer>> plates = new ArrayList<>();
			for (long k : s.grid().pressurePlates) {
				plates.add(List.of((int) (k >> 38), (int) (k << 52 >> 52), (int) (k << 26 >> 38)));
			}
			root.put("pressurePlates", plates);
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
		return new Snapshot(version, sx, sy, sz, goal, rules, scaffold, cfg, grid, expStatus, expExpanded);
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
		return m;
	}

	private static PathRules decodeRules(JsonObject o) {
		return new PathRules(
			o.get("breaks").getAsBoolean(),
			o.get("places").getAsBoolean(),
			o.get("sprints").getAsBoolean(),
			o.get("maxFall").getAsInt(),
			o.get("cheapScaffold").getAsBoolean(),
			o.get("portals").getAsBoolean());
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
			null,
			version);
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
		grid.put(x, y, z, cell, cb, cp, dm, tp);
	}
}
