package blockagent.core.combat;

/**
 * 投射物的彈道(docs/SPEC.md S4.2n、S9.1b)：依每種投射物的原版參數一 tick 一 tick 模擬，並解出要用什麼視角才打得到。
 * 不依賴 Minecraft，方便單元測試；方塊和實體的碰撞由遊戲那一層照這裡的每一步檢查。
 * <p>
 * 原版 26.3(已用 javap 確認)：
 * <ul>
 *   <li>出手方向 {@code Projectile.shootFromRotation}：{@code (-sin(yRot)cos(xRot), -sin(xRot + 偏移), cos(yRot)cos(xRot))}
 *   正規化後乘初速，再加上射手的移動速度(水平一律加；垂直只在射手不在地上時加)。偏移只加在垂直分量。
 *   弩({@code CrossbowItem.shootProjectile})用視線方向直接 {@code shoot}，不加射手速度。</li>
 *   <li>箭、三叉戟({@code AbstractArrow})：先移動，再乘阻力(空氣 0.99，水裡箭 0.6、三叉戟 0.99)、扣重力 0.05。</li>
 *   <li>雪球、蛋、珍珠、藥水、經驗瓶({@code ThrowableProjectile.tick})：先扣重力，再乘阻力(空氣 0.99、水裡 0.8)，最後移動。</li>
 * </ul>
 */
public final class Ballistics {
	/** 箭與投擲物在空氣中每 tick 的速度倍率(原版 {@code AbstractArrow.tick}、{@code ThrowableProjectile.tick})。 */
	public static final double AIR_DRAG = 0.99;
	/** 滿弓(蓄力 20 tick)的初速，格/tick。 */
	public static final double FULL_BOW_SPEED = 3.0;
	/** 最多模擬幾 tick(藥水初速 0.5，飛 30 格要一百多 tick)。 */
	static final int MAX_TICKS = 300;
	/**
	 * 被打回去的火球(26.3 javap)：初速是打的人的視線方向、大小 1({@code ProjectileDeflection.AIM_DEFLECT})；
	 * 之後每 tick 先移動、再把速度改成 (速度 + 0.1) × 0.95({@code AbstractHurtingProjectile.onDeflection} 把
	 * {@code accelerationPower} 設成 0.1；{@code applyInertia}、{@code getInertia} 0.95)。
	 */
	static final double DEFLECT_SPEED = 1.0, DEFLECT_ACCEL = 0.1, DEFLECT_INERTIA = 0.95;
	/** 提前量修正幾次：每次用上一次的預測位置重估飛行時間，目標比火球慢時誤差每次縮小，3 次後小於半格。 */
	private static final int LEAD_ROUNDS = 3;

	/** 被打回去的火球飛 {@code distance} 格要幾 tick。 */
	public static int deflectedFlightTicks(double distance) {
		double speed = DEFLECT_SPEED, gone = 0;
		int ticks = 0;
		while (gone < distance && ticks < MAX_TICKS) {
			gone += speed;
			speed = (speed + DEFLECT_ACCEL) * DEFLECT_INERTIA;
			ticks++;
		}
		return ticks;
	}

	/**
	 * 把火球從 {@code from} 打回去時該讓它飛向哪一點：目標現在在 {@code target}、每 tick 移動 {@code velocity}，
	 * 火球飛到時目標已經離開原地，所以瞄火球到達時目標會在的位置。三個參數與回傳值都是 {x, y, z}。
	 */
	public static double[] deflectLead(double[] from, double[] target, double[] velocity) {
		double[] aim = target.clone();
		for (int round = 0; round < LEAD_ROUNDS; round++) {
			int ticks = deflectedFlightTicks(Math.sqrt(sq(aim[0] - from[0]) + sq(aim[1] - from[1]) + sq(aim[2] - from[2])));
			for (int i = 0; i < 3; i++) aim[i] = target[i] + velocity[i] * ticks;
		}
		return aim;
	}

	private static double sq(double v) {
		return v * v;
	}
	/** 低弧線、高弧線搜尋的視線仰角範圍(度，往上為正)。 */
	private static final double LOWEST = -80, HIGHEST = 85;
	/** 落點偏差小於這個就不再修正方向(格)。 */
	private static final double GOOD_ENOUGH = 0.05;
	/** 往下掉到目標底下這麼多格還沒飛到就當成打不到。 */
	private static final double FLOOR = 64;

	private Ballistics() {
	}

	/**
	 * 一種投射物。
	 *
	 * @param speed          初速(格/tick)
	 * @param gravity        每 tick 扣多少垂直速度
	 * @param waterDrag      在水裡的阻力
	 * @param gravityFirst   true：先扣重力、乘阻力再移動(丟擲物)；false：先移動再乘阻力、扣重力(箭、三叉戟)
	 * @param pitchOffset    出手時加在 xRot 上的偏移(度，原版的符號：負的是往上，藥水 -20)
	 * @param addsShooterVelocity 出手時加上射手的移動速度(弩不加)
	 */
	public record Model(double speed, double gravity, double waterDrag, boolean gravityFirst, double pitchOffset,
		boolean addsShooterVelocity) {
		public Model withSpeed(double s) {
			return new Model(s, gravity, waterDrag, gravityFirst, pitchOffset, addsShooterVelocity);
		}
	}

