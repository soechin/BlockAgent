package blockagent.core;


import blockagent.core.combat.CombatPolicy;
import blockagent.core.world.Hazards;
import blockagent.core.combat.CombatPolicy.Difficulty;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/**
 * 生存決策的唯一出處(docs/ARCHITECTURE.md §5)：血多少要停手、回到多少才繼續、跑得掉嗎、吃什麼。
 * 自衛、撤退、打龍、給 AI 的 {@code health_low} 都用這裡，不分難度(難度只改每一下的傷害)。
 * <p>
 * 純邏輯，不碰 Minecraft 類別；呼叫端把護甲、周圍的怪、背包裡的食物換成數值傳進來。
 */
public final class Survival {
	private Survival() {
	}

	// ---- 5.1 血量門檻 ----

	/** 停手線的底：沒有怪時血 ≤ 6 停手。 */
	public static final double BASE_STOP_HP = 6;
	/** 停手線上限：回來線(+6)才不會超過 20。 */
	public static final double MAX_STOP_HP = 14;
	/** 回來線 = 停手線 + 6。 */
	public static final double RECOVER_GAP = 6;
	/** 近戰怪在這麼近(格)以內才算「接下來會挨的一下」。 */
	public static final double MELEE_RANGE = 6;
	/** 近戰最多算最痛的兩隻，射手最多算兩個。 */
	public static final int MAX_MELEE = 2, MAX_SHOOTERS = 2;
	/**
	 * 骷髏一箭(難度調整前)。26.3 javap：RangedBowAttackGoal 拉滿 20 tick 才射，BowItem.getPowerForTime(20) = 1；
	 * AbstractArrow.setBaseDamageFromMob 給基礎傷害 1 × 2 + triangle(難度編號 × 0.11, 0.57425)，普通平均 2.22(1.65–2.79)；
	 * 射出速度 1.6(AbstractSkeleton.performRangedAttack)，打中時 ceil(速度 × 基礎傷害)：近距離 3–5，平均值 ceil(3.55) = 4。
	 * 傷害類型 arrow 的 scaling 是 when_caused_by_living_non_player，再照難度調整。
	 */
	public static final double ARROW_HIT = 4;
	/**
	 * 龍頭、脖子咬一下(難度調整前)。26.3 javap：EnderDragon.hurt(List) 用 mobAttack、10 點；
	 * mob_attack 的 scaling 是 when_caused_by_living_non_player，照難度調整，會扣護甲。
	 */
	public static final double DRAGON_BITE = 10;
	/**
	 * 龍息雲碰一下(難度調整前)，取兩種雲較痛的那種。26.3 javap：AreaEffectCloud 以 0.5 倍套用瞬間傷害，
	 * HealOrHarmMobEffect 算 (int)(0.5 × (6 &lt;&lt; 等級編號) + 0.5)：
	 * <ul>
	 *   <li>龍火球的雲(DragonFireball.onHit)：INSTANT_DAMAGE 等級 II → 6。</li>
	 *   <li>停著噴的雲(DragonSittingFlamingPhase)：INSTANT_DAMAGE 等級 I → 3。</li>
	 * </ul>
	 * 傷害類型 indirect_magic(雲的主人是龍)：在 bypasses_armor 裡，不扣護甲；scaling 是 when_caused_by_living_non_player，
	 * 照難度調整(龍火球的雲：簡單 4、普通 6、困難 9)。同一朵雲對同一人每 20 tick 打一次(AreaEffectCloud.reapplicationDelay)。
	 * 不在 bypasses_enchantments 裡，保護附魔會再減，這裡不算(停手線偏高、偏安全)。
	 */
	public static final double BREATH_HIT = 6;

	/** 吃一口要 32 tick(26.3 javap：Consumable.DEFAULT_CONSUME_SECONDS = 1.6 秒)；持續傷害算這段時間內會扣多少。 */
	public static final int EAT_TICKS = 32;
	/** 單一安全格擋角內、且附近無破盾斧怪時，副手可用盾牌對可擋遠程傷害的折減倍率。 */
	public static final double SHIELD_DISCOUNT = 0.5;

	/** 保護附魔分類(26.3 data/minecraft/enchantment 與 tags/damage_type)。 */
	public enum DamageKind {
		MELEE, PROJECTILE, FIRE, FIREBALL, EXPLOSION, FALL, MAGIC, SONIC
	}

