package blockagent.arch;

import blockagent.arch.Sources.Source;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 分層的進度尺(docs/ARCHITECTURE.md 的分層)：只能往下引用，同層的單元互不引用。
 * 還沒改好的引用記在 layering-baseline.json(「來源單元 -> 目標單元」各有幾組「檔案 → 類別」)，數字只能變小。
 */
class LayeringTest {
	/** 誰都可以引用的葉節點(設定值、Mixin 的 Accessor/Invoker)。 */
	private static final String LEAF = "leaf";
	private static final String CORE = "core";
	private static final String MCP = "mcp";
	private static final String TASKS = "game/tasks";
	private static final String TOOLS = "game/tools";
	private static final String GAME_ROOT = "game(根)";
	private static final int ENTRY_LAYER = 8;

	/** 各單元的層級，數字小的在下面。{@code mcp} 不在這條梯子上：它只引用 core，只被工具層與進入點引用。 */
	private static final Map<String, Integer> LAYERS = Map.ofEntries(
		Map.entry(CORE, 0),
		Map.entry("game/scan", 1),
		Map.entry("game/world", 2),
		Map.entry(GAME_ROOT, 3),
		// 身體控制與導航：game 根套件的工具類別(Inv、Control)會逐步搬進這兩個套件，搬完之前它們可以引用還留在根套件的
		Map.entry("game/act", 4),
		Map.entry("game/nav", 4),
		Map.entry("game/step", 5),
		Map.entry(TASKS, 6),
		Map.entry("game/combat", 6),
		Map.entry("game/reflex", 6),
		Map.entry("game/build", 6),
		Map.entry(TOOLS, 7),
		Map.entry("進入點", ENTRY_LAYER));

	/** game 根套件裡屬於進入點的類別；其餘是底層工具類別。 */
	private static final Set<String> GAME_ENTRY = Set.of("Agent", "Hud");

	private static final Pattern PACKAGE = Pattern.compile("^\\s*package\\s+([\\w.]+)\\s*;", Pattern.MULTILINE);
	private static final Pattern REFERENCE = Pattern.compile("\\bblockagent\\.((?:[a-z_][a-z0-9_]*\\.)*)([A-Z]\\w*)");

	static String unitOf(String pkg, String cls) {
		if (pkg.isEmpty()) return "Config".equals(cls) ? LEAF : "進入點";
		if ("mixin".equals(pkg)) return cls.endsWith("Accessor") || cls.endsWith("Invoker") ? LEAF : "進入點";
		if (pkg.equals(CORE) || pkg.startsWith("core.")) return CORE;
		if (pkg.equals(MCP)) return MCP;
		if ("game".equals(pkg)) return GAME_ENTRY.contains(cls) ? "進入點" : GAME_ROOT;
		if (pkg.startsWith("game.nav")) return "game/nav";
		String unit = pkg.replace('.', '/');
		if (LAYERS.containsKey(unit) || unit.startsWith(TASKS + "/")) return unit;
		return fail("LayeringTest 不認得套件 " + pkg + "，新套件要先在層級表登記");
	}

	private static int layerOf(String unit) {
		return unit.startsWith(TASKS + "/") ? LAYERS.get(TASKS) : LAYERS.get(unit);
	}

	static boolean allowed(String from, String to) {
		if (from.equals(to) || LEAF.equals(to)) return true;
		if (CORE.equals(from) || MCP.equals(from)) return CORE.equals(to);
		if (CORE.equals(to)) return true;
		int fromLayer = layerOf(from);
		if (MCP.equals(to)) return fromLayer >= LAYERS.get(TOOLS);
		// 任務的領域套件可以引用任務基底套件；領域之間、基底往領域都不行
		if (from.startsWith(TASKS + "/") && TASKS.equals(to)) return true;
		return layerOf(to) < fromLayer;
	}

	/** 分層照檔案所在的目錄算，所以檔案裡宣告的套件要和目錄一致(javac 不檢查這件事)。 */
	@Test
	void declaredPackagesMatchDirectories() throws Exception {
		List<String> wrong = new ArrayList<>();
		for (Source s : Sources.main()) {
			String expected = s.pkg().isEmpty() ? "blockagent" : "blockagent." + s.pkg();
			Matcher m = PACKAGE.matcher(s.code());
			String declared = m.find() ? m.group(1) : "";
			if (!declared.equals(expected)) wrong.add(s.path() + "：宣告 " + declared + "，目錄是 " + expected);
		}
		assertTrue(wrong.isEmpty(), "套件宣告和目錄不一致：\n  " + String.join("\n  ", wrong));
	}

	@Test
	void referencesOnlyPointDown() throws Exception {
		List<Source> sources = Sources.main();
		Map<String, Set<String>> rootClassesByUnit = new HashMap<>();
		for (Source s : sources) {
			if ("game".equals(s.pkg())) rootClassesByUnit.computeIfAbsent(unitOf(s.pkg(), s.name()), _ -> new HashSet<>()).add(s.name());
		}
		Map<String, Set<String>> violations = new TreeMap<>();
		for (Source s : sources) {
			String from = unitOf(s.pkg(), s.name());
			String code = s.code().replaceFirst("package blockagent[^;]*;", "");
			Set<String> seen = new HashSet<>();
			Matcher m = REFERENCE.matcher(code);
			while (m.find()) {
				String pkg = m.group(1).isEmpty() ? "" : m.group(1).substring(0, m.group(1).length() - 1);
				record(violations, s, from, unitOf(pkg, m.group(2)), pkg + "." + m.group(2), seen);
			}
			// 同在 game 根套件的類別互相引用不用 import，照類別名找
			if ("game".equals(s.pkg())) {
				for (var e : rootClassesByUnit.entrySet()) {
					for (String cls : e.getValue()) {
						if (!cls.equals(s.name()) && Pattern.compile("\\b" + cls + "\\b").matcher(code).find()) {
							record(violations, s, from, e.getKey(), "game." + cls, seen);
						}
					}
				}
			}
		}
		Map<String, Integer> counts = new TreeMap<>();
		Map<String, String> details = new HashMap<>();
		violations.forEach((key, pairs) -> {
			counts.put(key, pairs.size());
			details.put(key, "\n    " + String.join("\n    ", pairs));
		});
		Sources.compare("layering-baseline.json", counts, details);
	}

	private static void record(Map<String, Set<String>> violations, Source s, String from, String to, String target, Set<String> seen) {
		if (allowed(from, to) || !seen.add(target)) return;
		violations.computeIfAbsent(from + " -> " + to, _ -> new TreeSet<>()).add(s.path() + " → " + target);
	}
}
