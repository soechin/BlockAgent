package blockagent.game.nav;

import blockagent.core.nav.MoveKind;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 一步逾時留下的證據：行動紀錄的 {@code nav_step_timeout} 寫出現場，逾時後要重算的那一次也把這一趟的逐 tick 軌跡(帶按著的鍵)傾印下來。
 * 往下潛的那一步走不完由測試造成(每 tick 把人放回原處)，不是在重現實機的原因。
 */
class OwnNavStepTimeoutTest {
	private static final int SURFACE = 63;

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@Test
	void aDiveThatNeverSinksLeavesTheSceneAndTheTickTrace(@TempDir Path tmp) throws IOException {
		Path dumps = tmp.resolve("dumps");
		try (NavRig r = new NavRig(new NavTrace(dumps, Runnable::run))) {
			r.h.kit.log.open(tmp.resolve("logs"));
			for (int y = SURFACE - 4; y <= SURFACE; y++) r.fc.floor(-3, -3, 3, 3, y, Blocks.STONE);
			for (int y = SURFACE - 3; y <= SURFACE; y++) r.fc.floor(-1, -1, 1, 1, y, Blocks.WATER);
			Vec3 held = new Vec3(0.5, SURFACE, 0.5);
			r.fc.standAt(held.x, held.y, held.z);
			r.startAsTask(r.walks.open(), Goals.at(new BlockPos(0, SURFACE - 3, 0)));

			int timeout = MoveKind.SWIM.defaultTimeoutTicks();
			for (int i = 0; i < timeout + 20; i++) {
				r.h.tick++;
				r.h.beforeTick.run();
				// 人沉不下去：每 tick 放回水面
				r.fc.standAt(held.x, held.y, held.z);
				r.fc.player.setDeltaMovement(Vec3.ZERO);
				r.nav.sync();
				r.nav.tick(r.fc.mc);
				r.h.kit.body.commit(r.fc.mc);
				r.h.kit.hands.commit(r.fc.mc);
			}
			r.h.kit.log.close();

			List<JsonObject> timeouts = Files.readAllLines(r.h.kit.log.file()).stream()
				.map(line -> JsonParser.parseString(line).getAsJsonObject())
				.filter(o -> o.get("action").getAsString().equals("nav_step_timeout")).toList();
			assertEquals(1, timeouts.size(), "逾時一次記一筆：" + timeouts);
			String scene = timeouts.getFirst().get("result").getAsString();
			assertTrue(scene.contains("step=SWIM@0," + SURFACE + ",0>0," + (SURFACE - 1) + ",0"), "那一步的起訖：" + scene);
			assertTrue(scene.contains("ticks=" + timeout) && scene.contains("timeout=" + timeout), "走了幾 tick：" + scene);
			assertTrue(scene.contains("pos=0.500," + SURFACE + ".000,0.500") && scene.contains("vel=0.000,0.000,0.000"), "精確位置與速度：" + scene);
			assertTrue(scene.contains("in_water=true") && scene.contains("air="), "在不在水裡、剩多少氣：" + scene);
			assertTrue(scene.contains("keys=sneak"), "往下潛按的是潛行：" + scene);
			assertTrue(scene.contains("to=\"minecraft:water[level=0]\"") && scene.contains("below_to=\"minecraft:water[level=0]\""),
				"終點附近的方塊狀態：" + scene);

			List<String> traces;
			try (Stream<Path> listed = Files.list(dumps)) {
				traces = listed.map(f -> f.getFileName().toString()).filter(n -> n.endsWith(".trace.json")).toList();
			}
			assertEquals(1, traces.size(), "逾時後要重算的那一次也要傾印：" + traces);
			assertTrue(traces.getFirst().contains("step_timeout_retry"), traces.toString());
			String trace = Files.readString(dumps.resolve(traces.getFirst()));
			assertTrue(trace.contains("\"keys\": \"sneak\""), "逐 tick 軌跡帶按著的鍵：" + trace.substring(0, Math.min(800, trace.length())));
		}
	}
}