	/**
	 * 玩家身上四件護甲的保護附魔等級總和。26.3 data/minecraft/enchantment：
	 * 保護 1/級、抗火/防爆/防彈射物 2/級、摔落保護 3/級，EPF 總計上限 20，減傷 {@code EPF / 25}(CombatRules.getDamageAfterMagicAbsorb)。
	 * 僅音爆({@code sonic_boom})在 {@code bypasses_enchantments} 內不受保護減傷。
	 */
	public record Protection(int general, int fire, int blast, int projectile, int fall) {
		public static final Protection NONE = new Protection(0, 0, 0, 0, 0);
		public static final int MAX_EPF = 20;

		public int epf(DamageKind kind) {
			if (kind == DamageKind.SONIC) return 0;
			int base = Math.max(0, general);
			int extra = switch (kind) {
				case PROJECTILE -> 2 * Math.max(0, projectile);
				case FIRE -> 2 * Math.max(0, fire);
				case FIREBALL -> 2 * Math.max(0, fire) + 2 * Math.max(0, projectile);
				case EXPLOSION -> 2 * Math.max(0, blast);
				case FALL -> 3 * Math.max(0, fall);
				case MELEE, MAGIC, SONIC -> 0;
			};
			return Math.min(MAX_EPF, base + extra);
		}
	}

	/** 扣掉保護附魔後的傷害(26.3 CombatRules.getDamageAfterMagicAbsorb：EPF 上限 20，最高減傷 80%)。 */
	public static double damageAfterProtection(double damage, int epf) {
		if (damage <= 0) return 0;
		int clamped = Math.clamp(epf, 0, Protection.MAX_EPF);
		return damage * (1.0 - clamped / 25.0);
	}

	/** 26.3 data/minecraft/enchantment/sharpness.json：1 級 +1.0，每升 1 級再 +0.5({@code 0.5 * level + 0.5})。 */
	public static double sharpnessBonus(int level) {
		return level <= 0 ? 0 : 0.5 * level + 0.5;
	}

	/**
	 * 怪拿附魔弓射出的一箭傷害(難度調整前)。26.3 javap AbstractArrow.onHitEntity + data/minecraft/enchantment/power.json：
	 * 力量每級在基礎傷害上加 {@code 1.0 + 0.5 * (level - 1)}，乘上速度 1.6 後取 ceil。
	 */
	public static double bowHit(int powerLevel) {
		if (powerLevel <= 0) return ARROW_HIT;
		return Math.ceil(1.6 * (2.22 + 0.5 * powerLevel + 0.5));
	}

	/**
	 * 一下傷害(難度調整前)：扣護甲的部分和不扣護甲的部分(魔法、音爆)。怪造成的傷害全都照難度調整
	 * (傷害類型的 scaling 是 when_caused_by_living_non_player 或 always，26.3 data/minecraft/damage_type)。
	 */
	public record Hit(double armored, double unarmored) {
		static final Hit NONE = new Hit(0, 0);
	}

	/** 沒列在表裡的近戰怪當殭屍(3 點)，射手當骷髏(一箭 4 點)。 */
	private static final Hit DEFAULT_MELEE = new Hit(3, 0), DEFAULT_RANGED = new Hit(ARROW_HIT, 0);

