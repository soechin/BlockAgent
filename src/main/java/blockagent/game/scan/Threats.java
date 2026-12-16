package blockagent.game.scan;

import blockagent.core.combat.ThreatKind;
import blockagent.core.entity.MobFacts;
import blockagent.core.entity.MobTable;

import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.OwnableEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.animal.equine.AbstractHorse;
import net.minecraft.world.entity.monster.Blaze;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.Ghast;
import net.minecraft.world.entity.monster.Guardian;
import net.minecraft.world.entity.monster.breeze.Breeze;
import net.minecraft.world.entity.monster.creaking.Creaking;
import net.minecraft.world.entity.monster.illager.SpellcasterIllager;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 威脅分類。種類固定的特性查 {@link MobTable}；這裡只讀客戶端看得到的當下狀態(手上拿什麼、在不在拉弓、生氣沒有)，
 * 是讀實體來分類的唯一出處。
 */
public final class Threats {

	private Threats() {
	}

	/** 一般怪物在這個距離內才打得到人；更遠的見 {@link #attackRange}。 */
	public static final double DEFAULT_RANGE = MobTable.DEFAULT_RANGE;
	/** 射程最遠的怪打得到人的距離。 */
	public static final double MAX_RANGE = MobTable.MAX_RANGE;

	/** 種類對應的那一列；尋路執行緒也可能經威脅快照間接用到，所以用並行容器。 */
	private static final Map<EntityType<?>, MobFacts> FACTS = new ConcurrentHashMap<>();

	/** 這隻生物種類固定的特性。 */
	public static MobFacts facts(Entity e) {
		return FACTS.computeIfAbsent(e.getType(), type -> MobTable.of(BuiltInRegistries.ENTITY_TYPE.getKey(type).getPath()));
	}

	/** 這隻怪在多遠就打得到人。 */
	public static double attackRange(Entity e) {
		return facts(e).attackRange();
	}

	public static boolean isHostileType(Entity e) {
		return e instanceof Enemy;
	}

	/** 沒有弓的時候用的分類。有弓時，平常要避開但能對射的怪改當遠程(見 {@link #kind(Entity, boolean, Player, Entity)})。 */
	public static ThreatKind kind(Entity e) {
		return kind(e, false, null, null);
	}

	public static ThreatKind kind(Entity e, boolean haveBow, Player player, Entity attacker) {
		MobFacts facts = facts(e);
		switch (facts.kind()) {
			case EXPLODER:
				return ThreatKind.EXPLODER;
			case AVOID:
				return haveBow && facts.answerableWithBow() ? ThreatKind.RANGED : ThreatKind.AVOID;
			default:
				break;
		}
		// 綁著嘎枝之心的嘎枝打不死(原版只有破壞心臟才會死)；沒綁心臟的(生怪蛋、指令)1 血，照近戰打
		if (heartBound(e)) return ThreatKind.AVOID;
		if (facts.pacifiedByGoldArmor() && (e == attacker || angry(e)
			|| player != null && !(e instanceof LivingEntity le && le.isBaby()) && !hasPiglinSafeArmor(player))) {
			return ranged(e) ? ThreatKind.RANGED : ThreatKind.MELEE;
		}
		if (facts.kind() == MobFacts.Kind.NEUTRAL) return ThreatKind.NEUTRAL;
		return ranged(e) ? ThreatKind.RANGED : ThreatKind.MELEE;
	}

	/** 綁著嘎枝之心的嘎枝(心臟位置有同步到客戶端)。 */
	public static boolean heartBound(Entity e) {
		Creaking c = creaking(e);
		return c != null && c.isHeartBound();
	}

	/**
	 * 被玩家看著而不能動的嘎枝(javap 26.3 {@code Creaking.checkCanMove} 用 {@code isLookingAtMe}；結果存在同步給客戶端的
	 * {@code CAN_MOVE}，{@code canMove()} 讀得到)。
	 */
	public static boolean frozenByGaze(Entity e) {
		Creaking c = creaking(e);
		return c != null && !c.canMove();
	}

	private static Creaking creaking(Entity e) {
		return e instanceof Creaking c ? c : null;
	}

	/** 身上有沒有穿一件防豬布林的金甲(javap 26.3 {@code PiglinAi.isWearingSafeArmor}：任一護甲欄在 {@code PIGLIN_SAFE_ARMOR})。 */
	public static boolean hasPiglinSafeArmor(Player player) {
		for (EquipmentSlot slot : new EquipmentSlot[]{EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET}) {
			if (player.getItemBySlot(slot).is(ItemTags.PIGLIN_SAFE_ARMOR)) return true;
		}
		return false;
	}

