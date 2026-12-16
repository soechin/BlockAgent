package blockagent.core.nav;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 終界登柱的兩次失敗搜尋(遊戲測試 {@code realistic_end_island}，2026-12-16 完整回歸的 trip 888、891)離線重跑。
 * <p>
 * 情況：代理人墊高到一半被龍息打回地面，站在柱腳要往上 18 格到柱頂邊上；柱腳原本要墊的地方還罩著那團龍息，
 * 要繞到旁邊才墊得上去。遊戲裡兩次都用完 15000 個節點而沒找到路。
 * <p>
 * 這裡驗證有合法的路(額度給夠就算得出來)、龍息擋下的移動分開記並和其他拒絕一起列在失敗原因裡；
 * 各種規則下要展開幾個節點只印出來，給之後研究施工估價啟動後為什麼仍要展開兩萬多個節點時對照。
 * <p>
 * 和遊戲的差別：傾印只記了當時搜尋讀過的格子，換規則或加額度後讀到的其他格子一律當成沒載入，量到的節點數是近似值；
 * 算得出的路每一格都在傾印裡，有路這件事不受影響。
 */
class EndPillarClimbReplayTest {
	private static final String[] TRIPS = {"888", "891"};
	/** 量「有沒有路」用的額度(設計取捨：兩份傾印最多要 25159 個節點，給一倍多的餘裕)。 */
	private static final int AMPLE_BUDGET = 60_000;

	@Test
	void aRouteExistsAroundTheBreathAndFailuresNameTheBreath() throws IOException {
		for (String trip : TRIPS) {
			String raw = read(trip);
			SearchResult original = replay(raw, false, false, null);
			assertTrue(original.stats().rejectedBreath() > 0, trip + "：柱腳的龍息應擋下一些移動");
			if (original.status() != SearchResult.Status.REACHED) {
				String detail = NavOutcome.fromSearch(1L, original).detail();
				assertTrue(detail.contains("rejected_moves ") && detail.contains(" dragon_breath="), trip + "：失敗原因要列出龍息擋下的移動：" + detail);
				System.out.println("[detail] trip=" + trip + " " + detail);
			}
			StringBuilder measured = new StringBuilder("[measure] trip=" + trip + " original=" + nodes(original));
			for (boolean cheap : new boolean[]{false, true}) {
				SearchResult ample = replay(raw, cheap, false, AMPLE_BUDGET);
				assertEquals(SearchResult.Status.REACHED, ample.status(), trip + " cheap=" + cheap + "：額度給夠應算得出繞過龍息的路");
				measured.append(cheap ? " cheap_scaffold=" : " default=").append(nodes(ample));
			}
			measured.append(" cheap_scaffold_without_breath=").append(nodes(replay(raw, true, true, null)));
			System.out.println(measured);
		}
	}

	private static String nodes(SearchResult r) {
		return r.stats().expandedNodes() + "/" + r.stats().budget() + "(" + r.status().name().toLowerCase(java.util.Locale.ROOT) + ")";
	}

	/** 照傾印重跑；可改成便宜的墊腳成本、拿掉龍息、換額度(null 照傾印)。 */
	private static SearchResult replay(String raw, boolean cheapScaffold, boolean withoutBreath, Integer budget) {
		JsonObject o = JsonParser.parseString(raw).getAsJsonObject();
		if (cheapScaffold) o.getAsJsonObject("rules").addProperty("cheapScaffold", true);
		if (withoutBreath) o.remove("breathBlocked");
		if (budget != null) o.getAsJsonObject("config").addProperty("totalNodeBudget", budget);
		return SearchDump.fromJson(o.toString()).replay();
	}

	private static String read(String trip) throws IOException {
		String path = "/blockagent/nav/dumps/end-pillar-climb-" + trip + ".search.json.gz";
		try (InputStream in = EndPillarClimbReplayTest.class.getResourceAsStream(path)) {
			assertNotNull(in, "找不到 " + path);
			return new String(new GZIPInputStream(in).readAllBytes(), StandardCharsets.UTF_8);
		}
	}
}