	/**
	 * 近戰一下(普通難度、難度調整前)。26.3 javap：攻擊屬性(createAttributes，沒寫的用預設 2)+ 生成時拿的武器
	 * (武器 = 工具基礎值 + 材質加成)：
	 * <ul>
	 *   <li>殭屍、屍殼、殭屍村民、溺屍 3；蜘蛛、洞穴蜘蛛 2(預設值)；蠹魚 1；終界蟎 2；終界使者 7。</li>
	 *   <li>史萊姆：攻擊 = 大小，自然生成最大 4(AbstractCubeMob.setSpawnSize：1 &lt;&lt; 最多 2)，取 4；最小的(大小 1)不會傷人。
	 *       岩漿怪：大小 + 2(MagmaCube.getAttackDamage)，取 6。</li>
	 *   <li>豬布林、殭屍化豬布林 5 + 金劍 3 = 8；豬布林蠻兵 7 + 金斧 6 = 13；衛道士 5 + 鐵斧 8 = 13。</li>
	 *   <li>疣豬獸、殭屍疣豬獸：每下 3 + nextInt(6)，平均 5.5；鐵魔像：7.5 + nextInt(15)，平均 14.5。</li>
	 *   <li>凋零骷髏 4(finalizeSpawn)+ 石劍 4 = 8(另給凋零，見 {@link #WITHER_SKELETON_WITHER})；劫毀獸 12。</li>
	 *   <li>狼 4、蜜蜂 2、北極熊 6、夜魅 6 + 大小(自然生成 0)、惱鬼 4 + 鐵劍 5 = 9、烈焰使者 6(2 格內才近戰)、嘎枝 3、伏守者 30。</li>
	 * </ul>
	 * 苦力怕不近戰，照 {@link Hazards#explosionDamage} 的爆炸範圍躲開，不算進停手線。
	 */
	public static Hit melee(String id) {
		if (id == null) return DEFAULT_MELEE;
		return switch (id) {
			case "zombie", "husk", "zombie_villager", "drowned", "creaking" -> new Hit(3, 0);
			case "spider", "cave_spider", "endermite", "bee" -> new Hit(2, 0);
			case "silverfish" -> new Hit(1, 0);
			case "enderman" -> new Hit(7, 0);
			case "slime", "wolf" -> new Hit(4, 0);
			case "magma_cube", "polar_bear", "phantom", "blaze" -> new Hit(6, 0);
			case "piglin", "zombified_piglin", "wither_skeleton" -> new Hit(8, 0);
			case "piglin_brute", "vindicator" -> new Hit(13, 0);
			case "hoglin", "zoglin" -> new Hit(5.5, 0);
			case "ravager" -> new Hit(12, 0);
			case "iron_golem" -> new Hit(14.5, 0);
			case "vex" -> new Hit(9, 0);
			case "warden" -> new Hit(30, 0);
			case "creeper" -> Hit.NONE;
			default -> DEFAULT_MELEE;
		};
	}

	/**
	 * 會拿武器的怪沒拿武器時的攻擊屬性；實際一下 = 這個 + 主手武器的攻擊加成(26.3 javap：Mob.doHurtTarget 用 ATTACK_DAMAGE 屬性，
	 * 主手武器的屬性加成算在裡面；鋒利附魔另加，這裡不算)。{@link #melee} 表裡的數字就是這個 + 生成時的預設武器：
	 * 殭屍類 3(殭屍、屍殼、殭屍村民、溺屍；有的生成時拿鐵劍 +5 或鐵鏟)、豬布林與殭屍化豬布林 5、豬布林蠻兵 7、衛道士 5、
	 * 凋零骷髏 4(finalizeSpawn)、惱鬼 4、骷髏類 2(手上不是弓時才近戰)。不拿武器的怪回傳 NaN。
	 */
	public static double armedBase(String id) {
		if (id == null) return Double.NaN;
		return switch (id) {
			case "zombie", "husk", "zombie_villager", "drowned" -> 3;
			case "piglin", "zombified_piglin", "vindicator" -> 5;
			case "piglin_brute" -> 7;
			case "wither_skeleton", "vex" -> 4;
			case "skeleton", "stray", "bogged" -> 2;
			default -> Double.NaN;
		};
	}

	/**
	 * 史萊姆、岩漿怪照實際大小的一下(26.3 javap)：Slime.setSize 把攻擊設成大小，大小 1 的(isTiny)不傷人(AbstractCubeMob.canDealDamage)；
	 * 岩漿怪 MagmaCube.getAttackDamage 再 +2，大小 1 也傷人。例：大史萊姆(4)4、中(2)2、小 0；岩漿怪 6 / 4 / 3。
	 * 不是這兩種回傳 NaN。
	 */
	public static double cubeHit(String id, int size) {
		if ("slime".equals(id)) return size <= 1 ? 0 : size;
		if ("magma_cube".equals(id)) return size + 2;
		return Double.NaN;
	}

	/**
	 * 凋零骷髏每下給的凋零：200 tick、每 40 tick 扣 1(WitherMobEffect)、第一下立刻扣，共 5 點；
	 * 凋零傷害不扣護甲，沒有造成者所以不隨難度變。停手線只算「一下」本身，凋零上身後照 {@link Dot} 算。
	 */
	public static final double WITHER_SKELETON_WITHER = 5;

