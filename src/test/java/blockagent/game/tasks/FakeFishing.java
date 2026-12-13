package blockagent.game.tasks;

import blockagent.mixin.FishingHookAccessor;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.projectile.FishingHook;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

import static blockagent.game.tasks.Blank.blank;
import static blockagent.game.tasks.Blank.set;

/** {@link FakeClient} 的釣竿與浮標：拋竿、飛行與落水、咬鉤、收竿、漁獲進背包。時序的依據見 {@link FakeClient}。 */
final class FakeFishing {
	private final FakeClient c;

	/** 用釣竿的那幾下各自到伺服器的 tick。 */
	private final List<Long> rodUses = new ArrayList<>();
	/** 還在飛向玩家的漁獲各自進背包的 tick。 */
	private final List<Long> catchesInFlight = new ArrayList<>();
	private Hook hook;
	private Vec3 hookVelocity;
	/** 浮標落水的 tick；還在飛或停在地上是 -1。 */
	private long hookLanded = -1;

	FakeFishing(FakeClient c) {
		this.c = c;
	}

	/** 浮標現在在哪一格；沒有浮標回 null。 */
	public BlockPos bobber() {
		return hook == null ? null : hook.blockPosition();
	}

	/** 伺服器這一 tick 的釣魚：浮標先動，再處理到達的那幾下，最後把飛到的漁獲放進背包。 */
	void tick() {
		if (hook != null && rodPutAway()) {
			hook = null;
			c.player.fishing = null;
		}
		if (hook != null) tickHook();
		for (Long arrives : List.copyOf(rodUses)) {
			if (arrives > c.harness.tick) continue;
			rodUses.remove(arrives);
			if (hook == null) cast();
			else reel();
		}
		for (Long arrives : List.copyOf(catchesInFlight)) {
			if (arrives > c.harness.tick) continue;
			catchesInFlight.remove(arrives);
			c.receive(c.catches, 1);
		}
	}

	/**
	 * 主手與副手都沒拿釣竿：伺服器的浮標每 tick 先問這個，成立就把自己移除(javap 26.3 {@code FishingHook.tick} → {@code shouldStopFishing})，
	 * 客戶端跟著清掉 {@code Player.fishing}。原版同時看玩家能不能互動與距離超過 32 格，這裡沒有做。
	 */
	private boolean rodPutAway() {
		return !c.player.getMainHandItem().is(Items.FISHING_ROD) && !c.player.getOffhandItem().is(Items.FISHING_ROD);
	}

	/** 伺服器把浮標移除，客戶端跟著清掉 {@code Player.fishing}(見 {@link FakeClient#removeBobber})。 */
	void removeHook() {
		hook = null;
		c.player.fishing = null;
	}

	void cast() {
		double yaw = Math.toRadians(c.player.getYRot()), pitch = Math.toRadians(c.player.getXRot());
		Vec3 heading = new Vec3(-Math.sin(yaw), Math.clamp(-Math.tan(pitch), -5, 5), Math.cos(yaw));
		hook = blank(Hook.class);
		c.entities.number(hook);
		hookVelocity = heading.scale(0.6 / heading.length() + 0.5);
		hookLanded = -1;
		moveHook(new Vec3(c.player.getX() - Math.sin(yaw) * 0.3, c.player.getEyeY(), c.player.getZ() + Math.cos(yaw) * 0.3));
		c.player.fishing = hook;
	}

	void reel() {
		if (hook.bitten && c.catchLandsAt != null) c.entities.dropAt(new ItemStack(c.catches), c.catchLandsAt);
		else if (hook.bitten) catchesInFlight.add(c.harness.tick + c.catchDelay);
		hook = null;
		c.player.fishing = null;
	}

	void tickHook() {
		if (hookLanded >= 0) {
			long cycle = (c.harness.tick - hookLanded) % (c.biteAfter + c.nibbleTicks);
			hook.bitten = c.biteAfter >= 0 && cycle >= c.biteAfter;
			return;
		}
		if (hookVelocity == null) return;
		hookVelocity = hookVelocity.add(0, -0.03, 0);
		Vec3 next = hook.position().add(hookVelocity);
		BlockState into = c.blocks.serverBlock(BlockPos.containing(next));
		if (!into.getFluidState().isEmpty()) {
			moveHook(next);
			hookLanded = c.harness.tick;
		} else if (into.isAir()) {
			moveHook(next);
			hookVelocity = hookVelocity.scale(0.92);
		} else {
			hookVelocity = null;
		}
	}

	void moveHook(Vec3 to) {
		set(Entity.class, hook, "position", to);
		set(Entity.class, hook, "blockPosition", BlockPos.containing(to));
	}

	InteractionResult useItem() {
		ItemStack held = c.inventory.getSelectedItem();
		c.sent.add("t" + c.harness.tick + " use " + blockagent.game.Inv.id(held));
		if (!held.is(Items.FISHING_ROD)) return InteractionResult.PASS;
		rodUses.add(c.harness.tick + c.serverDelay);
		return InteractionResult.SUCCESS;
	}

	/** 浮標：位置由 {@link FakeFishing#tickHook} 決定；咬鉤與否走正式程式讀的那個介面(遊戲裡由 Mixin 接到 {@code biting} 欄位)。 */
	static class Hook extends FishingHook implements FishingHookAccessor {
		boolean bitten;

		Hook() {
			super((EntityType<? extends FishingHook>) null, (Level) null);
		}

		@Override
		public boolean blockagent$isBiting() {
			return bitten;
		}
	}
}
