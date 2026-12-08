package blockagent.core;


import blockagent.core.items.BookReader;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 將工具回傳與事件送達整理成可稽核且不含私訊、聊天全文、書本全文或其他玩家自由文字的 ActionLog 摘要。
 */
public final class ActionLogSummary {
	private static final int MAX_RESULT_CHARS = 600;
	private static final int MAX_LIST_ITEMS = 12;
	private static final Pattern KV_TOKEN = Pattern.compile("(?:^|\\s)([a-z0-9_]+)=(\"[^\"]*\"|\\S+)");

	private ActionLogSummary() {
	}

	/** 格式化單次事件送達紀錄(不含聊天或事件正文)。 */
	public static String formatEventDelivery(String via, String toolName, EventQueue.Delivery delivery) {
		Map<String, Integer> types = countTypes(delivery.events());
		StringBuilder sb = new StringBuilder();
		sb.append("via=").append(via)
			.append(" tool=").append(toolName)
			.append(" count=").append(delivery.events().size());
		if (!types.isEmpty()) sb.append(" types=").append(formatTypeCounts(types));
		sb.append(" dropped=").append(delivery.dropped());
		return sb.toString();
	}

	/** 寫告示牌與書的工具參數裡，哪些是要寫進去的自由文字(落盤時只留字數)。 */
	private static final Map<String, List<String>> WRITTEN_TEXT_ARGS = Map.of(
		"write_sign", List.of("text"),
		"write_book", List.of("text", "title"));

	/**
	 * ActionLog 記工具參數時，把告示牌內容與書本正文、書名換成字數(S8 不落盤告示牌內容與書本正文)。
	 * 其他工具原樣回傳；有換掉時回傳複本，不改到呼叫端的參數。
	 */
	public static JsonObject redactWrittenText(String toolName, JsonObject args) {
		List<String> keys = WRITTEN_TEXT_ARGS.get(toolName);
		if (keys == null || args == null) return args;
		JsonObject copy = args.deepCopy();
		for (String k : keys) {
			var v = copy.get(k);
			if (v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isString()) {
				copy.addProperty(k, "<" + v.getAsString().length() + " chars>");
			}
		}
		return copy;
	}

	/** 格式化書本閱讀結果的無正文摘要(供 use_item 讀書與書台任務共用)。 */
	public static String bookSummary(String itemId, BookReader.BookView view) {
		StringBuilder sb = new StringBuilder();
		sb.append("item=").append(itemId).append(" pages=").append(view.totalPages());
		if (view.startPage() > 1) sb.append(" page=").append(view.startPage());
		if (view.nextPage() != null) sb.append(" next_page=").append(view.nextPage());
		if (view.truncated()) sb.append(" truncated=true");
		sb.append(" chars=").append(view.text().length());
		return sb.toString();
	}

	/** 整理單次工具呼叫的 ActionLog result 欄位。 */
	public static String formatToolCall(String toolName, boolean ok, String baseText, String waitNote,
										String eventDelivery, String extraNote) {
		String raw = baseText == null ? "" : baseText;
		String summary;
		if (!ok) {
			summary = clip(oneLine(raw));
		} else {
			summary = switch (toolName) {
				case "get_chat" -> summarizeChat(raw);
				case "get_players" -> summarizePlayers(raw);
				case "get_surroundings" -> summarizeSurroundings(raw);
				case "find_blocks" -> summarizeFindBlocks(raw);
				case "inspect_area" -> summarizeInspectArea(raw);
				case "get_self" -> summarizeSelf(raw);
				case "memory_read" -> summarizeMemory(raw);
				case "wait_events" -> summarizeWaitEvents(raw, eventDelivery);
				case "plan" -> summarizePlan(raw);
				case "use_item" -> raw.startsWith("OK read ") ? summarizeBookRead(raw) : clip(oneLine(raw));
				case "build_wall", "build_house", "build_blueprint" -> summarizeBuild(raw);
				default -> clip(oneLine(raw));
			};
			if (!"wait_events".equals(toolName) && waitNote != null && !waitNote.isBlank()) {
				summary = appendPart(summary, summarizeWaitNote(waitNote, eventDelivery));
			}
		}
		if (extraNote != null && !extraNote.isBlank()) {
			summary = appendPart(summary, oneLine(extraNote));
		}
		return clip(summary);
	}

