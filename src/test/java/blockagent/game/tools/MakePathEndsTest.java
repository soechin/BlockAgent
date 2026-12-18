package blockagent.game.tools;

import blockagent.core.result.ErrorCode;
import blockagent.core.result.ToolResult;
import blockagent.fake.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** make_path 的入口擋掉不合理的起點與目標({@link WorldTools#makePathEnds})：世界之外、就在腳邊、比一條路的上限遠。 */
class MakePathEndsTest {
	private static final BlockPos AT = new BlockPos(0, 64, 0);
	private Level level;

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	private ToolResult check(BlockPos at, int x, Integer y, int z) {
		level = new FakeClient(new TaskHarness()).mc.level;
		int distance = Math.max(Math.max(Math.abs(x - at.getX()), Math.abs(z - at.getZ())), y == null ? 0 : Math.abs(y - at.getY()));
		return WorldTools.makePathEnds(level, at, x, y, z, distance);
	}

	private static void assertRejected(ToolResult r, String why) {
		assertNotNull(r, why);
		assertEquals(ErrorCode.INVALID_ARGUMENT.name(), r.code(), r.text());
		assertTrue(r.reason().contains(why), r.text());
	}

	@Test
	void aDestinationWithinReachIsAccepted() {
		assertNull(check(AT, 40, null, 0));
		assertNull(check(AT, WorldTools.MAX_ROAD_DISTANCE, 70, -WorldTools.MAX_ROAD_DISTANCE));
	}

	@Test
	void aFarAwayDestinationIsRejectedAtOnce() {
		assertRejected(check(AT, WorldTools.MAX_ROAD_DISTANCE + 1, null, 0), "one road is at most " + WorldTools.MAX_ROAD_DISTANCE);
		assertRejected(check(AT, 29_000_000, null, -29_000_000), "one road is at most");
	}

	@Test
	void aDestinationOutsideTheWorldIsRejected() {
		assertRejected(check(AT, 2_000_000_000, null, 0), "the destination is outside the world");
		assertRejected(check(AT, 10, 400, 0), "the destination is outside the world");
		assertRejected(check(new BlockPos(0, -100, 0), 10, null, 0), "the start is outside the world");
	}

	@Test
	void aDestinationRightHereIsRejected() {
		assertRejected(check(AT, 1, null, 1), "the destination is right here");
	}
}