	/**
	 * 遠程一下(普通難度、難度調整前)；不會遠程攻擊的回傳 {@link #DEFAULT_RANGED}(呼叫端說牠在射，就當一箭)。26.3 javap：
	 * <ul>
	 *   <li>骷髏、流髑、沼骸：一箭 4(見 {@link #ARROW_HIT})；流髑另給緩速 600 tick，沼骸另給中毒 100 tick。</li>
	 *   <li>掠奪者、豬布林的弩：怪射的箭不暴擊(CrossbowItem 只有玩家射才暴擊)、基礎 2、速度 1.6，ceil(3.2) = 4。</li>
	 *   <li>溺屍丟三叉戟 8(ThrownTrident)；烈焰使者小火球 5(SmallFireball，另外著火)；伏守者子彈 4(另給飄浮 200 tick)；
	 *       旋風人風彈 1(AbstractWindCharge)。</li>
	 *   <li>地獄幽靈：火球直接打中 6(LargeFireball)+ 威力 1 的爆炸，貼身 {@link Hazards#explosionDamage}(1, 0, 1) = 15，共 21。</li>
	 *   <li>女巫：預設丟傷害藥水(Witch：Potions.HARMING，瞬間傷害 I)，正中 (int)(1 × 6 + 0.5) = 6，魔法不扣護甲。</li>
	 *   <li>喚魔者尖牙 6(EvokerFangs，indirect_magic 不扣護甲)。</li>
	 *   <li>守衛者光束(Guardian$GuardianAttackGoal)：魔法 1(困難再 +2)不扣護甲，加攻擊 6 扣護甲；遠古守衛者魔法再 +2、攻擊 8。</li>
	 *   <li>伏守者音爆 10(sonic_boom 不扣護甲，scaling always)。</li>
	 * </ul>
	 */
	public static Hit ranged(String id, Difficulty difficulty) {
		return ranged(id, difficulty, 0);
	}

	/** 遠程一下(難度調整前)，弓手加上力量附魔等級 {@code powerLevel}。 */
	public static Hit ranged(String id, Difficulty difficulty, int powerLevel) {
		if (id == null) return DEFAULT_RANGED;
		double hardBeam = difficulty == Difficulty.HARD ? 2 : 0;
		return switch (id) {
			case "skeleton", "stray", "bogged" -> new Hit(bowHit(powerLevel), 0);
			case "pillager", "piglin", "shulker" -> new Hit(4, 0);
			case "drowned" -> new Hit(8, 0);
			case "blaze" -> new Hit(5, 0);
			case "breeze" -> new Hit(1, 0);
			case "ghast" -> new Hit(6 + Hazards.explosionDamage(Hazards.GHAST_FIREBALL_POWER, 0, 1), 0);
			case "witch", "evoker" -> new Hit(0, 6);
			case "guardian" -> new Hit(6, 1 + hardBeam);
			case "elder_guardian" -> new Hit(8, 3 + hardBeam);
			case "warden" -> new Hit(0, 10);
			default -> DEFAULT_RANGED;
		};
	}

	/** 遠程怪對應的保護附魔分類(26.3 data/minecraft/tags/damage_type)。 */
	public static DamageKind rangedDamageKind(String id) {
		if (id == null) return DamageKind.PROJECTILE;
		return switch (id) {
			case "warden" -> DamageKind.SONIC;
			case "witch", "evoker", "guardian", "elder_guardian" -> DamageKind.MAGIC;
			case "blaze" -> DamageKind.FIREBALL;
			case "ghast" -> DamageKind.EXPLOSION;
			default -> DamageKind.PROJECTILE;
		};
	}

	private static boolean defaultShieldable(String id) {
		if (id == null) return true;
		return switch (id) {
			case "witch", "evoker", "guardian", "elder_guardian", "warden", "ghast" -> false;
			default -> true;
		};
	}

