package blockagent.core.entity;

import blockagent.core.entity.HerdPlan.Cell;
import blockagent.core.entity.HerdPlan.Gait;
import blockagent.core.entity.HerdPlan.Pace;
import blockagent.core.entity.HerdPlan.Pen;
import blockagent.core.entity.HerdPlan.Position;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HerdPlanTest {
	/** 原版 Leashable.leashElasticDistance / leashSnapDistance 預設值(javap 26.3)。 */
	private static final double ELASTIC = 6, SNAP = 12;
	/** 3x3 的圍欄內部，地面上那一層。 */
	private static final Pen PEN = Pen.between(2, 64, 2, 0, 64, 0);

	private static int[] out(Pen pen, Cell gate) {
		return pen.outward(gate.x(), gate.y(), gate.z());
	}

	@Test
	void penNormalizesCornersAndAllowsOneBlockOfHeight() {
		assertArrayEquals(new int[]{0, 64, 0, 2, 64, 2}, new int[]{PEN.minX(), PEN.minY(), PEN.minZ(), PEN.maxX(), PEN.maxY(), PEN.maxZ()});
		assertTrue(PEN.contains(0, 64, 2));
		assertTrue(PEN.contains(1, 63, 1));
		assertTrue(PEN.contains(1, 65, 1));
		assertFalse(PEN.contains(1, 66, 1));
		assertFalse(PEN.contains(3, 64, 1));
	}

	@Test
	void edgeIsTheRingAroundTheInside() {
		assertTrue(PEN.onEdge(-1, 64, 1));
		assertTrue(PEN.onEdge(3, 64, 3));
		assertFalse(PEN.onEdge(1, 64, 1));
		assertFalse(PEN.onEdge(4, 64, 1));
		assertFalse(PEN.onEdge(-1, 65, 1));
	}

	/** 小牛的半寬(原版 26.3 牛 0.9 寬、幼體縮半)與玩家的半寬(0.6 寬)。 */
	private static final double CALF = 0.225, PLAYER = 0.3;

	@Test
	void bodyAgainstTheFenceIsOnTheSideOfTheFenceLineItsBoxIsOn() {
		// 西邊柵欄 x=-1：中心探進柵欄格，身體還在欄內那半邊
		assertTrue(PEN.holds(-0.02, 64, 1.5, CALF));
		assertFalse(PEN.holds(-0.98, 64, 1.5, CALF));
		// 東邊柵欄 x=3：中心剛好在柵欄格的西邊界
		assertTrue(PEN.holds(3.00, 64, 1.5, CALF));
		// 擠進關著的門格、貼著門板欄內那面的人
		assertTrue(PEN.holds(-0.07, 64, 1.5, PLAYER));
		assertFalse(PEN.holds(-0.93, 64, 1.5, PLAYER));
		// 開著的門格裡跨在中線上：兩邊都不算
		assertFalse(PEN.holds(-0.4, 64, 1.5, CALF));
		// 中心在欄內就算，在離圍欄一格以上的外面就不算
		assertTrue(PEN.holds(1.5, 64, 1.5, CALF));
		assertFalse(PEN.holds(4.5, 64, 1.5, CALF));
	}

	@Test
	void cornerCellsNeedTheBoxInsideOnBothAxes() {
		assertTrue(PEN.holds(3.02, 64, 3.02, CALF));
		assertFalse(PEN.holds(3.02, 64, 3.9, CALF));
		// 凹角(L 形少掉的那一角是邊上那格)：只要一個軸落在欄內那半邊
		Pen l = Pen.of(List.of(new Cell(0, 64, 0), new Cell(1, 64, 0), new Cell(2, 64, 0), new Cell(0, 64, 1), new Cell(1, 64, 1), new Cell(2, 64, 1),
			new Cell(0, 64, 2), new Cell(1, 64, 2)));
		assertTrue(l.holds(2.2, 64, 2.8, CALF));
		assertTrue(l.holds(2.8, 64, 2.2, CALF));
		assertFalse(l.holds(2.8, 64, 2.8, CALF));
	}

	@Test
	void outwardPointsAwayFromTheInsideExceptAtCorners() {
		assertArrayEquals(new int[]{-1, 0}, PEN.outward(-1, 64, 1));
		assertArrayEquals(new int[]{1, 0}, PEN.outward(3, 64, 0));
		assertArrayEquals(new int[]{0, -1}, PEN.outward(2, 64, -1));
		assertArrayEquals(new int[]{0, 1}, PEN.outward(0, 64, 3));
		assertNull(PEN.outward(3, 64, 3));
		assertNull(PEN.outward(1, 64, 1));
	}

	@Test
	void standSpotIsFarthestFromTheGateThenNearestTheMiddle() {
		Cell gate = new Cell(-1, 64, 1);
		assertEquals(new Cell(2, 64, 1), HerdPlan.standSpot(List.of(new Cell(0, 64, 1), new Cell(2, 64, 1), new Cell(1, 64, 1)), gate, out(PEN, gate), PEN.center()));
		// 門在靠角落的邊上：離門一樣遠(距離平方 25)的兩格挑離圍欄中心近的那格
		Pen wide = Pen.between(0, 64, 0, 4, 64, 3);
		Cell north = new Cell(0, 64, -1);
		assertEquals(new Cell(3, 64, 3), HerdPlan.standSpot(List.of(new Cell(4, 64, 2), new Cell(3, 64, 3)), north, out(wide, north), wide.center()));
		assertNull(HerdPlan.standSpot(List.of(), gate, out(PEN, gate), PEN.center()));
	}

	@Test
	void standSpotPrefersTheDeepEndOfTheLineThroughTheGate() {
		// 門在西邊 (4,64,0)，內部 x 5..8：正對門的直線 (5..8, 0) 夠深，站最深的 (8,64,0) 而不是更遠的角落
		Pen pen = Pen.between(5, 64, -2, 8, 64, 2);
		Cell gate = new Cell(4, 64, 0);
		List<Cell> all = new java.util.ArrayList<>();
		for (int x = 5; x <= 8; x++) {
			for (int z = -2; z <= 2; z++) all.add(new Cell(x, 64, z));
		}
		assertEquals(new Cell(8, 64, 0), HerdPlan.standSpot(all, gate, out(pen, gate), pen.center()));
		// 直線中間有一格站不住：不夠深，改站離門最遠的角落
		List<Cell> blocked = all.stream().filter(c -> !(c.x() == 6 && c.z() == 0)).toList();
		assertEquals(8, HerdPlan.standSpot(blocked, gate, out(pen, gate), pen.center()).x());
		assertEquals(2, Math.abs(HerdPlan.standSpot(blocked, gate, out(pen, gate), pen.center()).z()));
	}

	@Test
	void nudgeSpotStopsOneJammedAnimalAndLetsTheOtherThrough() {
		// 西邊的門 (4,_,0)，兩隻羊並排頂在門外 (3.93, 0.05) 與 (3.93, 0.95)
		List<Cell> inside = new java.util.ArrayList<>();
		for (int x = 5; x <= 8; x++) {
			for (int z = -2; z <= 2; z++) inside.add(new Cell(x, 64, z));
		}
		Position a = new Position(3.93, 64, 0.05), b = new Position(3.93, 64, 0.95);
		Cell c = HerdPlan.nudgeSpot(inside, a, List.of(b));
		assertTrue(Math.sqrt(c.distanceSq(a.x(), a.z())) <= HerdPlan.TEMPT_STOP_DISTANCE - HerdPlan.NUDGE_MARGIN);
		assertTrue(Math.sqrt(c.distanceSq(b.x(), b.z())) >= HerdPlan.TEMPT_STOP_DISTANCE + HerdPlan.NUDGE_MARGIN);
		assertEquals(-2, c.z());
		// 只有正對門那一排可以站：兩隻離得一樣遠，分不出誰停誰走
		assertNull(HerdPlan.nudgeSpot(List.of(new Cell(5, 64, 0), new Cell(6, 64, 0)), a, List.of(b)));
	}

	@Test
	void nudgeUsesHeightForBothTheStoppedAndTheFollowingAnimal() {
		Cell feet = new Cell(0, 64, 0);
		double x = 0.5 + HerdPlan.TEMPT_STOP_DISTANCE - HerdPlan.NUDGE_MARGIN;
		Position near = new Position(x, feet.y(), 0.5);
		Position above = new Position(x, feet.y() + 1, 0.5);
		Position other = new Position(0.5 + HerdPlan.TEMPT_STOP_DISTANCE + HerdPlan.NUDGE_MARGIN, feet.y(), 0.5);
		assertEquals(feet, HerdPlan.nudgeSpot(List.of(feet), near, List.of(other)));
		assertNull(HerdPlan.nudgeSpot(List.of(feet), above, List.of(other)));
		assertEquals(feet, HerdPlan.nudgeSpot(List.of(feet), near, List.of(new Position(x, feet.y() - 2, 0.5))));
	}

	@Test
	void exitSpotIsBesideTheGateAwayFromTheHerd() {
		Pen pen = Pen.between(5, 64, -2, 8, 64, 2);
		Cell gate = new Cell(4, 64, 0);
		List<Cell> all = new java.util.ArrayList<>();
		for (int x = 5; x <= 8; x++) {
			for (int z = -2; z <= 2; z++) all.add(new Cell(x, 64, z));
		}
		assertEquals(new Cell(5, 64, -1), HerdPlan.exitSpot(all, gate, out(pen, gate), new double[]{6.5, 1.2}));
		assertEquals(new Cell(5, 64, 1), HerdPlan.exitSpot(all, gate, out(pen, gate), new double[]{6.5, -0.4}));
		// 門內那一排只有正對門的一格：沒得站
		assertNull(HerdPlan.exitSpot(List.of(new Cell(5, 64, 0)), gate, out(pen, gate), new double[]{6.5, 0.5}));
	}

	/** 4x5 的圍欄內部(x 5..8、z -2..2)，門在西邊 (4, 64, 0)。 */
	private static List<Cell> westPen() {
		List<Cell> all = new java.util.ArrayList<>();
		for (int x = 5; x <= 8; x++) {
			for (int z = -2; z <= 2; z++) all.add(new Cell(x, 64, z));
		}
		return all;
	}

	@Test
	void doorwayCoversTheInnerRowNextToTheGate() {
		Cell gate = new Cell(4, 64, 0);
		// herd_lead_into_pen 失敗時牛停在 x≈5.0、正對門
		assertTrue(HerdPlan.inDoorway(gate, 5.0, 0.5));
		assertTrue(HerdPlan.inDoorway(gate, 5.5, 1.5));
		assertFalse(HerdPlan.inDoorway(gate, 6.5, 0.5));
		assertFalse(HerdPlan.inDoorway(gate, 5.5, 2.5));
	}

	@Test
	void shoveRouteWalksThroughTheAnimalAwayFromTheGate() {
		Pen pen = Pen.between(5, 64, -2, 8, 64, 2);
		Cell gate = new Cell(4, 64, 0);
		int[] out = out(pen, gate);
		// 正對門、貼著門內那排：往裡推得從門那格出發，只能往旁邊推，往牠偏的那一側
		assertEquals(new HerdPlan.Shove(new Cell(5, 64, -1), new Cell(5, 64, 1)), HerdPlan.shoveRoute(westPen(), gate, out, new double[]{5.0, 0.6}));
		assertEquals(new HerdPlan.Shove(new Cell(5, 64, 1), new Cell(5, 64, -1)), HerdPlan.shoveRoute(westPen(), gate, out, new double[]{5.4, 0.3}));
		// 第二排：從門內那格穿過牠往裡推
		assertEquals(new HerdPlan.Shove(new Cell(5, 64, 0), new Cell(7, 64, 0)), HerdPlan.shoveRoute(westPen(), gate, out, new double[]{6.2, 0.5}));
		// 推一次到了旁邊那格還在門口：再往同一側推，離門更遠
		assertEquals(new HerdPlan.Shove(new Cell(5, 64, 0), new Cell(5, 64, 2)), HerdPlan.shoveRoute(westPen(), gate, out, new double[]{5.3, 1.5}));
		// 旁邊站不住：沒有走法
		assertNull(HerdPlan.shoveRoute(List.of(new Cell(5, 64, 0), new Cell(6, 64, 0)), gate, out, new double[]{5.5, 0.5}));
	}

	@Test
	void lureWaitsForStragglersBeforeTheyLeaveTemptRange() {
		Gait g = HerdPlan.lure();
		assertEquals(Pace.WALK, HerdPlan.pace(Pace.WALK, HerdPlan.LURE_PAUSE, g));
		assertEquals(Pace.WAIT, HerdPlan.pace(Pace.WALK, HerdPlan.LURE_PAUSE + 0.1, g));
		// 中間這段保持原狀，不會一停一走地抖動
		assertEquals(Pace.WAIT, HerdPlan.pace(Pace.WAIT, 5, g));
		assertEquals(Pace.WALK, HerdPlan.pace(Pace.WAIT, HerdPlan.LURE_RESUME, g));
		assertEquals(Pace.WALK, HerdPlan.pace(Pace.WALK, 0, g));
	}

	@Test
	void leadStopsBeforeTheLeashSnaps() {
		Gait g = HerdPlan.lead(ELASTIC, SNAP);
		assertTrue(g.pause() < SNAP && g.resume() > ELASTIC);
		assertEquals(Pace.WAIT, HerdPlan.pace(Pace.WALK, SNAP - 2, g));
		assertEquals(Pace.WAIT, HerdPlan.pace(Pace.WAIT, ELASTIC + 2, g));
		assertEquals(Pace.WALK, HerdPlan.pace(Pace.WAIT, ELASTIC, g));
	}

	@Test
	void visitOrderGoesToTheNearestNextPoint() {
		List<double[]> points = List.of(new double[]{10, 0}, new double[]{1, 0}, new double[]{5, 0}, new double[]{-2, 0});
		assertEquals(List.of(1, 3, 2, 0), HerdPlan.visitOrder(0, 0, points));
		assertEquals(List.of(), HerdPlan.visitOrder(0, 0, List.of()));
	}
}
