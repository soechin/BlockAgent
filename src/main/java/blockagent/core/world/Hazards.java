package blockagent.core.world;


import blockagent.core.Survival;
import blockagent.core.combat.DragonPolicy;
import java.util.Optional;
import java.util.Set;

/**
 * 地形與危險的唯一出處(docs/SPEC.md §7.1)：這格能不能站、碰不碰到危險、要走去的格子離危險夠不夠遠、
 * 走到哪裡才算離開，以及尋路成本。任務、反射、打龍都問這裡，用同一組數值。
 * <p>
 * 每種危險有三個距離：<b>碰到</b>(會受傷，要馬上離開)、<b>挑落腳點</b>(要走去的格子至少離這麼遠)、
 * <b>算離開</b>(走到這裡反射才結束)。算離開比碰到遠，中間的差是緩衝，免得在邊上進進出出。
 * <p>
 * 純邏輯，不碰 Minecraft 類別；讀世界由呼叫端做，只把結果(數值、或一格一格查的函式)傳進來。
 */
public final class Hazards {
	private Hazards() {
	}

	// ---- 4.1 這格能不能站 ----

	/** 查方塊：區塊載入沒有、有沒有碰撞、有沒有液體。 */
	public interface Terrain {
		boolean loaded(int x, int y, int z);

		/** 碰撞形狀不是空的(半磚、柵欄也算)。 */
		boolean solid(int x, int y, int z);

		boolean fluid(int x, int y, int z);

		/** 有水(含含水方塊)。 */
		boolean water(int x, int y, int z);
	}

	/** 腳在 (x,y,z) 站不站得住：腳那格和頭那格沒有碰撞、沒有液體；腳下那格有碰撞；區塊已載入。 */
	public static boolean standable(Terrain t, int x, int y, int z) {
		return t.loaded(x, y, z)
			&& !t.solid(x, y, z) && !t.fluid(x, y, z)
			&& !t.solid(x, y + 1, z) && !t.fluid(x, y + 1, z)
			&& t.solid(x, y - 1, z);
	}

	/** 腳在 (x,y,z) 浮在水面(或踩在淺水裡)：腳那格是沒有碰撞的水，頭那格沒有碰撞、沒有液體；區塊已載入。 */
	public static boolean waterSurface(Terrain t, int x, int y, int z) {
		return t.loaded(x, y, z)
			&& !t.solid(x, y, z) && t.water(x, y, z)
			&& !t.solid(x, y + 1, z) && !t.fluid(x, y + 1, z);
	}

	/** 腳在 (x,y,z) 踩在淺水裡：浮在水面的條件({@link #waterSurface})，加上腳下那格有碰撞(踩得到底，頭在水面上)。 */
	public static boolean shallowWater(Terrain t, int x, int y, int z) {
		return waterSurface(t, x, y, z) && t.solid(x, y - 1, z);
	}

	/** 站位：站得住的乾地({@link #standable})或淺水({@link #shallowWater})，人停在這裡不用游。 */
	public static boolean foothold(Terrain t, int x, int y, int z) {
		return standable(t, x, y, z) || shallowWater(t, x, y, z);
	}

	/** 腳在 (x,y,z) 是深水：腳那格是沒有碰撞的水、區塊已載入，而且不是淺水(踩不到底，或頭也在水裡)。 */
	public static boolean deepWater(Terrain t, int x, int y, int z) {
		return t.loaded(x, y, z) && !t.solid(x, y, z) && t.water(x, y, z) && !shallowWater(t, x, y, z);
	}

	// ---- 龍息雲 ----

	/**
	 * 挑落腳點：要走去的格子離雲邊至少 1.5 格。龍火球的雲(26.3 javap DragonFireball.onHit)半徑 3、持續 600 tick、
	 * 每 tick 變大 (7 − 3) / 600 = 0.0067 格(每秒 0.133 格)：停在離邊 1.5 格約 11 秒後被追上，離邊 1 格約 7.5 秒。
	 */
	public static final double BREATH_FOOTHOLD = 1.5;
	/** 算離開：離雲邊至少 1 格反射才結束(碰到是離雲邊 &lt; 0，中間留 1 格緩衝)。 */
	public static final double BREATH_CLEAR = 1.0;
	private static final double STANDING_HEIGHT = 1.8;

