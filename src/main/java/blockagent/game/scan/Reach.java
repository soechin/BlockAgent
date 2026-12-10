package blockagent.game.scan;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** 搆不搆得到、看不看得到一格方塊，以及要點它的哪一面；只讀世界，不動手。 */
public final class Reach {
	private Reach() {
	}

	public static boolean canReach(LocalPlayer p, BlockPos pos) {
		return p.isWithinBlockInteractionRange(pos, 0.0);
	}

	/**
	 * 從 {@code eye} 朝 {@code pos} 的實際外框(center + 6 方向內縮)打視線，回傳第一個真正命中該格的結果；
	 * 用於確保按鈕/拉桿/低矮作物/樹幹沒被鄰近方塊擋住視線。
	 */
	public static BlockHitResult sightLine(Level level, LocalPlayer player, Vec3 eye, BlockPos pos) {
		BlockState state = level.getBlockState(pos);
		var shape = state.getShape(level, pos);
		double minX, minY, minZ, maxX, maxY, maxZ;
		if (shape.isEmpty()) {
			minX = pos.getX();
			minY = pos.getY();
			minZ = pos.getZ();
			maxX = minX + 1.0;
			maxY = minY + 1.0;
			maxZ = minZ + 1.0;
		} else {
			var box = shape.bounds().move(pos);
			minX = box.minX;
			minY = box.minY;
			minZ = box.minZ;
			maxX = box.maxX;
			maxY = box.maxY;
			maxZ = box.maxZ;
		}
		for (double[] pt : samplePoints(minX, minY, minZ, maxX, maxY, maxZ)) {
			var hit = level.clip(new ClipContext(eye, new Vec3(pt[0], pt[1], pt[2]),
				ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
			if (hit.getType() != HitResult.Type.MISS && hit.getBlockPos().equals(pos)) return hit;
		}
		return null;
	}

	/** 依方塊實際外框產生視線採樣點(中心點加上六方向內縮 37.5%)，讓按鈕、一層雪等薄型方塊也能命中。 */
	public static double[][] samplePoints(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
		double cx = (minX + maxX) * 0.5;
		double cy = (minY + maxY) * 0.5;
		double cz = (minZ + maxZ) * 0.5;
		double rx = (maxX - minX) * 0.375;
		double ry = (maxY - minY) * 0.375;
		double rz = (maxZ - minZ) * 0.375;
		return new double[][]{
			{cx, cy, cz},
			{cx, cy - ry, cz},
			{cx, cy + ry, cz},
			{cx, cy, cz - rz},
			{cx, cy, cz + rz},
			{cx - rx, cy, cz},
			{cx + rx, cy, cz},
		};
	}

	/** 朝向玩家的那一面。 */
	public static Direction faceToward(LocalPlayer p, BlockPos pos) {
		Vec3 d = p.getEyePosition().subtract(Vec3.atCenterOf(pos));
		return Direction.getApproximateNearest(d.x, d.y, d.z);
	}

	/**
	 * 朝向玩家、而且外面沒被擋住的那一面(例如地板只露出上面)。直接使用物品(水桶)時伺服器是照視線找落點，
	 * 對準被鄰格蓋住的側面會落到隔壁格(2026-11-22 測試：倒水倒歪一格)。沒有露出來的面就退回 faceToward。
	 */
	public static Direction exposedFaceToward(Minecraft mc, BlockPos pos) {
		Vec3 d = mc.player.getEyePosition().subtract(Vec3.atCenterOf(pos));
		Direction best = null;
		double bestDot = 0;
		for (Direction dir : Direction.values()) {
			double dot = d.x * dir.getStepX() + d.y * dir.getStepY() + d.z * dir.getStepZ();
			if (dot <= bestDot) continue;
			BlockPos n = pos.relative(dir);
			if (!mc.level.getBlockState(n).getCollisionShape(mc.level, n).isEmpty()) continue;
			best = dir;
			bestDot = dot;
		}
		return best != null ? best : faceToward(mc.player, pos);
	}

	/** 點 {@code pos} 的 {@code face} 這一面正中央的命中結果。 */
	public static BlockHitResult hit(BlockPos pos, Direction face) {
		Vec3 c = Vec3.atCenterOf(pos).add(face.getStepX() * 0.5, face.getStepY() * 0.5, face.getStepZ() * 0.5);
		return new BlockHitResult(c, face, pos, false);
	}
}