	private static String summarizeChat(String raw) {
		if (raw.startsWith("chat=none")) return "chat=none lines=0";
		return "lines=" + countLines(raw) + " chars=" + raw.length();
	}

	private static String summarizePlayers(String raw) {
		if (raw.startsWith("players=none")) return "players=0 truncated=false";
		int count = 0;
		boolean truncated = false;
		for (String line : raw.split("\n")) {
			if (line.startsWith("- ")) count++;
			else if (line.startsWith("truncated=true")) truncated = true;
		}
		return "players=" + count + " truncated=" + truncated + " chars=" + raw.length();
	}

	private static String summarizeSurroundings(String raw) {
		String terrain = null, light = null, biome = null, players = null, hidden = null;
		boolean truncated = false, dragon = false;
		int blockCount = 0, mobCount = 0, crystalCount = 0, frameCount = 0, vehicleCount = 0, dropCount = 0;
		Set<String> blockLabels = new LinkedHashSet<>();
		Set<String> mobLabels = new LinkedHashSet<>();
		String section = "";
		for (String line : raw.split("\n")) {
			if (line.startsWith("under=")) {
				terrain = kvValue(line, "terrain");
				light = kvValue(line, "light");
			} else if (line.startsWith("biome=")) {
				biome = kvValue(line, "biome");
			} else if (line.equals("blocks") || line.startsWith("blocks ") || line.startsWith("blocks:")) {
				section = "blocks";
			} else if (line.equals("mobs") || line.startsWith("mobs ") || line.startsWith("mobs:")) {
				section = "mobs";
			} else if (line.startsWith("players=")) {
				players = kvValue(line, "players");
			} else if (line.startsWith("truncated=true")) {
				truncated = true;
				hidden = kvValue(line, "hidden");
			} else if (line.startsWith("- ")) {
				String body = line.substring(2);
				if (body.startsWith("dragon ")) {
					dragon = true;
				} else if (body.startsWith("end_crystal ")) {
					crystalCount++;
				} else if (body.startsWith("frame ")) {
					frameCount++;
				} else if (body.startsWith("vehicle ")) {
					vehicleCount++;
				} else if (body.startsWith("drop ")) {
					dropCount++;
				} else if ("blocks".equals(section)) {
					blockCount++;
					String label = firstWord(body);
					if (!label.isEmpty() && blockLabels.size() < MAX_LIST_ITEMS) blockLabels.add(label);
				} else if ("mobs".equals(section)) {
					mobCount++;
					String[] words = body.split(" ", 3);
					if (words.length >= 2 && mobLabels.size() < MAX_LIST_ITEMS) mobLabels.add(words[0] + ":" + words[1]);
				}
			}
		}
		StringBuilder sb = new StringBuilder();
		if (terrain != null) appendKv(sb, "terrain", terrain);
		if (light != null) appendKv(sb, "light", light);
		if (biome != null) appendKv(sb, "biome", biome);
		appendKv(sb, "blocks", blockCount == 0 ? "0" : blockCount + "(" + String.join(",", blockLabels) + ")");
		appendKv(sb, "mobs", mobCount == 0 ? "0" : mobCount + "(" + String.join(",", mobLabels) + ")");
		if (dragon) appendKv(sb, "dragon", "true");
		if (crystalCount > 0) appendKv(sb, "end_crystals", String.valueOf(crystalCount));
		if (frameCount > 0) appendKv(sb, "frames", String.valueOf(frameCount));
		if (vehicleCount > 0) appendKv(sb, "vehicles", String.valueOf(vehicleCount));
		if (dropCount > 0) appendKv(sb, "drops", String.valueOf(dropCount));
		if (players != null) appendKv(sb, "players", players);
		appendKv(sb, "truncated", String.valueOf(truncated));
		if (hidden != null) appendKv(sb, "hidden", hidden);
		appendKv(sb, "chars", String.valueOf(raw.length()));
		return sb.toString();
	}

