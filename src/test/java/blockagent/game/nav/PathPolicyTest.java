package blockagent.game.nav;

import blockagent.core.combat.DragonPolicy;
import blockagent.core.nav.PathRules;
import blockagent.game.scan.DangerZones;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PathPolicyTest {
	/** 尋路執行緒讀的清單與對照表是建立當下的副本：之後改來源不影響它，它本身也不能改。 */
	@Test
	void keepsItsOwnImmutableCopies() {
		List<DangerZones.Zone> threats = new ArrayList<>();
		threats.add(new DangerZones.Zone(7, new BlockPos(1, 64, 1), 16, "skeleton", "overworld", 100));
		Map<BlockPos, Double> burn = new HashMap<>();
		burn.put(new BlockPos(2, 64, 2), 4.0);
		List<DragonPolicy.Cloud> clouds = new ArrayList<>();
		PathPolicy policy = new PathPolicy(PathRules.FREE, (_, _, _) -> false, (_, _, _, _) -> true, threats, burn, clouds, false);

		threats.clear();
		burn.clear();

		assertEquals(1, policy.threats().size());
		assertEquals(4.0, policy.burnCosts().get(new BlockPos(2, 64, 2)));
		assertThrows(UnsupportedOperationException.class, () -> policy.threats().clear());
		assertThrows(UnsupportedOperationException.class, () -> policy.burnCosts().clear());
		assertThrows(UnsupportedOperationException.class, () -> policy.clouds().clear());
	}
}
