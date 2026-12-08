package blockagent.core.portal;


import blockagent.core.Plan;
import blockagent.core.combat.Ballistics;
/**
 * 丟終界珍珠穿進終界折躍門(docs/SPEC.md §4)的純邏輯：門的形狀、珍珠會不會穿進門格、出手的隨機偏差，以及挑出手的仰角。
 * 不依賴 Minecraft；方塊碰撞由遊戲那一層照 {@link World} 回答。
 * <p>
 * 原版 26.3(已用 javap 確認)：
 * <ul>
 *   <li>{@code EndGatewayFeature.place}：門格上下 1 格是十字形基岩(含正中)，上下 2 格只有正中一塊基岩，其他是空氣。
 *   人的頭會撞到上方的基岩，走不進門格，只能丟東西穿進去。</li>
 *   <li>{@code ThrowableProjectile.tick}：先扣重力、乘阻力，再用珍珠位置的射線找這一步撞到的方塊，移到撞點(沒撞到就移完)，
 *   接著 {@code applyEffectsFromBlocks} 把碰撞箱(0.25×0.25，位置在底部中心)沿這一步掃過的方塊都算進去，
 *   碰到門格就由 {@code EndGatewayBlock.entityInside} 送走，之後才處理撞到的方塊。所以同一步先碰到門格再撞牆也算進門。</li>
 *   <li>{@code EnderpearlItem.use}：初速 1.5、偏差係數 1.0，{@code Projectile.getMovementToShoot} 在正規化的方向上每軸加
 *   {@code triangle(0, 0.0172275)} 再乘初速。</li>
 *   <li>{@code TheEndGatewayBlockEntity}：送走一個實體後冷卻 40 tick；門的年齡每滿 2400 tick 也冷卻一次；冷卻中穿過去不會被送走。</li>
 * </ul>
 */
public final class GatewayShot {
	/** 珍珠出手每軸的最大偏差(正規化方向上)。 */
	public static final double SPREAD = 0.0172275;
	/** 珍珠碰撞箱半寬與高度。 */
	static final double HALF = 0.125, HEIGHT = 0.25;
	/** 冷卻 tick、門的年齡每幾 tick 冷卻一次。 */
	public static final int COOLDOWN = 40, ATTENTION = 2400;
	/** 打到門的基岩或落點不安全的機率上限：超過就不丟。 */
	public static final double MAX_DANGER = 0.001;
	/** 每軸偏差切幾段估機率。 */
	private static final int CELLS = 10;
	/** 仰角掃描範圍與步距(度，往上為正)。 */
	private static final double LOW = -40, HIGH = 80, STEP = 0.5;
	private static final int MAX_TICKS = 200;
	/** 每段偏差的中心與機率(三角分布)。 */
	private static final double[][] NODES = nodes();

	private GatewayShot() {
	}

	/** 門格上下的基岩(dx, dy, dz 相對門格)。 */
	public static boolean bedrock(int dx, int dy, int dz) {
		if (Math.abs(dx) > 1 || Math.abs(dz) > 1) return false;
		int ay = Math.abs(dy);
		if (ay == 2) return dx == 0 && dz == 0;
		return ay == 1 && (dx == 0 || dz == 0);
	}

	/** 方塊碰撞(遊戲那一層看實際的世界)。 */
	public interface World {
		/** 從 a 到 b 第一個撞到的方塊；沒撞到回 null。 */
		Hit clip(double ax, double ay, double az, double bx, double by, double bz);

		/** 珍珠撞到這格(不是門的基岩)，玩家被拉過去站得穩、不會掉進虛空或岩漿嗎。 */
		boolean safeLanding(Hit hit);

		/** 珍珠掉到這個高度以下就當成掉進虛空(沒有傳送)。 */
		double floor();
	}

	/** 撞到的方塊和撞點；face 是撞到的那一面(0–5，照遊戲那一層的定義)。 */
	public record Hit(int x, int y, int z, int face, double hx, double hy, double hz) {
	}

	/** 一發的結果：進門、掉進虛空(只損失珍珠)、落在安全的地方、危險(打到門的基岩或落點不安全)。 */
	public enum Outcome {ENTER, LOST, LAND, DANGER}

