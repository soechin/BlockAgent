package blockagent.game.combat;

import blockagent.game.Agent;
import blockagent.game.Inv;
import blockagent.game.world.RuleGuard;
import blockagent.game.tasks.Moves;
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
	private Deflect() {
	}

	/** 旋風人的風彈打回去傷害很小，但不打的話會被炸飛摔傷(遊戲測試：不理風彈 20 → 7 血)，所以照打。 */
	static boolean hittable(Entity e) {
		return e instanceof Projectile && e.isAlive()
			&& (e.is(EntityTypeTags.REDIRECTABLE_PROJECTILE) || e instanceof ShulkerBullet);
	}

	/** 攻擊距離內有飛向自己的可打投射物就打它，回傳它的名字(給戰術紀錄)；沒有回傳 null。 */
	public static String tryHit(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (p == null || mc.level == null || mc.gameMode == null || mc.getConnection() == null) return null;
		Agent agent = Agent.get();
		if (agent == null) return null;
		RuleGuard guard = agent.guard;
		Entity best = null;
		double bestD = Double.MAX_VALUE;
		for (Entity e : Sense.now(mc).around(6, Deflect::hittable)) {
			if (((Projectile) e).getOwner() == p) continue;
			Vec3 toMe = p.getEyePosition().subtract(e.position());
			if (!(e instanceof ShulkerBullet) && e.getDeltaMovement().dot(toMe) <= 0) continue;
			// 比攻擊距離少一點，免得伺服器判定打不到
			if (!p.isWithinEntityInteractionRange(e, -0.3) || !p.hasLineOfSight(e) || guard.protectedEntityOnLine(e) != null) continue;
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
			&& !Inv.selectBestWeapon(mc, stack -> stack.is(ItemTags.AXES))) return null;
		if (!guard.canAttack(best).allowed()) return null;
		// 打回去的方向是伺服器收到攻擊時玩家的視角：朝向丟的人，並先把視角送給伺服器
		Vec3 aim = redirect && owner != null && owner.isAlive() ? owner.getBoundingBox().getCenter() : best.getBoundingBox().getCenter();
		Moves.lookAt(p, aim);
		if (p.isUsingItem()) ShieldGuard.lower(mc);
		mc.getConnection().send(new ServerboundMovePlayerPacket.Rot(p.getYRot(), p.getXRot(), p.onGround(), p.horizontalCollision));
		mc.gameMode.attack(p, best);
		p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		return Combat.id(best);
	}
}
