package blockagent.core.entity;

import blockagent.core.combat.CombatPolicy.Difficulty;
import blockagent.core.entity.MobFacts.Kind;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MobTableTest {
	/** 力量附魔的最高等級(26.3 data/minecraft/enchantment/power.json 的 max_level)。 */
	private static final int MAX_POWER_LEVEL = 5;

	@BeforeAll
	static void boot() {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
	}

	@Test
	void everyRowIsARegisteredEntityType() {
		List<String> unknown = new ArrayList<>();
		for (String id : MobTable.ids()) {
			if (!BuiltInRegistries.ENTITY_TYPE.containsKey(Identifier.withDefaultNamespace(id))) unknown.add(id);
		}
		assertTrue(unknown.isEmpty(), "表裡有原版沒有的生物：" + unknown);
	}

	/** 遊戲改版多了新怪時在這裡失敗：先查牠的攻擊方式再補一列，不要讓牠默默套用預設值。 */
	@Test
	void everyMonsterTypeHasARow() {
		List<String> missing = new ArrayList<>();
		for (EntityType<?> type : BuiltInRegistries.ENTITY_TYPE) {
			String id = BuiltInRegistries.ENTITY_TYPE.getKey(type).getPath();
			if (type.getCategory() == MobCategory.MONSTER && !MobTable.ids().contains(id)) missing.add(id);
		}
		assertTrue(missing.isEmpty(), "怪物類別的生物沒有列在表裡：" + missing);
	}

	/**
	 * 拿弓的骷髏類數值與骷髏相同(26.3 javap：Stray、Bogged、Parched 都 extends AbstractSkeleton，沒有改攻擊屬性，
	 * getArrow 只替箭加上緩速、中毒、虛弱)。
	 */
	@Test
	void bowSkeletonsHitLikeTheSkeleton() {
		MobFacts skeleton = MobTable.of("skeleton");
		for (String id : List.of("stray", "bogged", "parched")) {
			MobFacts facts = MobTable.of(id);
			assertEquals(skeleton.armedBase(), facts.armedBase(), 1e-9, id);
			assertEquals(skeleton.melee(), facts.melee(), id);
			for (int power = 0; power <= MAX_POWER_LEVEL; power++) {
				assertEquals(skeleton.ranged().hit(Difficulty.NORMAL, power), facts.ranged().hit(Difficulty.NORMAL, power), id + " power=" + power);
			}
		}
	}

	@Test
	void unknownTypesUseTheDefaultRow() {
		assertSame(MobTable.DEFAULT, MobTable.of("no_such_mob"));
		assertSame(MobTable.DEFAULT, MobTable.of(null));
		assertEquals(Kind.NORMAL, MobTable.DEFAULT.kind());
		assertEquals(MobTable.DEFAULT_RANGE, MobTable.DEFAULT.attackRange());
		assertFalse(MobTable.DEFAULT.innateRanged());
	}

	@Test
	void maxRangeIsTheFarthestAttackRange() {
		assertEquals(MobTable.of("ghast").attackRange(), MobTable.MAX_RANGE);
		assertEquals(64, MobTable.MAX_RANGE);
	}
}