	private static String summarizeFindBlocks(String raw) {
		List<String> found = new ArrayList<>();
		String pendingType = null;
		String pendingCount = null;
		String notFound = null;
		for (String line : raw.split("\n")) {
			if (line.startsWith("type=")) {
				if (pendingType != null) found.add(pendingType + ":" + pendingCount);
				pendingType = kvValue(line, "type");
				pendingCount = kvValue(line, "found");
			} else if (line.startsWith("- ") && pendingType != null) {
				String pos = kvValue(line, "pos");
				found.add(pendingType + ":" + pendingCount + (pos == null ? "" : "@" + pos));
				pendingType = null;
				pendingCount = null;
			} else if (line.startsWith("not_found=")) {
				if (pendingType != null) {
					found.add(pendingType + ":" + pendingCount);
					pendingType = null;
					pendingCount = null;
				}
				notFound = kvValue(line, "not_found");
			}
		}
		if (pendingType != null) found.add(pendingType + ":" + pendingCount);
		StringBuilder sb = new StringBuilder();
		if (!found.isEmpty()) appendKv(sb, "found", String.join(",", found));
		if (notFound != null) appendKv(sb, "not_found", notFound);
		appendKv(sb, "truncated", "false");
		appendKv(sb, "chars", String.valueOf(raw.length()));
		return sb.toString();
	}

	private static String summarizeInspectArea(String raw) {
		String[] lines = raw.split("\n");
		String head = lines.length > 0 ? lines[0] : "";
		String counts = null, nextOffset = null;
		int shown = 0;
		boolean blocksNone = false;
		boolean otherTypes = false;
		for (int i = 1; i < lines.length; i++) {
			String line = lines[i];
			if (line.startsWith("counts=")) {
				counts = line;
				otherTypes = line.contains(" other_types=");
			} else if (line.equals("blocks=none")) {
				blocksNone = true;
			} else if (line.startsWith("- ")) {
				shown++;
			} else if (line.startsWith("next_offset=")) {
				nextOffset = kvValue(line, "next_offset");
			}
		}
		StringBuilder sb = new StringBuilder(head);
		if (counts != null) {
			sb.append(' ').append(counts);
			appendKv(sb, "truncated", String.valueOf(otherTypes));
		} else {
			if (blocksNone) appendKv(sb, "blocks", "none");
			else appendKv(sb, "shown", String.valueOf(shown));
			appendKv(sb, "truncated", String.valueOf(nextOffset != null));
			if (nextOffset != null) appendKv(sb, "next_offset", nextOffset);
		}
		appendKv(sb, "chars", String.valueOf(raw.length()));
		return sb.toString();
	}

	private static String summarizeSelf(String raw) {
		String pos = null, dim = null, biome = null, hp = null, food = null, task = null, session = null;
		boolean truncated = false;
		for (String line : raw.split("\n")) {
			if (pos == null && line.startsWith("pos=")) {
				pos = kvValue(line, "pos");
				dim = kvValue(line, "dim");
				biome = kvValue(line, "biome");
			} else if (hp == null && line.startsWith("hp=")) {
				hp = kvValue(line, "hp");
				food = kvValue(line, "food");
			} else if (task == null && line.startsWith("task=")) {
				task = kvValue(line, "task");
			} else if (session == null && line.startsWith("session=")) {
				session = kvValue(line, "session");
			} else if (line.startsWith("truncated=true")) {
				truncated = true;
			}
		}
		StringBuilder sb = new StringBuilder();
		if (pos != null) appendKv(sb, "pos", pos);
		if (dim != null) appendKv(sb, "dim", dim);
		if (biome != null) appendKv(sb, "biome", biome);
		if (hp != null) appendKv(sb, "hp", hp);
		if (food != null) appendKv(sb, "food", food);
		if (task != null) appendKv(sb, "task", task);
		if (session != null) appendKv(sb, "session", session);
		appendKv(sb, "truncated", String.valueOf(truncated));
		appendKv(sb, "chars", String.valueOf(raw.length()));
		return sb.toString();
	}

