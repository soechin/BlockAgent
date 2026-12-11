package blockagent.core.combat;

import blockagent.core.combat.Incoming.Hit;
import blockagent.core.combat.Incoming.Kind;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 舉盾朝向的情境表：每一筆攻擊從哪個角度(度)來、幾 tick 後到。 */
class ShieldFacingTest {
	private static Hit hit(Kind kind, double degrees, int eta) {
		double rad = Math.toRadians(degrees);
		return new Hit(1, kind, eta, false).from(Math.cos(rad), Math.sin(rad));
	}

	/** 朝向與某個角度的夾角餘弦。 */
	private static double cosTo(ShieldFacing.Choice choice, double degrees) {
		double rad = Math.toRadians(degrees);
		return choice.x() * Math.cos(rad) + choice.z() * Math.sin(rad);
	}

	@Test
	void coversBothArchersWithinSafeArc() {
		// 兩隻骷髏夾角 100 度(≤ 120 度安全角)：取中線同時擋下
		var choice = ShieldFacing.choose(List.of(hit(Kind.ARROW, 0, 4), hit(Kind.ARROW, 100, 5)));
		assertNotNull(choice);
		assertTrue(choice.coversAll());
		assertEquals(1.0, cosTo(choice, 50), 1e-3);
	}

	@Test
	void fireballNeedsTighterAngleThanArrow() {
		// 火球(0 度)+ 箭(80 度)：中線 40 度擋不住火球擦邊(> 30 度)，要貼著火球那一邊
		var choice = ShieldFacing.choose(List.of(hit(Kind.FIREBALL, 0, 3), hit(Kind.ARROW, 80, 4)));
		assertNotNull(choice);
		assertTrue(choice.coversAll(), "應找到兩邊都擋得住的朝向");
		assertTrue(cosTo(choice, 0) >= ShieldFacing.FIREBALL_BLOCK_COS - 1e-4, "火球必須落在 30 度內");
		assertTrue(cosTo(choice, 80) >= ShieldFacing.DEFAULT_BLOCK_COS - 1e-4, "箭必須落在 60 度內");
	}

	@Test
	void whenNotAllFitTheWorstAndSoonestWins() {
		// 底線：迫近的火球與背後的近戰怪擋不住兩邊 → 對準火球
		var fireVsMelee = ShieldFacing.choose(List.of(hit(Kind.FIREBALL, 0, 2), hit(Kind.MELEE, 170, 3)));
		assertFalse(fireVsMelee.coversAll());
		assertTrue(cosTo(fireVsMelee, 0) >= ShieldFacing.FIREBALL_BLOCK_COS, "兩邊擋不住時應優先對準迫近火球");
		// 三面包圍：擋得住火球與同側的箭，放掉背後的近戰怪
		var surrounded = ShieldFacing.choose(List.of(hit(Kind.FIREBALL, 0, 3), hit(Kind.ARROW, 40, 8), hit(Kind.MELEE, 175, 4)));
		assertFalse(surrounded.coversAll());
		assertTrue(cosTo(surrounded, 0) >= ShieldFacing.FIREBALL_BLOCK_COS);
		assertTrue(cosTo(surrounded, 40) >= ShieldFacing.DEFAULT_BLOCK_COS);
		// 骷髏還在拉弓(10 tick)、近戰怪 1 tick 就到 → 先擋近戰怪
		var meleeFirst = ShieldFacing.choose(List.of(hit(Kind.ARROW, 0, 10), hit(Kind.MELEE, 170, 1)));
		assertFalse(meleeFirst.coversAll());
		assertTrue(cosTo(meleeFirst, 170) >= ShieldFacing.DEFAULT_BLOCK_COS);
	}

	@Test
	void burningMeleeAboutToArriveOutranksAnArrow() {
		// 著火的殭屍 5 tick 內貼上來(被打到會著火)與同時到的箭擋不住兩邊 → 擋殭屍
		Hit burning = hit(Kind.MELEE, 170, 5).ignites(true);
		var choice = ShieldFacing.choose(List.of(hit(Kind.ARROW, 0, 5), burning));
		assertTrue(cosTo(choice, 170) >= ShieldFacing.DEFAULT_BLOCK_COS);
		// 沒著火的殭屍就讓給箭
		var plain = ShieldFacing.choose(List.of(hit(Kind.ARROW, 0, 5), hit(Kind.MELEE, 170, 5)));
		assertTrue(cosTo(plain, 0) >= ShieldFacing.DEFAULT_BLOCK_COS);
	}

	@Test
	void volleyWithUnknownTimingCountsAsImminent() {
		// 連射中的烈焰使者看不出下一發何時來：當成馬上到，贏過 8 tick 後才到的箭
		Hit volley = new Hit(1, Kind.FIREBALL, Incoming.NEVER, true).from(1, 0);
		var choice = ShieldFacing.choose(List.of(volley, hit(Kind.ARROW, 170, 8)));
		assertTrue(cosTo(choice, 0) >= ShieldFacing.FIREBALL_BLOCK_COS);
	}

	@Test
	void wideAnglesAreNotCoveredAndUnknownDirectionsAreIgnored() {
		assertTrue(ShieldFacing.coversAll(List.of(hit(Kind.ARROW, 0, 0), hit(Kind.ARROW, 110, 0))));
		// 150 度時中線離兩邊各 75 度，擦邊容易超過原版 90 度
		assertFalse(ShieldFacing.coversAll(List.of(hit(Kind.ARROW, 0, 0), hit(Kind.ARROW, 150, 0))));
		assertNull(ShieldFacing.choose(List.of()), "沒有攻擊就沒有朝向");
		assertNull(ShieldFacing.choose(List.of(new Hit(1, Kind.ARROW, 3, false))), "不知道來向的不算");
		assertFalse(ShieldFacing.coversAll(List.of()));
	}
}
