package blockagent.game.combat;

import net.minecraft.core.component.DataComponents;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import net.minecraft.world.entity.monster.Blaze;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.Ghast;
import net.minecraft.world.entity.monster.Guardian;
import net.minecraft.world.entity.monster.Phantom;
import net.minecraft.world.entity.monster.Shulker;
import net.minecraft.world.entity.monster.Vex;
import net.minecraft.world.entity.monster.Witch;
import net.minecraft.world.entity.monster.breeze.Breeze;
import net.minecraft.world.entity.monster.creaking.Creaking;
import net.minecraft.world.entity.monster.cubemob.MagmaCube;
import net.minecraft.world.entity.monster.cubemob.Slime;
import net.minecraft.world.entity.monster.illager.Evoker;
import net.minecraft.world.entity.monster.illager.SpellcasterIllager;
import net.minecraft.world.entity.monster.piglin.AbstractPiglin;
import net.minecraft.world.entity.monster.piglin.Piglin;
import net.minecraft.world.entity.monster.piglin.PiglinBrute;
import net.minecraft.world.entity.monster.spider.Spider;
import net.minecraft.world.entity.monster.warden.Warden;
import net.minecraft.world.entity.monster.zombie.Drowned;
import net.minecraft.world.entity.monster.zombie.ZombifiedPiglin;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TridentItem;

/**
 * 怪物分類(docs/SPEC.md S9.1b)。只看生物的種類和客戶端看得到的狀態(手上拿什麼、在不在拉弓、生氣沒有)。
 */
public final class Threats {
	public enum Kind {
		/** 苦力怕：打一下就退，膨脹就跑。 */
		EXPLODER("exploder"),
		/** 會從遠處攻擊：衝過去近戰、拉弓時舉盾，走不近就對射或躲起來。 */
		RANGED("ranged"),
		/** 走過來咬人的：走近、冷卻滿才打。 */
		MELEE("melee"),
		/** 不惹牠就不會攻擊：牠沒生氣、也沒打過自己就不動手。 */
		NEUTRAL("neutral"),
		/** 打不過、打不死或不該打：往遠處跑。 */
		AVOID("avoid");

		public final String label;

		Kind(String label) {
			this.label = label;
		}
	}

	private Threats() {
	}

	/** 一般怪物在這個距離內才打得到人(骷髏 15 格)；更遠的見 {@link #attackRange}。 */
	public static final double DEFAULT_RANGE = 16;
	/** 射程最遠的怪(地獄幽靈)。 */
	public static final double MAX_RANGE = 64;

	/**
	 * 這隻怪在多遠就打得到人(26.3 原版數值)：地獄幽靈 64、烈焰使者 48(跟隨距離)、旋風人 24、界伏蚌 20，
	 * 其他都在 16 格內(骷髏 15、女巫和溺屍 10、掠奪者 8)。
	 */
	public static double attackRange(Entity e) {
		if (e instanceof Ghast) return 64;
		if (e instanceof Blaze) return 48;
		if (e instanceof Breeze) return 24;
		if (e instanceof Shulker) return 20;
		return DEFAULT_RANGE;
	}

	public static boolean isHostileType(Entity e) {
		return e instanceof Enemy;
	}

	/** 沒有弓的時候用的分類。有弓時，ghast 改當遠程對射(見 {@link #kind(Entity, boolean, Player, Entity)})。 */
	public static Kind kind(Entity e) {
		return kind(e, false, null, null);
	}

	public static Kind kind(Entity e, boolean haveBow, Player player, Entity attacker) {
		if (e instanceof Creeper) return Kind.EXPLODER;
		// 鐵傀儡被惹毛時照近戰打，打不打得過交給勝算(CombatPolicy.meleeThreatOf)，跟劫毀獸一樣
		if (e instanceof Warden || e instanceof WitherBoss || e instanceof EnderDragon) return Kind.AVOID;
		// 綁著嘎枝之心的嘎枝打不死(原版只有破壞心臟才會死)；沒綁心臟的(生怪蛋、指令)1 血，照近戰打
		if (heartBound(e)) return Kind.AVOID;
		if (e instanceof Ghast) return haveBow ? Kind.RANGED : Kind.AVOID;
		if (e instanceof Piglin piglin && (e == attacker || angry(e)
			|| player != null && !piglin.isBaby() && !hasPiglinSafeArmor(player))) {
			return ranged(e) ? Kind.RANGED : Kind.MELEE;
		}
		if (e instanceof Enderman || e instanceof ZombifiedPiglin || e instanceof Spider
			|| (e instanceof AbstractPiglin && !(e instanceof PiglinBrute))) {
			return Kind.NEUTRAL;
		}
		if (ranged(e)) return Kind.RANGED;
		return Kind.MELEE;
	}

	/** 綁著嘎枝之心的嘎枝(心臟位置有同步到客戶端)。 */
	public static boolean heartBound(Entity e) {
		return e instanceof Creaking c && c.isHeartBound();
	}

	/** 身上有沒有穿一件防豬布林的金甲(javap 26.3 {@code PiglinAi.isWearingSafeArmor}：任一護甲欄在 {@code PIGLIN_SAFE_ARMOR})。 */
	public static boolean hasPiglinSafeArmor(Player player) {
		for (EquipmentSlot slot : new EquipmentSlot[]{EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET}) {
			if (player.getItemBySlot(slot).is(ItemTags.PIGLIN_SAFE_ARMOR)) return true;
		}
		return false;
	}