	/**
	 * 周圍的一隻怪：生物 ID(不含命名空間)、離自己多遠、這時是不是在遠程攻擊(拿弓、弩、三叉戟，或本來就只會遠程)、看不看得到自己。
	 * 遠程的看得到自己就算一發；近戰的 6 格內才算一下。
	 * {@code meleeHit} 是讀到的實際近戰一下(難度調整前，扣護甲的部分；照手上武器 {@link #armedBase}、鋒利附魔或大小 {@link #cubeHit} 算)，
	 * NaN 表示照 {@link #melee} 的表。
	 * {@code powerLevel}/{@code flame} 為附魔弓的力量等級與火焰(目標無抗火時另計吃一口期間著火傷害)；{@code shieldable} 表示該遠程攻擊可被盾牌正面格擋。
	 */
	public record Foe(String id, double distance, boolean ranged, boolean seesMe, double meleeHit, int powerLevel,
		boolean flame, boolean shieldable) {
		public Foe(String id, double distance, boolean ranged, boolean seesMe) {
			this(id, distance, ranged, seesMe, Double.NaN, 0, false, ranged && defaultShieldable(id));
		}

		public Foe(String id, double distance, boolean ranged, boolean seesMe, double meleeHit) {
			this(id, distance, ranged, seesMe, meleeHit, 0, false, ranged && defaultShieldable(id));
		}

		/** 近戰這一下：讀到的實際值，沒有就照表。 */
		public Hit hit() {
			return Double.isNaN(meleeHit) ? Survival.melee(id) : new Hit(meleeHit, 0);
		}

		public static Foe melee(String id, double distance) {
			return new Foe(id, distance, false, true);
		}

		public static Foe shooter(String id, double distance) {
			return new Foe(id, distance, true, true);
		}

		public static Foe shooter(String id, double distance, boolean seesMe, int powerLevel, boolean flame, boolean shieldable) {
			return new Foe(id, distance, true, seesMe, Double.NaN, powerLevel, flame, shieldable);
		}
	}

	/**
	 * 身上正在扣血的來源。每次扣的量和間隔(26.3 javap)：
	 * <ul>
	 *   <li>中毒：每 25 &gt;&gt; 等級 tick 扣 1(PoisonMobEffect，血剩 1 就不再扣)。</li>
	 *   <li>凋零：每 40 &gt;&gt; 等級 tick 扣 1(WitherMobEffect)。</li>
	 *   <li>著火：每 20 tick 扣 1(Entity.baseTick，在岩漿裡另算)。</li>
	 *   <li>溺水：氧氣 300 tick 用完後每 20 tick 扣 2(LivingEntity：氧氣到 −20 扣 2 並歸零)。</li>
	 *   <li>凍傷：在細雪裡 140 tick 凍滿後每 40 tick 扣 1。</li>
	 *   <li>餓：飢餓 0 時每 80 tick 扣 1(FoodData.tick；簡單難度剩 10、普通剩 1 就停，困難會餓死)。</li>
	 *   <li>窒息：卡在方塊內每 tick 呼叫 hurtServer(inWall, 1.0f)，受 10 tick 無敵幀限制實際每 10 tick 扣 1(LivingEntity.baseTick / hurtServer)。</li>
	 * </ul>
	 * 這些都沒有造成者，不隨難度變，也都不扣護甲(data/minecraft/tags/damage_type/bypasses_armor)。
	 */
	public enum Bleed {
		POISON(25, 1), WITHER(40, 1), ON_FIRE(20, 1), DROWNING(20, 2), FREEZING(40, 1), STARVING(80, 1), SUFFOCATING(10, 1);

		final int period;
		final double damage;

		Bleed(int period, double damage) {
			this.period = period;
			this.damage = damage;
		}
	}

	/** 一個正在扣血的來源與等級(中毒、凋零才有等級，其他填 0)。 */
	public record Dot(Bleed kind, int amplifier) {
		/** 吃一口(32 tick)期間最多扣多少：ceil(32 / 間隔) 次。 */
		public double duringEat() {
			return duringEat(Protection.NONE);
		}

		/** 吃一口(32 tick)期間扣掉保護附魔後最多扣多少。 */
		public double duringEat(Protection prot) {
			int period = Math.max(1, kind.period >> (kind == Bleed.POISON || kind == Bleed.WITHER ? amplifier : 0));
			double raw = Math.ceil((double) EAT_TICKS / period) * kind.damage;
			DamageKind dk = kind == Bleed.ON_FIRE ? DamageKind.FIRE : DamageKind.MAGIC;
			return damageAfterProtection(raw, prot.epf(dk));
		}
	}