	/** 照這個初速從 (fx,fy,fz) 丟出去的結果。 */
	public static Outcome fly(double fx, double fy, double fz, double[] v, int gx, int gy, int gz, World w, Ballistics.Water water) {
		var f = new Ballistics.Flight(Ballistics.THROWN, fx, fy, fz, v, water);
		double floor = w.floor();
		for (int t = 0; t < MAX_TICKS; t++) {
			f.step();
			Hit hit = w.clip(f.px, f.py, f.pz, f.x, f.y, f.z);
			double ex = hit == null ? f.x : hit.hx(), ey = hit == null ? f.y : hit.hy(), ez = hit == null ? f.z : hit.hz();
			if (sweeps(f.px, f.py, f.pz, ex, ey, ez, gx, gy, gz)) return Outcome.ENTER;
			if (hit != null) {
				if (bedrock(hit.x() - gx, hit.y() - gy, hit.z() - gz)) return Outcome.DANGER;
				return w.safeLanding(hit) ? Outcome.LAND : Outcome.DANGER;
			}
			if (f.y < floor) return Outcome.LOST;
		}
		return Outcome.LOST;
	}

	/** 珍珠的碰撞箱從 a 掃到 b 時有沒有碰到門格(碰撞箱底部中心在射線上)。 */
	public static boolean sweeps(double ax, double ay, double az, double bx, double by, double bz, int gx, int gy, int gz) {
		double[] lo = {gx - HALF, gy - HEIGHT, gz - HALF}, hi = {gx + 1 + HALF, gy + 1, gz + 1 + HALF};
		double[] a = {ax, ay, az}, d = {bx - ax, by - ay, bz - az};
		double t0 = 0, t1 = 1;
		for (int i = 0; i < 3; i++) {
			if (Math.abs(d[i]) < 1e-12) {
				if (a[i] <= lo[i] || a[i] >= hi[i]) return false;
				continue;
			}
			double ta = (lo[i] - a[i]) / d[i], tb = (hi[i] - a[i]) / d[i];
			if (ta > tb) {
				double s = ta;
				ta = tb;
				tb = s;
			}
			t0 = Math.max(t0, ta);
			t1 = Math.min(t1, tb);
			if (t0 >= t1) return false;
		}
		return true;
	}

	/**
	 * 挑出的視角：chance 是進門的機率，danger 是打到基岩或落點不安全的機率(都已把出手偏差算進去)。
	 */
	public record Plan(float yRot, float xRot, int ticks, double chance, double danger) {
	}