	private static String summarizeMemory(String raw) {
		if (raw.startsWith("memory=none")) return "entries=0";
		List<String> keys = new ArrayList<>();
		int count = 0;
		for (String line : raw.split("\n")) {
			if (!line.startsWith("- ")) continue;
			count++;
			int eq = line.indexOf('=');
			if (eq > 2 && keys.size() < MAX_LIST_ITEMS) keys.add(line.substring(2, eq));
		}
		StringBuilder sb = new StringBuilder();
		appendKv(sb, "entries", String.valueOf(count));
		if (!keys.isEmpty()) appendKv(sb, "keys", String.join(",", keys));
		appendKv(sb, "chars", String.valueOf(raw.length()));
		return sb.toString();
	}

	private static String summarizePlan(String raw) {
		if (raw.startsWith("OK ")) return oneLine(raw);
		if (raw.startsWith("plan=none") || raw.startsWith("plan=finished")) return oneLine(raw);
		String[] lines = raw.split("\n");
		int steps = 0;
		for (String line : lines) {
			if (!line.isEmpty() && Character.isDigit(line.charAt(0)) && line.contains(". ")) steps++;
		}
		return oneLine(lines[0]) + " steps=" + steps + " chars=" + raw.length();
	}

	private static String summarizeBookRead(String raw) {
		String item = kvValue(raw, "item");
		String pages = kvValue(raw, "pages");
		String page = kvValue(raw, "page");
		String nextPage = kvValue(raw, "next_page");
		String truncated = kvValue(raw, "truncated");
		StringBuilder sb = new StringBuilder("OK read");
		if (item != null) appendKv(sb, "item", item);
		if (pages != null) appendKv(sb, "pages", pages);
		if (page != null) appendKv(sb, "page", page);
		if (nextPage != null) appendKv(sb, "next_page", nextPage);
		if (truncated != null) appendKv(sb, "truncated", truncated);
		appendKv(sb, "chars", String.valueOf(raw.length()));
		return sb.toString();
	}

	private static String summarizeBuild(String raw) {
		if (raw.startsWith("DRY_RUN ")) {
			String[] lines = raw.split("\n");
			String work = null, missing = null, nextOffset = null;
			for (int i = 1; i < lines.length; i++) {
				String line = lines[i];
				if (work == null && line.startsWith("work ")) work = line;
				else if (missing == null && line.startsWith("missing=")) missing = line;
				else if (line.startsWith("next_offset=")) nextOffset = kvValue(line, "next_offset");
			}
			StringBuilder sb = new StringBuilder(lines[0]);
			if (work != null) sb.append(' ').append(work);
			if (missing != null) sb.append(' ').append(missing);
			appendKv(sb, "truncated", String.valueOf(nextOffset != null));
			if (nextOffset != null) appendKv(sb, "next_offset", nextOffset);
			appendKv(sb, "chars", String.valueOf(raw.length()));
			return sb.toString();
		}
		if (raw.startsWith("blueprints=none")) return "blueprints=0 truncated=false";
		if (raw.startsWith("blueprints\n") || raw.equals("blueprints")) {
			int count = 0;
			String nextOffset = null;
			for (String line : raw.split("\n")) {
				if (line.startsWith("- ")) count++;
				else if (line.startsWith("next_offset=")) nextOffset = kvValue(line, "next_offset");
			}
			StringBuilder sb = new StringBuilder();
			appendKv(sb, "blueprints", String.valueOf(count));
			appendKv(sb, "truncated", String.valueOf(nextOffset != null));
			if (nextOffset != null) appendKv(sb, "next_offset", nextOffset);
			appendKv(sb, "chars", String.valueOf(raw.length()));
			return sb.toString();
		}
		if (raw.startsWith("id=") && raw.contains("\nsite ")) {
			String[] lines = raw.split("\n");
			String site = null, parts = null, nextOffset = null;
			for (int i = 1; i < lines.length; i++) {
				String line = lines[i];
				if (site == null && line.startsWith("site ")) site = line;
				else if (parts == null && line.startsWith("parts ")) parts = line;
				else if (line.startsWith("next_offset=")) nextOffset = kvValue(line, "next_offset");
			}
			StringBuilder sb = new StringBuilder(lines[0]);
			if (site != null) sb.append(' ').append(site);
			if (parts != null) sb.append(' ').append(parts);
			appendKv(sb, "truncated", String.valueOf(nextOffset != null));
			if (nextOffset != null) appendKv(sb, "next_offset", nextOffset);
			appendKv(sb, "chars", String.valueOf(raw.length()));
			return sb.toString();
		}
		return oneLine(raw);
	}

