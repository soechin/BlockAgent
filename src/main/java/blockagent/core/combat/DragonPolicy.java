package blockagent.core.combat;


import blockagent.core.world.Hazards;
/**
 * 終界龍戰的純邏輯(docs/SPEC.md S4.2o)：階段分類、近戰站位的幾何條件、預測噴火位置、籠子判斷、虛空邊緣扣分。
 * 數值都用 javap 對過 26.3 原版(EnderDragon、AbstractDragonSittingPhase、DragonSittingFlamingPhase、EndSpikeFeature)。
 */
public final class DragonPolicy {
	/** EnderDragonPhase 的編號(26.3 註冊順序)。 */
	public static final int HOLDING_PATTERN = 0, STRAFE_PLAYER = 1, LANDING_APPROACH = 2, LANDING = 3, TAKEOFF = 4,
		SITTING_FLAMING = 5, SITTING_SCANNING = 6, SITTING_ATTACKING = 7, CHARGING_PLAYER = 8, DYING = 9, HOVERING = 10;
	private static final String[] NAMES = {"holding_pattern", "strafe_player", "landing_approach", "landing", "takeoff",
		"sitting_flaming", "sitting_scanning", "sitting_attacking", "charging_player", "dying", "hovering"};

	/** 玩家攻擊距離(眼睛到對方碰撞箱)。 */
	public static final double REACH = 3.0;
	/** 頭、脖子碰撞箱往外擴 1 格內會受 10 點傷害(EnderDragon.hurt(List))。 */
	public static final double BITE = 1.0;
	/**
	 * 翅膀：水平擴 4、上下擴 2、整個往下移 2(EnderDragon.aiStep 的 knockBack)。只在龍沒停著時才算：
	 * 推力是 {@code Entity.push}，只設 needsSync；玩家自己的客戶端要 syncVelocity(受傷才設)才收得到，
	 * 龍停著時翅膀不傷人，所以推不動玩家。龍在飛時另外受 5 點傷害，就會連推力一起被甩出去。
	 */
	public static final double WING_H = 4, WING_V = 2, WING_DOWN = 2;
	/** 停著噴的龍息：頭往外 2.5 格、半徑 5(DragonSittingFlamingPhase)。 */
	public static final double FLAME_AHEAD = 2.5, FLAME_RADIUS = 5;
	/** 龍息雲的高度(AreaEffectCloud 碰撞箱 0.5 格)。 */
	public static final double CLOUD_HEIGHT = 0.5;
	/** 等待區：噴泉中心水平 8–20 格。 */
	public static final double WAIT_MIN = 8, WAIT_MAX = 20;
	/** 飛行中正朝自己飛來、頭在這麼近就當成衝過來。 */
	public static final double STRAFE_DODGE_RANGE = 24;

	private DragonPolicy() {
	}

	public enum Stance {FLYING, PERCHED, DYING}

	public static Stance stance(int phase) {
		return switch (phase) {
			case SITTING_FLAMING, SITTING_SCANNING, SITTING_ATTACKING -> Stance.PERCHED;
			case DYING -> Stance.DYING;
			default -> Stance.FLYING;
		};
	}

	public static String phaseName(int phase) {
		return phase >= 0 && phase < NAMES.length ? NAMES[phase] : "unknown";
	}

	/** 吼叫、噴火期間：預測噴出的龍息範圍也不站。 */
	public static boolean flameSoon(int phase) {
		return phase == SITTING_ATTACKING || phase == SITTING_FLAMING;
	}

	/** 龍正衝過來：直衝玩家，或飛近玩家(吐火球)時頭在 24 格內、正朝自己飛。 */
	public static boolean charging(int phase, double headDistance, boolean approaching) {
		return phase == CHARGING_PLAYER || phase == STRAFE_PLAYER && approaching && headDistance <= STRAFE_DODGE_RANGE;
	}

	/** 碰撞箱。 */
	public record Box(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
		public Box inflate(double x, double y, double z) {
			return new Box(minX - x, minY - y, minZ - z, maxX + x, maxY + y, maxZ + z);
		}

		public Box move(double x, double y, double z) {
			return new Box(minX + x, minY + y, minZ + z, maxX + x, maxY + y, maxZ + z);
		}

		public boolean intersects(Box o) {
			return minX < o.maxX && maxX > o.minX && minY < o.maxY && maxY > o.minY && minZ < o.maxZ && maxZ > o.minZ;
		}

		/** 點到碰撞箱的距離(在裡面是 0)。 */
		public double distanceTo(double x, double y, double z) {
			double dx = Math.max(0, Math.max(minX - x, x - maxX));
			double dy = Math.max(0, Math.max(minY - y, y - maxY));
			double dz = Math.max(0, Math.max(minZ - z, z - maxZ));
			return Math.sqrt(dx * dx + dy * dy + dz * dz);
		}

		/** 玩家站在 (x,y,z)(腳)時的碰撞箱：寬 0.6、高 1.8。 */
		public static Box player(double x, double y, double z) {
			return new Box(x - 0.3, y, z - 0.3, x + 0.3, y + 1.8, z + 0.3);
		}
	}

	/** 龍各部位的碰撞箱(客戶端 tickPart 每 tick 更新)。 */
	public record Parts(Box head, Box neck, Box wing1, Box wing2) {
	}

	/** 眼睛打得到頭或脖子(玩家眼睛高 1.62)。 */
	public static boolean canHit(double x, double y, double z, Parts d) {
		double ey = y + 1.62;
		return Math.min(d.head().distanceTo(x, ey, z), d.neck().distanceTo(x, ey, z)) <= REACH;
	}

