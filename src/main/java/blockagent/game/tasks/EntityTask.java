package blockagent.game.tasks;

import blockagent.game.act.Moves;
import baritone.api.pathing.goals.GoalNear;
import blockagent.game.Agent;
import blockagent.game.Bari;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.BlockAttachedEntity;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** 先走到生物或載具旁邊，再對它按右鍵的任務(use_on_entity、mount)共用的走近與互動。 */
public abstract class EntityTask extends Task {
	private static final int REPATH_INTERVAL = 5;

	protected final Entity target;
	protected final String targetName;
	private BlockPos destination;
	private long lastPathTick = Long.MIN_VALUE / 2;

	protected EntityTask(Agent agent, String name, Entity target) {
		super(agent, name);
		this.target = target;
		this.targetName = BuiltInRegistries.ENTITY_TYPE.getKey(target.getType()).getPath() + " id=" + target.getId();
	}

	/** 目標在遊戲語言裡的名稱(給 HUD)；targetName 是給 AI 的 ID，不能換。 */
	protected String hudName() {
		return target.getName().getString();
	}

	@Override
	public boolean moves() {
		return true;
	}

	/** 走近生物只用走的：不墊方塊翻過柵欄、不挖開圍欄或牆。 */
	@Override
	public void adjustBaritone(baritone.api.Settings s) {
		s.allowPlace.value = false;
		s.allowBreak.value = false;
	}

	/** 目標還在嗎。 */
	protected boolean present(Minecraft mc) {
		return mc.level.getEntity(target.getId()) == target && target.isAlive();
	}

	/** 走近；已經碰得到就停下並回傳 true。 */
	protected boolean approach(Minecraft mc) {
		var p = mc.player;
		trackApproach(mc, target.position());
		if (canSee(p, target) && p.isWithinEntityInteractionRange(target, 0)) {
			if (destination != null) {
				Bari.stopAll();
				destination = null;
			}
			return true;
		}
		trackApproach(p.position(), target.position());
		BlockPos at = target.blockPosition();
		if (agent.tick() - lastPathTick >= REPATH_INTERVAL && !(at.equals(destination) && Bari.busy())) {
			destination = at;
			lastPathTick = agent.tick();
			path(new GoalNear(at, 1));
		}
		return false;
	}

	/**
	 * 拴繩結等 {@link BlockAttachedEntity} 位於所附方塊內，原版 {@code hasLineOfSight} 以 COLLIDER 射向中心會被該方塊擋住；
	 * 改以視線到外框表面的 OUTLINE 射線判斷，只放行未撞到其他方塊(或僅碰到目標本身所占格)的情況。
	 */
	private static boolean canSee(LocalPlayer p, Entity target) {
		if (p.hasLineOfSight(target)) return true;
		if (!(target instanceof BlockAttachedEntity attached)) return false;
		Vec3 eye = p.getEyePosition();
		Vec3 center = target.getBoundingBox().getCenter();
		Vec3 surface = target.getBoundingBox().clip(eye, center).orElse(center);
		var hit = p.level().clip(new ClipContext(eye, surface, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
		return hit.getType() == HitResult.Type.MISS || hit.getBlockPos().equals(attached.getPos());
	}

	/** 看著目標按右鍵(規矩由 MultiPlayerGameModeMixin.interact 檢查)。 */
	protected InteractionResult interact(Minecraft mc) {
		var p = mc.player;
		Moves.lookAt(p, target.getBoundingBox().getCenter());
		InteractionResult r = mc.gameMode.interact(p, target, new EntityHitResult(target, target.getBoundingBox().getCenter()), InteractionHand.MAIN_HAND);
		if (r.consumesAction()) p.swing(InteractionHand.MAIN_HAND, net.minecraft.world.item.component.SwingAnimation.DEFAULT, true);
		return r;
	}

	@Override
	protected void onStop(Minecraft mc) {
		if (destination != null) Bari.stopAll();
		destination = null;
	}

	@Override
	protected void onResume(Minecraft mc) {
		destination = null;
	}
}
