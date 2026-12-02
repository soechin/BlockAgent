package blockagent.core;

import java.util.LinkedHashMap;

/** 工作階段內可依任務 ID 補查的結案，供 client 與 MCP 執行緒共用。 */
public final class TaskResults {
	public static final int CAPACITY = 200;

	public record Result(long id, String type, String text) {
		public String line() {
			return type + " " + text;
		}
	}

	private final LinkedHashMap<Long, Result> results = new LinkedHashMap<>();

	public synchronized Result remember(long id, String type, String text) {
		var result = new Result(id, type, text);
		results.put(id, result);
		if (results.size() > CAPACITY) results.pollFirstEntry();
		return result;
	}

	public synchronized Result get(long id) {
		if (id != 0) return results.get(id);
		var latest = results.lastEntry();
		return latest == null ? null : latest.getValue();
	}

	public synchronized void clear() {
		results.clear();
	}
}
