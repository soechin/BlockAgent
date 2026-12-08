package blockagent.core.items;


import blockagent.core.OwnershipLedger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SmeltBatchesTest {
	private static final String OVER = "minecraft:overworld";
	private static final String NETHER = "minecraft:the_nether";

	@Test
	void recordsBatchesPerDimensionAndReplacesSamePos() {
		var b = new SmeltBatches();
		long p1 = OwnershipLedger.pack(1, 64, 2), p2 = OwnershipLedger.pack(5, 64, 2);
		b.put(new SmeltBatches.Batch(OVER, p1, "furnace", "raw_iron", "iron_ingot", 8, 200, 1600));
		b.put(new SmeltBatches.Batch(OVER, p2, "blast_furnace", "raw_iron", "iron_ingot", 16, 100, 1600));
		b.put(new SmeltBatches.Batch(NETHER, p1, "furnace", "raw_gold", "gold_ingot", 4, 200, 800));
		assertEquals(2, b.in(OVER).size());
		assertEquals(1, b.countOutside(OVER));
		b.put(new SmeltBatches.Batch(OVER, p1, "furnace", "sand", "glass", 3, 200, 600));
		assertEquals("sand", b.get(OVER, p1).input(), "同一座爐子新的批次取代舊的");
		assertEquals(2, b.in(OVER).size());
		b.remove(OVER, p1);
		b.remove(OVER, p2);
		assertTrue(b.in(OVER).isEmpty());
		b.clear();
		assertEquals(0, b.countOutside(OVER));
	}

	@Test
	void readyEstimateCountsQueuedItemsAndCurrentProgress() {
		assertEquals(1000 + 8 * 200, SmeltBatches.readyAt(1000, 8, 200, 0f));
		assertEquals(1000 + 4 * 100 - 50, SmeltBatches.readyAt(1000, 4, 100, 0.5f), "正在燒的那件已燒一半");
		assertEquals(1000, SmeltBatches.readyAt(1000, 0, 200, 0.3f));
		var batch = new SmeltBatches.Batch(OVER, 0, "furnace", "raw_iron", "iron_ingot", 8, 200, 2600);
		assertEquals(1600, batch.readyInTicks(1000));
		assertEquals(0, batch.readyInTicks(3000), "燒完不回負數");
		assertEquals(80, SmeltBatches.seconds(1600));
		assertEquals(1, SmeltBatches.seconds(1), "不足一秒進位");
	}
}
