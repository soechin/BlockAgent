package blockagent.core;

import blockagent.core.result.Kv;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 遊戲進度(Advancements)摘要：{@code get_advancements} 的清單與規劃快照的每分頁統計。
 * <p>
 * 只看得到伺服器送給客戶端的進度，和原版進度畫面一致(26.3 {@code AdvancementVisibilityEvaluator}：
 * 已完成的、已完成者的上層，以及已完成者往下兩層內、中間沒有 {@code hidden} 的；沒有 {@code DisplayInfo} 的配方進度只在完成後才送)。
 * 進度的 criteria 本體不上傳({@code Advancement.STREAM_CODEC} 只寫 parent、display、requirements、telemetry)，
 * 所以缺少的條件只能列 {@code AdvancementRequirements} 裡的條件名稱。
 */
public final class AdvancementBook {
	private AdvancementBook() {
	}

	/** 原版五個分頁，依原版進度畫面的順序；其他分頁(資料包)排在後面，依名稱排序。 */
	public static final List<String> VANILLA_TABS = List.of("story", "nether", "end", "adventure", "husbandry");
	/**
	 * 每項未完成進度最多列幾個缺少的條件。實測調校：探索類(adventuring_time 五十多個生態域、kill_all_mobs 三十多種怪)
	 * 列十來個已夠挑下一站，全列會讓一項就佔掉數百字。
	 */
	public static final int MISSING_LIMIT = 12;
	/** 規劃快照每分頁最多列幾個未完成進度。實測調校：原版一個分頁同時可見的未完成進度通常不到十個，再多就只列數量。 */
	public static final int SNAPSHOT_OPEN_PER_TAB = 8;

	public enum Status {OPEN, DONE, ALL}

	/**
	 * 一項客戶端看得到的進度。
	 *
	 * @param id           去掉 {@code minecraft:} 的進度 ID(例：{@code story/smelt_iron})
	 * @param tab          分頁，見 {@link #tabOf}
	 * @param type         原版 {@code AdvancementType}：task、goal 或 challenge
	 * @param desc         描述，依客戶端語言
	 * @param requirements 原版 {@code AdvancementRequirements}：外層每組都要達成，組內任一條件即可
	 * @param doneCriteria 已達成的條件名稱
	 * @param done         原版 {@code AdvancementProgress.isDone}
	 */
	public record Entry(String id, String tab, String type, String desc, List<List<String>> requirements,
						Set<String> doneCriteria, boolean done) {
	}

	/** 原版命名空間省略不寫(和物品、方塊 ID 一致)。 */
	public static String shortId(String id) {
		return id.startsWith("minecraft:") ? id.substring("minecraft:".length()) : id;
	}

	/** 分頁名稱取自根進度 ID：{@code minecraft:story/root} 是 {@code story}，資料包的保留命名空間。 */
	public static String tabOf(String rootId) {
		String s = shortId(rootId);
		return s.endsWith("/root") ? s.substring(0, s.length() - "/root".length()) : s;
	}

	/** 還沒達成的條件組；一組有多個條件時任一即可，用 {@code /} 連接。 */
	static List<String> missing(Entry e) {
		List<String> out = new ArrayList<>();
		for (List<String> group : e.requirements()) {
			if (group.stream().anyMatch(e.doneCriteria()::contains)) continue;
			out.add(String.join("/", group.stream().map(AdvancementBook::shortId).toList()));
		}
		return out;
	}

	/** 依分頁分組；分頁順序見 {@link #VANILLA_TABS}，組內保持呼叫端給的順序。 */
	static Map<String, List<Entry>> byTab(List<Entry> entries) {
		Map<String, List<Entry>> grouped = new LinkedHashMap<>();
		entries.stream().map(Entry::tab).distinct().sorted(tabOrder()).forEach(t -> grouped.put(t, new ArrayList<>()));
		for (Entry e : entries) grouped.get(e.tab()).add(e);
		return grouped;
	}

	private static Comparator<String> tabOrder() {
		return Comparator.<String>comparingInt(t -> {
			int i = VANILLA_TABS.indexOf(t);
			return i < 0 ? VANILLA_TABS.size() : i;
		}).thenComparing(Comparator.naturalOrder());
	}

