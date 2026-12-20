package blockagent.game.reflex;

import blockagent.core.body.Channel;
import blockagent.core.nav.PathRules;
import blockagent.core.result.ErrorCode;
import blockagent.fake.FakeClient;
import blockagent.game.act.Moves;
import blockagent.game.nav.NavTrace;
import blockagent.game.nav.OwnNav;
import blockagent.game.nav.PathPolicy;
import blockagent.game.nav.Walks;
import blockagent.game.step.ShoreExit;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 脫困反射在深水裡：交給正式的 {@link OwnNav} 游到最近的站位；範圍內沒有站位時照實回報。
 * 世界、按鍵與游泳的物理由 {@link FakeClient} 提供(原版的水中公式，沒有水流推動)。
 */
class UnstuckWaterTest {
	/** 池底那一層。 */
	private static final int BED = 59;
	/** 水面那一格(腳在這一格時浮在水面)。 */
	private static final int SURFACE = 63;

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	private static final class Rig {
		final TaskHarness h = new TaskHarness();
		final FakeClient fc = new FakeClient(h);
		final OwnNav nav;
		final UnstuckReflex reflex;

		Rig() {
			PathPolicy policy = new PathPolicy(PathRules.FREE, (_, _, _) -> false, (_, _, _, _) -> false,
				List.of(), Map.of(), List.of(), false);
			nav = new OwnNav(() -> policy, () -> false, () -> h.tick,
				h.kit.claims, h.kit.body, h.kit.hands, h.kit.guard, h.kit.tracker,
				h.kit.log, _ -> false, _ -> { }, new NavTrace(null));
			Walks walks = new Walks(nav, () -> h.tick, h.kit.claims);
			Moves.beforeAim(() -> {
				h.kit.claims.need(Channel.LOOK);
				if (walks.any()) walks.release();
			});
			Moves.navAimValidator((holder, version) -> {
				h.kit.claims.need(Channel.LOOK);
				return walks.isCurrent(holder, version);
			});
			reflex = new UnstuckReflex(walks.open(), h.kit.body, h.kit.hands, h.kit.guard, () -> null,
				() -> false, () -> nav.state().searching(), () -> h.tick);
		}

		/** 一塊實心台地，中間挖出 {@code half} 格半徑的方形水池(池底 {@link #BED}、水面 {@link #SURFACE})；台地比池子寬 {@code rim} 格。 */
		void pool(int half, int rim) {
			int edge = half + rim;
			for (int y = BED; y <= SURFACE; y++) fc.floor(-edge, -edge, edge, edge, y, Blocks.STONE);
			for (int y = BED + 1; y <= SURFACE; y++) fc.floor(-half, -half, half, half, y, Blocks.WATER);
		}

		void stepOneTick() {
			h.tick++;
			h.beforeTick.run();
			nav.sync();
			nav.tick(fc.mc);
			h.kit.body.commit(fc.mc);
			h.kit.hands.commit(fc.mc);
		}

		/** 照 {@code Reflexes} 的順序每 tick 問一次結束了沒、沒結束就做一步，直到結束；回傳結束的原因。 */
		String run(int limit) {
			reflex.begin(fc.mc, 1L);
			for (int i = 0; i < limit; i++) {
				String how = reflex.finished(fc.mc, i);
				if (how == null) how = reflex.act(fc.mc, i);
				if (how != null) return how;
				stepOneTick();
			}
			return null;
		}
	}

	/** 浮在 9×9、4 格深的水池正中央，岸在 5 格外：游過去爬上岸就算脫困，任務接著做。 */
	@Test
	void deepWaterSwimsToTheNearestFoothold() {
		Rig r = new Rig();
		r.pool(4, 4);
		r.fc.standAt(0.5, SURFACE, 0.5);
		r.stepOneTick();
		assertTrue(ShoreExit.inWater(r.fc.mc) && !ShoreExit.standing(r.fc.mc), "佈置：人要在深水裡");

		String how = r.run(600);

		assertEquals("done", how, "應游上岸：pos=" + r.fc.player.position());
		assertTrue(ShoreExit.standing(r.fc.mc), "結束時要站得住：" + r.fc.player.position());
		BlockPos at = r.fc.player.blockPosition();
		assertTrue(Math.max(Math.abs(at.getX()), Math.abs(at.getZ())) == 5 && at.getY() == SURFACE + 1,
			"應停在池邊最近的岸上：" + at.toShortString());
		Ending ending = r.reflex.end(r.fc.mc, how);
		assertEquals(Ending.Fate.RESUME, ending.fate(), "脫困後任務接著做：" + ending);
	}

	/** 四周到範圍外都是深水：範圍內沒有站位，第一次就照實回報上不了岸、任務以走不通結束，不叫導航亂游。 */
	@Test
	void deepWaterWithNoFootholdInRangeReportsIt() {
		Rig r = new Rig();
		int half = ShoreExit.FOOTHOLD_RADIUS + 2;
		r.pool(half, 1);
		r.fc.standAt(0.5, SURFACE, 0.5);
		r.stepOneTick();

		String how = r.run(20);

		assertEquals(UnstuckReflex.NO_SHORE_ROUTE, how);
		assertFalse(r.nav.state().active(), "沒有站位就不叫導航游");
		Ending ending = r.reflex.end(r.fc.mc, how);
		assertEquals(Ending.Fate.FAIL, ending.fate());
		assertEquals(ShoreExit.NO_FOOTHOLD_REASON, ending.reason());
		assertEquals(ShoreExit.NO_ROUTE_HINT, ending.hint());
		assertEquals(ErrorCode.PATH_BLOCKED, ending.code());
	}
}