	/**
	 * 腳在 (x,y,z) 離這朵雲的邊多遠(水平)：到雲中心的水平距離 − 雲半徑；負的表示在雲裡。
	 * 身體(高 1.8，26.3 Avatar.STANDING_DIMENSIONS 0.6 × 1.8)碰不到雲的高度(0.5 格，AreaEffectCloud.getDimensions)時不算，
	 * 回傳正無限大；雲的 y 是 NaN(預測的噴火)時不看高度。
	 * 雲半徑會隨時間變大，用呼叫當下的半徑。
	 */
	public static double breathEdge(double x, double y, double z, DragonPolicy.Cloud c) {
		if (!Double.isNaN(c.y()) && !(y < c.y() + DragonPolicy.CLOUD_HEIGHT && y + STANDING_HEIGHT > c.y())) {
			return Double.POSITIVE_INFINITY;
		}
		return Math.hypot(x - c.x(), z - c.z()) - c.radius();
	}

	/** 離所有雲(包含預測的噴火)最近的雲邊多遠；沒有雲是正無限大。 */
	public static double breathEdge(double x, double y, double z, Iterable<DragonPolicy.Cloud> clouds) {
		double min = Double.POSITIVE_INFINITY;
		for (DragonPolicy.Cloud c : clouds) min = Math.min(min, breathEdge(x, y, z, c));
		return min;
	}

	/** 碰到：在雲裡(水平距離 &lt; 半徑，身體碰到雲的高度)。 */
	public static boolean breathTouches(double x, double y, double z, Iterable<DragonPolicy.Cloud> clouds) {
		return breathEdge(x, y, z, clouds) < 0;
	}

	/** 已在某朵雲內的撤離可從該雲內起步。其餘移動的整段路徑都須在雲外。 */
	public static boolean breathPathBlocked(double ax, double ay, double az, double bx, double by, double bz,
		Iterable<DragonPolicy.Cloud> clouds, boolean escaping) {
		for (DragonPolicy.Cloud cloud : clouds) {
			if (escaping && breathEdge(ax, ay, az, cloud) < 0) continue;
			double first = 0, last = 1;
			if (!Double.isNaN(cloud.y())) {
				double dy = by - ay;
				if (dy == 0) {
					if (!Double.isFinite(breathEdge(ax, ay, az, cloud))) continue;
				} else {
					double low = (cloud.y() - STANDING_HEIGHT - ay) / dy;
					double high = (cloud.y() + DragonPolicy.CLOUD_HEIGHT - ay) / dy;
					first = Math.max(0, Math.min(low, high));
					last = Math.min(1, Math.max(low, high));
					if (first >= last) continue;
				}
			}
			double dx = bx - ax, dz = bz - az;
			if (DragonPolicy.crossesCloud(ax + first * dx, az + first * dz, ax + last * dx, az + last * dz, cloud, 0)) return true;
		}
		return false;
	}

	/** 可以當落腳點：離雲邊 ≥ 1.5。 */
	public static boolean breathFoothold(double x, double y, double z, Iterable<DragonPolicy.Cloud> clouds) {
		return breathEdge(x, y, z, clouds) >= BREATH_FOOTHOLD;
	}

	/** 算離開：離雲邊 ≥ 1。 */
	public static boolean breathClear(double x, double y, double z, Iterable<DragonPolicy.Cloud> clouds) {
		return breathEdge(x, y, z, clouds) >= BREATH_CLEAR;
	}

	// ---- 預測噴火、龍頭、翅膀 ----

	/**
	 * 龍在吼叫或噴火時，預測會噴出的龍息：頭往前 2.5 格、半徑 5 的雲(只看水平)。
	 * 其他階段沒有。回傳的雲和真的雲一起丟給 {@link #breathEdge}，挑落腳點、算離開都跟龍息雲一樣。
	 */
	public static Optional<DragonPolicy.Cloud> predictedFlame(int phase, double headX, double headZ, double bodyX, double bodyZ) {
		if (!DragonPolicy.flameSoon(phase)) return Optional.empty();
		double[] c = DragonPolicy.flameCenter(headX, headZ, bodyX, bodyZ);
		return Optional.of(new DragonPolicy.Cloud(c[0], Double.NaN, c[1], DragonPolicy.FLAME_RADIUS));
	}

