package blockagent.game;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 世界記憶(docs/SPEC.md S4.8)：存讀、key 白名單、上限、存不下時不改動。 */
class MemoryTest {
	@TempDir
	Path tmp;

	@Test
	void savesAndReloadsPerWorld() throws Exception {
		Path file = tmp.resolve("worlds/sp-a/memory.json");
		Memory m = new Memory();
		assertEquals("not in a world", m.put("places", "家 1,64,2"), "沒進世界不能寫");
		m.load(file);
		assertNull(m.put("places", "家 1,64,2"));
		assertNull(m.put("user_prefs", "蓋房子"));
		assertTrue(Files.exists(file), "寫入後要存檔(先寫暫存檔再搬過去)");
		try (var files = Files.list(file.getParent())) {
			assertEquals(1, files.count(), "不能留下暫存檔");
		}

		Memory again = new Memory();
		again.load(file);
		assertEquals(Map.of("places", "家 1,64,2", "user_prefs", "蓋房子"), again.all());
		assertTrue(again.delete("places"));
		assertFalse(again.delete("places"));

		again.load(tmp.resolve("worlds/sp-b/memory.json"));
		assertEquals(0, again.size(), "換世界後是另一份記憶");
	}

	@Test
	void rejectsOversizedEntriesWithoutChangingAnything() throws IOException {
		Memory m = new Memory();
		m.load(tmp.resolve("memory.json"));
		assertNotNull(m.put("places_" + "k".repeat(Memory.MAX_KEY), "x"));
		assertNotNull(m.put("places", "x".repeat(Memory.MAX_VALUE + 1)));
		assertNull(m.put("places", "舊值"));
		// 塞滿 16 KB：最後一筆放不下時回傳原因，原本的值不變
		String fail = null;
		for (int i = 0; fail == null && i < 100; i++) fail = m.put("places_" + i, "x".repeat(Memory.MAX_VALUE));
		assertNotNull(fail, "應該在 16 KB 時拒絕");
		assertTrue(fail.contains("memory is full"), fail);
		assertEquals("舊值", m.all().get("places"));
		int before = m.size();
		assertNotNull(m.put("places", "x".repeat(Memory.MAX_VALUE)), "覆蓋成更長的值也會超過");
		assertEquals("舊值", m.all().get("places"), "超過時保留舊值");
		assertEquals(before, m.size());
	}

	@Test
	void onlyWhitelistedKeysCanBeWritten() throws IOException {
		Memory m = new Memory();
		m.load(tmp.resolve("memory.json"));
		for (String key : Memory.KEYS) assertNull(m.put(key, "x"), key);
		assertNull(m.put("places_nether", "x"), "地點可以依區域分條");
		for (String key : new String[] {"", "home", "goal", "places_", "places_Nether", "nether_death", "user_prefs_2"}) {
			assertEquals(Memory.KEY_RULE, m.put(key, "x"), key);
		}
		assertEquals(Memory.KEYS.size() + 1, m.size(), "被擋下的 key 不寫入");
	}

	@Test
	void legacyKeysStayReadableAndDeletable() throws Exception {
		Path file = tmp.resolve("memory.json");
		Files.writeString(file, "{\"home\": \"1,64,2\", \"places\": \"家 1,64,2\", \"nether_death\": \"掉進熔岩\"}");
		Memory m = new Memory();
		m.load(file);
		assertEquals(3, m.size(), "舊 key 照樣讀進來");
		assertEquals(List.of("home", "nether_death"), m.legacyKeys());
		assertEquals(Memory.KEY_RULE, m.put("home", "2,64,3"), "舊 key 不能再寫");
		assertTrue(m.delete("home"));
		assertTrue(m.delete("nether_death"));
		assertEquals(List.of(), m.legacyKeys());
		assertEquals(Map.of("places", "家 1,64,2"), m.all());
	}

	@Test
	void failedSaveLeavesPreviousContentsAvailable() throws IOException {
		Path file = tmp.resolve("memory.json");
		Memory memory = new Memory();
		memory.load(file);
		assertNull(memory.put("places", "old"));
		Files.delete(file);
		Files.createDirectory(file);
		Path child = Files.writeString(file.resolve("keep"), "unrelated");

		assertThrows(IOException.class, () -> memory.put("places", "new"));
		assertThrows(IOException.class, () -> memory.put("agreements", "new"));
		assertThrows(IOException.class, () -> memory.delete("places"));
		assertEquals(Map.of("places", "old"), memory.all());
		assertEquals("unrelated", Files.readString(child));

		Files.delete(child);
		Files.delete(file);
		assertNull(memory.put("places", "new"));
		Memory reloaded = new Memory();
		reloaded.load(file);
		assertEquals(Map.of("places", "new"), reloaded.all());
	}

	@Test
	void brokenFileLoadsEmpty() throws Exception {
		Path file = tmp.resolve("memory.json");
		Files.writeString(file, "{not json");
		Memory m = new Memory();
		m.load(file);
		assertTrue(m.loaded());
		assertEquals(0, m.size());
	}
}