	/**
	 * 停手線 = 6 + 接下來會挨的幾下 + 吃一口期間持續傷害會扣的 + 預期摔落傷害，上限 14。
	 * <ul>
	 *   <li>接下來會挨的幾下：6 格內最痛的兩隻近戰怪各一下，加上看得到自己的射手最痛的兩發。</li>
	 *   <li>每一下用當前難度的傷害(26.3 Player.hurtServer：和平 0、簡單 min(÷2+1, 原值)、普通 ×1、困難 ×1.5)，
	 *       扣護甲的部分扣掉護甲，再依對應保護附魔減傷(音爆除外)。</li>
	 *   <li>盾牌折減(僅可格擋遠程)：當副手有可用未冷卻盾牌、附近無破盾斧怪、且所有可擋遠程怪落在單一安全格擋角內時，
	 *       可擋遠程傷害乘 {@link #SHIELD_DISCOUNT}；近戰、魔法/音爆、爆炸與夾擊不折減。</li>
	 *   <li>手上不死圖騰不降低停手線，維持最後一道保險。</li>
	 *   <li>龍算一隻近戰怪(不看距離)：取龍咬(扣護甲與保護)和龍息一下(不扣護甲、扣一般保護)較痛的那個。</li>
	 *   <li>苦力怕不算(照爆炸範圍躲開)。</li>
	 * </ul>
	 */
	public static double stopHp(Difficulty difficulty, int armor, double toughness, List<Foe> foes, boolean dragon, List<Dot> dots) {
		return stopHp(difficulty, armor, toughness, Protection.NONE, foes, dragon, dots, false, 0);
	}

	public static double stopHp(Difficulty difficulty, int armor, double toughness, Protection prot, List<Foe> foes,
		boolean dragon, List<Dot> dots, boolean shieldBlocksRanged, double incomingFall) {
		Protection p = prot == null ? Protection.NONE : prot;
		List<Double> melee = new ArrayList<>();
		List<Double> ranged = new ArrayList<>();
		for (Foe f : foes) {
			if ("creeper".equals(f.id())) continue;
			if (f.ranged()) {
				if (f.seesMe()) {
					double hit = taken(difficulty, ranged(f.id(), difficulty, f.powerLevel()), armor, toughness, p, rangedDamageKind(f.id()));
					if (f.flame()) hit += new Dot(Bleed.ON_FIRE, 0).duringEat(p);
					if (shieldBlocksRanged && f.shieldable()) hit *= SHIELD_DISCOUNT;
					ranged.add(hit);
				}
			} else if (f.distance() <= MELEE_RANGE) {
				melee.add(taken(difficulty, f.hit(), armor, toughness, p, DamageKind.MELEE));
			}
		}
		if (dragon) {
			double bite = taken(difficulty, new Hit(DRAGON_BITE, 0), armor, toughness, p, DamageKind.MELEE);
			double breath = damageAfterProtection(difficulty.scaledHit(BREATH_HIT), p.epf(DamageKind.MAGIC));
			melee.add(Math.max(bite, breath));
		}
		double next = top(melee, MAX_MELEE) + top(ranged, MAX_SHOOTERS);
		for (Dot d : dots) next += d.duringEat(p);
		if (incomingFall > 0) next += incomingFall;
		return Math.min(MAX_STOP_HP, BASE_STOP_HP + next);
	}

	/** 挨一下實際掉多少：照難度調整後，扣護甲的部分扣掉護甲，再加不扣護甲的部分。 */
	public static double taken(Difficulty difficulty, Hit hit, int armor, double toughness) {
		return taken(difficulty, hit, armor, toughness, Protection.NONE, DamageKind.MELEE);
	}

	/** 挨一下實際掉多少：照難度調整、扣護甲後再套用保護附魔({@link DamageKind#SONIC} 不受保護減傷)。 */
	public static double taken(Difficulty difficulty, Hit hit, int armor, double toughness, Protection prot, DamageKind kind) {
		double raw = CombatPolicy.damageAfterArmor(difficulty.scaledHit(hit.armored()), armor, toughness)
			+ difficulty.scaledHit(hit.unarmored());
		return damageAfterProtection(raw, (prot == null ? Protection.NONE : prot).epf(kind));
	}

	private static double top(List<Double> hits, int n) {
		hits.sort(Comparator.reverseOrder());
		double sum = 0;
		for (int i = 0; i < Math.min(n, hits.size()); i++) sum += hits.get(i);
		return sum;
	}

