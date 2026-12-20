package blockagent.game.nav;

import blockagent.Vanilla;
import blockagent.core.nav.Goal;
import blockagent.core.nav.NavOutcome;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 走路時的視角(離線執行器，{@link NavRig} 的原版碰撞與按鍵物理)：沿著路走時不整個回頭。
 * 下台階要落地才算到，人從台緣掉下去時常已經過了那一格的中心；這時目標在身後幾公分，不該為了它把頭轉 180 度。
 */
class WalkFacingTest {
	/** 一個 tick 內視角水平轉超過這麼多(度)就算回頭：路線上最急的轉彎是 90 度的直角。 */
	private static final float TURNED_AROUND = 90f;

	@BeforeAll
	static void boot() {
		Vanilla.boot();
	}

	private record Walked(NavOutcome outcome, BlockPos feet, int turnArounds, float maxTurn, int ticks) {
	}

	/** 走到目標，數一個 tick 內水平視角變化超過 {@link #TURNED_AROUND} 的次數。 */
	private static Walked walk(NavRig r, Goal goal, int maxTicks) {
		Walk walk = r.walks.open();
		r.startAsTask(walk, goal);
		float last = r.fc.player.getYRot();
		int turnArounds = 0;
		float maxTurn = 0;
		int ticks = 0;
		for (int i = 0; i < maxTicks && (i == 0 || r.nav.state().active()); i++) {
			ticks++;
			r.stepOneTick();
			float yaw = r.fc.player.getYRot();
			float turn = Math.abs(Mth.wrapDegrees(yaw - last));
			if (i > 0) {
				maxTurn = Math.max(maxTurn, turn);
				if (turn > TURNED_AROUND) turnArounds++;
			}
			last = yaw;
		}
		return new Walked(walk.outcome(), r.nav.feet(), turnArounds, maxTurn, ticks);
	}

	/** 一格寬、三格高的礦道樓梯：x=2..10 每往前一格低一格，兩頭是平地。 */
	private static void mineStairs(NavRig r) {
		for (int x = -1; x <= 14; x++) {
			for (int y = 50; y <= 70; y++) {
				for (int z = -1; z <= 1; z++) r.fc.block(new BlockPos(x, y, z), Blocks.STONE);
			}
		}
		for (int x = 0; x <= 13; x++) {
			int feet = 64 - Math.clamp(x - 1, 0, 9);
			for (int y = feet; y <= feet + 2; y++) r.fc.block(new BlockPos(x, y, 0), Blocks.AIR);
		}
	}

	@Test
	void walkingDownMineStairsNeverTurnsAround() {
		try (NavRig r = new NavRig()) {
			mineStairs(r);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walked w = walk(r, new Goal.Block(13, 55, 0), 400);
			System.out.printf(Locale.ROOT, "[facing-down] out=%s feet=%s turnArounds=%d maxTurn=%.1f ticks=%d%n",
				w.outcome(), w.feet(), w.turnArounds(), w.maxTurn(), w.ticks());
			assertNotNull(w.outcome());
			assertEquals(NavOutcome.Reason.ARRIVED, w.outcome().reason(), "應走完下樓梯：" + w.outcome());
			assertEquals(new BlockPos(13, 55, 0), w.feet());
			assertEquals(0, w.turnArounds(), "下樓梯時不該整個回頭，最大一次轉了 " + w.maxTurn() + " 度");
		}
	}

	@Test
	void backsUpOnlyForATargetCloseBehind() {
		// 視角朝 +x(yaw -90)
		float facingEast = -90f;
		assertTrue(WalkDrivers.backsUp(facingEast, -0.2, 0.05, Math.hypot(-0.2, 0.05)), "衝過頭一點點：退回去");
		assertFalse(WalkDrivers.backsUp(facingEast, -0.8, 0.0, 0.8), "身後遠一點的目標照常轉頭");
		assertFalse(WalkDrivers.backsUp(facingEast, 0.2, 0.1, Math.hypot(0.2, 0.1)), "前方的目標照常轉頭");
		assertFalse(WalkDrivers.backsUp(facingEast, 0.0, 0.3, 0.3), "正側面(直角轉彎)照常轉頭");
	}

