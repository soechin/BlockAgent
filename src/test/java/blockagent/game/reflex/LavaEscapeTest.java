package blockagent.game.reflex;

import blockagent.core.body.Channel;
import blockagent.core.nav.PathRules;
import blockagent.core.world.Hazards;
import blockagent.fake.FakeClient;
import blockagent.game.act.Moves;
import blockagent.game.nav.Goals;
import blockagent.game.nav.NavTrace;
import blockagent.game.nav.OwnNav;
import blockagent.game.nav.PathPolicy;
import blockagent.game.nav.Walks;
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
 * 岩漿逃生與一般乾地避險的離線驗證：接上正式 {@link OwnNav}、{@link LavaAvoidReflex} 與 {@link FakeClient}。
 */
class LavaEscapeTest {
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
		final Walks walks;
		final LavaAvoidReflex reflex;

		Rig() {
			PathPolicy policy = new PathPolicy(PathRules.FREE.walkOnly(), (_, _, _) -> false, (_, _, _, _) -> false,
				List.of(), Map.of(), List.of(), false);
			nav = new OwnNav(() -> policy, () -> false, () -> h.tick,
				h.kit.claims, h.kit.body, h.kit.hands, h.kit.guard, h.kit.tracker,
				h.kit.log, _ -> false, _ -> { }, new NavTrace(null));
			walks = new Walks(nav, () -> h.tick, h.kit.claims);
			Moves.beforeAim(() -> {
				h.kit.claims.need(Channel.LOOK);
				if (walks.any()) walks.release();
			});
			Moves.navAimValidator((holder, version) -> {
				h.kit.claims.need(Channel.LOOK);
				return walks.isCurrent(holder, version);
			});
			reflex = new LavaAvoidReflex(walks.open(), h.kit.body, _ -> false, () -> false, () -> h.tick);
		}

		void stepOneTick() {
			h.tick++;
			h.beforeTick.run();
			nav.sync();
			nav.tick(fc.mc);
			h.kit.body.commit(fc.mc);
			h.kit.hands.commit(fc.mc);
		}
	}

	/** 掉進 3×3 岩漿池(四周 1 格高石岸與開闊安全平台)時，LavaAvoidReflex + OwnNav 能游出並退到 3 格外的安全乾地。 */
	@Test
	void lavaAvoidReflexEscapesThreeByThreeLavaPoolToDryLand() {
		Rig r = new Rig();
		r.fc.floor(-8, -8, 8, 8, 62, Blocks.STONE);
		r.fc.floor(-8, -8, 8, 8, 63, Blocks.STONE);
		r.fc.floor(-1, -1, 1, 1, 63, Blocks.LAVA);
		// 玩家掉進岩漿池正中央 (0, 63, 0)
		r.fc.standAt(0.5, 63.0, 0.5);
		// 先跑 1 tick 讓 EntityFluidInteraction 更新 isInLava()
		r.stepOneTick();
		assertTrue(r.fc.player.isInLava(), "測試起點應在岩漿中");
		assertEquals("in_lava", r.reflex.trigger(r.fc.mc, null));

		r.reflex.begin(r.fc.mc, 1L);
		String done = null;
		for (int i = 0; i < 300; i++) {
			done = r.reflex.finished(r.fc.mc, i);
			if (done != null) break;
			String act = r.reflex.act(r.fc.mc, i);
			if (act != null) {
				done = act;
				break;
			}
			r.stepOneTick();
		}

		assertTrue("done".equals(done) || "moved_clear".equals(done),
			"應成功逃離岩漿池，實際=" + done + " pos=" + r.fc.player.position());
		assertFalse(r.fc.player.isInLava(), "結案時不應還在岩漿裡");
		BlockPos end = r.fc.player.blockPosition();
		int distFromPool = Math.max(Math.max(Math.abs(end.getX()) - 1, Math.abs(end.getZ()) - 1), 0);
		assertEquals("done", done, "開闊平台應正常離開危險範圍");
		assertTrue(distFromPool > Hazards.BURN_CLEAR, "安全範圍內不可有岩漿：" + end);
		assertTrue(distFromPool >= 3, "應退到離岩漿池至少 3 格的安全乾地，實際 pos=" + end.toShortString());
	}

	/** 一般從乾地尋路時，絕不主動踩進岩漿(即使繞路比較遠或必須回報找不到路)。 */
	@Test
	void dryLandPathingNeverStepsIntoLava() {
		Rig r = new Rig();
		r.fc.floor(-4, -4, 8, 4, 63, Blocks.STONE);
		// 在起點 (0,64,0) 與終點 (4,64,0) 之間築一條寬度橫跨整片測試區的岩漿壕溝(加上側牆封死繞路)
		for (int z = -4; z <= 4; z++) {
			r.fc.block(new BlockPos(2, 63, z), Blocks.LAVA);
		}
		for (int x = -4; x <= 8; x++) {
			for (int y = 64; y <= 66; y++) {
				r.fc.block(new BlockPos(x, y, -4), Blocks.STONE);
				r.fc.block(new BlockPos(x, y, 4), Blocks.STONE);
			}
		}
		r.fc.standAt(0.5, 64.0, 0.5);

		r.h.kit.claims.taskTurn(true);
		try {
			r.walks.open().to(Goals.at(new BlockPos(4, 64, 0)));
		} finally {
			r.h.kit.claims.taskTurn(false);
		}

		assertTrue(r.nav.state().active(), "導航必須已接手");
		boolean enteredLava = false;
		for (int i = 0; i < 80; i++) {
			r.stepOneTick();
			if (r.fc.player.isInLava() || r.fc.serverBlock(r.fc.player.blockPosition()).is(Blocks.LAVA)) {
				enteredLava = true;
			}
			if (!r.nav.state().active()) break;
		}
		var outcome = r.nav.state().outcome();
		assertTrue(outcome != null && outcome.isFailure() && outcome.expandedNodes() > 0, r.nav.state().toString());
		assertFalse(enteredLava, "一般乾地尋路絕不能走進岩漿");
		assertTrue(r.fc.player.getX() < 2.0, "應停在岩漿壕溝乾地側，實際 x=" + r.fc.player.getX());
	}
}