	/** 會從遠處打人的生物：拿弓或弩、拿三叉戟的溺屍，以及女巫、烈焰使者、旋風人、界伏蚌、深海守衛、喚魔者(尖牙)。 */
	public static boolean ranged(Entity e) {
		if (e instanceof Witch || e instanceof Blaze || e instanceof Breeze || e instanceof Shulker || e instanceof Guardian || e instanceof Ghast
			|| e instanceof Evoker) {
			return true;
		}
		if (e instanceof Mob m) {
			ItemStack hand = m.getMainHandItem();
			if (hand.getItem() instanceof BowItem || hand.getItem() instanceof CrossbowItem) return true;
			return m instanceof Drowned && hand.getItem() instanceof TridentItem;
		}
		return false;
	}

	/**
	 * 這隻遠程怪的攻擊盾牌擋得住、而且 ShieldGuard 會偵測。擋不住的：女巫藥水(效果照樣中)、
	 * 深海守衛雷射和喚魔者尖牙(魔法傷害，原版 bypasses_shield)。界伏蚌子彈擋得住，擋下來也不會飄起來。
	 */
	public static boolean shieldBlocks(Entity e) {
		return !(e instanceof Witch || e instanceof Guardian || e instanceof Evoker);
	}

	/** 手上的武器打中盾牌會讓盾停用(原版斧頭 5 秒)：衛道士、豬布林獸這類拿斧頭的怪。 */
	public static boolean disablesShield(Entity e) {
		if (!(e instanceof LivingEntity le)) return false;
		var hand = le.getMainHandItem();
		if (hand.is(ItemTags.AXES)) return true;
		var weapon = hand.get(DataComponents.WEAPON);
		return weapon != null && weapon.disableBlockingForSeconds() > 0;
	}

	/** 會飛、走路追不到的：只在打得到時出手。 */
	public static boolean flying(Entity e) {
		return e instanceof Phantom || e instanceof Vex || e instanceof Ghast || e instanceof Blaze;
	}

	/**
	 * 用身體撞人的方塊怪(史萊姆、岩漿怪)。原版 26.3 {@code AbstractCubeMob.playerTouch}：碰到就打，不揮手、沒有出手冷卻，
	 * 貼著時每次無敵時間(10 tick)一過就再撞一下。盾擋下傷害 3 以上的一下扣 1 + 傷害 的耐久(盾的 item_damage)：
	 * 大岩漿怪一下 6 扣 7，盾 336 耐久擋約 48 下(貼著撞約 24 秒)就壞；擋下時牠被彈開又跳回來，也等不到「剛揮完」的空檔砍。
	 * 對牠們不舉盾，靠站位退開、冷卻好了再砍。
	 */
	public static boolean bodySlams(Entity e) {
		return e instanceof Slime || e instanceof MagmaCube;
	}

	/**
	 * 牠是不是已經衝著人來了：手臂舉起({@code isAggressive})、在拉弓、終界使者在尖叫、苦力怕在膨脹、
	 * 地獄幽靈在蓄力、烈焰使者身上冒火(蓄力)、旋風人在吸氣或射風彈、深海守衛在瞄準、喚魔者在施法。
	 */
	public static boolean angry(Entity e) {
		if (e instanceof Ghast g && g.isCharging()) return true;
		if (e instanceof Blaze b && b.isOnFire()) return true;
		if (e instanceof Breeze && (e.hasPose(Pose.SHOOTING) || e.hasPose(Pose.INHALING))) return true;
		if (e instanceof Guardian g && g.hasActiveAttackTarget()) return true;
		if (e instanceof SpellcasterIllager s && s.isCastingSpell()) return true;
		if (e instanceof Enderman en && en.isCreepy()) return true;
		if (e instanceof Creeper c && c.getSwellDir() > 0) return true;
		if (e instanceof Mob m && m.isAggressive()) return true;
		return e instanceof LivingEntity le && le.isUsingItem();
	}

	/**
	 * 算不算威脅(撤退、進食、hostile_near、尋路避怪都用這個)：敵對生物都算；中立生物要生氣了或剛打過自己才算；
	 * 剛打過自己的非敵對生物(鐵傀儡、狼、蜜蜂等，受保護生物除外)也算，免得被打殘不會撤退(P3-M3)。
	 * 終界龍不算：會飛、會衝，跑也沒用，只由 {@code hunt(target=ender_dragon)} 處理(S4.2o)。
	 *
	 * @param attacker 最近打過自己的生物，可以是 null
	 */
	public static boolean isThreat(Entity e, Player player, Entity attacker) {
		if (!e.isAlive() || e instanceof EnderDragon) return false;
		if (!(e instanceof Enemy)) {
			return e == attacker && e instanceof LivingEntity && !blockagent.game.RuleGuard.isProtectedEntity(e);
		}
		if (kind(e, false, player, attacker) != Kind.NEUTRAL) return true;
		return e == attacker || angry(e);
	}

	/** 給 AI 看的狀態，例如「正在膨脹」；沒有特別的狀態回傳空字串。 */
	public static String state(Entity e) {
		if (e instanceof Creeper c && c.getSwellDir() > 0) return "swelling";
		if (heartBound(e)) return "heart_bound";
		if (e instanceof Enderman en && en.isCreepy()) return "angry";
		if (e instanceof LivingEntity le && le.isUsingItem() && ranged(e)) return "drawing_bow";
		if (kind(e) == Kind.NEUTRAL && angry(e)) return "angry";
		return "";
	}
}
