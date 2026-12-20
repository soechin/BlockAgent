package blockagent.game.world;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 任務的施工標記：各種格子怎麼回答，以及發布出去之後不會跟著任務的資料變。 */
class WorkSiteTest {
	@BeforeAll
	static void boot() {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
	}

	@Test
	void noneMarksNothing() {
		assertNull(WorkSite.NONE.keptAt(1, 2, 3));
		assertFalse(WorkSite.NONE.clearingAt(1, 2, 3));
		assertFalse(WorkSite.NONE.noScaffoldAt(1, 2, 3));
		assertFalse(WorkSite.NONE.breaksOnPath(Blocks.STONE.defaultBlockState()));
	}

	@Test
	void answersEachKindOfCellByPosition() {
		WorkSite site = new WorkSite(Set.of(new BlockPos(1, 64, 1)), "kept by the build", Set.of(new BlockPos(2, 64, 2)),
			Set.of(Blocks.IRON_ORE), Set.of(new BlockPos(3, 64, 3)));
		assertEquals("kept by the build", site.keptAt(1, 64, 1));
		assertNull(site.keptAt(2, 64, 2), "正要清掉的格子不是保護的格子");
		assertTrue(site.clearingAt(2, 64, 2));
		assertFalse(site.clearingAt(1, 64, 1));
		assertTrue(site.noScaffoldAt(3, 64, 3));
		assertFalse(site.noScaffoldAt(3, 65, 3));
		assertTrue(site.breaksOnPath(Blocks.IRON_ORE.defaultBlockState()));
		assertFalse(site.breaksOnPath(Blocks.STONE.defaultBlockState()));
	}

	/** 尋路執行緒拿到的那一份不會跟著任務之後的改動變：任務改完要再發布一份新的。 */
	@Test
	void publishedSiteDoesNotFollowLaterChanges() {
		Set<BlockPos> clearing = new HashSet<>(Set.of(new BlockPos(5, 70, 5), new BlockPos(6, 70, 5)));
		WorkSite before = new WorkSite(Set.of(), null, clearing, Set.of(), Set.of());
		clearing.remove(new BlockPos(5, 70, 5));
		assertTrue(before.clearingAt(5, 70, 5), "已發布的一份仍是發布當下的內容");
		assertFalse(new WorkSite(Set.of(), null, clearing, Set.of(), Set.of()).clearingAt(5, 70, 5));
		assertThrows(UnsupportedOperationException.class, () -> before.clearing().add(new BlockPos(0, 0, 0)));
	}

	@Test
	void shorthandsMarkOnlyOneKind() {
		WorkSite mining = WorkSite.breakingOnPath(Set.of(Blocks.COAL_ORE));
		assertTrue(mining.breaksOnPath(Blocks.COAL_ORE.defaultBlockState()));
		assertNull(mining.keptAt(0, 0, 0));
		WorkSite portal = WorkSite.keeping(Set.of(new BlockPos(0, 64, 0)), "kept by the portal being lit");
		assertEquals("kept by the portal being lit", portal.keptAt(0, 64, 0));
		assertFalse(portal.noScaffoldAt(0, 64, 0));
		assertFalse(portal.ownRoadAt(0, 64, 0), "保留的格子預設不是開路的路面");
	}

	/** 開路的路面是保留格子的一部分：一樣不准拆，另外標成路面；不在保留格子裡的路面不收。 */
	@Test
	void ownRoadIsPartOfKept() {
		BlockPos floor = new BlockPos(0, 63, 0);
		WorkSite road = new WorkSite(Set.of(floor), "floor", Set.of(), Set.of(), Set.of(), Set.of(), Set.of(floor));
		assertEquals("floor", road.keptAt(0, 63, 0));
		assertTrue(road.ownRoadAt(0, 63, 0));
		assertFalse(road.ownRoadAt(1, 63, 0));
		assertThrows(IllegalArgumentException.class,
			() -> new WorkSite(Set.of(), "floor", Set.of(), Set.of(), Set.of(), Set.of(), Set.of(floor)));
	}
}