	/**
	 * 從 (fx,fy,fz)(珍珠出手的位置)朝門格 (gx,gy,gz) 正面丟，掃仰角找沒有偏差時會進門的區段，
	 * 每段取中間和四分之一處算上偏差：危險機率 ≤ {@link #MAX_DANGER} 的裡面挑進門機率最高的。都不行回 null。
	 */
	public static Plan plan(double fx, double fy, double fz, int gx, int gy, int gz, World w, Ballistics.Water water) {
		double dx = gx + 0.5 - fx, dz = gz + 0.5 - fz;
		if (Math.hypot(dx, dz) < 1) return null;
		float yRot = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90);
		Plan best = null;
		int runStart = -1;
		int steps = (int) Math.round((HIGH - LOW) / STEP);
		for (int i = 0; i <= steps + 1; i++) {
			boolean enters = i <= steps && fly(fx, fy, fz, launch(yRot, LOW + i * STEP, 0, 0, 0), gx, gy, gz, w, water) == Outcome.ENTER;
			if (enters && runStart < 0) runStart = i;
			if (enters || runStart < 0) continue;
			int last = i - 1, len = last - runStart + 1;
			for (int k : new int[]{runStart + len / 2, runStart + len / 4, runStart + 3 * len / 4}) {
				Plan p = evaluate(fx, fy, fz, yRot, LOW + k * STEP, gx, gy, gz, w, water);
				if (p != null && p.danger() <= MAX_DANGER && (best == null || p.chance() > best.chance())) best = p;
			}
			runStart = -1;
		}
		return best;
	}

	/** 這個視角把出手偏差算進去的進門機率和危險機率。 */
	static Plan evaluate(double fx, double fy, double fz, float yRot, double elev, int gx, int gy, int gz, World w, Ballistics.Water water) {
		double enter = 0, danger = 0;
		for (double[] x : NODES) {
			for (double[] y : NODES) {
				for (double[] z : NODES) {
					double mass = x[1] * y[1] * z[1];
					Outcome o = fly(fx, fy, fz, launch(yRot, elev, x[0], y[0], z[0]), gx, gy, gz, w, water);
					if (o == Outcome.ENTER) enter += mass;
					else if (o == Outcome.DANGER) danger += mass;
				}
			}
		}
		var nominal = new Ballistics.Flight(Ballistics.THROWN, fx, fy, fz, launch(yRot, elev, 0, 0, 0), water);
		do {
			nominal.step();
		} while (nominal.ticks < MAX_TICKS && !sweeps(nominal.px, nominal.py, nominal.pz, nominal.x, nominal.y, nominal.z, gx, gy, gz));
		return new Plan(yRot, (float) -elev, nominal.ticks, enter, danger);
	}

	/** 照原版：視角算出的方向(已正規化)每軸加上偏差，再乘初速 1.5(站著丟，不加自己的速度)。 */
	static double[] launch(float yRot, double elev, double ex, double ey, double ez) {
		double[] dir = Ballistics.launch(Ballistics.THROWN.withSpeed(1), yRot, -elev, Ballistics.Vel.ZERO);
		double s = Ballistics.THROWN.speed();
		return new double[]{(dir[0] + ex) * s, (dir[1] + ey) * s, (dir[2] + ez) * s};
	}

	/** 三角分布 [-SPREAD, SPREAD] 切成 {@link #CELLS} 段：每段的中心與機率。 */
	private static double[][] nodes() {
		double[][] out = new double[CELLS][2];
		for (int i = 0; i < CELLS; i++) {
			double lo = -SPREAD + 2 * SPREAD * i / CELLS, hi = lo + 2 * SPREAD / CELLS;
			out[i][0] = (lo + hi) / 2;
			out[i][1] = cdf(hi) - cdf(lo);
		}
		return out;
	}

	private static double cdf(double x) {
		double u = Math.clamp(x / SPREAD, -1, 1);
		return u < 0 ? 0.5 * (1 + u) * (1 + u) : 1 - 0.5 * (1 - u) * (1 - u);
	}

	/**
	 * 門的年齡 age、冷卻 cooldown 時，再過 ticks 才飛到：這段時間門都不在冷卻嗎(冷卻中穿過去不會被送走)。
	 * 年齡每滿 {@link #ATTENTION} 冷卻 {@link #COOLDOWN} tick；多留 margin tick 給伺服器和客戶端的時間差。
	 */
	public static boolean openFor(long age, int cooldown, int ticks, int margin) {
		if (cooldown > 0) return false;
		long untilBeam = ATTENTION - Math.floorMod(age, ATTENTION);
		return untilBeam > ticks + margin;
	}

	/** 原版 findExitPosition 找落腳方塊的範圍：門周圍 ±5 格的方形(javap：findTallestBlock 的 radius 參數 bipush 5)。 */
	public static final int EXIT_RADIUS = 5;
	/** 原版找不到方塊時站的高度：門格上 2 格再往上 1 格，也就是門頂那塊基岩上面。 */
	public static final int CAP_STAND = 3;

	/** 方塊格子：給 {@link #exitPosition} 查高度(遊戲那一層看實際的世界)。 */
	public interface Column {
		/** 這格是不是完整方塊(碰撞箱是整格)。 */
		boolean fullBlock(int x, int y, int z);

		boolean bedrock(int x, int y, int z);
	}

	/**
	 * 原版 {@code TheEndGatewayBlockEntity.findExitPosition}：玩家從另一頭穿過來時落在這座門附近哪裡。
	 * 在門周圍 {@link #EXIT_RADIUS} 格(不含門那一欄)找最高的完整方塊(不算基岩)，站在它上面；都沒有就站在門頂那塊基岩上(門格上 {@link #CAP_STAND} 格)。
	 */
	public static int[] exitPosition(int gx, int gy, int gz, int maxY, int minY, Column c) {
		int[] best = null;
		for (int dx = -EXIT_RADIUS; dx <= EXIT_RADIUS; dx++) {
			for (int dz = -EXIT_RADIUS; dz <= EXIT_RADIUS; dz++) {
				if (dx == 0 && dz == 0) continue;
				int floor = best == null ? minY : best[1];
				for (int y = maxY; y > floor; y--) {
					if (c.fullBlock(gx + dx, y, gz + dz) && !c.bedrock(gx + dx, y, gz + dz)) {
						best = new int[]{gx + dx, y, gz + dz};
						break;
					}
				}
			}
		}
		return best == null ? new int[]{gx, gy + CAP_STAND, gz} : new int[]{best[0], best[1] + 1, best[2]};
	}
}
