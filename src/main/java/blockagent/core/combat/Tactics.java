package blockagent.core.combat;

/**
 * 戰鬥每個 tick 的動作優先序：由上往下，第一個「現在可以」的就去做；做了卻沒有結果(例如只是改了狀態)就接著往下問。
 * 主動狩獵、自衛、撤退與龍戰都照這一張表，各自回答自己會的動作「可不可以」；先後順序只寫在這裡。
 */
public final class Tactics {
	/** 候選動作，宣告的順序就是優先序：保命的在前，進攻的在後。 */
	public enum Move {
		/** 苦力怕快爆了：來得及就跑出爆炸範圍，來不及就面向牠舉盾。比什麼都急。 */
		AVOID_BLAST,
		/** 站的地方有危險(火、龍息、龍的身體)：打滅或走出去。 */
		HANDLE_HAZARD,
		/** 血到停手線又跑不掉：找空檔吃；龍戰是退到一旁吃到回來線。 */
		EAT,
		/** 打得回去的投射物飛進攻擊距離：打回去。 */
		DEFLECT,
		/** 盾擋不住的攻擊(深海守衛的雷射、尖牙、龍的衝撞與火球)：躲開。 */
		DODGE_UNBLOCKABLE,
		/** 目標潛在深水裡，砍不到也射不到：不追了。 */
		LEAVE_SUBMERGED,
		/** 箭閃得開：側移閃開，不停下來舉盾。 */
		DODGE_SHOT,
		/** 遠程攻擊與近戰怪前後腳到：挑一個兩邊都擋得住的朝向舉盾。 */
		SHIELD_BOTH,
		/** 別的近戰怪先貼上來：改打牠。 */
		SWITCH_FRONT,
		/** 烈焰使者在頭頂，盾擋不到：找掩體或水平拉開。 */
		LEAVE_STEEP_FIRE,
		/** 射手從兩邊夾擊，盾只擋得住一邊：來得及就躲進掩體。 */
		TAKE_COVER,
		/** 有遠程攻擊要擋：舉盾。 */
		SHIELD,
		/** 追遠程怪途中被近戰怪貼上：回頭處理牠。 */
		HANDLE_PURSUER,
		/** 脫身途中被跑不掉的怪追近：不再背對牠，回頭正面打。 */
		TURN_AND_FIGHT,
		/** 打不贏：脫身。 */
		DISENGAGE,
		/** 目標在深水裡：從岸上射。 */
		SHOOT_SUBMERGED,
		/** 照目標的種類打(近戰、遠程、苦力怕、飛的)。 */
		ENGAGE
	}

	/** 當下的局面：每個動作現在可不可以。只會照優先序由上往下各問一次，問到才算。 */
	public interface Facts {
		boolean can(Move move);
	}

	private static final Move[] ORDER = Move.values();

	private Tactics() {
	}

	/** 排在 {@code after} 之後、第一個現在可以的動作；{@code after} 是 null 從頭問起，都不行回傳 null。 */
	public static Move next(Facts facts, Move after) {
		for (int i = after == null ? 0 : after.ordinal() + 1; i < ORDER.length; i++) {
			if (facts.can(ORDER[i])) return ORDER[i];
		}
		return null;
	}
}
