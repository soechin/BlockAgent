package blockagent.game.act;

import blockagent.game.scan.Reach;
import java.util.ArrayList;
import blockagent.game.scan.HazardScan;
import blockagent.game.Bari;
import blockagent.mixin.ToggleKeyMappingInvoker;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.ToggleKeyMapping;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.function.Predicate;

/** 任務共用的小動作：轉頭、放開移動鍵、對方塊按右鍵、打滅腳邊的火。 */
public final class Moves {
	private Moves() {
	}

	/**
	 * 對準動作的唯一視角設定入口(docs/ARCHITECTURE.md §5)：先停下 Baritone 走路再轉頭，
	 * 避免尋路把視角拉回移動方向。
	 */
	public static void lookAngles(LocalPlayer p, float yaw, float pitch) {
		if (Bari.busy()) Bari.stopAll();
		float clamped = Mth.clamp(pitch, -90f, 90f);
		p.setYRot(yaw);
		p.setXRot(clamped);
		p.yRotO = yaw;
		p.xRotO = clamped;
	}

	/** 先停下 Baritone 走路再對準目標點。 */
	public static void lookAt(LocalPlayer p, Vec3 target) {
		Vec3 eye = p.getEyePosition();
		double dx = target.x - eye.x, dy = target.y - eye.y, dz = target.z - eye.z;
		double h = Math.sqrt(dx * dx + dz * dz);
		float yaw = (float) (Mth.atan2(dz, dx) * (180 / Math.PI)) - 90f;
		float pitch = (float) -(Mth.atan2(dy, h) * (180 / Math.PI));
		lookAngles(p, yaw, pitch);
	}

	/** 先停下 Baritone 走路，水平面向目標並套用指定俯仰角。 */
	public static void lookAtWithPitch(LocalPlayer p, Vec3 target, float pitch) {
		Vec3 eye = p.getEyePosition();
		float yaw = (float) (Mth.atan2(target.z - eye.z, target.x - eye.x) * (180 / Math.PI)) - 90f;
		lookAngles(p, yaw, pitch);
	}

	/** 在任務或反射交接時釋放原版移動鍵；動作鍵由目前的工具或反射收尾。 */
	public static void releaseMovement(Minecraft mc) {
		if (mc.options == null) return;
		var keys = mc.options;
		for (KeyMapping key : List.of(keys.keyUp, keys.keyDown, keys.keyLeft, keys.keyRight, keys.keyJump, keys.keySprint, keys.keyShift)) {
			if (key instanceof ToggleKeyMapping toggle) ((ToggleKeyMappingInvoker) toggle).blockagent$reset();
			else key.setDown(false);
		}
	}


	/** 對方塊按右鍵(使用方塊或放置手上的方塊)。 */
	public static InteractionResult useOn(Minecraft mc, BlockPos pos, Direction face) {
		LocalPlayer p = mc.player;
		BlockHitResult hr = Reach.hit(pos, face);
		lookAt(p, hr.getLocation());
		InteractionResult r = mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND, hr);
		if (r.consumesAction()) p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		return r;
	}

	/**
	 * MC 26.3 的 BlockTransformer(斧/鏟/鋤)在副手拿盾牌且沒蹲下時會回 PASS 讓位給舉盾，鋤地、削皮、鏟草徑都沒反應(R11)。
	 * 同一 tick 先用正常的容器 SWAP 暫時換走副手盾牌，useOn 完 finally 立刻換回；封包照順序送，伺服器看得到同樣的順序。
	 */
	public static InteractionResult useOnWithShieldBypass(Minecraft mc, BlockPos pos, Direction face) {
		LocalPlayer p = mc.player;
		boolean needsBypass = p.getMainHandItem().has(net.minecraft.core.component.DataComponents.BLOCK_TRANSFORMER)
			&& p.getOffhandItem().has(net.minecraft.core.component.DataComponents.BLOCKS_ATTACKS)
			&& !p.isSecondaryUseActive()
			&& p.containerMenu == p.inventoryMenu;
		if (!needsBypass) return useOn(mc, pos, face);
		int swapIdx = blockagent.game.Inv.findOffhandShieldSwapSlot(p);
		if (swapIdx < 0) return useOn(mc, pos, face);
		blockagent.game.Inv.swapToOffhand(mc, swapIdx);
		try {
			return useOn(mc, pos, face);
		} finally {
			blockagent.game.Inv.swapToOffhand(mc, swapIdx);
		}
	}


	/**
	 * 左鍵打滅清單裡第一格打得掉的火(26.3 javap {@code BaseFireBlock} 硬度 0，{@code startDestroyBlock} 1 tick 瞬滅且不耗工具耐久)。
	 * 清單要先用 {@code HazardScan.canExtinguish} 篩過(搆得到、沒被擋、規矩與任務都准)。
	 * {@code aim=true} 時先轉頭對準(僅在未由 Baritone 走路時使用，避免 {@link #lookAt} 停掉路徑)。
	 */
	public static BlockPos extinguishOne(Minecraft mc, List<BlockPos> extinguishable, boolean aim) {
		if (mc.player == null || mc.gameMode == null) return null;
		for (BlockPos pos : extinguishable) {
			if (aim) lookAt(mc.player, Vec3.atCenterOf(pos));
			if (mc.gameMode.startDestroyBlock(pos, Reach.faceToward(mc.player, pos))) {
				mc.player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
				return pos;
			}
		}
		return null;
	}

	/**
	 * 撿掉落物的尋路目標：附近站得住、站在格內任何位置都撿得到它的任一格({@link blockagent.core.items.PickupReach})，
	 * 讓 Baritone 挑走得到又最近的那格；一格都沒有才站上掉落物那一格。
	 */
	public static baritone.api.pathing.goals.Goal pickupGoal(net.minecraft.world.level.Level level, net.minecraft.world.entity.item.ItemEntity item) {
		return pickupGoal(level, item, _ -> true);
	}

	/** 同上，只站 {@code allowed} 的格子(例如只在圍欄裡)；一格都沒有、掉落物那格也不准站時回 null。 */
	public static baritone.api.pathing.goals.Goal pickupGoal(net.minecraft.world.level.Level level, net.minecraft.world.entity.item.ItemEntity item,
															 Predicate<BlockPos> allowed) {
		BlockPos at = item.blockPosition();
		List<baritone.api.pathing.goals.Goal> goals = new ArrayList<>();
		// 水平只有相鄰格撿得到(見 PickupReach)；上下：身高 1.8 加放大 0.5，腳最多比掉落物那格低 2 格、高 1 格
		for (BlockPos q : BlockPos.betweenClosed(at.offset(-1, -2, -1), at.offset(1, 1, 1))) {
			var cell = new blockagent.core.items.PickupReach.Cell(q.getX(), q.getY(), q.getZ());
			if (allowed.test(q) && blockagent.core.items.PickupReach.reaches(cell, item.getX(), item.getY(), item.getZ())
				&& HazardScan.standable(level, q)) {
				goals.add(new baritone.api.pathing.goals.GoalBlock(q.immutable()));
			}
		}
		if (goals.isEmpty()) return allowed.test(at) ? new baritone.api.pathing.goals.GoalNear(at, 0) : null;
		return new baritone.api.pathing.goals.GoalComposite(goals.toArray(baritone.api.pathing.goals.Goal[]::new));
	}
}