	/**
	 * 腳在 (x,y,z) 會不會被龍頭、脖子咬到(碰撞箱往外 1 格，一下 10 點)，或龍在飛時被翅膀甩飛
	 * (翅膀碰撞箱水平擴 4、上下擴 2、往下移 2；5 點並甩飛)。挑落腳點、算離開都是「不碰到」。
	 */
	public static boolean dragonTouches(double x, double y, double z, DragonPolicy.Parts parts, boolean flying) {
		return DragonPolicy.touches(x, y, z, parts, flying);
	}

	// ---- 會燒的方塊(岩漿、火) ----

	/** 碰到：在裡面，或相鄰 1 格(含斜角)。 */
	public static final int BURN_TOUCH = 1;
	/** 算離開：3 格內都沒有。 */
	public static final int BURN_CLEAR = 3;
	/** 挑落腳點：5 格外(4 格內都沒有)。 */
	public static final int BURN_FOOTHOLD = 5;

	/** 查方塊：這格是不是岩漿或火。 */
	public interface Burning {
		boolean at(int x, int y, int z);
	}

	/**
	 * 腳在 (x,y,z) 離最近的岩漿或火幾格：水平取 x、z 差較大的那個(斜角也算 1 格)，
	 * 高度看腳下一層、腳、頭三層。在腳或頭那格(或正下方)是 0；{@code range} 格內都沒有就回傳 {@code range + 1}。
	 */
	public static int burnDistance(Burning b, int x, int y, int z, int range) {
		for (int r = 0; r <= range; r++) {
			for (int dx = -r; dx <= r; dx++) {
				for (int dz = -r; dz <= r; dz++) {
					if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
					for (int dy = -1; dy <= 1; dy++) {
						if (b.at(x + dx, y + dy, z + dz)) return r;
					}
				}
			}
		}
		return range + 1;
	}

	/** 碰到：在岩漿或火裡，或相鄰 1 格(含斜角)。 */
	public static boolean burnTouches(Burning b, int x, int y, int z) {
		return burnDistance(b, x, y, z, BURN_TOUCH) <= BURN_TOUCH;
	}

	/** 可以當落腳點：5 格外(4 格內都沒有)。 */
	public static boolean burnFoothold(Burning b, int x, int y, int z) {
		return burnDistance(b, x, y, z, BURN_FOOTHOLD - 1) >= BURN_FOOTHOLD;
	}

	/** 算離開：3 格內都沒有。 */
	public static boolean burnClear(Burning b, int x, int y, int z) {
		return burnDistance(b, x, y, z, BURN_CLEAR) > BURN_CLEAR;
	}

	/**
	 * 可就地左鍵打滅的小撮火上限(格數)：1–3 格零星火(火球落地、打火石)每格一下就打滅，不中斷戰鬥或任務；
	 * 4 格以上(例如 2×2 火海)視為成片的火，交由 {@code lava_avoid} 撤離(docs/SPEC.md §7.1)。設計取捨：3 與 4 的分界沒有量過打滅與撤離各花多久。
	 */
	public static final int SMALL_FIRE_MAX = 3;

	/**
	 * 腳在 {@code (x,y,z)} 碰到的燃燒源是否只是可就地打滅的小撮火：
	 * 相鄰 1 格內不可有岩漿、至少有 1 格火，且與這些火相連的火團總格數不超過 {@link #SMALL_FIRE_MAX}。
	 */
	public static boolean isSmallFirePatch(Burning lava, Burning fire, int x, int y, int z) {
		java.util.ArrayDeque<int[]> queue = new java.util.ArrayDeque<>();
		java.util.HashSet<Long> seen = new java.util.HashSet<>();
		for (int dy = -1; dy <= 1; dy++) {
			for (int dx = -BURN_TOUCH; dx <= BURN_TOUCH; dx++) {
				for (int dz = -BURN_TOUCH; dz <= BURN_TOUCH; dz++) {
					int nx = x + dx, ny = y + dy, nz = z + dz;
					if (lava.at(nx, ny, nz)) return false;
					if (fire.at(nx, ny, nz)) {
						long key = packCell(nx - x, ny - y, nz - z);
						if (seen.add(key)) {
							if (seen.size() > SMALL_FIRE_MAX) return false;
							queue.add(new int[]{nx, ny, nz});
						}
					}
				}
			}
		}
		if (seen.isEmpty()) return false;
		while (!queue.isEmpty()) {
			int[] cur = queue.removeFirst();
			for (int dy = -1; dy <= 1; dy++) {
				for (int dx = -1; dx <= 1; dx++) {
					for (int dz = -1; dz <= 1; dz++) {
						if (dx == 0 && dy == 0 && dz == 0) continue;
						int nx = cur[0] + dx, ny = cur[1] + dy, nz = cur[2] + dz;
						if (Math.abs(nx - x) > BURN_CLEAR || Math.abs(ny - y) > 2 || Math.abs(nz - z) > BURN_CLEAR) continue;
						if (!fire.at(nx, ny, nz)) continue;
						long key = packCell(nx - x, ny - y, nz - z);
						if (seen.add(key)) {
							if (seen.size() > SMALL_FIRE_MAX) return false;
							queue.add(new int[]{nx, ny, nz});
						}
					}
				}
			}
		}
		return true;
	}

