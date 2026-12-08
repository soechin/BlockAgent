package blockagent.core.combat;

import java.util.List;

/**
 * 不跟終界使者對上眼：算視線會不會被原版當成「盯著看」，會的話找一個最接近的俯仰角避開。
 * 原版判斷(javap 26.3 {@code Enderman.isBeingStaredBy} → {@code LivingEntity.isLookingAtMe(player, 0.025, true, false, eyeY)})：
 * 玩家視線單位向量與「玩家眼睛 → 終界使者(x, 眼睛高度, z)」單位向量的內積 &gt; 1 − 0.025 / 距離，而且看得到。
 * 這裡不算擋不擋得到(保守地當作看得到)，只看角度。
 */
public final class Gaze {
	/** 原版 {@code isBeingStaredBy} 傳給 {@code isLookingAtMe} 的容許值。 */
	public static final double VANILLA_TOLERANCE = 0.025;
	/**
	 * 判斷時把容許值放大一倍(錐角約放寬 1.4 倍)：伺服器上的位置和客戶端看到的差一兩 tick，
	 * 終界使者走路每 tick 約 0.3 格；放寬後 2 格外的錐角從約 9° 變約 13°，64 格處從約 1.6° 變約 2.3°。
	 */
	static final double TOLERANCE = VANILLA_TOLERANCE * 2;
	/** 俯仰角每次多偏 1°，找到第一個避得開的角度就停。 */
	static final float STEP_DEG = 1f;
	/** 最多偏 30°：2 格內貼臉時錐角約 13°，加上旁邊其他終界使者也夠用；再偏下去寧可不改。 */
	static final float MAX_OFFSET_DEG = 30f;

	private Gaze() {}

	/** 從玩家眼睛指向終界使者眼睛高度的位移(終界使者座標減玩家眼睛座標)。 */
	public record Eye(double dx, double dy, double dz) {}

	/** 這個視角(度，原版座標系)會不會被當成盯著這隻終界使者。 */
	public static boolean stares(float yawDeg, float pitchDeg, Eye eye) {
		double len = Math.sqrt(eye.dx * eye.dx + eye.dy * eye.dy + eye.dz * eye.dz);
		if (len < 1e-6) return true;
		double[] v = view(yawDeg, pitchDeg);
		double dot = (v[0] * eye.dx + v[1] * eye.dy + v[2] * eye.dz) / len;
		return dot > 1 - TOLERANCE / len;
	}

	/** 照原版 {@code Entity.calculateViewVector}：yaw 0 朝 +z、pitch 正值朝下。 */
	static double[] view(float yawDeg, float pitchDeg) {
		double pitch = Math.toRadians(pitchDeg);
		double yaw = Math.toRadians(-yawDeg);
		double cosP = Math.cos(pitch);
		return new double[]{Math.sin(yaw) * cosP, -Math.sin(pitch), Math.cos(yaw) * cosP};
	}

	/**
	 * 要送給伺服器的俯仰角：沒有盯著任何一隻就原樣回傳；有的話依序試往下 1°、往上 1°、往下 2°…，
	 * 回傳第一個不盯著任何一隻的角度(限制在 ±90°)；偏到 {@link #MAX_OFFSET_DEG} 都避不開就原樣回傳。
	 */
	public static float safePitch(float yawDeg, float pitchDeg, List<Eye> eyes) {
		if (clear(yawDeg, pitchDeg, eyes)) return pitchDeg;
		for (float off = STEP_DEG; off <= MAX_OFFSET_DEG; off += STEP_DEG) {
			float down = Math.min(90f, pitchDeg + off);
			if (clear(yawDeg, down, eyes)) return down;
			float up = Math.max(-90f, pitchDeg - off);
			if (clear(yawDeg, up, eyes)) return up;
		}
		return pitchDeg;
	}

	private static boolean clear(float yawDeg, float pitchDeg, List<Eye> eyes) {
		for (Eye e : eyes) {
			if (stares(yawDeg, pitchDeg, e)) return false;
		}
		return true;
	}
}
