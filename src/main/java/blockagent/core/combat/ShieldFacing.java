package blockagent.core.combat;

import java.util.ArrayList;
import java.util.List;

/**
 * 舉盾要朝哪個水平方向：讀來襲時間表上每一筆的來向({@link Incoming.Hit#dx})、多快到、沒擋下有多痛。
 * <p>
 * 原版盾牌的水平格擋角是視線左右各 90 度({@code LivingEntity.applyItemBlocking})，判定點是投射物命中座標而不是射手中心；
 * 考慮碰撞箱擦邊的偏角，一般攻擊收在左右各 60 度內，火球收在 30 度內。擋不住全部時，挑「嚴重度 × 急迫度」總分最高的那一邊。
 */
public final class ShieldFacing {
	/** 一般多方向格擋的安全總夾角(度)：左右各 60 度，保留 30 度餘裕給碰撞箱偏角。 */
	public static final double SAFE_ARC_DEGREES = 120;
	public static final double DEFAULT_BLOCK_COS = Math.cos(Math.toRadians(SAFE_ARC_DEGREES / 2));
	/** 火球角點擦邊最大偏角為 atan2(0.6, 0.6) = 45 度，加上烈焰使者散射與轉頭延遲，限制火球偏角 ≤ 30 度以保 60 度餘裕。 */
	public static final double FIREBALL_BLOCK_COS = Math.cos(Math.toRadians(30));

	/** 這麼快就到的攻擊排最優先。 */
	private static final int URGENCY_IMMINENT = 10;
	/** 10 tick(半秒)內會到的排第二。 */
	private static final int SOON_TICKS = 10;
	private static final int URGENCY_SOON = 2;

	/** 面向的水平單位向量，以及這個方向是不是擋得住全部。 */
	public record Choice(double x, double z, boolean coversAll) {
	}

	private ShieldFacing() {
	}

	/**
	 * 挑舉盾朝向：全部都能收進各自的安全角時，回傳餘裕最大的那個方向；否則回傳擋住的攻擊總分最高的方向，同分取最差餘裕較大的。
	 * 不知道來向的攻擊不算；沒有任何來向時回傳 null。
	 */
	public static Choice choose(List<Incoming.Hit> all) {
		List<Incoming.Hit> hits = new ArrayList<>();
		for (Incoming.Hit h : all) if (h.hasDirection()) hits.add(h);
		if (hits.isEmpty()) return null;
		List<double[]> candidates = new ArrayList<>();
		for (Incoming.Hit h : hits) candidates.add(new double[] {h.dx(), h.dz()});
		for (int i = 0; i < hits.size(); i++) {
			Incoming.Hit a = hits.get(i);
			for (int j = i + 1; j < hits.size(); j++) {
				Incoming.Hit b = hits.get(j);
				double sx = a.dx() + b.dx(), sz = a.dz() + b.dz();
				double len = Math.hypot(sx, sz);
				if (len * len > 1e-6) candidates.add(new double[] {sx / len, sz / len});
				// 兩邊的安全角不一樣大時(火球 30 度、箭 60 度)，補上貼著較嚴那一邊邊界的方向
				if (Math.abs(minCos(a) - minCos(b)) > 1e-4) {
					addRotated(candidates, a, b, Math.acos(minCos(a)));
					addRotated(candidates, b, a, Math.acos(minCos(b)));
				}
			}
		}
		double[] best = null;
		boolean bestCoversAll = false;
		int bestScore = -1;
		double bestMargin = -2;
		for (double[] c : candidates) {
			int covered = 0;
			int score = 0;
			double worstMargin = 2;
			for (Incoming.Hit h : hits) {
				double margin = c[0] * h.dx() + c[1] * h.dz() - minCos(h);
				if (margin >= -1e-6) {
					covered++;
					score += h.severity() * urgency(h);
					worstMargin = Math.min(worstMargin, margin);
				}
			}
			if (covered == 0) continue;
			boolean coversAll = covered == hits.size();
			if (best == null
				|| (coversAll && !bestCoversAll)
				|| (coversAll == bestCoversAll && (score > bestScore || (score == bestScore && worstMargin > bestMargin)))) {
				best = c;
				bestCoversAll = coversAll;
				bestScore = score;
				bestMargin = worstMargin;
			}
		}
		return best == null ? null : new Choice(best[0], best[1], bestCoversAll);
	}

	/** 一面盾擋得住全部(至少有一筆知道來向)。 */
	public static boolean coversAll(List<Incoming.Hit> hits) {
		Choice choice = choose(hits);
		return choice != null && choice.coversAll();
	}

	/** 這一筆要收在離盾面中線多近(餘弦)。 */
	public static double minCos(Incoming.Hit h) {
		return h.kind() == Incoming.Kind.FIREBALL ? FIREBALL_BLOCK_COS : DEFAULT_BLOCK_COS;
	}

