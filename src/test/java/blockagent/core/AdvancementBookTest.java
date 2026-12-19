package blockagent.core;

import blockagent.core.AdvancementBook.Entry;
import blockagent.core.AdvancementBook.Status;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdvancementBookTest {
	private static final int NO_LIMIT = Integer.MAX_VALUE;

	private static Entry single(String id, String tab, boolean done) {
		return new Entry(id, tab, "task", "do " + id, List.of(List.of("c")), done ? Set.of("c") : Set.of(), done);
	}

	@Test
	void tabAndIdDropTheVanillaNamespace() {
		assertEquals("story", AdvancementBook.tabOf("minecraft:story/root"));
		assertEquals("mypack:quests", AdvancementBook.tabOf("mypack:quests/root"));
		assertEquals("story/smelt_iron", AdvancementBook.shortId("minecraft:story/smelt_iron"));
		assertEquals("mypack:x", AdvancementBook.shortId("mypack:x"));
	}

	/** 外層每組都要達成、組內任一即可(原版 AdvancementRequirements)；已達成任一個的組不算缺。 */
	@Test
	void missingListsUnmetGroups() {
		var e = new Entry("adventure/a", "adventure", "challenge", "d",
			List.of(List.of("minecraft:plains"), List.of("minecraft:desert"), List.of("x", "y"), List.of("p", "q")),
			Set.of("minecraft:plains", "q"), false);
		assertEquals(List.of("desert", "x/y"), AdvancementBook.missing(e));
	}

	@Test
	void openListShowsProgressOnlyForMultiCriteria() {
		var multi = new Entry("adventure/adventuring_time", "adventure", "challenge", "Discover every biome",
			List.of(List.of("minecraft:plains"), List.of("minecraft:desert")), Set.of("minecraft:plains"), false);
		String out = AdvancementBook.render(List.of(single("story/root", "story", true), single("story/mine_stone", "story", false), multi),
			null, Status.OPEN, NO_LIMIT, 0);
		assertTrue(out.startsWith("done=1 visible=3"), out);
		assertTrue(out.contains("- story/mine_stone desc=\"do story/mine_stone\""), "單一條件不列 progress：" + out);
		assertTrue(out.contains("- adventure/adventuring_time type=challenge progress=1/2 missing=desert desc=\"Discover every biome\""), out);
		assertFalse(out.contains("done_ids"), "open 不列已完成 ID：" + out);
		assertTrue(out.contains("[story]") && out.contains("[adventure]"), out);
		assertTrue(out.indexOf("[story]") < out.indexOf("[adventure]"), "分頁依原版順序：" + out);
	}

	@Test
	void missingIsCappedWithMoreCount() {
		List<List<String>> req = new ArrayList<>();
		for (int i = 0; i < AdvancementBook.MISSING_LIMIT + 3; i++) req.add(List.of("b" + i));
		var e = new Entry("adventure/x", "adventure", "challenge", "d", req, Set.of(), false);
		String out = AdvancementBook.render(List.of(e), null, Status.OPEN, NO_LIMIT, 0);
		assertTrue(out.contains("progress=0/" + req.size()) && out.contains(" more=3 "), out);
		List<String> shown = new ArrayList<>();
		for (int i = 0; i < AdvancementBook.MISSING_LIMIT; i++) shown.add("b" + i);
		assertTrue(out.contains(" missing=" + String.join(",", shown) + " "), out);
		assertFalse(out.contains("b" + AdvancementBook.MISSING_LIMIT + ","), out);
	}

	@Test
	void filterByTabAndStatus() {
		var list = List.of(single("story/root", "story", true), single("story/mine_stone", "story", false),
			single("nether/root", "nether", true));
		String done = AdvancementBook.render(list, "story", Status.DONE, NO_LIMIT, 0);
		assertEquals("tab=story done=1 visible=2\n[story] done=1/2\ndone_ids=story/root", done);
		String all = AdvancementBook.render(list, null, Status.ALL, NO_LIMIT, 0);
		assertTrue(all.contains("done_ids=nether/root") && all.contains("- story/mine_stone"), all);
		assertEquals("tab=end done=0 visible=0", AdvancementBook.render(list, "end", Status.OPEN, NO_LIMIT, 0));
	}

	@Test
	void truncatesWholeLinesWithinLimit() {
		List<Entry> list = new ArrayList<>();
		for (int i = 0; i < 100; i++) list.add(single("story/a" + i, "story", false));
		int limit = 400;
		String out = AdvancementBook.render(list, null, Status.OPEN, limit, 0);
		assertTrue(out.length() <= limit, out.length() + "\n" + out);
		assertTrue(out.contains("truncated=true hidden_lines=") && out.endsWith("hint=repeat with offset=next_offset"), out);
		String[] lines = out.split("\n");
		assertTrue(lines[lines.length - 2].startsWith("- story/a"), "截斷在整行：" + out);
	}

	@Test
	void pagesCompletedIdsAcrossOneTab() {
		List<Entry> entries = new ArrayList<>();
		for (int i = 0; i < 30; i++) entries.add(single("story/done_" + i, "story", true));
		int offset = 0;
		StringBuilder seen = new StringBuilder();
		do {
			String page = AdvancementBook.render(entries, "story", Status.DONE, 300, offset);
			assertTrue(page.length() <= 300, page);
			seen.append(page).append('\n');
			var next = java.util.regex.Pattern.compile("next_offset=(\\d+)").matcher(page);
			if (!next.find()) break;
			int previous = offset;
			offset = Integer.parseInt(next.group(1));
			assertTrue(offset > previous, page);
		} while (true);
		for (Entry e : entries) {
			var match = java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(e.id()) + "(?=,|\\n)").matcher(seen);
			assertTrue(match.find(), e.id());
			assertFalse(match.find(), e.id());
		}
	}

	@Test
	void plannerSummaryCapsOpenPerTab() {
		assertEquals("none", AdvancementBook.plannerSummary(List.of()));
		List<Entry> list = new ArrayList<>();
		list.add(single("husbandry/root", "husbandry", true));
		list.add(single("story/root", "story", true));
		for (int i = 0; i < AdvancementBook.SNAPSHOT_OPEN_PER_TAB + 2; i++) list.add(single("story/s" + i, "story", false));
		String out = AdvancementBook.plannerSummary(list);
		String[] lines = out.split("\n");
		assertEquals(2, lines.length, out);
		assertTrue(lines[0].startsWith("- story done=1/" + (AdvancementBook.SNAPSHOT_OPEN_PER_TAB + 3) + " open=story/s0,"), out);
		assertTrue(lines[0].endsWith(" more=2"), out);
		assertEquals("- husbandry done=1/1", lines[1]);
	}
}
