package blockagent.game;

import blockagent.BlockAgentMod;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 依世界分開的記憶(docs/SPEC.md S4.8)。key-value 文字，單個值最多 500 字，整份最多 16 KB。
 * 只收白名單 key({@link #KEYS}，地點可用 {@code places_<區域>} 分成多條)；白名單外的舊 key 讀得到、刪得掉，但不能再寫。
 */
public final class Memory {
	public static final int MAX_VALUE = 500;
	public static final int MAX_KEY = 64;
	public static final int MAX_TOTAL_BYTES = 16 * 1024;
	/** 能寫的 key：使用者偏好、地點、藍圖、約定、世界規則。 */
	public static final List<String> KEYS = List.of("user_prefs", "places", "blueprints", "agreements", "world_rules");
	/** 地點一條 500 字放不下時，依區域分成 places_nether、places_end 這類 key。 */
	private static final Pattern PLACES_AREA = Pattern.compile("places_[a-z0-9_]+");
	static final String KEY_RULE = "key must be one of user_prefs, places (or places_<area>), blueprints, agreements, world_rules";
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	private Map<String, String> entries = new LinkedHashMap<>();
	private Path file;

	public synchronized void load(Path file) {
		this.file = file;
		entries.clear();
		try {
			if (Files.exists(file)) {
				JsonObject o = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
				for (var e : o.entrySet()) entries.put(e.getKey(), e.getValue().getAsString());
			}
		} catch (IOException | RuntimeException e) {
			BlockAgentMod.LOG.warn("讀取記憶失敗：{}", e.toString());
		}
	}

	public synchronized void unload() {
		entries.clear();
		file = null;
	}

	public synchronized void clear() {
		if (file == null) return;
		try {
			save(new LinkedHashMap<>(), "{}");
		} catch (IOException e) {
			BlockAgentMod.LOG.warn("清除記憶失敗：{}", e.toString());
		}
	}

	public synchronized boolean loaded() {
		return file != null;
	}

	public synchronized Map<String, String> all() {
		return new LinkedHashMap<>(entries);
	}

	public synchronized int size() {
		return entries.size();
	}

	/** 白名單內的 key 才能寫入。 */
	public static boolean allowedKey(String key) {
		return key != null && key.length() <= MAX_KEY && (KEYS.contains(key) || PLACES_AREA.matcher(key).matches());
	}

	/** 白名單外、只能讀和刪的舊 key，依存檔順序。 */
	public synchronized List<String> legacyKeys() {
		return entries.keySet().stream().filter(k -> !allowedKey(k)).toList();
	}

	/** 回傳 null 表示已存檔，字串表示驗證失敗，磁碟錯誤則拋出 IOException。 */
	public synchronized String put(String key, String value) throws IOException {
		if (file == null) return "not in a world";
		if (!allowedKey(key)) return KEY_RULE;
		if (value == null) return "value must not be empty";
		if (value.length() > MAX_VALUE) return "value is " + value.length() + " characters; max " + MAX_VALUE;
		Map<String, String> next = new LinkedHashMap<>(entries);
		next.put(key, value);
		String json = GSON.toJson(next);
		if (json.getBytes(StandardCharsets.UTF_8).length > MAX_TOTAL_BYTES) {
			return "memory is full (16 KB); memory_delete unneeded entries first";
		}
		save(next, json);
		return null;
	}

	public synchronized boolean delete(String key) throws IOException {
		if (!entries.containsKey(key)) return false;
		Map<String, String> next = new LinkedHashMap<>(entries);
		next.remove(key);
		save(next, GSON.toJson(next));
		return true;
	}

	private void save(Map<String, String> next, String json) throws IOException {
		blockagent.core.AtomicFiles.writeString(file, json);
		entries = next;
	}
}