	/** 會從遠處打人的生物：天生遠程的，或手上拿弓、弩，或拿三叉戟且會丟的。 */
	public static boolean ranged(Entity e) {
		MobFacts facts = facts(e);
		if (facts.innateRanged()) return true;
		if (e instanceof Mob m) {
			ItemStack hand = m.getMainHandItem();
			if (RangedItems.isBow(hand) || RangedItems.isCrossbow(hand)) return true;
			return facts.throwsTrident() && RangedItems.isTrident(hand);
		}
		return false;
	}

	/** 這隻遠程怪的攻擊盾牌擋得住、而且 ShieldGuard 會偵測。 */
	public static boolean shieldBlocks(Entity e) {
		return facts(e).shieldBlocks();
	}

	/** 手上的武器打中盾牌會讓盾停用(原版斧頭 5 秒)：衛道士、豬布林蠻兵這類拿斧頭的怪。 */
	public static boolean disablesShield(Entity e) {
		if (!(e instanceof LivingEntity le)) return false;
		var hand = le.getMainHandItem();
		if (hand.is(ItemTags.AXES)) return true;
		var weapon = hand.get(DataComponents.WEAPON);
		return weapon != null && weapon.disableBlockingForSeconds() > 0;
	}

	/** 會飛、走路追不到的：只在打得到時出手。 */
	public static boolean flying(Entity e) {
		return facts(e).flying();
	}

	/** 會跳到空中再落地的(旋風人)：見 {@link blockagent.core.entity.MobFacts#leaps}。 */
	public static boolean leaps(Entity e) {
		return facts(e).leaps();
	}

	/**
	 * 用身體撞人的方塊怪。盾擋下傷害 3 以上的一下扣 1 + 傷害 的耐久(盾的 item_damage)：
	 * 大岩漿怪一下 6 扣 7，盾 336 耐久擋約 48 下(貼著撞約 24 秒)就壞；擋下時牠被彈開又跳回來，也等不到「剛揮完」的空檔砍。
	 * 對牠們不舉盾，靠站位退開、冷卻好了再砍。
	 */
	public static boolean bodySlams(Entity e) {
		return facts(e).bodySlams();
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
	 * 剛打過自己的非敵對生物(鐵魔像、狼、蜜蜂等，受保護生物除外)也算，免得被打殘不會撤退。
	 * 只在指定獵殺時處理的({@link MobFacts#huntOnly})不算。
	 *
	 * @param attacker 最近打過自己的生物，可以是 null
	 */
	public static boolean isThreat(Entity e, Player player, Entity attacker) {
		if (!e.isAlive() || facts(e).huntOnly()) return false;
		if (!(e instanceof Enemy)) {
			return e == attacker && e instanceof LivingEntity && !isProtectedEntity(e);
		}
		if (kind(e, false, player, attacker) != ThreatKind.NEUTRAL) return true;
		return e == attacker || angry(e);
	}

	/** 受保護的生物：玩家、有主人的寵物、已馴服的坐騎、村民與流浪商人。不能傷害，也不當成威脅。 */
	public static boolean isProtectedEntity(Entity e) {
		if (e instanceof Player) return true;
		if (e instanceof OwnableEntity o && o.getOwnerReference() != null) return true;
		// 原版駱駝的 isTamed() 永遠是 true，連枯骸騎的駱駝屍殼也是；怪物類(駱駝屍殼、殭屍馬)沒有主人就不算寵物
		if (e instanceof AbstractHorse h && h.isTamed() && e.getType().getCategory() != MobCategory.MONSTER) return true;
		return e instanceof AbstractVillager;
	}

	/** 給 AI 看的狀態，例如「正在膨脹」；沒有特別的狀態回傳空字串。 */
	public static String state(Entity e) {
		if (e instanceof Creeper c && c.getSwellDir() > 0) return "swelling";
		if (heartBound(e)) return "heart_bound";
		if (e instanceof Enderman en && en.isCreepy()) return "angry";
		if (e instanceof LivingEntity le && le.isUsingItem() && ranged(e)) return "drawing_bow";
		if (kind(e) == ThreatKind.NEUTRAL && angry(e)) return "angry";
		return "";
	}

	/**
	 * 近戰怪打不打得到 {@code me}(原版 {@code Mob.isWithinMeleeAttackRange})：牠的碰撞箱往水平方向各加 0.83 格，
	 * 跟對方的碰撞箱重疊就打得到。是分軸比，所以斜角比正面遠(正面約 1.43 格，斜角約 2.0 格)。{@code margin} 是多留的餘裕。
	 */
	public static boolean inMeleeReach(Entity mob, Entity me, double margin) {
		double reach = mob.getBbWidth() / 2 + 0.828 + me.getBbWidth() / 2 + margin;
		return Math.abs(mob.getX() - me.getX()) <= reach && Math.abs(mob.getZ() - me.getZ()) <= reach
			&& mob.getBoundingBox().minY <= me.getBoundingBox().maxY + margin && me.getBoundingBox().minY <= mob.getBoundingBox().maxY + margin;
	}
}
