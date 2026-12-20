package blockagent.game.world;

import blockagent.core.Event;
import blockagent.fake.FakeClient;
import blockagent.game.tasks.TaskHarness;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 死掉時的 {@code died} 事件照這個世界的 keepInventory 說東西在哪，不叫 AI 跑回去找沒掉的東西。 */
class DeathEventTest {
	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	/** 站在原點死掉、收到死亡訊息，送出的 died 事件。 */
	private static Event die(java.util.function.Consumer<FakeClient> world) {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		world.accept(c);
		c.player.setHealth(0);
		OwnershipTracker tracker = h.kit.tracker;
		tracker.onDeathMessage("Player was shot by Skeleton");
		tracker.tick(c.mc);
		return h.drain().stream().filter(e -> e.type().equals("died")).findFirst().orElseThrow();
	}

	@Test
	void keepInventoryMeansNothingWasDropped() {
		String text = die(c -> c.keepInventory(true)).text();
		assertFalse(text.contains("items were dropped there"), "底線：keepInventory 開著不說東西掉在死亡地點：" + text);
		assertTrue(text.contains("inventory and xp kept"), text);
	}

	@Test
	void withoutKeepInventoryItemsAreAtTheDeathSpot() {
		String text = die(c -> c.keepInventory(false)).text();
		assertTrue(text.contains("items were dropped there"), text);
	}

	@Test
	void anUnknownRuleIsNotClaimedEitherWay() {
		String text = die(_ -> { }).text();
		assertTrue(text.contains("keepInventory unknown"), "連到別人的伺服器讀不到規則 → 照實說不知道：" + text);
	}
}
