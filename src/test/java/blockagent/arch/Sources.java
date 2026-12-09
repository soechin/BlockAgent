package blockagent.arch;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** 進度尺測試共用：讀 {@code src/main/java} 的原始碼(去掉註解)，以及和基準檔比對。 */
final class Sources {
	private Sources() {
	}

	/** 一個原始檔：套件(如 {@code game.scan}，根套件是空字串)、類別名、相對路徑、去掉註解的內容。 */
	record Source(String pkg, String name, String path, String code) {
	}

	private static final Pattern BLOCK_COMMENT = Pattern.compile("/\\*.*?\\*/", Pattern.DOTALL);
	private static final Pattern LINE_COMMENT = Pattern.compile("//.*");

	/** 從目前目錄往上找有 settings.gradle 的專案根目錄。 */
	static Path projectRoot() {
		for (Path p = Path.of("").toAbsolutePath(); p != null; p = p.getParent()) {
			if (Files.exists(p.resolve("settings.gradle")) || Files.exists(p.resolve("settings.gradle.kts"))) return p;
		}
		throw new IllegalStateException("找不到專案根目錄(settings.gradle)");
	}

	static List<Source> main() throws IOException {
		Path base = projectRoot().resolve("src/main/java/blockagent");
		List<Source> out = new ArrayList<>();
		try (Stream<Path> files = Files.walk(base)) {
			for (Path f : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
				Path rel = base.relativize(f);
				String path = rel.toString().replace('\\', '/');
				String pkg = rel.getParent() == null ? "" : rel.getParent().toString().replace('\\', '/').replace('/', '.');
				String name = f.getFileName().toString().replace(".java", "");
				String code = LINE_COMMENT.matcher(BLOCK_COMMENT.matcher(Files.readString(f)).replaceAll("")).replaceAll("");
				out.add(new Source(pkg, name, path, code));
			}
		}
		return out;
	}

	/**
	 * 和基準檔比對。任何差異都失敗，並把實際數字寫到旁邊的 {@code .actual.json}：
	 * 變大或多出項目表示退步，要改程式；變小表示有進展，把基準調低。
	 */
	static void compare(String baselineName, Map<String, Integer> actual, Map<String, String> details) throws IOException {
		Path baseline = projectRoot().resolve("src/test/resources/blockagent/" + baselineName);
		assertTrue(Files.exists(baseline), "找不到基準檔：" + baseline);
		Map<String, Integer> expected = new GsonBuilder().create()
			.fromJson(Files.readString(baseline), new TypeToken<TreeMap<String, Integer>>() { }.getType());
		Map<String, Integer> sorted = new TreeMap<>(actual);
		if (sorted.equals(expected)) return;
		List<String> worse = new ArrayList<>();
		List<String> better = new ArrayList<>();
		for (var e : sorted.entrySet()) {
			int was = expected.getOrDefault(e.getKey(), 0);
			if (e.getValue() > was) worse.add(e.getKey() + "：" + was + " → " + e.getValue() + details.getOrDefault(e.getKey(), ""));
			else if (e.getValue() < was) better.add(e.getKey() + "：" + was + " → " + e.getValue());
		}
		for (var e : expected.entrySet()) {
			if (!sorted.containsKey(e.getKey())) better.add(e.getKey() + "：" + e.getValue() + " → 0");
		}
		Path out = baseline.resolveSibling(baselineName.replace(".json", ".actual.json"));
		Files.writeString(out, new GsonBuilder().setPrettyPrinting().create().toJson(sorted) + "\n");
		StringBuilder msg = new StringBuilder(baselineName + " 和實際不同(實際的寫在 " + out.getFileName() + ")。");
		if (!worse.isEmpty()) msg.append("\n變多了，要改程式而不是改基準：\n  ").append(String.join("\n  ", worse));
		if (!better.isEmpty()) msg.append("\n變少了，把基準調低：\n  ").append(String.join("\n  ", better));
		fail(msg.toString());
	}
}