	private static String summarizeWaitEvents(String raw, String eventDelivery) {
		if (eventDelivery != null && !eventDelivery.isBlank()) {
			String out = "OK events " + eventDelivery;
			String running = findWaitRunningLine(raw);
			return running == null ? out : appendPart(out, running);
		}
		return oneLine(raw);
	}

	private static String summarizeWaitNote(String waitNote, String eventDelivery) {
		if (eventDelivery != null && !eventDelivery.isBlank()) {
			String running = findWaitRunningLine(waitNote);
			String part = "wait_events(" + eventDelivery + ")";
			return running == null ? part : appendPart(part, running);
		}
		return oneLine(waitNote);
	}

	private static String findWaitRunningLine(String raw) {
		for (String line : raw.split("\n")) {
			if (line.startsWith("WAIT task_running")) return line.strip();
		}
		return null;
	}

	private static Map<String, Integer> countTypes(List<Event> events) {
		Map<String, Integer> types = new LinkedHashMap<>();
		for (Event e : events) types.merge(e.type(), 1, Integer::sum);
		return types;
	}

	private static String formatTypeCounts(Map<String, Integer> types) {
		StringBuilder sb = new StringBuilder();
		for (var en : types.entrySet()) {
			if (!sb.isEmpty()) sb.append(',');
			sb.append(en.getKey()).append(':').append(en.getValue());
		}
		return sb.toString();
	}

	private static int countLines(String s) {
		if (s.isEmpty()) return 0;
		int n = 1;
		for (int i = 0; i < s.length(); i++) if (s.charAt(i) == '\n') n++;
		return n;
	}

	private static String firstWord(String s) {
		int sp = s.indexOf(' ');
		return sp < 0 ? s : s.substring(0, sp);
	}

	private static String kvValue(String line, String key) {
		Matcher m = KV_TOKEN.matcher(line);
		while (m.find()) {
			if (key.equals(m.group(1))) return m.group(2);
		}
		return null;
	}

	private static void appendKv(StringBuilder sb, String key, String value) {
		if (!sb.isEmpty()) sb.append(' ');
		sb.append(key).append('=').append(value);
	}

	private static String appendPart(String base, String part) {
		if (part == null || part.isBlank()) return base;
		if (base == null || base.isBlank()) return part;
		return base + " | " + part;
	}

	private static String oneLine(String s) {
		return s.strip().replace("\r", " ").replace("\n", " ; ");
	}

	private static String clip(String s) {
		if (s.length() <= MAX_RESULT_CHARS) return s;
		return s.substring(0, MAX_RESULT_CHARS - 3) + "...";
	}
}
