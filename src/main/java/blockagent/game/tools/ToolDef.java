package blockagent.game.tools;

import blockagent.mcp.Schema;
import blockagent.mcp.ToolRegistry;
import blockagent.mcp.ToolRegistry.Hints;
import com.google.gson.JsonObject;

/**
 * 一個工具的定義：名稱、給 AI 看的說明、參數結構與處理函式。
 *
 * @param startsTask 會開始背景任務：任務開始後等到結束才回傳(見 {@link #task})
 */
record ToolDef(String name, String description, Hints hints, JsonObject inputSchema, boolean startsTask, ToolRegistry.Handler handler) {
	static ToolDef of(String name, String description, Hints hints, JsonObject schema, ToolRegistry.Handler handler) {
		return new ToolDef(name, description, hints, schema, false, handler);
	}

	/**
	 * 會開始背景任務的工具。每個都多兩個參數(說明寫在 instructions，不在每個工具重複)：
	 * replace(取代進行中的任務)和 wait_sec(任務開始後等到結束才回傳，預設 30 秒，0 立刻回傳)。
	 */
	static ToolDef task(String name, String description, Hints hints, Schema schema, ToolRegistry.Handler handler) {
		JsonObject built = schema.bool("replace", null, false).def(false)
			.integer("wait_sec", null, false).range(0, 120).def(Tools.DEFAULT_WAIT_SEC).build();
		return new ToolDef(name, description, hints, built, true, handler);
	}
}