	private static long packCell(int dx, int dy, int dz) {
		return ((long) (dx + 16) << 16) | ((long) (dy + 16) << 8) | (long) (dz + 16);
	}

	// ---- 碰到才會傷人的方塊 ----

	/**
	 * 站在裡面會受傷的方塊(腳或頭那格)。26.3 javap：
	 * <ul>
	 *   <li>甜莓叢：在裡面移動時每次 1(SweetBerryBushBlock.entityInside，還會減速)。</li>
	 *   <li>凋零玫瑰：在裡面就給凋零 40 tick(WitherRoseBlock，每 40 tick 扣 1)。</li>
	 *   <li>營火 1、靈魂營火 2(CampfireBlock.fireDamage，站上去腳那格就是營火)。</li>
	 *   <li>細雪：在裡面 140 tick 凍滿後每 40 tick 扣 1(LivingEntity.aiStep、Entity.getTicksRequiredToFreeze)。</li>
	 * </ul>
	 * 熄滅的營火不傷人，查方塊時給 {@code campfire_unlit}，不在這裡面。岩漿、火、靈魂火照 {@link #burnTouches}。
	 */
	public static final Set<String> HURT_INSIDE = Set.of("sweet_berry_bush", "wither_rose", "campfire", "soul_campfire", "powder_snow");
	/** 踩在上面會受傷：岩漿塊扣 1(MagmaBlock.stepOn；蹲著走不會)。 */
	public static final Set<String> HURT_ON = Set.of("magma_block");
	/** 走進去會被纏住、幾乎動不了：蜘蛛網(javap 26.3 WebBlock.entityInside → makeStuckInBlock，水平速度 ×0.25、垂直 ×0.05)。 */
	public static final Set<String> STUCK_INSIDE = Set.of("cobweb");
	/** 撞到側面會受傷：仙人掌 1(CactusBlock.entityInside)。站在旁邊那格中間碰不到，被擊退或走偏就會撞上，所以旁邊 4 格也算碰到。 */
	public static final String CACTUS = "cactus";

	/**
	 * 碰到才傷人的方塊裡，需要對周圍相鄰格也提高尋路避讓成本的種類：凋零玫瑰、點著的營火。
	 */
	public static final Set<String> PATH_UNGUARDED = Set.of("wither_rose", "campfire", "soul_campfire");

