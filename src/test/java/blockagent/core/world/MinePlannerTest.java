package blockagent.core.world;

import blockagent.core.world.BlueprintPlanner.Coord;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MinePlannerTest {
	@Test
	void connectedClusterIncludes26ConnectedBranchesAndSeparatesTrees() {
		Set<Coord> forest = Set.of(
			// 樹 A：主幹 (0,64..67,0) 與斜上樹枝 (1,68,1)、(2,69,1)
			new Coord(0, 64, 0),
			new Coord(0, 65, 0),
			new Coord(0, 66, 0),
			new Coord(0, 67, 0),
			new Coord(1, 68, 1),
			new Coord(2, 69, 1),
			// 樹 B：距離 3 格，不與樹 A 相連
			new Coord(5, 64, 0),
			new Coord(5, 65, 0)
		);

		Set<Coord> treeA = MinePlanner.extractConnectedCluster(new Coord(0, 64, 0), forest, MinePlanner.MAX_TREE_CLUSTER_SIZE);
		assertEquals(6, treeA.size());
		assertTrue(treeA.contains(new Coord(2, 69, 1)));
		assertFalse(treeA.contains(new Coord(5, 64, 0)));

		// 玩家在 (6,64,0) 離樹 B 最近時選樹 B；站在 (1,64,0) 離樹 A 最近時選樹 A
		assertEquals(2, MinePlanner.selectTreeCluster(forest, new Coord(6, 64, 0)).size());
		assertEquals(6, MinePlanner.selectTreeCluster(forest, new Coord(1, 64, 0)).size());
	}

	@Test
	void pickNextTreeLogChopsBottomUpWithinCluster() {
		List<Coord> cluster = List.of(
			new Coord(0, 68, 0),
			new Coord(0, 65, 0),
			new Coord(0, 64, 0),
			new Coord(1, 65, 0)
		);
		Coord player = new Coord(0, 64, 2);

		// 全部都可立即打到時先砍最低層 y=64
		assertEquals(new Coord(0, 64, 0), MinePlanner.pickNextTreeLog(cluster, player, _ -> true));
		// 即使 y=68 可先揮到，只要同棵樹下方還有可打到的 y=65，優先由下往上砍近的 y=65
		assertEquals(new Coord(0, 65, 0),
			MinePlanner.pickNextTreeLog(cluster, player, c -> c.y() >= 65));
		// 目前都搆不到時仍選最低層 y=64 去靠近或搭腳
		assertEquals(new Coord(0, 64, 0), MinePlanner.pickNextTreeLog(cluster, player, _ -> false));
		assertNull(MinePlanner.pickNextTreeLog(List.of(), player, _ -> true));
	}

	@Test
	void leafDropSupportBreaksLeavesWhenNoGroundPickupSpotExists() {
		// 掉落物停在 (10, 69, -4) 的樹葉頂端，y ≈ 70.0
		assertEquals(new Coord(10, 69, -4), MinePlanner.dropSupportPos(10.4, 70.01, -3.7));
		// 正下方是天然可拆樹葉且地面無不踩樹葉可撿點 → 先打掉樹葉讓掉落物掉下來
		assertTrue(MinePlanner.shouldBreakLeafForDrop(true, false));
		// 周圍已有地面可撿點時直接走過去撿，不必多此一舉打樹葉
		assertFalse(MinePlanner.shouldBreakLeafForDrop(true, true));
		// 停在泥土/草地上而非樹葉 → 不打腳下方塊
		assertFalse(MinePlanner.shouldBreakLeafForDrop(false, false));
	}

	@Test
	void selectVeinClusterPrefersClusterExposedToOpenSpace() {
		Set<Coord> buriedNear = Set.of(new Coord(2, 64, 0), new Coord(2, 65, 0));
		Set<Coord> exposedFar = Set.of(new Coord(5, 64, 0), new Coord(5, 64, 1));
		Set<Coord> all = new java.util.LinkedHashSet<>();
		all.addAll(buriedNear);
		all.addAll(exposedFar);
		Coord player = new Coord(0, 64, 0);

		// 即使 buriedNear 比較近，只要 exposedFar 有貼著既有開放空間的格子，就先選 exposedFar
		Set<Coord> picked = MinePlanner.selectVeinCluster(all, player, exposedFar::contains);
		assertEquals(exposedFar, picked);

		// 同群集內若皆可立即挖到，優先挑已貼近開放空間的格子
		Coord next = MinePlanner.pickNextVeinTarget(
			List.of(new Coord(5, 64, 0), new Coord(6, 64, 0)),
			player,
			_ -> true,
			c -> c.x() == 6);
		assertEquals(new Coord(6, 64, 0), next);

		assertNull(MinePlanner.pickNextVeinTarget(List.of(), player, _ -> true, _ -> true));
	}

	@Test
	void pickCavityWidenCellPrioritizesThinDividerInsideRadius() {
		Coord origin = new Coord(0, 64, 0);
		Coord player = new Coord(2, 64, 0);
		Coord target = new Coord(6, 64, 0);
		// (3,64,0) 與 (3,65,0) 是左右兩側都是空氣(x=2 與 x=4)的 1 格夾牆，應優先挑中
		Set<Coord> solid = Set.of(
			new Coord(3, 64, 0),
			new Coord(3, 65, 0),
			new Coord(2, 64, 2),
			new Coord(2, 65, 2)
		);
		Coord widen = MinePlanner.pickCavityWidenCell(
			player, target, origin,
			c -> !solid.contains(c),
			solid::contains,
			-1, 8, -3, 3);
		assertEquals(new Coord(3, 65, 0), widen);

		// 若夾牆在水平半徑 CAVITY_WIDEN_RADIUS(3) 之外則不會挑選
		Set<Coord> farOnly = Set.of(new Coord(6, 64, 0));
		assertNull(MinePlanner.pickCavityWidenCell(
			player, target, origin,
			c -> !farOnly.contains(c),
			farOnly::contains,
			-1, 8, -3, 3));
	}
}