	/** 站在這裡會被咬到(頭、脖子擴 1 格)，或 wings 為 true(龍沒停著)時被翅膀甩飛(翅膀擴大的範圍)。 */
	public static boolean touches(double x, double y, double z, Parts d, boolean wings) {
		Box me = Box.player(x, y, z);
		return me.intersects(d.head().inflate(BITE, BITE, BITE)) || me.intersects(d.neck().inflate(BITE, BITE, BITE))
			|| wings && (me.intersects(wingZone(d.wing1())) || me.intersects(wingZone(d.wing2())));
	}

	public static Box wingZone(Box wing) {
		return wing.inflate(WING_H, WING_V, WING_H).move(0, -WING_DOWN, 0);
	}

	/** 停著噴火時龍息雲的水平中心：頭 + 頭相對身體的水平方向 × 2.5。 */
	public static double[] flameCenter(double headX, double headZ, double bodyX, double bodyZ) {
		double dx = headX - bodyX, dz = headZ - bodyZ, len = Math.hypot(dx, dz);
		if (len < 1e-6) return new double[]{headX, headZ};
		return new double[]{headX + dx / len * FLAME_AHEAD, headZ + dz / len * FLAME_AHEAD};
	}

	/**
	 * 龍息雲。y 是 NaN 表示只看水平(預測的噴火：雲會落在地面，高度先不管)。
	 */
	public record Cloud(double x, double y, double z, double radius) {
	}

	/** 從 (ax,az) 直走到 (bx,bz) 會不會穿過這朵雲(只看水平；多算 margin)。 */
	public static boolean crossesCloud(double ax, double az, double bx, double bz, Cloud c, double margin) {
		double dx = bx - ax, dz = bz - az, len2 = dx * dx + dz * dz;
		double t = len2 < 1e-9 ? 0 : Math.max(0, Math.min(1, ((c.x() - ax) * dx + (c.z() - az) * dz) / len2));
		double px = ax + dx * t - c.x(), pz = az + dz * t - c.z(), r = c.radius() + margin;
		return px * px + pz * pz < r * r;
	}

	/**
	 * 近戰站的格子(龍停著時)：打得到、咬不到、離龍息雲(含預測的噴火)邊 ≥ 1.5({@link Hazards#breathFoothold}，挑落腳點)。
	 * 龍停著時翅膀推不動玩家，不必避開。
	 */
	public static boolean meleeSpot(double x, double y, double z, Parts d, Iterable<Cloud> clouds) {
		return canHit(x, y, z, d) && !touches(x, y, z, d, false) && Hazards.breathFoothold(x, y, z, clouds);
	}

	/** 短步選位的權重(實測調校值)：站在龍息或龍身裡 100 分，離目標每格 3 分，閃衝撞或火球時離攻擊路線不夠遠每格 12 分。 */
	private static final double UNSAFE_COST = 100, STEP_DISTANCE_COST = 3, DODGE_EXPOSURE_COST = 12;

	/** 避開龍息/龍身比向目標靠近幾格更重要。 */
	public static double stepCost(boolean unsafe, double distanceFromVoid, double distanceToGoal) {
		return (unsafe ? UNSAFE_COST : 0) + Hazards.voidCost(distanceFromVoid) + stepDistanceCost(distanceToGoal);
	}

	public static double stepDistanceCost(double distance) {
		return distance * STEP_DISTANCE_COST;
	}

	/** 閃衝撞或火球時，離開攻擊路線的代價高於一般向目標靠近。 */
	public static double dodgeExposureCost(double clearance, double distanceFromAttack) {
		return Math.max(0, clearance - distanceFromAttack) * DODGE_EXPOSURE_COST;
	}

	/** 查方塊：這一格是不是鐵柵欄。 */
	public interface Bars {
		boolean at(int x, int y, int z);
	}

	/**
	 * 水晶有沒有被籠子圍住(EndSpikeFeature：柱頂往上 4 層、水平 5×5 的鐵柵欄外殼，含頂蓋)。
	 * 從水晶那格看外圈(水平差 2)往下 1 到往上 3 層，以及正上方 1–3 層的頂蓋，有鐵柵欄就算。
	 */
	public static boolean caged(int x, int y, int z, Bars bars) {
		for (int dx = -2; dx <= 2; dx++) {
			for (int dz = -2; dz <= 2; dz++) {
				boolean ring = Math.abs(dx) == 2 || Math.abs(dz) == 2;
				for (int dy = ring ? -1 : 1; dy <= 3; dy++) {
					if (bars.at(x + dx, y + dy, z + dz)) return true;
				}
			}
		}
		return false;
	}

	/** 離等待區(噴泉中心水平 8–20 格)多遠；在裡面是 0。 */
	public static double outsideWaitRing(double horizontalDistanceFromCenter) {
		if (horizontalDistanceFromCenter < WAIT_MIN) return WAIT_MIN - horizontalDistanceFromCenter;
		return Math.max(0, horizontalDistanceFromCenter - WAIT_MAX);
	}

	/** 點離水平線(過 (fx,fz)、方向 (lx,lz) 單位向量)的距離。 */
	public static double offLine(double px, double pz, double fx, double fz, double lx, double lz) {
		double rx = px - fx, rz = pz - fz;
		return Math.abs(rx * lz - rz * lx);
	}
}
