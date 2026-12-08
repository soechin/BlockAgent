package blockagent.game.scan;

import blockagent.mcp.Args;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** AreaInspection.Region 體積、座標溢位與分頁上限測試。 */
class AreaInspectionTest {
	@Test
	void acceptsExactMaxVolumeAndRejectsOneOver() {
		var ok = AreaInspection.Region.between(new BlockPos(0, 0, 0), new BlockPos(31, 31, 31));
		assertEquals(AreaInspection.MAX_VOLUME, ok.volume());
		var tooBig = AreaInspection.Region.between(new BlockPos(0, 0, 0), new BlockPos(32, 31, 31));
		assertThrows(Args.BadArgument.class, tooBig::volume);
	}

	@Test
	void rejectsInvertedOrOverflowedCoordinates() {
		// 模擬 Integer.MIN_VALUE.below() 或 Integer.MAX_VALUE.above(2) 溢位後造成的 max < min 反轉
		var inverted = new AreaInspection.Region(new BlockPos(0, Integer.MAX_VALUE, 0), new BlockPos(0, Integer.MIN_VALUE, 0));
		assertThrows(Args.BadArgument.class, inverted::volume);
		var invertedY = new AreaInspection.Region(new BlockPos(0, 10, 0), new BlockPos(0, 5, 0));
		assertThrows(Args.BadArgument.class, invertedY::volume);
	}

	@Test
	void limitAcceptsUpToMaxLimitAndRejectsOutsideRange() {
		assertTrue(AreaInspection.MAX_LIMIT >= 80, "inspect_area limit 應至少允許 80：" + AreaInspection.MAX_LIMIT);
		JsonObject atMax = new JsonObject();
		atMax.addProperty("limit", AreaInspection.MAX_LIMIT);
		assertEquals(AreaInspection.MAX_LIMIT, new Args(atMax).integer("limit", AreaInspection.PAGE_SIZE, 1, AreaInspection.MAX_LIMIT));

		JsonObject over = new JsonObject();
		over.addProperty("limit", AreaInspection.MAX_LIMIT + 1);
		assertThrows(Args.BadArgument.class, () -> new Args(over).integer("limit", AreaInspection.PAGE_SIZE, 1, AreaInspection.MAX_LIMIT));

		JsonObject zero = new JsonObject();
		zero.addProperty("limit", 0);
		assertThrows(Args.BadArgument.class, () -> new Args(zero).integer("limit", AreaInspection.PAGE_SIZE, 1, AreaInspection.MAX_LIMIT));
	}
}
