package blockagent.core.entity;

import blockagent.core.Survival.DamageKind;
import blockagent.core.Survival.Hit;
import blockagent.core.combat.Fighter.Difficulty;

/**
 * 一種生物固定不變的特性({@link MobTable} 的一列)。會隨當下狀態變的(生不生氣、手上拿什麼、有沒有綁心臟)不在這裡。
 *
 * @param id                 生物 ID(不含命名空間)
 * @param kind               基本的應對方式
 * @param attackRange        多遠就打得到人(格)
 * @param innateRanged       天生從遠處攻擊(不看手上武器)
 * @param answerableWithBow  平常要避開，手上有弓時改成對射
 * @param shieldBlocks       牠的遠程攻擊舉盾擋得住
 * @param flying             會飛，走路追不到
 * @param leaps              會跳到空中再落地(旋風人，原版 {@code breeze.LongJump})：在空中時往牠底下靠近，等牠落地
 * @param bodySlams          用身體撞人，沒有揮手也沒有出手冷卻
 * @param throwsTrident      手上拿三叉戟時會丟
 * @param pacifiedByGoldArmor 成體看到沒穿金甲的玩家才敵對
 * @param teleports          會瞬移，跑不掉
 * @param huntOnly           不算威脅也不自衛，只在指定獵殺時處理
 * @param melee              近戰一下(普通難度、難度調整前)
 * @param armedBase          會拿武器的怪沒拿武器時的攻擊屬性；不拿武器的是 NaN
 * @param ranged             遠程一下(難度調整前)
 * @param rangedDamageKind   遠程攻擊對應的保護附魔分類
 * @param rangedShieldable   估計停手線時，牠的遠程攻擊算不算擋得住
 */
public record MobFacts(String id, Kind kind, double attackRange, boolean innateRanged, boolean answerableWithBow, boolean shieldBlocks,
	boolean flying, boolean leaps, boolean bodySlams, boolean throwsTrident, boolean pacifiedByGoldArmor, boolean teleports, boolean huntOnly, Hit melee, double armedBase,
	Ranged ranged, DamageKind rangedDamageKind, boolean rangedShieldable) {

	/** 基本的應對方式；遠程或近戰另看 {@link #innateRanged} 與手上武器。 */
	public enum Kind {
		/** 沒有特別的應對：敵對生物照一般方式打，其他生物惹到自己才算威脅。 */
		NORMAL,
		/** 不惹牠就不打人。 */
		NEUTRAL,
		/** 會自爆。 */
		EXPLODER,
		/** 打不贏或打不死，避開。 */
		AVOID
	}

	/** 遠程一下的傷害，可能隨難度與弓的力量附魔等級變。 */
	@FunctionalInterface
	public interface Ranged {
		Hit hit(Difficulty difficulty, int powerLevel);
	}
}
