package blockagent.game.combat;

import blockagent.game.act.Hands;
import blockagent.core.combat.Ballistics;
import blockagent.game.Agent;
import blockagent.game.world.RuleGuard;
import blockagent.game.act.Moves;
import blockagent.game.scan.Sense;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.tags.EntityTypeTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.ShulkerBullet;
import net.minecraft.world.phys.Vec3;

/**
 * 把飛來的投射物打回去或打掉(docs/SPEC.md S9.1b)：地獄幽靈的火球、風彈(原版 redirectable_projectile)
 * 被打中會照打的人的視角飛回去，地獄幽靈被反彈的火球打中受 1000 點傷害；界伏蚌的子彈打一下就消失。
 * 烈焰使者的小火球打不回去，交給 {@link ShieldGuard}。
 */
public final class Deflect {
	/** 找可以打回去的投射物的範圍：比攻擊距離(3 格)多一倍，先轉頭對準。 */
	private static final double SCAN_RANGE = 6;
	/** 出手的距離比攻擊距離少這麼多，免得伺服器判定打不到。 */
	private static final double REACH_INSET = 0.3;

	private Deflect() {
	}

	/** 旋風人的風彈打回去傷害很小，但不打的話會被炸飛摔傷(遊戲測試：不理風彈 20 → 7 血)，所以照打。 */
	static boolean hittable(Entity e) {
		return e instanceof Projectile && e.isAlive()
			&& (e.is(EntityTypeTags.REDIRECTABLE_PROJECTILE) || e instanceof ShulkerBullet);
	}

	/**
	 * 打回去時視線該對準的點。火球照視線的方向從它自己的位置飛出去(不是從眼睛)，丟的人也在移動(地獄幽靈飄移)，
	 * 所以方向取「火球 → 火球飛到時丟的人會在的位置」，再換成從眼睛看出去的同方向的點。
	 */
	private static Vec3 returnAim(LocalPlayer p, Entity projectile, Entity owner) {
		Vec3 from = projectile.getBoundingBox().getCenter();
		Vec3 target = owner.getBoundingBox().getCenter();
		Vec3 velocity = owner.position().subtract(owner.xo, owner.yo, owner.zo);
		double[] lead = Ballistics.deflectLead(new double[] {from.x, from.y, from.z}, new double[] {target.x, target.y, target.z},
			new double[] {velocity.x, velocity.y, velocity.z});
		return p.getEyePosition().add(lead[0] - from.x, lead[1] - from.y, lead[2] - from.z);
	}

	/** 攻擊距離內有飛向自己的可打投射物就打它，回傳它的名字(給戰術紀錄)；沒有回傳 null。 */
	public static String tryHit(Hands hands, Minecraft mc) {
		LocalPlayer p = mc.player;
		if (p == null || mc.level == null || mc.gameMode == null || mc.getConnection() == null) return null;
		Agent agent = Agent.get();
		if (agent == null) return null;
		RuleGuard guard = agent.guard;
		Entity best = null;
		double bestD = Double.MAX_VALUE;
		for (Entity e : Sense.now(mc).around(SCAN_RANGE, Deflect::hittable)) {
			if (((Projectile) e).getOwner() == p) continue;
			Vec3 toMe = p.getEyePosition().subtract(e.position());
			if (!(e instanceof ShulkerBullet) && e.getDeltaMovement().dot(toMe) <= 0) continue;
			if (!p.isWithinEntityInteractionRange(e, -REACH_INSET) || !p.hasLineOfSight(e) || guard.protectedEntityOnLine(e) != null) continue;
			Entity owner = ((Projectile) e).getOwner();
			if (e.is(EntityTypeTags.REDIRECTABLE_PROJECTILE) && owner != null && owner.isAlive()
				&& (RuleGuard.isProtectedEntity(owner) || guard.protectedEntityOnLine(owner) != null)) continue;
			double d = e.distanceToSqr(p);
			if (d < bestD) {
				bestD = d;
				best = e;
			}
		}
		if (best == null) return null;
		Entity owner = ((Projectile) best).getOwner();
		boolean redirect = best.is(EntityTypeTags.REDIRECTABLE_PROJECTILE);
		if (best instanceof ShulkerBullet && p.getMainHandItem().is(ItemTags.SWORDS)
			&& RuleGuard.protectedNearTarget(p, best) != null
			&& !hands.holdWeapon(mc, stack -> stack.is(ItemTags.AXES))) return null;
		if (!guard.canAttack(best).allowed()) return null;
		// 打回去的方向是伺服器收到攻擊時玩家的視角：朝向丟的人，並先把視角送給伺服器
		Moves.lookAt(p, redirect && owner != null && owner.isAlive() ? returnAim(p, best, owner) : best.getBoundingBox().getCenter());
		if (p.isUsingItem()) ShieldGuard.lower(hands, mc);
		mc.getConnection().send(new ServerboundMovePlayerPacket.Rot(p.getYRot(), p.getXRot(), p.onGround(), p.horizontalCollision));
		mc.gameMode.attack(p, best);
		p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		return Combat.id(best);
	}
}