	/** 回來線 = 停手線 + 6(最多 20)。 */
	public static double recoverHp(double stopHp) {
		return Math.min(20, stopHp + RECOVER_GAP);
	}

	/** 停手回血中嗎：沒在回血時血 ≤ 停手線開始；回血中要回到 ≥ 回來線才結束。血量含吸收的黃心。 */
	public static boolean resting(boolean wasResting, double hp, double stopHp) {
		return wasResting ? hp < recoverHp(stopHp) : hp <= stopHp;
	}

	// ---- 5.2 逃或打 ----

	/** 近戰怪在這麼近(格)以內才看跑不跑得掉。 */
	public static final double OUTRUN_RANGE = 8;
	/**
	 * 自己在一般地面(摩擦 0.6)上每 tick 走多遠。26.3 javap：玩家移動速度 0.1(Player)，衝刺 ×1.3(SPEED_MODIFIER_SPRINTING
	 * +0.3 ADD_MULTIPLIED_TOTAL)；地面加速 = 速度 × 0.21600002 / 摩擦³(LivingEntity.getFrictionInfluencedSpeed)，
	 * 每 tick 速度乘 摩擦 × 0.91 = 0.546，輸入乘 0.98(LocalPlayer)：穩定後每 tick 走 0.98 × 速度 / (1 − 0.546)。
	 * 走路 0.2159、衝刺 0.2806。
	 */
	public static final double WALK_SPEED = 0.98 * 0.1 / (1 - 0.6 * 0.91), SPRINT_SPEED = WALK_SPEED * 1.3;
	/** 對方速度到自己的 90% 就算跑不掉。 */
	public static final double OUTRUN_RATIO = 0.9;
	/** 飢餓到這裡(含)以下不能衝刺(26.3 javap：FoodData.hasEnoughFood 是飢餓 &gt; 6)。 */
	public static final int SPRINT_MIN_HUNGER = 6;

	/** 一隻近戰怪：離自己多遠、地面速度(格/tick)、會不會瞬移(終界使者)。 */
	public record Chaser(double distance, double groundSpeed, boolean teleports) {
	}

	/** 飢餓 &gt; 6 才能衝刺。 */
	public static boolean canSprint(int hunger) {
		return hunger > SPRINT_MIN_HUNGER;
	}

	/** 26.3 MobEffects.SLOWNESS：每級對移動速度施加 −15%(ADD_MULTIPLIED_TOTAL)。 */
	public static double slownessFactor(int amplifier) {
		return amplifier < 0 ? 1.0 : Math.max(0.0, 1.0 - 0.15 * (amplifier + 1));
	}

	/** 跑不掉的速度門檻：能衝刺時 0.9 × 0.2806 = 0.2525 格/tick，不能衝刺時 0.9 × 0.2159 = 0.1943。 */
	public static double outrunSpeed(boolean canSprint) {
		return outrunSpeed(canSprint, 1.0);
	}

	/** 同上，另乘自身移動速度倍率(緩速、迅捷等效果)。 */
	public static double outrunSpeed(boolean canSprint, double speedMultiplier) {
		return OUTRUN_RATIO * (canSprint ? SPRINT_SPEED : WALK_SPEED) * Math.max(0.0, speedMultiplier);
	}

	/**
	 * 跑不掉：8 格內有地面速度 ≥ 自己 90% 的近戰怪，或會瞬移的終界使者。
	 * 跑不掉就不逃，原地打、舉盾，邊打邊找空檔吃；其他情況才跑開。
	 */
	public static boolean cannotOutrun(List<Chaser> chasers, boolean canSprint) {
		return cannotOutrun(chasers, canSprint, 1.0);
	}

	/** 同上，另帶自身移動速度倍率({@link #slownessFactor} 或實際移動速度屬性倍率)。 */
	public static boolean cannotOutrun(List<Chaser> chasers, boolean canSprint, double speedMultiplier) {
		return cannotOutrunIndex(chasers, canSprint, speedMultiplier) >= 0;
	}

