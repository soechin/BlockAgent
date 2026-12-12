package blockagent.testkit;

import com.mojang.authlib.GameProfile;
import java.util.UUID;
import net.fabricmc.fabric.api.entity.FakePlayer;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.phys.Vec3;

/**
 * 只測原版動物：假玩家在門外按門、拿小麥，再往後退一格。記錄牛有沒有走到門格，
 * 不把隨機行為或每秒 tick 數當成通過條件。沒有執行客戶端的移動、尋路與任務。
 */
public final class PenExperiment {
	/** 腳本在四分之一秒開門，一秒時退後，觀察到第十秒(每秒 20 個遊戲 tick)。 */
	private static final int SECOND = 20;
	private static final int OPEN = SECOND / 4;
	private static final int RETREAT = SECOND;
	private static final int TICKS = 10 * SECOND;

	@GameTest(maxTicks = TICKS + 1)
	public void lure(GameTestHelper h) {
		for (int x = 0; x < 8; x++) {
			for (int z = 0; z < 8; z++) {
				h.setBlock(x, 0, z, Blocks.STONE);
				if (x == 0 || x == 6 || z == 0 || z == 5) h.setBlock(x, 1, z, Blocks.OAK_FENCE);
			}
		}
		var gate = new BlockPos(3, 1, 5);
		h.setBlock(gate, Blocks.OAK_FENCE_GATE);
		var cow = h.spawn(EntityTypes.COW, new BlockPos(3, 1, 2));
		var player = new FakePlayer(h.getLevel(), new GameProfile(UUID.randomUUID(), "Lure")) {
		};
		player.setPos(h.absoluteVec(new Vec3(3.5, 1, 6.5)));
		h.getLevel().addNewPlayer(player);
		long start = System.nanoTime();
		h.runAtTickTime(OPEN, () -> {
			h.useBlock(gate, player);
			player.setItemInHand(InteractionHand.MAIN_HAND, Items.WHEAT.getDefaultInstance());
		});
		h.runAtTickTime(RETREAT, () -> player.setPos(h.absoluteVec(new Vec3(3.5, 1, 7.5))));
		h.runAtTickTime(TICKS, () -> {
			h.assertBlockProperty(gate, FenceGateBlock.OPEN, true);
			h.assertTrue(cow.isAlive() && player.getMainHandItem().is(Items.WHEAT), "牛或誘餌不在場");
			double rate = TICKS * 1e9 / (System.nanoTime() - start);
			double offset = cow.getZ() - h.absolutePos(gate).getZ();
			System.out.println("[pen] ticks=" + TICKS + " rate=" + rate + " cowZFromGate=" + offset);
			h.succeed();
		});
	}
}