	/**
	 * {@code get_advancements} 的回應：總數，再依分頁列出完成數、已完成 ID(done/all)與未完成進度(open/all)。
	 * 未完成進度有兩組以上條件時附 {@code progress} 與缺少的條件。超過 {@code maxChars} 從整行截斷。
	 *
	 * @param tab 只看這個分頁；null 表示全部
	 */
	public static String render(List<Entry> entries, String tab, Status status, int maxChars, int offset) {
		List<Entry> shown = tab == null ? entries : entries.stream().filter(e -> e.tab().equals(tab)).toList();
		long done = shown.stream().filter(Entry::done).count();
		List<String> lines = new ArrayList<>();
		lines.add(Kv.of().put("tab", tab).put("done", done).put("visible", shown.size()).putIf(offset > 0, "offset", offset).toString());
		for (var t : byTab(shown).entrySet()) {
			List<Entry> list = t.getValue();
			List<String> doneIds = list.stream().filter(Entry::done).map(Entry::id).toList();
			lines.add(Kv.of("[" + t.getKey() + "]").put("done", doneIds.size() + "/" + list.size()).toString());
			if (status != Status.OPEN) appendDoneIds(lines, doneIds, maxChars / 2);
			if (status == Status.DONE) continue;
			for (Entry e : list) {
				if (!e.done()) lines.add(openLine(e));
			}
		}
		return clip(lines, maxChars, offset);
	}

	private static void appendDoneIds(List<String> lines, List<String> ids, int width) {
		String prefix = "done_ids=";
		StringBuilder line = new StringBuilder(prefix);
		for (String id : ids) {
			if (line.length() > prefix.length() && line.length() + 1 + id.length() > width) {
				lines.add(line.toString());
				line = new StringBuilder(prefix);
			}
			if (line.length() > prefix.length()) line.append(',');
			line.append(id);
		}
		if (line.length() > prefix.length()) lines.add(line.toString());
	}

	private static String openLine(Entry e) {
		Kv line = Kv.of("-").word(e.id()).putIf(!"task".equals(e.type()), "type", e.type());
		if (e.requirements().size() > 1) {
			List<String> missing = missing(e);
			line.put("progress", (e.requirements().size() - missing.size()) + "/" + e.requirements().size())
				.put("missing", String.join(",", missing.subList(0, Math.min(missing.size(), MISSING_LIMIT))))
				.putIf(missing.size() > MISSING_LIMIT, "more", missing.size() - MISSING_LIMIT);
		}
		return line.quoted("desc", e.desc()).toString();
	}

	private static String clip(List<String> lines, int maxChars, int offset) {
		int first = Math.min(offset, lines.size() - 1) + 1;
		StringBuilder page = new StringBuilder(lines.getFirst());
		for (int i = first; i < lines.size(); i++) {
			String line = lines.get(i);
			String afterLine = moreLines(lines.size(), i + 1);
			int space = maxChars - page.length() - 1 - afterLine.length();
			if (line.length() <= space) {
				page.append('\n').append(line);
			} else if (i == first && space > 3) {
				page.append('\n').append(line, 0, space - 3).append("...");
			} else {
				return page.append(moreLines(lines.size(), i)).toString();
			}
		}
		return page.toString();
	}

	private static String moreLines(int size, int next) {
		if (next == size) return "";
		return "\n" + Kv.of().put("truncated", true).put("hidden_lines", size - next).put("next_offset", next - 1)
			+ " | hint=repeat with offset=next_offset";
	}

	/**
	 * 規劃快照的 {@code [advancements]} 段：每個看得到的分頁一行完成數與未完成進度 ID，
	 * 每分頁最多 {@link #SNAPSHOT_OPEN_PER_TAB} 個。完全沒有看得到的進度時寫 none。
	 */
	public static String plannerSummary(List<Entry> entries) {
		if (entries.isEmpty()) return "none";
		StringBuilder sb = new StringBuilder();
		for (var t : byTab(entries).entrySet()) {
			List<Entry> list = t.getValue();
			List<String> open = list.stream().filter(e -> !e.done()).map(Entry::id).toList();
			Kv line = Kv.of("- " + t.getKey()).put("done", (list.size() - open.size()) + "/" + list.size())
				.putIf(!open.isEmpty(), "open", String.join(",", open.subList(0, Math.min(open.size(), SNAPSHOT_OPEN_PER_TAB))))
				.putIf(open.size() > SNAPSHOT_OPEN_PER_TAB, "more", open.size() - SNAPSHOT_OPEN_PER_TAB);
			if (!sb.isEmpty()) sb.append('\n');
			sb.append(line);
		}
		return sb.toString();
	}
}