	/** 回傳最近一隻跑不掉追兵在 {@code chasers} 中的索引；全部跑得掉時回傳 -1。 */
	public static int cannotOutrunIndex(List<Chaser> chasers, boolean canSprint, double speedMultiplier) {
		double limit = outrunSpeed(canSprint, speedMultiplier);
		int best = -1;
		double bestDist = Double.MAX_VALUE;
		for (int i = 0; i < chasers.size(); i++) {
			Chaser c = chasers.get(i);
			if (c.distance() <= OUTRUN_RANGE && (c.teleports() || c.groundSpeed() >= limit) && c.distance() < bestDist) {
				best = i;
				bestDist = c.distance();
			}
		}
		return best;
	}

	// ---- 5.3 吃什麼 ----

	/**
	 * 不吃的食物(物品 ID，不含命名空間)；飢餓 ≤ 6 時腐肉例外。26.3 javap(Consumables)：腐肉 80% 飢餓 30 秒、
	 * 蜘蛛眼中毒 5 秒、毒馬鈴薯 60% 中毒 5 秒、河豚中毒 II 60 秒 + 飢餓 III 15 秒 + 噁心、歌萊果亂傳送、可疑的燉湯效果不定。
	 * 生雞肉(30% 飢餓 30 秒)只扣飢餓度，不扣血，照一般食物(營養 2，很少被挑到)。
	 */
	public static final Set<String> BAD_FOOD =
		Set.of("rotten_flesh", "spider_eye", "poisonous_potato", "pufferfish", "chorus_fruit", "suspicious_stew");
	/** 金蘋果：附魔的先吃。 */
	public static final List<String> GOLDEN_APPLES = List.of("enchanted_golden_apple", "golden_apple");
	/** 牛奶：清掉身上所有效果(26.3 javap：ClearAllStatusEffectsConsumeEffect)，連回血、吸收、抗火也清掉。不是食物，營養 0。 */
	public static final String MILK = "milk_bucket";
	/** 蜂蜜瓶：營養 6、飽了也能喝、解中毒(26.3 javap：Foods.HONEY_BOTTLE alwaysEdible，RemoveStatusEffects POISON)。 */
	public static final String HONEY = "honey_bottle";
	/** 飢餓度到這裡(含)以下，腐肉也吃。 */
	public static final int ROTTEN_FLESH_HUNGER = 6;

	/** 背包裡的一種食物(或牛奶)：物品 ID(不含命名空間)和營養值。 */
	public record Food(String id, int nutrition) {
	}

	/** 身上跟吃東西有關的效果。 */
	public enum Status {REGENERATING, POISONED, WITHERED}

	/**
	 * 挑要吃(喝)的；沒有可吃的回傳 null。
	 * <ol>
	 *   <li>血 ≤ 停手線而且沒在回血：金蘋果優先(飽了也能吃)。</li>
	 *   <li>血 ≤ 停手線、凋零中、沒在回血、沒有金蘋果：喝牛奶(凋零會扣到死；牛奶也清掉其他效果)。</li>
	 *   <li>中毒：喝蜂蜜瓶(飽了也能喝)。</li>
	 *   <li>其他時候：飢餓 &lt; 20 才吃，挑營養最高的(一樣高取先列的)；金蘋果、牛奶不算一般食物。</li>
	 *   <li>{@link #BAD_FOOD} 不吃；飢餓 ≤ 6 時腐肉可以吃。</li>
	 * </ol>
	 *
	 * @param hp 血量，含吸收的黃心
	 */
	public static Food pickFood(List<Food> foods, double hp, double stopHp, int hunger, Set<Status> status) {
		boolean low = hp <= stopHp && !status.contains(Status.REGENERATING);
		if (low) {
			for (String apple : GOLDEN_APPLES) {
				Food f = find(foods, apple);
				if (f != null) return f;
			}
			if (status.contains(Status.WITHERED) && find(foods, MILK) != null) return find(foods, MILK);
		}
		if (status.contains(Status.POISONED) && find(foods, HONEY) != null) return find(foods, HONEY);
		if (hunger >= 20) return null;
		Food best = null;
		for (Food f : foods) {
			if (GOLDEN_APPLES.contains(f.id()) || f.id().equals(MILK)) continue;
			if (BAD_FOOD.contains(f.id()) && !(f.id().equals("rotten_flesh") && hunger <= ROTTEN_FLESH_HUNGER)) continue;
			if (best == null || f.nutrition() > best.nutrition()) best = f;
		}
		return best;
	}

	private static Food find(List<Food> foods, String id) {
		for (Food f : foods) if (f.id().equals(id)) return f;
		return null;
	}
}
