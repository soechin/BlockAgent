package blockagent.game.reflex;

import net.minecraft.world.item.ItemStack;
import java.util.function.Predicate;
import blockagent.game.world.RuleGuard;
import blockagent.game.world.OwnershipTracker;
import blockagent.game.act.UseItemAt;
import blockagent.game.act.Hands;
import blockagent.game.Inv;
import blockagent.game.act.Moves;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;

/** 防摔：可以放水的地方快速下墜超過 4 格、身上有水桶，就在落地前往腳下倒水，落地後把水舀回來。 */
final class FallReflex implements Reflex {
	private static final Predicate<ItemStack> WATER_BUCKET = Inv.only(Items.WATER_BUCKET);
	private static final Predicate<ItemStack> EMPTY_BUCKET = Inv.only(Items.BUCKET);

	private final Hands hands;
	private final RuleGuard guard;
	private final OwnershipTracker tracker;
	/** 放水前身上的水桶數；落地的 tick(還沒落地是 -1)。 */
	private boolean bucketPlaced;
	private int bucketsBefore;
	private int landedAt;
	/** 倒下去的水在哪一格；倒水與舀回各是一個動作。 */
	private BlockPos water;
	private UseItemAt pour;
	private UseItemAt scoop;

	FallReflex(Hands hands, RuleGuard guard, OwnershipTracker tracker) {
		this.hands = hands;
		this.guard = guard;
		this.tracker = tracker;
	}

	@Override
	public String trigger(Minecraft mc, Reflexes.Kind active) {
		LocalPlayer p = mc.player;
		return Reflexes.waterWorks(mc) && !p.onGround() && p.fallDistance > 4 && p.getDeltaMovement().y < -0.5
			&& Inv.count(p, Items.WATER_BUCKET) > 0 ? "falling=" + Math.round(p.fallDistance) : null;
	}

	@Override
	public void begin(Minecraft mc, long taskId) {
		bucketPlaced = false;
		landedAt = -1;
		water = null;
		pour = null;
		scoop = null;
		bucketsBefore = Inv.count(mc.player, Items.WATER_BUCKET);
	}

	/** 放了水就要舀回來(身上本來有幾桶水就回到幾桶)；落地 2 秒還舀不回來就算了。 */
	@Override
	public String finished(Minecraft mc, int activeTicks) {
		LocalPlayer p = mc.player;
		boolean done = p.onGround() && (!bucketPlaced || Inv.count(p, Items.WATER_BUCKET) >= bucketsBefore
			|| (landedAt >= 0 && activeTicks - landedAt > 40));
		return done ? "done" : null;
	}

	@Override
	public String act(Minecraft mc, int activeTicks) {
		LocalPlayer p = mc.player;
		if (p.onGround() && landedAt < 0) landedAt = activeTicks;
		if (!bucketPlaced) {
			if (p.onGround() || !Reflexes.waterWorks(mc)) return null;
			BlockPos ground = groundBelow(mc);
			// 看得到地面就先拿好水桶、朝下看；離地 3 格內才倒
			if (ground == null || !hands.hold(mc, WATER_BUCKET)) return null;
			Vec3 top = Vec3.atCenterOf(ground).add(0, 0.5, 0);
			Moves.lookAtWithPitch(p, top, 90f);
			if (p.blockPosition().getY() - ground.getY() > 3) return null;
			if (pour == null) {
				water = ground.above();
				pour = new UseItemAt(guard, tracker, hands, WATER_BUCKET, water, st -> !st.getFluidState().isEmpty())
					.aiming(m -> {
						Moves.lookAtWithPitch(m.player, top, 90f);
						return true;
					});
			}
			// 送出去就算倒了；這一下沒被接受就下一個 tick 再試
			if (pour.tick(mc).pending()) bucketPlaced = true;
			else pour = null;
		} else if (p.onGround()) {
			if (scoop == null) {
				scoop = new UseItemAt(guard, tracker, hands, EMPTY_BUCKET, water, st -> st.getFluidState().isEmpty())
					.aiming(m -> {
						Moves.lookAngles(m.player, m.player.getYRot(), 90f);
						return true;
					});
			}
			// 沒舀到就再舀；舀回來了沒由水桶數判斷(finished)
			if (!scoop.tick(mc).pending()) scoop = null;
		}
		return null;
	}

	/** 腳下 4 格內第一個不是空氣的方塊。 */
	private static BlockPos groundBelow(Minecraft mc) {
		for (int i = 1; i <= 4; i++) {
			BlockPos b = mc.player.blockPosition().below(i);
			if (!mc.level.getBlockState(b).isAir()) return b;
		}
		return null;
	}

	@Override
	public Ending end(Minecraft mc, String how) {
		Ending ending = Ending.resume("water_bucket_landing");
		return how.startsWith("gave_up") ? ending.cancel("fall (could not confirm a safe landing)") : ending;
	}
}
