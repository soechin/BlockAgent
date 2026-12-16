package blockagent.core.entity;

import blockagent.core.Survival;
import blockagent.core.Survival.DamageKind;
import blockagent.core.Survival.Hit;
import blockagent.core.combat.Fighter.Difficulty;
import blockagent.core.entity.MobFacts.Kind;
import blockagent.core.entity.MobFacts.Ranged;
import blockagent.core.world.Hazards;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 生物的知識表：一種一列，數值都是 26.3 原版(javap)。沒列的種類用 {@link #DEFAULT}。
 * 讀客戶端實體的地方(手上武器、當下狀態)在 {@code game/scan/Threats}，這裡只放種類固定的特性。
 */
public final class MobTable {
	private MobTable() {
	}

	/** 一般怪物在這個距離內才打得到人(骷髏 15 格)。 */
	public static final double DEFAULT_RANGE = 16;

	/** 射程最遠的怪(地獄幽靈)打得到人的距離：{@link MobFacts#attackRange} 的最大值。 */
	public static final double MAX_RANGE;

	private static final Map<String, MobFacts> ROWS = new LinkedHashMap<>();
	private static final List<Row> BUILDING = new ArrayList<>();

	/** 沒列在表裡的：近戰當殭屍(3 點)，呼叫端說牠在射就當骷髏(一箭 {@link Survival#ARROW_HIT})。 */
	public static final MobFacts DEFAULT = new Row("").facts();

	static {
		// ---- 殭屍類：攻擊屬性 3(Zombie.createAttributes)；有的生成時拿鐵劍或鐵鏟，實際一下照手上武器算 ----
		row("zombie").melee(3).armedBase(3);
		row("husk").melee(3).armedBase(3);
		row("zombie_villager").melee(3).armedBase(3);
		// 溺屍：拿三叉戟時會丟(Drowned.performRangedAttack)，ThrownTrident 一下 8
		row("drowned").melee(3).armedBase(3).throwsTrident().ranged(8);
		// 殭屍化豬布林：攻擊屬性 5 + 金劍 3 = 8；NeutralMob，不惹不打
		row("zombified_piglin").neutral().melee(8).armedBase(5);

		// ---- 骷髏類：一箭 4(力量附魔另加，見 Survival.bowHit)；手上不是弓時近戰，攻擊屬性 2 ----
		row("skeleton").armedBase(2).bow();
		// 流髑的箭另給緩速 600 tick
		row("stray").armedBase(2).bow();
		// 沼骸的箭另給中毒 100 tick
		row("bogged").armedBase(2).bow();
		// 旱骸的箭另給虛弱 600 tick(Parched.getArrow)；屬性只改了血量，生成時一樣拿弓(AbstractSkeleton.populateDefaultEquipmentSlots)
		row("parched").armedBase(2).bow();
		// 凋零骷髏：攻擊屬性 4(finalizeSpawn)+ 石劍 4 = 8，另給凋零(Survival.WITHER_SKELETON_WITHER)
		row("wither_skeleton").melee(8).armedBase(4);

		// ---- 蜘蛛與小型怪 ----
		// 蜘蛛、洞穴蜘蛛：攻擊屬性用預設 2；暗處才主動攻擊，當中立
		row("spider").neutral().melee(2);
		row("cave_spider").neutral().melee(2);
		row("endermite").melee(2);
		row("silverfish").melee(1);
		// 苦力怕不近戰，照 Hazards.explosionDamage 的爆炸範圍躲開，不算進停手線
		row("creeper").exploder().melee(0);
		// 終界使者：攻擊 7；NeutralMob，會瞬移所以跑不掉
		row("enderman").neutral().teleports().melee(7);
		// 嘎枝：攻擊 3；有沒有綁嘎枝之心是當下狀態，不在表裡
		row("creaking").melee(3);

		// ---- 方塊怪：碰到就打(AbstractCubeMob.playerTouch)，不揮手、沒有出手冷卻；實際一下照大小(Survival.cubeHit) ----
		// 史萊姆：攻擊 = 大小，自然生成最大 4
		row("slime").bodySlams().melee(4);
		// 岩漿怪：大小 + 2(MagmaCube.getAttackDamage)，取 6
		row("magma_cube").bodySlams().melee(6);

		// ---- 豬布林 ----
		// 豬布林：攻擊屬性 5 + 金劍 3 = 8；弩箭不暴擊，ceil(2 × 1.6) = 4。成體看到沒穿金甲的玩家才敵對(PiglinAi.isWearingSafeArmor)
		row("piglin").neutral().pacifiedByGoldArmor().melee(8).armedBase(5).ranged(4);
		// 豬布林蠻兵：攻擊屬性 7 + 金斧 6 = 13
		row("piglin_brute").melee(13).armedBase(7);
		// 疣豬獸、殭屍疣豬獸：每下 3 + nextInt(6)，平均 5.5
		row("hoglin").melee(5.5);
		row("zoglin").melee(5.5);

		// ---- 災厄村民 ----
		// 衛道士：攻擊屬性 5 + 鐵斧 8 = 13
		row("vindicator").melee(13).armedBase(5);
		// 掠奪者的弩：同豬布林，一箭 4
		row("pillager").ranged(4);
		// 喚魔者：尖牙 6(EvokerFangs，indirect_magic 不扣護甲、bypasses_shield)
		row("evoker").innateRanged().shieldCannotBlock().rangedMagic(6);
		// 幻術師(生存模式不會自然生成)：沿用預設
		row("illusioner");
		row("ravager").melee(12);
		// 惱鬼：攻擊屬性 4 + 鐵劍 5 = 9
		row("vex").flying().melee(9).armedBase(4);
		// 女巫：預設丟傷害藥水(瞬間傷害 I)，正中 (int)(1 × 6 + 0.5) = 6，魔法不扣護甲；盾擋不住藥水效果
		row("witch").innateRanged().shieldCannotBlock().rangedMagic(6);

		// ---- 天生遠程 ----
		// 烈焰使者：跟隨距離 48 格內就會射；小火球 5(SmallFireball，另外著火)，2 格內近戰 6
		row("blaze").range(48).innateRanged().flying().melee(6).ranged(5).rangedDamageKind(DamageKind.FIREBALL);
		// 旋風人：24 格；風彈 1(AbstractWindCharge)
		row("breeze").range(24).innateRanged().leaps().ranged(1);
		// 界伏蚌：20 格；子彈 4(另給飄浮 200 tick)，盾擋得住
		row("shulker").range(20).innateRanged().ranged(4);
		// 地獄幽靈：64 格；火球直接打中 6(LargeFireball)+ 威力 1 的爆炸，貼身共 21。沒有弓時避開，有弓時對射
		row("ghast").avoid().answerableWithBow().range(64).innateRanged().flying()
			.ranged(6 + Hazards.explosionDamage(Hazards.GHAST_FIREBALL_POWER, 0, 1)).rangedDamageKind(DamageKind.EXPLOSION).rangedUnshieldable();
		// 深海守衛的光束(Guardian$GuardianAttackGoal)：攻擊 6 扣護甲，加魔法 1(困難再 +2)不扣護甲；魔法傷害 bypasses_shield
		row("guardian").innateRanged().shieldCannotBlock().beam(6, 1);
		// 遠古深海守衛：攻擊 8、魔法再 +2
		row("elder_guardian").innateRanged().shieldCannotBlock().beam(8, 3);
		// 夜魅：攻擊 6 + 大小(自然生成 0)
		row("phantom").flying().melee(6);

		// ---- 打不贏的 ----
		// 伏守者：近戰 30；音爆 10(sonic_boom 不扣護甲)
		row("warden").avoid().melee(30).ranged(new Hit(0, 10), DamageKind.SONIC).rangedUnshieldable();
		row("wither").avoid();
		// 終界龍會飛、會衝，跑也沒用：不算威脅，只由 hunt(target=ender_dragon) 處理
		row("ender_dragon").avoid().huntOnly();
		// ---- 原版歸在怪物類別、數值尚未個別查證的：沿用預設 ----
		row("giant");
		row("camel_husk");
		row("sulfur_cube");
		row("zombie_horse");
		row("zombie_nautilus");

		// ---- 不是敵對生物，被惹毛或打過自己時才算 ----
		// 鐵魔像：7.5 + nextInt(15)，平均 14.5
		row("iron_golem").melee(14.5);
		row("wolf").melee(4);
		row("bee").melee(2);
		row("polar_bear").melee(6);

		double farthest = DEFAULT_RANGE;
		for (Row row : BUILDING) {
			ROWS.put(row.id, row.facts());
			farthest = Math.max(farthest, row.attackRange);
		}
		MAX_RANGE = farthest;
		BUILDING.clear();
	}

	/** 這種生物的特性；不認得的(含 null)回傳 {@link #DEFAULT}。 */
	public static MobFacts of(String id) {
		return id == null ? DEFAULT : ROWS.getOrDefault(id, DEFAULT);
	}

	/** 表裡有列的生物 ID。 */
	public static Set<String> ids() {
		return Collections.unmodifiableSet(ROWS.keySet());
	}

	private static Row row(String id) {
		Row row = new Row(id);
		BUILDING.add(row);
		return row;
	}

	/** 填一列用。 */
	private static final class Row {
		private final String id;
		private Kind kind = Kind.NORMAL;
		private double attackRange = DEFAULT_RANGE;
		private boolean innateRanged;
		private boolean answerableWithBow;
		private boolean shieldBlocks = true;
		private boolean flying;
		private boolean leaps;
		private boolean bodySlams;
		private boolean throwsTrident;
		private boolean pacifiedByGoldArmor;
		private boolean teleports;
		private boolean huntOnly;
		private Hit melee = new Hit(3, 0);
		private double armedBase = Double.NaN;
		private Ranged ranged = (_, _) -> new Hit(Survival.ARROW_HIT, 0);
		private DamageKind rangedDamageKind = DamageKind.PROJECTILE;
		private boolean rangedShieldable = true;

		Row(String id) {
			this.id = id;
		}

		MobFacts facts() {
			return new MobFacts(id, kind, attackRange, innateRanged, answerableWithBow, shieldBlocks, flying, leaps, bodySlams, throwsTrident,
				pacifiedByGoldArmor, teleports, huntOnly, melee, armedBase, ranged, rangedDamageKind, rangedShieldable);
		}

		Row neutral() {
			kind = Kind.NEUTRAL;
			return this;
		}

		Row exploder() {
			kind = Kind.EXPLODER;
			return this;
		}

		Row avoid() {
			kind = Kind.AVOID;
			return this;
		}

		Row range(double blocks) {
			attackRange = blocks;
			return this;
		}

		Row innateRanged() {
			innateRanged = true;
			return this;
		}

		Row answerableWithBow() {
			answerableWithBow = true;
			return this;
		}

		/** 盾擋不住牠的遠程攻擊；估停手線時也不算擋得住。 */
		Row shieldCannotBlock() {
			shieldBlocks = false;
			rangedShieldable = false;
			return this;
		}

		/** 只在估停手線時不算擋得住(舉盾的判斷另看 {@link MobFacts#shieldBlocks})。 */
		Row rangedUnshieldable() {
			rangedShieldable = false;
			return this;
		}

		Row flying() {
			flying = true;
			return this;
		}

		Row leaps() {
			leaps = true;
			return this;
		}

		Row bodySlams() {
			bodySlams = true;
			return this;
		}

		Row throwsTrident() {
			throwsTrident = true;
			return this;
		}

		Row pacifiedByGoldArmor() {
			pacifiedByGoldArmor = true;
			return this;
		}

		Row teleports() {
			teleports = true;
			return this;
		}

		Row huntOnly() {
			huntOnly = true;
			return this;
		}

		Row melee(double armored) {
			melee = new Hit(armored, 0);
			return this;
		}

		Row armedBase(double attribute) {
			armedBase = attribute;
			return this;
		}

		/** 扣護甲的遠程一下。 */
		Row ranged(double armored) {
			return ranged(new Hit(armored, 0), DamageKind.PROJECTILE);
		}

		Row ranged(Hit hit, DamageKind kindOfDamage) {
			ranged = (_, _) -> hit;
			rangedDamageKind = kindOfDamage;
			return this;
		}

		/** 不扣護甲的魔法一下。 */
		Row rangedMagic(double unarmored) {
			return ranged(new Hit(0, unarmored), DamageKind.MAGIC);
		}

		/** 弓箭：隨力量附魔等級加傷害。 */
		Row bow() {
			ranged = (_, power) -> new Hit(Survival.bowHit(power), 0);
			return this;
		}

		/** 守衛者光束：扣護甲的攻擊加不扣護甲的魔法，困難難度魔法再 +2。 */
		Row beam(double armored, double magic) {
			ranged = (difficulty, _) -> new Hit(armored, magic + (difficulty == Difficulty.HARD ? 2 : 0));
			rangedDamageKind = DamageKind.MAGIC;
			return this;
		}

		Row rangedDamageKind(DamageKind kindOfDamage) {
			rangedDamageKind = kindOfDamage;
			return this;
		}
	}
}
