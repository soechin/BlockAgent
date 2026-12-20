package blockagent.game.act;

import blockagent.fake.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 自動放工作站({@link PlaceBlock#findSpot}，craft、smelt、brew、smithing、stonecut 共用)挑的格子：放下去不能把路堵住。
 * 世界是 {@link FakeClient} 的石頭地形，玩家站在 (0,64,0)。
 */
class StationSpotTest {
	private static final BlockPos ME = new BlockPos(0, 64, 0);

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	/** 整片石頭裡沿 x 軸挖一條 1 格寬、2 格高的礦道(x 從 -5 到 5)，玩家站在中間。 */
	private static FakeClient tunnel() {
		FakeClient c = new FakeClient(new TaskHarness());
		for (int x = -7; x <= 7; x++) {
			for (int y = 63; y <= 66; y++) {
				for (int z = -4; z <= 4; z++) c.block(new BlockPos(x, y, z), Blocks.STONE);
			}
		}
		for (int x = -5; x <= 5; x++) {
			c.block(new BlockPos(x, 64, 0), Blocks.AIR);
			c.block(new BlockPos(x, 65, 0), Blocks.AIR);
		}
		c.standAt(0.5, 64, 0.5);
		return c;
	}

	@Test
	void inATunnelTheSideNicheIsUsedRatherThanTheTunnel() {
		FakeClient c = tunnel();
		// 礦道旁邊挖了一格高的凹洞：放在那裡，礦道兩頭照樣走得通
		c.block(new BlockPos(0, 64, 1), Blocks.AIR);

		assertEquals(new BlockPos(0, 64, 1), PlaceBlock.findSpot(c.mc, null));
	}

	@Test
	void aTunnelWithNoRoomBesideItGetsNoStation() {
		FakeClient c = tunnel();

		// 礦道裡每一格放下去都會把礦道截斷：不放
		assertNull(PlaceBlock.findSpot(c.mc, null));
	}

	@Test
	void theCellInFrontOfADoorIsLeftFree() {
		FakeClient c = new FakeClient(new TaskHarness());
		c.floor(-6, -6, 6, 6, 63, Blocks.STONE);
		// 北邊一道牆，(-1,64,-1) 是門
		for (int x = -6; x <= 6; x++) {
			c.block(new BlockPos(x, 64, -1), Blocks.STONE);
			c.block(new BlockPos(x, 65, -1), Blocks.STONE);
		}
		BlockState door = Blocks.OAK_DOOR.defaultBlockState();
		c.block(new BlockPos(-1, 64, -1), door.setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER));
		c.block(new BlockPos(-1, 65, -1), door.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER));
		c.standAt(0.5, 64, 0.5);

		BlockPos spot = PlaceBlock.findSpot(c.mc, null);

		// 一樣近的格子裡，門口那一格(-1,64,0)不放
		assertEquals(1, spot.distManhattan(ME), String.valueOf(spot));
		assertNotEquals(new BlockPos(-1, 64, 0), spot);
	}

	@Test
	void inTheOpenTheNearestFreeCellIsStillUsed() {
		FakeClient c = new FakeClient(new TaskHarness());
		c.floor(-6, -6, 6, 6, 63, Blocks.STONE);
		c.standAt(0.5, 64, 0.5);

		BlockPos spot = PlaceBlock.findSpot(c.mc, null);

		assertEquals(1, spot.distManhattan(ME), String.valueOf(spot));
		assertEquals(64, spot.getY());
	}
}
