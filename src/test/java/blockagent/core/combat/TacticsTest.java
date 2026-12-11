package blockagent.core.combat;

import blockagent.core.combat.Tactics.Move;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** 動作優先序的情境表：每一列是「現在哪些動作可以」與該先做哪一個。「底線」是絕對不能錯的，其餘是偏好。 */
class TacticsTest {
	private static void expect(Move first, String what, Move... possible) {
		Set<Move> can = possible.length == 0 ? EnumSet.noneOf(Move.class) : EnumSet.copyOf(List.of(possible));
		assertEquals(first, Tactics.next(can::contains, null), what);
	}

	@Test
	void survivalComesBeforeAttacking() {
		expect(Move.AVOID_BLAST, "底線：苦力怕快爆了，有箭要擋、目標就在面前 → 先處理爆炸", Move.SHIELD, Move.ENGAGE, Move.AVOID_BLAST);
		expect(Move.AVOID_BLAST, "底線：苦力怕快爆了，手上正要吃 → 先處理爆炸", Move.EAT, Move.AVOID_BLAST);
		expect(Move.DEFLECT, "底線：火球飛到面前、又能舉盾 → 打回去(盾擋火球會被炸開)", Move.SHIELD, Move.DEFLECT, Move.ENGAGE);
		expect(Move.DODGE_UNBLOCKABLE, "底線：尖牙與箭同時來 → 先躲盾擋不住的", Move.SHIELD, Move.DODGE_UNBLOCKABLE);
		expect(Move.SHIELD, "底線：有箭要擋、目標在攻擊距離內 → 先擋", Move.ENGAGE, Move.SHIELD);
		expect(Move.DISENGAGE, "底線：打不贏 → 脫身，不再出手", Move.ENGAGE, Move.DISENGAGE);
	}

	@Test
	void preferencesAmongDefences() {
		expect(Move.HANDLE_HAZARD, "站在火裡又到了停手線 → 先離開火再吃", Move.EAT, Move.HANDLE_HAZARD);
		expect(Move.EAT, "到了停手線、有空檔，火球還沒進攻擊距離 → 吃", Move.EAT, Move.SHIELD);
		expect(Move.DODGE_SHOT, "箭閃得開 → 側移，不停下來舉盾", Move.SHIELD, Move.DODGE_SHOT);
		expect(Move.SHIELD_BOTH, "箭和近戰怪前後腳到 → 挑兩邊都擋得住的朝向，不只對著射手", Move.SHIELD, Move.SHIELD_BOTH);
		expect(Move.LEAVE_STEEP_FIRE, "烈焰使者在頭頂 → 先離開正下方，不原地舉盾", Move.SHIELD, Move.LEAVE_STEEP_FIRE);
		expect(Move.TAKE_COVER, "射手從兩邊夾擊、掩體來得及 → 躲進去，不只擋一邊", Move.SHIELD, Move.TAKE_COVER);
		expect(Move.SWITCH_FRONT, "別的近戰怪先貼上來、沒有箭迫近 → 改打牠", Move.SWITCH_FRONT, Move.SHIELD, Move.ENGAGE);
		expect(Move.TURN_AND_FIGHT, "脫身途中被跑不掉的怪追近 → 回頭打，不繼續背對牠跑", Move.DISENGAGE, Move.TURN_AND_FIGHT);
		expect(Move.SHOOT_SUBMERGED, "目標在深水裡、有弓 → 從岸上射", Move.SHOOT_SUBMERGED, Move.ENGAGE);
	}

	@Test
	void asksOnlyDownwardsAndOncePerMove() {
		List<Move> asked = new ArrayList<>();
		Tactics.Facts facts = move -> {
			asked.add(move);
			return move == Move.DEFLECT || move == Move.SHIELD;
		};
		assertEquals(Move.DEFLECT, Tactics.next(facts, null));
		assertEquals(List.of(Move.AVOID_BLAST, Move.HANDLE_HAZARD, Move.EAT, Move.DEFLECT), asked, "只問到第一個可以的為止");
		asked.clear();
		assertEquals(Move.SHIELD, Tactics.next(facts, Move.DEFLECT), "做了沒有結果就從下一個接著問");
		assertEquals(Move.DODGE_UNBLOCKABLE, asked.getFirst());
		assertNull(Tactics.next(move -> false, null), "都不行就沒有動作");
		assertNull(Tactics.next(move -> true, Move.ENGAGE));
	}
}
