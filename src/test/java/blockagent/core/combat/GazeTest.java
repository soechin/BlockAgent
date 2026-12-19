package blockagent.core.combat;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GazeTest {
	/** 正前方(+z，yaw 0)的終界使者，眼睛比玩家眼睛高 dy。 */
	private static Gaze.Eye ahead(double dist, double dy) {
		return new Gaze.Eye(0, dy, dist);
	}

	private static float pitchToward(Gaze.Eye e) {
		return (float) -Math.toDegrees(Math.atan2(e.dy(), Math.hypot(e.dx(), e.dz())));
	}

	@Test
	void lookingStraightAtTheEyesStares() {
		Gaze.Eye e = ahead(20, 0.93);
		assertTrue(Gaze.stares(0, pitchToward(e), e));
	}

	@Test
	void farEndermanOnSameLevelStaresWhenLookingAtHorizon() {
		// 同一高度、眼睛高 0.93 格：40 格外平視就落在錐角裡(原版錐角約 2.0°，眼睛只高 1.3°)，5 格內平視不會(眼睛高 10.5°)
		assertTrue(Gaze.stares(0, 0, ahead(40, 0.93)));
		assertFalse(Gaze.stares(0, 0, ahead(5, 0.93)));
	}

	@Test
	void lookingAwayDoesNotStare() {
		assertFalse(Gaze.stares(90, 0, ahead(20, 0.93)));
		assertFalse(Gaze.stares(0, 60, ahead(20, 0.93)));
	}

	@Test
	void viewMatchesVanillaAxes() {
		// 原版 calculateViewVector：yaw 0 朝 +z、yaw 90 朝 -x、pitch 90 朝下
		double[] south = Gaze.view(0, 0);
		double[] west = Gaze.view(90, 0);
		double[] down = Gaze.view(0, 90);
		assertEquals(1, south[2], 1e-9);
		assertEquals(-1, west[0], 1e-9);
		assertEquals(-1, down[1], 1e-9);
	}

	@Test
	void safePitchLeavesClearViewAlone() {
		assertEquals(10f, Gaze.safePitch(0, 10f, List.of(ahead(20, 0.93))));
		assertEquals(10f, Gaze.safePitch(0, 10f, List.of()));
	}

	@Test
	void safePitchMovesJustOutOfTheCone() {
		Gaze.Eye e = ahead(20, 0.93);
		float at = pitchToward(e);
		float safe = Gaze.safePitch(0, at, List.of(e));
		assertFalse(Gaze.stares(0, safe, e));
		// 20 格的錐角(放寬後)約 4°，偏移不需要超過這個太多
		assertTrue(Math.abs(safe - at) <= 5f, "offset " + (safe - at));
	}

	@Test
	void pitchUsesTheSmallestWholeDegreeAndRespectsTheLimit() {
		// SPEC §8。正前方同高時以夾角直接反算，獨立於 stares 的向量運算。
		double distance = 20;
		double cone = Math.toDegrees(Math.acos(1 - 2 * Gaze.VANILLA_TOLERANCE / distance));
		assertEquals(Math.ceil(cone), Math.abs(Gaze.safePitch(0, 0, List.of(ahead(distance, 0)))));
		// 距離 0.3 格時錐角約 33.6°，超出可偏移的 30°，應保留原視角。
		assertEquals(0f, Gaze.safePitch(0, 0, List.of(ahead(0.3, 0))));
	}

	@Test
	void safePitchAvoidsSeveralEndermenAtOnce() {
		Gaze.Eye near = ahead(3, 0.93);
		Gaze.Eye below = ahead(30, -2.5);
		float at = pitchToward(near);
		float safe = Gaze.safePitch(0, at, List.of(near, below));
		assertFalse(Gaze.stares(0, safe, near));
		assertFalse(Gaze.stares(0, safe, below));
	}

	@Test
	void safePitchStaysWithinVanillaRange() {
		// 正下方貼腳的終界使者(不太可能，但不能送出超過 ±90 的角度)
		Gaze.Eye under = new Gaze.Eye(0, -1, 0.01);
		float safe = Gaze.safePitch(0, 90f, List.of(under));
		assertTrue(safe >= -90f && safe <= 90f);
		assertFalse(Gaze.stares(0, safe, under));
	}
}
