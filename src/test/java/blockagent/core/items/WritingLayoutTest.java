package blockagent.core.items;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.ToIntFunction;

import static org.junit.jupiter.api.Assertions.*;

/** 寫告示牌與書的排版：清理、告示牌折行、書本分頁、站在哪一面。 */
class WritingLayoutTest {
	/** 每個字 6 像素寬(原版預設字型多數英數字 5 像素加 1 像素間距)。 */
	private static final ToIntFunction<String> SIX_PX = s -> s.codePointCount(0, s.length()) * 6;
	/** 原版告示牌一行最寬 90 像素(javap 26.3 SignBlockEntity.MAX_TEXT_LINE_WIDTH)，六像素字型可放 15 字。 */
	private static final int SIGN_WIDTH = 90;

	@Test
	void cleansFormattingAndKeepsBlankLines() {
		assertEquals(List.of("紅字", "", "下一行"), WritingLayout.cleanLines("§c紅字\r\n\n  下一行  "));
		assertEquals(List.of("a", "b"), WritingLayout.cleanLines("a\\nb"), "字面上的 \\n 也當換行");
		assertEquals(List.of(), WritingLayout.cleanLines(null));
	}

	@Test
	void signKeepsShortLinesAndPadsToFour() {
		var l = WritingLayout.layoutSign("Home\nof Ming", SIX_PX, SIGN_WIDTH);
		assertEquals(List.of("Home", "of Ming", "", ""), l.lines());
		assertFalse(l.wrapped());
		assertEquals(2, l.used());
	}

	@Test
	void signWrapsWideLinesByWordThenByChar() {
		// 26 字放不進 15 字寬，照空白折成兩行
		var words = WritingLayout.layoutSign("iron mine is to the left go", SIX_PX, SIGN_WIDTH);
		assertEquals(List.of("iron mine is to", "the left go", "", ""), words.lines());
		assertTrue(words.wrapped());
		// 沒有空白的中文照字元切
		var cjk = WritingLayout.layoutSign("鐵礦在左邊往前走二十格再右轉就到", SIX_PX, SIGN_WIDTH);
		assertEquals("鐵礦在左邊往前走二十格再右轉就", cjk.lines().get(0));
		assertEquals("到", cjk.lines().get(1));
	}

	@Test
	void signRejectsMoreThanFourLinesButIgnoresTrailingBlankLines() {
		assertEquals(4, WritingLayout.layoutSign("1\n2\n3\n4\n\n\n", SIX_PX, SIGN_WIDTH).used());
		var e = assertThrows(IllegalArgumentException.class, () -> WritingLayout.layoutSign("1\n2\n3\n4\n5", SIX_PX, SIGN_WIDTH));
		assertTrue(e.getMessage().contains("5 lines"), e.getMessage());
		assertThrows(IllegalArgumentException.class, () -> WritingLayout.layoutSign("x".repeat(15 * 4 + 1), SIX_PX, SIGN_WIDTH));
	}

	/** 假的書頁斷行：每行最多 10 字，換行符號另起一行。 */
	private static int tenPerLine(String s) {
		int n = 0;
		for (String line : s.split("\n", -1)) n += Math.max(1, (line.length() + 9) / 10);
		return n;
	}

	@Test
	void paginatesByParagraphsWordsAndExplicitBreaks() {
		// 一頁 2 行：第一段剛好 2 行，第二段放不下換頁
		var pages = WritingLayout.paginate("aaaa bbbb cccc\nnext page", WritingLayoutTest::tenPerLine, 2);
		assertEquals(List.of("aaaa bbbb cccc", "next page"), pages);
		// --- 強制換頁，空頁不留，換頁處的空行不留
		assertEquals(List.of("one", "two"), WritingLayout.paginate("one\n---\n---\n\ntwo\n", WritingLayoutTest::tenPerLine, 14));
		// 長段落照字詞切到下一頁，單字比整頁還長就照字元切
		var words = WritingLayout.paginate("alpha beta gamma delta", s -> s.split("[ \n]", -1).length, 2);
		assertEquals(List.of("alpha beta", "gamma delta"), words);
		var chars = WritingLayout.paginate("x".repeat(25), WritingLayoutTest::tenPerLine, 1);
		assertEquals(List.of("x".repeat(10), "x".repeat(10), "x".repeat(5)), chars);
		assertEquals(List.of(), WritingLayout.paginate("  \n\n", WritingLayoutTest::tenPerLine, 14));
	}

	@Test
	void paginateKeepsEachPageUnderTheCharLimit() {
		var pages = WritingLayout.paginate("y".repeat(WritingLayout.BOOK_PAGE_CHARS + 1), _ -> 1, 14);
		assertEquals(2, pages.size());
		assertEquals(WritingLayout.BOOK_PAGE_CHARS, pages.get(0).length());
	}

	@Test
	void frontSideFollowsVanillaFacingRule() {
		// yRot=0 的告示牌正面朝南(+z)：站南邊是正面，北邊是背面
		assertTrue(WritingLayout.frontDistance(0, 0, 2) > 0);
		assertTrue(WritingLayout.frontDistance(0, 0, -2) < 0);
		// yRot=90 正面朝西(-x)
		assertEquals(2, WritingLayout.frontDistance(90, -2, 0), 1e-9);
		assertEquals(-2, WritingLayout.frontDistance(90, 2, 0), 1e-9);
		// 剛好在側面(相差 90 度)原版算正面
		assertEquals(0, WritingLayout.frontDistance(0, 3, 0), 1e-9);
		// 斜後方 45 度：背面
		assertTrue(WritingLayout.frontDistance(180, 1, 1) < 0);
	}
}