	public static final Model ARROW = new Model(FULL_BOW_SPEED, 0.05, 0.6, false, 0, true);
	public static final Model CROSSBOW_ARROW = new Model(3.15, 0.05, 0.6, false, 0, false);
	public static final Model TRIDENT = new Model(2.5, 0.05, 0.99, false, 0, true);
	/** 雪球、蛋、終界珍珠。 */
	public static final Model THROWN = new Model(1.5, 0.03, 0.8, true, 0, true);
	/** 噴濺、滯留藥水。 */
	public static final Model POTION = new Model(0.5, 0.05, 0.8, true, -20, true);
	public static final Model XP_BOTTLE = new Model(0.7, 0.07, 0.8, true, -20, true);

	/** 某個位置有沒有水(遊戲那一層看方塊的液體)。 */
	@FunctionalInterface
	public interface Water {
		Water NONE = (x, y, z) -> false;

		boolean at(double x, double y, double z);
	}

	/** 射手速度：出手時加到投射物上的部分(已照原版扣掉在地上時的垂直方向)。 */
	public record Vel(double x, double y, double z) {
		public static final Vel ZERO = new Vel(0, 0, 0);

		/** 射手這一 tick 的位移；在地上時原版不加垂直方向。 */
		public static Vel ofShooter(double dx, double dy, double dz, boolean onGround) {
			return new Vel(dx, onGround ? 0 : dy, dz);
		}
	}

	/** 照原版從 yRot、xRot 算出手速度。 */
	public static double[] launch(Model m, double yRot, double xRot, Vel shooter) {
		double y = Math.toRadians(yRot), x = Math.toRadians(xRot);
		double dx = -Math.sin(y) * Math.cos(x), dy = -Math.sin(x + Math.toRadians(m.pitchOffset())), dz = Math.cos(y) * Math.cos(x);
		double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
		double s = m.speed() / len;
		double[] v = {dx * s, dy * s, dz * s};
		if (m.addsShooterVelocity() && shooter != null) {
			v[0] += shooter.x();
			v[1] += shooter.y();
			v[2] += shooter.z();
		}
		return v;
	}

	/** 飛行中的投射物：位置、速度和上一步的位置(遊戲那一層拿這一段檢查碰撞)。 */
	public static final class Flight {
		public double x, y, z, vx, vy, vz;
		public double px, py, pz;
		public int ticks;
		private final Model m;
		private final Water water;

		public Flight(Model m, double x, double y, double z, double[] v, Water water) {
			this.m = m;
			this.x = px = x;
			this.y = py = y;
			this.z = pz = z;
			this.vx = v[0];
			this.vy = v[1];
			this.vz = v[2];
			this.water = water == null ? Water.NONE : water;
		}

		/** 走一 tick；這一步從 (px,py,pz) 到 (x,y,z)。 */
		public void step() {
			px = x;
			py = y;
			pz = z;
			if (m.gravityFirst()) {
				vy -= m.gravity();
				double drag = water.at(x, y, z) ? m.waterDrag() : AIR_DRAG;
				vx *= drag;
				vy *= drag;
				vz *= drag;
				x += vx;
				y += vy;
				z += vz;
			} else {
				x += vx;
				y += vy;
				z += vz;
				double drag = water.at(x, y, z) ? m.waterDrag() : AIR_DRAG;
				vx *= drag;
				vy = vy * drag - m.gravity();
				vz *= drag;
			}
			ticks++;
		}
	}

	/** 解出的視角(原版的 yRot、xRot)和飛到目標的 tick 數；high 是不是高弧線。 */
	public record Aim(float yRot, float xRot, int ticks, boolean high) {
		/** 仰角(度，往上為正)。 */
		public double elevation() {
			return -xRot;
		}
	}

	/**
	 * 照這個視角飛，水平離出發點 dist 遠時的位置；飛不到(或往下掉到 floor 以下)回 null。{0:x, 1:y, 2:z, 3:ticks}。
	 */
	static double[] crossing(Model m, double fx, double fy, double fz, double yRot, double xRot, Vel shooter, double dist, double floor,
		Water w) {
		Flight f = new Flight(m, fx, fy, fz, launch(m, yRot, xRot, shooter), w);
		double d2 = dist * dist;
		for (int t = 0; t < MAX_TICKS; t++) {
			f.step();
			double hx = f.x - fx, hz = f.z - fz;
			double now = hx * hx + hz * hz;
			if (now >= d2) {
				double ph = Math.hypot(f.px - fx, f.pz - fz), nh = Math.sqrt(now);
				double k = nh - ph < 1e-9 ? 1 : (dist - ph) / (nh - ph);
				return new double[]{f.px + (f.x - f.px) * k, f.py + (f.y - f.py) * k, f.pz + (f.z - f.pz) * k, f.ticks};
			}
			// 已經往下掉到目標底下很遠，或水平幾乎不動了：飛不到
			if (f.vy < 0 && f.y < floor) return null;
			if (Math.abs(f.vx) + Math.abs(f.vz) < 1e-4 && f.vy <= 0) return null;
		}
		return null;
	}