	/**
	 * 尋路成本用：腳在 (x,y,z) 時，腳或頭那層的周圍 8 格(含自己、斜角)有 {@link #PATH_UNGUARDED}，腳下那層的周圍 8 格有
	 * {@link #HURT_ON}(岩漿塊)，或前後左右有仙人掌。只算那一格不夠：繞過一排凋零玫瑰的排尾時切角，腳在旁邊那格、
	 * 身體(寬 0.6)擦進玫瑰那格就被凋零(遊戲測試 contact_path)；斜走擦過岩漿塊的角，原版把它當成腳下的方塊而扣血
	 * (地獄開路的遊戲測試)。跟岩漿、火一樣要算到相鄰 1 格。仙人掌照 {@link #contactTouches}：貼著相鄰 4 格走也需提高避讓成本。
	 */
	public static boolean pathContact(Blocks b, int x, int y, int z) {
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				if (HURT_ON.contains(b.id(x + dx, y - 1, z + dz))) return true;
			}
		}
		for (int dy = 0; dy <= 1; dy++) {
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					if (PATH_UNGUARDED.contains(b.id(x + dx, y + dy, z + dz))) return true;
				}
			}
			if (CACTUS.equals(b.id(x + 1, y + dy, z)) || CACTUS.equals(b.id(x - 1, y + dy, z))
				|| CACTUS.equals(b.id(x, y + dy, z + 1)) || CACTUS.equals(b.id(x, y + dy, z - 1))) return true;
		}
		return false;
	}

	/** 查方塊：這格的方塊 ID(不含命名空間)。 */
	public interface Blocks {
		String id(int x, int y, int z);
	}

	/**
	 * 腳在 (x,y,z) 會不會被方塊傷到：腳或頭那格是 {@link #HURT_INSIDE}，腳下是 {@link #HURT_ON}，
	 * 或腳、頭高度的前後左右有仙人掌。挑落腳點和算離開都是「不碰到」：這些方塊不會擴散，離開那格就不再受傷。
	 */
	public static boolean contactTouches(Blocks b, int x, int y, int z) {
		if (HURT_INSIDE.contains(b.id(x, y, z)) || HURT_INSIDE.contains(b.id(x, y + 1, z))) return true;
		if (HURT_ON.contains(b.id(x, y - 1, z))) return true;
		for (int dy = 0; dy <= 1; dy++) {
			if (CACTUS.equals(b.id(x + 1, y + dy, z)) || CACTUS.equals(b.id(x - 1, y + dy, z))
				|| CACTUS.equals(b.id(x, y + dy, z + 1)) || CACTUS.equals(b.id(x, y + dy, z - 1))) return true;
		}
		return false;
	}

	// ---- 摔落 ----

	/** 摔這麼高(格)以內不扣血(26.3 javap：Attributes.SAFE_FALL_DISTANCE 預設 3)。 */
	public static final double SAFE_FALL = 3;
	/** 落地時不會摔傷的方塊：水(落水就把摔落距離歸零)，以及 fall_damage_resetting 標籤和細雪(卡住就歸零)。 */
	public static final Set<String> NO_FALL_DAMAGE = Set.of("water", "ladder", "vine", "scaffolding", "weeping_vines",
		"weeping_vines_plant", "twisting_vines", "twisting_vines_plant", "cave_vines", "cave_vines_plant", "sweet_berry_bush",
		"cobweb", "powder_snow");

	/**
	 * 從 fallDistance 格高摔到 landing 方塊上扣多少(不扣護甲、不隨難度變)。26.3 javap：
	 * LivingEntity.calculateFallDamage = floor((距離 + 1e-6 − 3) × 倍數)；Block.fallOn 倍數 1，
	 * 乾草塊、蜂蜜塊 0.2，黏液塊 0(沒蹲著時)，往上的鐘乳石(石筍)距離 +2.5、倍數 2。
	 * 例：摔 4 格扣 1，摔 23 格扣 20(滿血摔死)，摔進水裡 0。
	 */
	public static double fallDamage(double fallDistance, String landing) {
		return fallDamage(fallDistance, landing, 0);
	}

	/** 同上，另扣掉保護與摔落保護附魔(EPF 上限 20，{@link Survival#damageAfterProtection})。 */
	public static double fallDamage(double fallDistance, String landing, int fallEpf) {
		if (landing != null && NO_FALL_DAMAGE.contains(landing)) return 0;
		double distance = fallDistance, multiplier = 1;
		if ("hay_block".equals(landing) || "honey_block".equals(landing)) multiplier = 0.2;
		else if ("slime_block".equals(landing)) multiplier = 0;
		else if ("pointed_dripstone".equals(landing)) {
			distance += 2.5;
			multiplier = 2;
		}
		double raw = Math.max(0, Math.floor((distance + 1e-6 - SAFE_FALL) * multiplier));
		return Survival.damageAfterProtection(raw, fallEpf);
	}

	// ---- 飄浮後摔落預測 ----

	/**
	 * 飄浮效果剩餘期間預計還會再上升幾格。26.3 javap LivingEntity.travelInAir：
	 * 每 tick {@code vy = (vy + (0.05 * (amplifier + 1) - vy) * 0.2) * 0.98}，受頭頂天花板淨空 {@code ceilingClearance} 限制。
	 */
	public static double levitationPeakRise(double currentVy, int amplifier, int remainingTicks, double ceilingClearance) {
		if (remainingTicks <= 0 || amplifier < 0 || ceilingClearance <= 0) return 0;
		double targetVy = 0.05 * (amplifier + 1);
		double vy = currentVy;
		double rise = 0;
		int ticks = Math.min(remainingTicks, 600);
		for (int i = 0; i < ticks; i++) {
			vy = (vy + (targetVy - vy) * 0.2) * 0.98;
			rise += Math.max(0, vy);
			if (rise >= ceilingClearance) return ceilingClearance;
		}
		return rise;
	}

	/**
	 * 飄浮結束後的預測摔落傷害(有緩降效果時為 0)。
	 *
	 * @param heightAboveGround 目前腳底離下方落地面的高度(格)
	 * @param ceilingClearance  目前頭頂離上方阻擋物的淨空(格；無天花板傳 {@code Double.POSITIVE_INFINITY})
	 */
	public static double levitationFallDamage(double heightAboveGround, double currentVy, int amplifier, int remainingTicks,
		double ceilingClearance, String landing, boolean slowFalling, int fallEpf) {
		if (slowFalling) return 0;
		double totalHeight = Math.max(0, heightAboveGround) + levitationPeakRise(currentVy, amplifier, remainingTicks, ceilingClearance);
		return fallDamage(totalHeight, landing, fallEpf);
	}

	// ---- 擊退撞進危險預測 ----

	/** 26.3 LivingEntity.knockback 預設近戰基礎擊退強度 0.4；轉換成預估水平滑行距離的經驗係數。 */
	public static final double BASE_KNOCKBACK_STRENGTH = 0.4;
	private static final double KNOCKBACK_DIST_FACTOR = 3.5;
	private static final double MAX_KNOCKBACK_DIST = 8.0;

	/**
	 * 估算被擊退後水平推移距離(格)。26.3 javap LivingEntity.knockback 與 data/minecraft/enchantment/knockback.json：
	 * 基礎強度 + 擊退附魔(每級 +0.5)，再乘 {@code (1 - knockbackResistance)}。
	 */
	public static double knockbackDistance(double baseStrength, int knockbackLevel, double knockbackResistance) {
		double resist = Math.clamp(knockbackResistance, 0.0, 1.0);
		double strength = Math.max(0.0, (baseStrength + 0.5 * Math.max(0, knockbackLevel)) * (1.0 - resist));
		return Math.min(MAX_KNOCKBACK_DIST, strength * KNOCKBACK_DIST_FACTOR);
	}

	/**
	 * 估算被爆炸推開的水平距離(格)。26.3 javap ServerExplosion.hurtEntities：推力 = (1 − 距離 / 直徑) × 看得到的比例
	 * × (1 − explosion_knockback_resistance)，方向從爆炸中心指向眼睛；轉成滑行距離用和近戰擊退同一個經驗係數。
	 */
	public static double explosionKnockbackDistance(double power, double distance, double exposure, double knockbackResistance) {
		double d = distance / (power * 2);
		if (d > 1) return 0;
		double push = (1 - d) * Math.clamp(exposure, 0.0, 1.0) * (1 - Math.clamp(knockbackResistance, 0.0, 1.0));
		return Math.min(MAX_KNOCKBACK_DIST, push * KNOCKBACK_DIST_FACTOR);
	}

	/** 檢查擊退路徑上或落腳點的一格是否有危險(岩漿/火、仙人掌或傷人方塊、會扣血的摔落、或虛空)。 */
	public interface KnockbackProbe {
		boolean dangerousAt(int x, int y, int z);
	}

	/**
	 * 沿擊退方向 {@code (awayX, awayZ)} 推進 {@code distance} 格，檢查路徑與落點會不會撞進岩漿、火、仙人掌、深坑或虛空。
	 */
	public static boolean knockbackEndangers(double x, double y, double z, double awayX, double awayZ, double distance, KnockbackProbe probe) {
		double len = Math.hypot(awayX, awayZ);
		if (len < 1e-4 || distance <= 0) return false;
		double nx = awayX / len, nz = awayZ / len;
		double reach = Math.max(1.0, distance);
		int baseY = (int) Math.floor(y + 0.1);
		int lastBx = Integer.MIN_VALUE, lastBz = Integer.MIN_VALUE;
		for (double s = 0.5; s <= reach + 1e-6; s += 0.5) {
			double step = Math.min(s, reach);
			int bx = (int) Math.floor(x + nx * step);
			int bz = (int) Math.floor(z + nz * step);
			if (bx == lastBx && bz == lastBz) continue;
			lastBx = bx;
			lastBz = bz;
			if (probe.dangerousAt(bx, baseY, bz)) return true;
		}
		return false;
	}

	// ---- 爆炸 ----

	/** 兩點之間的方塊碰撞射線是否無遮擋(供 {@link #seenPercent} 使用)。 */
	public interface LineClear {
		boolean clear(double ax, double ay, double az, double bx, double by, double bz);
	}

	/**
	 * 爆炸露出比例 0–1，對齊 26.3 javap {@code ServerExplosion.getSeenPercent}：
	 * 在實體碰撞箱上以均勻網格取樣，回傳對爆炸中心無碰撞方塊遮擋的射線比例。
	 */
	public static double seenPercent(double explosionX, double explosionY, double explosionZ, DragonPolicy.Box box, LineClear line) {
		double dx = 1.0 / ((box.maxX() - box.minX()) * 2.0 + 1.0);
		double dy = 1.0 / ((box.maxY() - box.minY()) * 2.0 + 1.0);
		double dz = 1.0 / ((box.maxZ() - box.minZ()) * 2.0 + 1.0);
		double ox = (1.0 - Math.floor(1.0 / dx) * dx) / 2.0;
		double oz = (1.0 - Math.floor(1.0 / dz) * dz) / 2.0;
		if (dx < 0 || dy < 0 || dz < 0) return 0;
		int hits = 0, total = 0;
		for (double fx = 0; fx <= 1.0; fx += dx) {
			for (double fy = 0; fy <= 1.0; fy += dy) {
				for (double fz = 0; fz <= 1.0; fz += dz) {
					double px = box.minX() + (box.maxX() - box.minX()) * fx + ox;
					double py = box.minY() + (box.maxY() - box.minY()) * fy;
					double pz = box.minZ() + (box.maxZ() - box.minZ()) * fz + oz;
					if (line.clear(px, py, pz, explosionX, explosionY, explosionZ)) hits++;
					total++;
				}
			}
		}
		return total == 0 ? 0 : (double) hits / total;
	}

	/** 苦力怕爆炸威力 3，充能的 ×2(Creeper.explodeCreeper)；點燃的 TNT 4(PrimedTnt)；地獄幽靈火球 1(LargeFireball)。 */
	public static final double CREEPER_POWER = 3, CHARGED_CREEPER_POWER = 6, TNT_POWER = 4, GHAST_FIREBALL_POWER = 1;
	/** 終界水晶被打爆的威力 6，爆炸中心在水晶底部(26.3 javap EndCrystal.hurtServer：ServerLevel.explode 在 getX/getY/getZ、6.0F)。 */
	public static final double CRYSTAL_POWER = 6;
	/** 苦力怕：目標 3 格內開始膨脹，7 格外才停下來(SwellGoal)，膨脹滿 30 tick 就炸(Creeper.maxSwell)。 */
	public static final double CREEPER_SWELL_START = 3, CREEPER_SWELL_STOP = 7;
	public static final int CREEPER_FUSE_TICKS = 30;

	/**
	 * 爆炸傷害(難度調整前；scaling 是 always，會扣護甲)。26.3 javap ServerExplosion.hurtEntities 與
	 * ExplosionDamageCalculator.getEntityDamageAmount：直徑 = 威力 × 2，d = 腳到爆炸中心的距離 / 直徑，d &gt; 1 不受傷；
	 * e = (1 − d) × 看得到的比例，傷害 = (e² + e) / 2 × 7 × 直徑 + 1。
	 *
	 * @param exposure 身體看得到爆炸中心的比例 0–1(Explosion.getSeenPercent)；不知道就給 1
	 */
	public static double explosionDamage(double power, double distance, double exposure) {
		double diameter = power * 2;
		double d = distance / diameter;
		if (d > 1) return 0;
		double e = (1 - d) * exposure;
		return (e * e + e) / 2 * 7 * diameter + 1;
	}

	/** 自己挨一次爆炸：照難度、護甲、保護附魔算完會掉的血，以及會不會被推進危險(推下柱子、推進火裡)。 */
	public record Blast(double taken, boolean pushedIntoDanger) {
		public static final Blast NONE = new Blast(0, false);
	}

	/** 碰到：在爆炸範圍內(距離 ≤ 威力 × 2)。挑落腳點和算離開都是範圍外：苦力怕 6 格、充能苦力怕 12 格、TNT 8 格。 */
	public static boolean explosionTouches(double power, double distance) {
		return distance <= power * 2;
	}

	// ---- 虛空邊緣 ----

	/** 離虛空邊緣 24 格內開始扣分。 */
	public static final double VOID_MARGIN = 24;

	/** 按鍵走位挑一步時的虛空扣分 0–1(離虛空邊緣，也就是往下沒有方塊的那一欄)：24 格外 0，越近越多(平方)。 */
	public static double voidPenalty(double distanceToVoid) {
		if (distanceToVoid >= VOID_MARGIN) return 0;
		double t = (VOID_MARGIN - Math.max(0, distanceToVoid)) / VOID_MARGIN;
		return t * t;
	}

	/** 走位選點的虛空成本。 */
	public static double voidCost(double distanceToVoid) {
		return 60 * voidPenalty(distanceToVoid);
	}

	/**
	 * 每一欄離最近的虛空欄多遠(水平，兩趟掃描的倒角距離：直走 1、斜走 √2，誤差幾個百分比)。
	 * voids 是 w × h 的格子(索引 x * h + z)；格子裡都沒有虛空時全是 {@link #VOID_MARGIN}。
	 */
	public static double[] voidDistances(boolean[] voids, int w, int h) {
		double[] d = new double[w * h];
		double far = VOID_MARGIN;
		for (int i = 0; i < d.length; i++) d[i] = voids[i] ? 0 : far;
		double diag = Math.sqrt(2);
		for (int x = 0; x < w; x++) {
			for (int z = 0; z < h; z++) {
				int i = x * h + z;
				if (x > 0) d[i] = Math.min(d[i], d[i - h] + 1);
				if (z > 0) d[i] = Math.min(d[i], d[i - 1] + 1);
				if (x > 0 && z > 0) d[i] = Math.min(d[i], d[i - h - 1] + diag);
				if (x > 0 && z < h - 1) d[i] = Math.min(d[i], d[i - h + 1] + diag);
			}
		}
		for (int x = w - 1; x >= 0; x--) {
			for (int z = h - 1; z >= 0; z--) {
				int i = x * h + z;
				if (x < w - 1) d[i] = Math.min(d[i], d[i + h] + 1);
				if (z < h - 1) d[i] = Math.min(d[i], d[i + 1] + 1);
				if (x < w - 1 && z < h - 1) d[i] = Math.min(d[i], d[i + h + 1] + diag);
				if (x < w - 1 && z > 0) d[i] = Math.min(d[i], d[i + h - 1] + diag);
			}
		}
		return d;
	}


	// ---- 尋路成本 ----

	/** 不能走的成本上限(設計取捨：遠大於任何合法路徑成本 1,000,000)。 */
	public static final double COST_INF = 1_000_000;
	/** 會燒的方塊旁邊的落腳格成本倍數：有離遠一點的路就走那條，只有貼著才過得去時才貼著。 */
	public static final double BURN_COST = 10;

	/**
	 * 走到一格落腳格的成本倍數。
	 *
	 * @param burning  這格碰到岩漿或火({@link #burnTouches})：×10。地獄到處是岩漿，完全禁止會讓很多路走不通
	 * @param contact  碰到需對相鄰格提高避讓成本的傷人方塊({@link #pathContact}：凋零玫瑰、點著的營火、腳下那層的岩漿塊相鄰 1 格，仙人掌旁)：
	 *                 跟岩漿、火一樣 ×10
	 */
	public static double pathCost(boolean burning, boolean contact) {
		return burning || contact ? BURN_COST : 1;
	}
}