	@Test
	void turningOntoASecondFlightNeverTurnsAround() {
		try (NavRig r = new NavRig()) {
			mineStairs(r);
			// 樓梯底(x=11)轉直角往 +z 接第二段：z=1..6 每往前一格再低一格
			for (int x = 10; x <= 12; x++) {
				for (int y = 45; y <= 60; y++) {
					for (int z = 1; z <= 9; z++) r.fc.block(new BlockPos(x, y, z), Blocks.STONE);
				}
			}
			for (int z = 1; z <= 8; z++) {
				int feet = 55 - Math.clamp(z, 0, 6);
				for (int y = feet; y <= feet + 2; y++) r.fc.block(new BlockPos(11, y, z), Blocks.AIR);
			}
			r.fc.standAt(0.5, 64.0, 0.5);
			Walked w = walk(r, new Goal.Block(11, 49, 8), 600);
			System.out.printf(Locale.ROOT, "[facing-turn] out=%s feet=%s turnArounds=%d maxTurn=%.1f ticks=%d%n",
				w.outcome(), w.feet(), w.turnArounds(), w.maxTurn(), w.ticks());
			assertNotNull(w.outcome());
			assertEquals(NavOutcome.Reason.ARRIVED, w.outcome().reason(), "應走完兩段樓梯：" + w.outcome());
			assertEquals(new BlockPos(11, 49, 8), w.feet());
			assertEquals(0, w.turnArounds(), "轉進第二段樓梯時不該整個回頭，最大一次轉了 " + w.maxTurn() + " 度");
		}
	}

	@Test
	void walkingUpMineStairsNeverTurnsAround() {
		try (NavRig r = new NavRig()) {
			mineStairs(r);
			r.fc.standAt(13.5, 55.0, 0.5);
			Walked w = walk(r, new Goal.Block(0, 64, 0), 400);
			System.out.printf(Locale.ROOT, "[facing-up] out=%s feet=%s turnArounds=%d maxTurn=%.1f ticks=%d%n",
				w.outcome(), w.feet(), w.turnArounds(), w.maxTurn(), w.ticks());
			assertNotNull(w.outcome());
			assertEquals(NavOutcome.Reason.ARRIVED, w.outcome().reason(), "應走完上樓梯：" + w.outcome());
			assertEquals(new BlockPos(0, 64, 0), w.feet());
			assertEquals(0, w.turnArounds(), "上樓梯時不該整個回頭，最大一次轉了 " + w.maxTurn() + " 度");
		}
	}

	@Test
	void steppingDownTerracesInTheOpenNeverTurnsAround() {
		try (NavRig r = new NavRig()) {
			// 開闊的梯田：x=2..8 每往前一格低一格，兩側不擋
			for (int x = -1; x <= 12; x++) {
				int top = 63 - Math.clamp(x - 1, 0, 7);
				for (int z = -3; z <= 3; z++) {
					for (int y = 50; y <= top; y++) r.fc.block(new BlockPos(x, y, z), Blocks.STONE);
				}
			}
			r.fc.standAt(0.5, 64.0, 0.5);
			Walked w = walk(r, new Goal.Block(11, 57, 0), 400);
			System.out.printf(Locale.ROOT, "[facing-terrace] out=%s feet=%s turnArounds=%d maxTurn=%.1f ticks=%d%n",
				w.outcome(), w.feet(), w.turnArounds(), w.maxTurn(), w.ticks());
			assertNotNull(w.outcome());
			assertEquals(NavOutcome.Reason.ARRIVED, w.outcome().reason(), "應走完梯田：" + w.outcome());
			assertEquals(new BlockPos(11, 57, 0), w.feet());
			assertEquals(0, w.turnArounds(), "下梯田時不該整個回頭，最大一次轉了 " + w.maxTurn() + " 度");
		}
	}
}