	private static void addRotated(List<double[]> out, Incoming.Hit from, Incoming.Hit toward, double maxAngle) {
		double dot = Math.max(-1, Math.min(1, from.dx() * toward.dx() + from.dz() * toward.dz()));
		double angle = Math.acos(dot);
		if (angle <= 1e-4 || angle <= maxAngle) return;
		double cross = from.dx() * toward.dz() - from.dz() * toward.dx();
		double a = (cross >= 0 ? 1 : -1) * (maxAngle - 1e-3);
		double cos = Math.cos(a), sin = Math.sin(a);
		double x = from.dx() * cos - from.dz() * sin, z = from.dx() * sin + from.dz() * cos;
		double len = Math.hypot(x, z);
		out.add(new double[] {x / len, z / len});
	}

	/** 連發中看不出下一發何時來的，當成馬上到。 */
	private static int urgency(Incoming.Hit h) {
		if (h.eta() <= Busy.RAISE_SHIELD || h.eta() == Incoming.NEVER && h.volley()) return URGENCY_IMMINENT;
		return h.eta() <= SOON_TICKS ? URGENCY_SOON : 1;
	}

	/** 盾牌只擋正面：跟面對的方向差超過這個角度(cos 值)的射手擋不到。 */
	public static final double SHIELD_FRONT_COS = 0.0;

	/** 箭的速度大約 1.6 格/tick。 */
	private static final double ARROW_SPEED = 1.6;

	/** 骷髏放箭後盾牌至少舉這麼久，以及箭的飛行時間外再留的餘裕(放箭到箭出現在客戶端的延遲)。 */
	private static final int ARROW_HOLD_MIN = 8, ARROW_HOLD_SLACK = 4;

	/** 骷髏放箭後盾牌還要舉幾 tick：箭飛過來的時間再留一點餘裕，最少 8 tick。 */
	public static int shieldHoldTicks(double distance) {
		return Math.max(ARROW_HOLD_MIN, (int) Math.ceil(distance / ARROW_SPEED) + ARROW_HOLD_SLACK);
	}

	/**
	 * 烈焰使者高出腳底此高度(格)以上時，在正下方已揮不到(眼高 1.62 + 近戰伸手 3.0，再扣碰撞箱餘裕)，
	 * 且火球幾乎垂直落下。26.3 javap {@code LivingEntity.applyItemBlocking} 以投射物命中座標與玩家腳部的
	 * 水平向量夾角 ≤ 90° 判盾，站在正下方時火球散射極易打中頭頂後半側而穿透盾牌。
	 */
	public static final double BLAZE_OVERHEAD_DY = 3.5;
	/** 高處烈焰使者的最小安全水平拉開距離(格)：避免落入正下方垂直火球與多隻 360° 夾擊。 */
	public static final double BLAZE_SAFE_MIN_DIST = 4.5;
	/** 高處烈焰使者的安全水平/垂直比：水平 ≥ dy × 0.85(入射仰角 ≤ ~50°)確保火球從正面碰撞箱入射並收斂多隻威脅方向。 */
	public static final double BLAZE_SAFE_SLOPE = 0.85;

	/** 烈焰使者是否高懸在近戰揮不到、正下方舉盾不可靠的高處。 */
	public static boolean isBlazeOverhead(double dy) {
		return dy >= BLAZE_OVERHEAD_DY;
	}

	/** 面對高出腳底 {@code dy} 格的烈焰使者，可穩定舉盾格擋的最小水平距離(格)；低於高處門檻回傳 0。 */
	public static double blazeSafeHorizontalDist(double dy) {
		return dy < BLAZE_OVERHEAD_DY ? 0.0 : Math.max(BLAZE_SAFE_MIN_DIST, dy * BLAZE_SAFE_SLOPE);
	}

	/** 玩家是否正處於高處烈焰使者下方「舉盾不可靠」的陡峭錐內。 */
	public static boolean isBlazeSteep(double horizDist, double dy) {
		return isBlazeOverhead(dy) && horizDist < blazeSafeHorizontalDist(dy);
	}

	/**
	 * 脫身或撤退時，停下舉盾面向 {@code (faceDx, faceDz)} 安不安全：
	 * 如果有其他看得到自己的遠程怪在側面/背後(跟舉盾方向夾角超過 90 度)，停下來只會背對牠們挨射，應該繼續跑。
	 *
	 * @param archerOffsets 各個看得到自己的遠程怪相對於自己的水平向量 {@code {dx, dz}}
	 */
	public static boolean canSafelyStopToShield(double faceDx, double faceDz, List<double[]> archerOffsets) {
		double fLen = Math.hypot(faceDx, faceDz);
		if (fLen < 1e-4) return true;
		double fx = faceDx / fLen, fz = faceDz / fLen;
		for (double[] a : archerOffsets) {
			double aLen = Math.hypot(a[0], a[1]);
			if (aLen < 1e-4) continue;
			if ((a[0] * fx + a[1] * fz) / aLen < SHIELD_FRONT_COS) return false;
		}
		return true;
	}
}
