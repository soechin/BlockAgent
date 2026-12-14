package blockagent.game.act;

import blockagent.game.scan.Reach;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.function.Supplier;

/** 任務共用的小動作：轉頭、對方塊按右鍵、打滅腳邊的火。 */
public final class Moves {
	/** 驗證導航執行器是否仍持有目前目標與版本，以及視角通道是否可用。 */
	@FunctionalInterface
	public interface NavAimValidator {
		boolean allows(Object holder, long goalVersion);
	}

	private record NavAimScope(Object holder, long goalVersion) {
	}

	private static Runnable beforeAim = () -> {};
	private static NavAimValidator navAimValidator = (_, _) -> false;
	private static NavAimScope activeNavAim;

	private Moves() {
	}

	/** 轉頭對準之前要先做的事(停下導航，免得它把視角拉回移動方向)；由 {@code Agent} 接上。 */
	public static void beforeAim(Runnable stopWalking) {
		beforeAim = stopWalking;
	}

	/** 導航自己瞄準時的驗證器(檢查視角通道與持有者/目標版本仍有效，保留導航路線)；由 {@code Agent} 接上。 */
	public static void navAimValidator(NavAimValidator validator) {
		navAimValidator = validator == null ? (_, _) -> false : validator;
	}

	/**
	 * 在導航自己瞄準的範圍內執行動作(例如 {@code UseBlock}/{@code BreakBlock}/{@code PlaceBlock})：
	 * 範圍內呼叫 {@link #lookAngles} 會驗證持有者與目標版本並保留導航路徑；若版本已過期則直接略過不出手。
	 */
	public static <T> T asNavAim(Object holder, long goalVersion, Supplier<T> action, T fallback) {
		if (!navAimValidator.allows(holder, goalVersion)) return fallback;
		NavAimScope prev = activeNavAim;
		activeNavAim = new NavAimScope(holder, goalVersion);
		try {
			return action.get();
		} finally {
			activeNavAim = prev;
		}
	}

	/**
	 * 導航執行器專用轉頭入口：帶著仍有效的持有者與目標版本才轉頭並保留路徑；換人或取消後舊版本不得再轉頭。
	 */
	public static boolean navLookAngles(LocalPlayer p, float yaw, float pitch, Object holder, long goalVersion) {
		if (!navAimValidator.allows(holder, goalVersion)) return false;
		applyAngles(p, yaw, pitch);
		return true;
	}

	/** 導航執行器專用對準目標點；舊版本或失去視角時回傳 false。 */
	public static boolean navLookAt(LocalPlayer p, Vec3 target, Object holder, long goalVersion) {
		if (!navAimValidator.allows(holder, goalVersion)) return false;
		Vec3 eye = p.getEyePosition();
		double dx = target.x - eye.x, dy = target.y - eye.y, dz = target.z - eye.z;
		double h = Math.sqrt(dx * dx + dz * dz);
		float yaw = (float) (Mth.atan2(dz, dx) * (180 / Math.PI)) - 90f;
		float pitch = (float) -(Mth.atan2(dy, h) * (180 / Math.PI));
		applyAngles(p, yaw, pitch);
		return true;
	}

	/** 立刻把目前玩家視角送給伺服器(同 {@code Attack.strikeFacing}，確保同 tick 後續動作讀到剛轉好的視角)。 */
	public static void syncFacing(LocalPlayer p) {
		if (p != null && p.connection != null) {
			p.connection.send(new ServerboundMovePlayerPacket.Rot(p.getYRot(), p.getXRot(), p.onGround(), p.horizontalCollision));
		}
	}

	/**
	 * 對準動作的唯一視角設定入口(docs/ARCHITECTURE.md §4.4)：外部呼叫先停下導航再轉頭，
	 * 避免尋路把視角拉回移動方向；導航自己在 {@link #asNavAim} 範圍內瞄準則驗證版本並保留路徑。
	 */
	public static void lookAngles(LocalPlayer p, float yaw, float pitch) {
		NavAimScope scope = activeNavAim;
		if (scope != null) {
			if (!navAimValidator.allows(scope.holder, scope.goalVersion)) return;
			applyAngles(p, yaw, pitch);
			return;
		}
		beforeAim.run();
		applyAngles(p, yaw, pitch);
	}

	private static void applyAngles(LocalPlayer p, float yaw, float pitch) {
		float clamped = Mth.clamp(pitch, -90f, 90f);
		p.setYRot(yaw);
		p.setXRot(clamped);
		p.yRotO = yaw;
		p.xRotO = clamped;
	}

	/** 先停下導航再對準目標點。 */
	public static void lookAt(LocalPlayer p, Vec3 target) {
		Vec3 eye = p.getEyePosition();
		double dx = target.x - eye.x, dy = target.y - eye.y, dz = target.z - eye.z;
		double h = Math.sqrt(dx * dx + dz * dz);
		float yaw = (float) (Mth.atan2(dz, dx) * (180 / Math.PI)) - 90f;
		float pitch = (float) -(Mth.atan2(dy, h) * (180 / Math.PI));
		lookAngles(p, yaw, pitch);
	}

	/** 先停下導航，水平面向目標並套用指定俯仰角。 */
	public static void lookAtWithPitch(LocalPlayer p, Vec3 target, float pitch) {
		Vec3 eye = p.getEyePosition();
		float yaw = (float) (Mth.atan2(target.z - eye.z, target.x - eye.x) * (180 / Math.PI)) - 90f;
		lookAngles(p, yaw, pitch);
	}

	/** 對方塊按右鍵(使用方塊或放置手上的方塊)；同 tick 先同步視角再明確傳 {@link BlockHitResult}。 */
	public static InteractionResult useOn(Minecraft mc, BlockPos pos, Direction face) {
		LocalPlayer p = mc.player;
		BlockHitResult hr = Reach.hit(pos, face);
		lookAt(p, hr.getLocation());
		if (activeNavAim != null) syncFacing(p);
		InteractionResult r = mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND, hr);
		if (r.consumesAction()) p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		return r;
	}

	/**
	 * 左鍵打滅清單裡第一格打得掉的火(26.3 javap {@code BaseFireBlock} 硬度 0，{@code startDestroyBlock} 1 tick 瞬滅且不耗工具耐久)。
	 * 清單要先用 {@code HazardScan.canExtinguish} 篩過(搆得到、沒被擋、規矩與任務都准)。
	 * {@code aim=true} 時先轉頭對準(僅在導航沒在走時使用，避免 {@link #lookAt} 停掉路徑)。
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
}