	/** 往目標那個方向、用這個仰角，水平飛到目標距離時比目標高多少；飛不到回負無限大。 */
	private static double heightMiss(Model m, double fx, double fy, double fz, double yRot, double elev, Vel s, double dist, double ty,
		Water w) {
		double[] c = crossing(m, fx, fy, fz, yRot, -elev, s, dist, ty - FLOOR, w);
		return c == null ? Double.NEGATIVE_INFINITY : c[1] - ty;
	}

	/**
	 * 要用什麼視角才打得到目標點。先修正仰角(二分法)，再看水平偏了多少角度修正 yRot，最多 6 輪。
	 * high=false 取低弧線、true 取高弧線。打不到(太遠)回 null。
	 */
	public static Aim aim(Model m, double fx, double fy, double fz, double tx, double ty, double tz, Vel shooter, boolean high, Water w) {
		double dx = tx - fx, dz = tz - fz, dist = Math.hypot(dx, dz);
		if (dist < 0.05) {
			if (high) return null;
			return new Aim(0, ty >= fy ? -90 : 90, 1, false);
		}
		double yRot = Math.toDegrees(Math.atan2(dz, dx)) - 90;
		double elev = Double.NaN;
		for (int round = 0; round < 6; round++) {
			elev = elevation(m, fx, fy, fz, yRot, shooter, dist, ty, high, w);
			if (Double.isNaN(elev)) return null;
			double[] c = crossing(m, fx, fy, fz, yRot, -elev, shooter, dist, ty - FLOOR, w);
			if (c == null) return null;
			double want = Math.atan2(dz, dx), got = Math.atan2(c[2] - fz, c[0] - fx);
			double err = wrap(want - got);
			if (Math.abs(err) * dist < GOOD_ENOUGH) return new Aim((float) yRot, (float) -elev, (int) c[3], high);
			yRot += Math.toDegrees(err);
		}
		double[] c = crossing(m, fx, fy, fz, yRot, -elev, shooter, dist, ty - FLOOR, w);
		return c == null ? null : new Aim((float) yRot, (float) -elev, (int) c[3], high);
	}

	/** 這個方向上，要多少仰角(度)才在 dist 處剛好到 ty 的高度；打不到回 NaN。 */
	private static double elevation(Model m, double fx, double fy, double fz, double yRot, Vel s, double dist, double ty, boolean high,
		Water w) {
		// 先找最高點在哪個仰角(有偏移、有射手速度時不一定是 45°)
		double peak = LOWEST, best = Double.NEGATIVE_INFINITY;
		for (double e = LOWEST; e <= HIGHEST; e += 5) {
			double h = heightMiss(m, fx, fy, fz, yRot, e, s, dist, ty, w);
			if (h > best) {
				best = h;
				peak = e;
			}
		}
		if (best < 0) return Double.NaN;
		// 二分法：低弧線在 [LOWEST, peak] 上隨仰角變高，高弧線在 [peak, HIGHEST] 上變低
		double lo = high ? peak : LOWEST, hi = high ? HIGHEST : peak;
		if (high && heightMiss(m, fx, fy, fz, yRot, hi, s, dist, ty, w) > 0) return Double.NaN;
		if (!high && heightMiss(m, fx, fy, fz, yRot, lo, s, dist, ty, w) > 0) return lo;
		for (int i = 0; i < 24; i++) {
			double mid = (lo + hi) / 2;
			boolean above = heightMiss(m, fx, fy, fz, yRot, mid, s, dist, ty, w) > 0;
			if (above == high) lo = mid;
			else hi = mid;
		}
		return (lo + hi) / 2;
	}

	/**
	 * 站著(不加射手速度、全程空氣)時，高低差 dy(目標減出發點)最遠打得到多遠(格)：每個仰角飛到往下穿過 dy 的高度為止，
	 * 取最遠的水平距離。
	 */
	public static double maxRange(Model m, double dy) {
		double best = 0;
		for (double e = LOWEST; e <= HIGHEST; e += 1) {
			Flight f = new Flight(m, 0, 0, 0, launch(m, 0, -e, Vel.ZERO), Water.NONE);
			for (int t = 0; t < MAX_TICKS; t++) {
				f.step();
				if (f.y < dy && f.vy < 0) {
					double k = (f.py - dy) / (f.py - f.y);
					double h = Math.hypot(f.px + (f.x - f.px) * k, f.pz + (f.z - f.pz) * k);
					if (f.py >= dy) best = Math.max(best, h);
					break;
				}
			}
		}
		return best;
	}

	private static double wrap(double rad) {
		while (rad > Math.PI) rad -= 2 * Math.PI;
		while (rad < -Math.PI) rad += 2 * Math.PI;
		return rad;
	}
}
