package blockagent.core.entity;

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
