package blockagent.core.nav;

/**
 * 導航穿過自己點開的木門或柵欄門之後，要不要回頭把它關上(純邏輯，不碰 Minecraft 類別)。
 *
 * <p>只關這一趟自己從關著點成開著的那一扇(雙門只記點到的那一扇；原版 26.3 javap {@code DoorBlock.useWithoutItem}
 * 只切換被點的那扇門的 {@code OPEN}，不連動旁邊的門)。本來就開著、壓力板或紅石開的、鐵門都不關。
 * 關門是順手的事：不走回頭路、不重試，關不成也不讓這一趟重算或失敗。
 */
public final class DoorClosing {
	/**
	 * 關著的柵欄門碰撞箱的高度(格)：原版 26.3 javap {@code FenceGateBlock.SHAPE_COLLISION} 是
	 * {@code Block.column(16, 4, 0, 24)}，高 24/16 格。生物在這段高度內的門格裡就不關。
	 */
	public static final double GATE_HEIGHT = 1.5;
	/** 門是上下兩格高的方塊(原版 {@code DoorBlock.HALF})，門板占滿這兩格高。 */
	public static final double DOOR_HEIGHT = 2.0;

	private DoorClosing() {
	}

	/** 這一 tick 對一扇記下的門怎麼做。 */
	public enum Verdict {
		/** 停下來回頭點門。 */
		CLOSE,
		/** 先記著，下一 tick 再看(還沒穿過、門口有生物、手或腳正忙)。 */
		WAIT,
		/** 不關了，忘掉這扇門。 */
		DROP
	}

	/**
	 * 判斷用的事實。
	 *
	 * @param rulesClose     走路的一方准導航關門({@link PathRules#closesDoors})
	 * @param taskWalk       這一趟是任務走的；反射(逃命、自衛)走的不關
	 * @param leading        牽著拴繩動物：關門會把牠關在另一邊
	 * @param stillOpen      門還在、還是同一種門、還開著；被別人關上或拆掉就不動
	 * @param inReach        人還搆得到門；走遠了就算了，不走回頭路
	 * @param selfInDoorway  自己的身體碰到門關上後門板會在的地方(還沒穿過，或剛穿過還貼著)：關下去會把自己卡在門板裡
	 * @param othersInDoorway 門格(高 {@link #GATE_HEIGHT} 或 {@link #DOOR_HEIGHT})裡有別的玩家或生物
	 * @param routeReenters  剩下的路線還要再穿過這扇門
	 * @param steady         站在地上、當下這一步可以停、要用的通道沒被別人拿著
	 * @param arriving       已經到了目的地：等不了，現在關不成就不關
	 */
	public record Facts(boolean rulesClose, boolean taskWalk, boolean leading, boolean stillOpen, boolean inReach,
						boolean selfInDoorway, boolean othersInDoorway, boolean routeReenters, boolean steady,
						boolean arriving) {
	}

	/** 怎麼做與為什麼(記進行動紀錄)；{@link Verdict#CLOSE} 時 {@code why} 是空字串。 */
	public record Decision(Verdict verdict, String why) {
		static Decision drop(String why) {
			return new Decision(Verdict.DROP, why);
		}
	}

	public static Decision decide(Facts f) {
		if (!f.rulesClose()) return Decision.drop("rules_keep_doors");
		if (!f.taskWalk()) return Decision.drop("not_task_walk");
		if (f.leading()) return Decision.drop("leading_animal");
		if (!f.stillOpen()) return Decision.drop("not_open");
		if (!f.inReach()) return Decision.drop("out_of_reach");
		String notYet = f.selfInDoorway() ? "self_in_doorway"
			: f.othersInDoorway() ? "doorway_occupied"
			: f.routeReenters() ? "route_reenters"
			: !f.steady() ? "not_steady" : null;
		if (notYet == null) return new Decision(Verdict.CLOSE, "");
		return new Decision(f.arriving() ? Verdict.DROP : Verdict.WAIT, notYet);
	}
}
