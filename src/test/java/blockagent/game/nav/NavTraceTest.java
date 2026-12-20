package blockagent.game.nav;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 失敗傾印的去重、保留數量與交給寫檔執行緒的時機。 */
class NavTraceTest {
	private static List<String> names(Path dir) throws IOException {
		try (Stream<Path> listed = Files.list(dir)) {
			return listed.map(f -> f.getFileName().toString()).sorted().toList();
		}
	}

	@Test
	void repeatedSameFailureWritesOneDumpAndTheNextDumpSaysHowManyWereSkipped(@TempDir Path dir) throws IOException {
		NavTrace trace = new NavTrace(dir, Runnable::run);
		trace.recordTick(100, 7, 0, null, 0.5, 64, 0.5, 0, 0, 0, true, false, "", "searching", "in_progress");
		trace.captureFailure(7, "no_path", "no_path|0,64,0|a", null);
		trace.captureFailure(8, "no_path", "no_path|0,64,0|a", null);
		trace.captureFailure(9, "no_path", "no_path|0,64,0|a", null);
		assertEquals(1, names(dir).size(), "原地重試一再出現的同一種失敗只留第一份");

		trace.recordTick(160, 10, 0, null, 0.5, 64, 0.5, 0, 0, 0, true, false, "", "searching", "in_progress");
		trace.captureFailure(10, "no_path", "no_path|5,64,0|a", null);
		List<String> files = names(dir);
		assertEquals(2, files.size());
		String second = Files.readString(dir.resolve(files.get(1)));
		assertTrue(second.contains("\"repeatedFailuresSkippedBefore\": 2"), second);
		assertTrue(second.contains("\"action\": \"searching\""), "逐 tick 紀錄要跟著這一趟一起寫出：" + second);
	}

	@Test
	void keepsOnlyTheMostRecentDumpsOnDisk(@TempDir Path dir) throws IOException {
		NavTrace trace = new NavTrace(dir, Runnable::run);
		for (int i = 0; i < 40; i++) {
			trace.captureFailure(i, "execution_blocked", "execution_blocked|" + i, null);
		}
		List<String> files = names(dir);
		assertEquals(16, files.size(), files.toString());
		assertTrue(files.get(files.size() - 1).contains("-trip-39-"), "最新的一份要留著：" + files);
		assertFalse(files.stream().anyMatch(n -> n.contains("-trip-0-")), "最舊的要刪掉：" + files);
	}

	@Test
	void gameThreadOnlyHandsTheDumpToTheWriter(@TempDir Path dir) throws IOException {
		List<Runnable> queued = new ArrayList<>();
		NavTrace trace = new NavTrace(dir, queued::add);
		trace.captureFailure(1, "no_path", "no_path|0,64,0|a", null);
		assertEquals(1, queued.size());
		assertTrue(names(dir).isEmpty(), "呼叫端的執行緒不寫檔");
		queued.get(0).run();
		assertEquals(1, names(dir).size());
	}

	@Test
	void withoutDumpDirectoryNothingIsQueued() {
		List<Runnable> queued = new ArrayList<>();
		new NavTrace(null, queued::add).captureFailure(1, "no_path", "no_path|0,64,0|a", null);
		assertTrue(queued.isEmpty());
	}
}
