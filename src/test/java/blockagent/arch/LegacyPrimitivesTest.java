package blockagent.arch;

import blockagent.arch.Sources.Source;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 舊原語的進度尺：各處自己掃世界、自己按鍵出手、自己計時、自己判斷種類的寫法各出現幾次。
 * 數字記在 legacy-primitives.json，只能變小；共用機制自己的檔案列為豁免。
 */
class LegacyPrimitivesTest {
	/** 一種舊原語：名稱、樣式、豁免的路徑開頭(共用機制自己)。 */
	private record Primitive(String name, Pattern pattern, List<String> exempt) {
		Primitive(String name, String regex, String... exempt) {
			this(name, Pattern.compile(regex, Pattern.MULTILINE), List.of(exempt));
		}
	}

	private static final String MOB_PACKAGES = "net\\.minecraft\\.world\\.entity\\.(?:monster|boss|animal|npc|raid|ambient)\\.";
	private static final Pattern MOB_IMPORT = Pattern.compile("import " + MOB_PACKAGES + "(?:[a-z_]+\\.)*([A-Z]\\w*);");

	/** 世界快照要照原版的規則另外處理龍的部位，不算種類特判。 */
	private static final List<String> MOB_CHECK_EXEMPT = List.of("game/scan/WorldSnapshot.java");

	/**
	 * 方塊與物品的種類判斷可以留著的地方：傳送門的結構集中在 {@code Portals} 與 {@code PortalScan}，
	 * 哪些方塊與物品不能碰的規矩集中在 {@code RuleGuard}。
	 */
	private static final String[] KIND_CHECK_EXEMPT = {"game/tools/Portals.java", "game/scan/PortalScan.java", "game/world/RuleGuard.java"};

	/**
	 * 用物品類別判斷種類({@code instanceof BowItem} 這類)。{@code BlockItem}、{@code BucketItem} 這兩族問的是「放不放得下去」，
	 * 不是哪一種物品，不算。
	 */
	private static final String ITEM_CLASS_CHECK =
		"instanceof (?:net\\.minecraft\\.world\\.item\\.)?(?!\\w*(?:Block|Bucket)Item\\b)[A-Z]\\w*Item\\b";

	private static final List<Primitive> PRIMITIVES = List.of(
		new Primitive("自行掃實體", "\\.getEntities\\(|\\.getEntitiesOfClass\\(|\\.entitiesForRendering\\(",
			"game/scan/Sense.java", "game/scan/WorldSnapshot.java"),
		new Primitive("直接讀方塊", "\\.getBlockState\\(", "game/nav/NavWindow.java"),
		new Primitive("直接按鍵", "\\.setDown\\(|KeyMapping\\.releaseAll\\(", "game/act/Body.java", "game/act/Hands.java"),
		new Primitive("直接出手", "\\bgameMode\\."),
		new Primitive("直接換物品",
			"\\.setSelectedSlot\\(|ContainerInput\\.SWAP", "game/act/Hands.java"),
		new Primitive("手寫計時與重試欄位",
			"^\\s*(?:private|protected) (?:volatile )?(?:int|long) \\w*(?:Tick|Ticks|Until|Deadline|Wait|Timer|Cooldown|Since|Tries|Attempts|Retries)\\w*(?: = [^;]+)?;",
			"game/act/Action.java", "game/step/", "game/tasks/Task.java"),
		new Primitive("階段列舉", "\\benum \\w*(?:Stage|Phase)\\b"),
		new Primitive("任務的暫停與收尾覆寫", "\\bvoid (?:onShiftTimers|onResume|onStop)\\("),
		new Primitive("方塊種類特判", "\\.is\\(Blocks\\.|[=!]= Blocks\\.", KIND_CHECK_EXEMPT),
		new Primitive("物品種類特判", "\\.is\\(Items\\.|[=!]= Items\\.|" + ITEM_CLASS_CHECK, KIND_CHECK_EXEMPT),
		new Primitive("直接停尋路", "\\bnav\\.stop\\(|\\bwalks\\.release\\(", "game/nav/"),
		new Primitive("直接問尋路狀態", "\\bnav\\.busy\\(|\\bwalks(\\.|::)any\\b", "game/nav/"),
		new Primitive("引用 Baritone", "\\bbaritone\\.[a-z]", "game/nav/baritone/", "mixin/"),
		new Primitive("Agent.get()", "Agent\\.get\\(\\)", "mixin/"));

	@Test
	void legacyPrimitivesOnlyShrink() throws Exception {
		Map<String, Integer> counts = new TreeMap<>();
		Map<String, Map<String, Integer>> perFile = new HashMap<>();
		for (Primitive p : PRIMITIVES) counts.put(p.name(), 0);
		counts.put("怪的種類特判", 0);
		for (Source s : Sources.main()) {
			for (Primitive p : PRIMITIVES) {
				if (p.exempt().stream().anyMatch(s.path()::startsWith)) continue;
				add(counts, perFile, p.name(), s, count(p.pattern(), s.code()));
			}
			if (!MOB_CHECK_EXEMPT.contains(s.path())) add(counts, perFile, "怪的種類特判", s, mobChecks(s.code()));
		}
		Map<String, String> details = new HashMap<>();
		perFile.forEach((name, files) -> {
			List<String> lines = new ArrayList<>();
			new TreeMap<>(files).forEach((path, n) -> lines.add(path + " " + n));
			details.put(name, "\n    " + String.join("\n    ", lines));
		});
		Sources.compare("legacy-primitives.json", counts, details);
	}

	/** {@code instanceof} 某種怪、動物或村民(依這個檔案 import 的類別，加上寫全名的)。 */
	private static int mobChecks(String code) {
		List<String> names = new ArrayList<>();
		Matcher m = MOB_IMPORT.matcher(code);
		while (m.find()) names.add(m.group(1));
		int n = count(Pattern.compile("instanceof " + MOB_PACKAGES), code);
		if (!names.isEmpty()) n += count(Pattern.compile("instanceof (?:" + String.join("|", names) + ")\\b"), code);
		return n;
	}

	private static int count(Pattern pattern, String code) {
		int n = 0;
		Matcher m = pattern.matcher(code);
		while (m.find()) n++;
		return n;
	}

	private static void add(Map<String, Integer> counts, Map<String, Map<String, Integer>> perFile, String name, Source s, int n) {
		if (n == 0) return;
		counts.merge(name, n, Integer::sum);
		perFile.computeIfAbsent(name, _ -> new HashMap<>()).put(s.path(), n);
	}
}
