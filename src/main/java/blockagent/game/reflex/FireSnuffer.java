package blockagent.game.reflex;

import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import blockagent.game.nav.Nav;
import blockagent.game.ActionLog;
import blockagent.game.Fmt;
import blockagent.game.act.Moves;
import blockagent.game.scan.HazardScan;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;

/** 沒有反射在跑時，順手打滅腳邊或接下來路上的單格、小撮火；不中斷任務。 */
final class FireSnuffer implements Watch {
	/** 路徑上往前看幾步找擋路的小火：火要貼近了才打得到，看 2 步就夠在走進去之前打滅。 */
	private static final int FIRE_LOOKAHEAD = 2;

	private final Nav nav;
	/** 導航正在走(不管是誰叫的)：走路中不轉頭去對準火。 */
	private final BooleanSupplier walking;
	private final ActionLog log;
	private final Predicate<BlockPos> canSnuff;

	FireSnuffer(Nav nav, BooleanSupplier walking, ActionLog log, Predicate<BlockPos> canSnuff) {
		this.nav = nav;
		this.walking = walking;
		this.log = log;
		this.canSnuff = canSnuff;
	}

	@Override
	public void tick(Minecraft mc, Reflexes.Kind active) {
		LocalPlayer p = mc.player;
		if (active != null || Reflexes.invulnerable(p) || mc.level == null || p.isUsingItem()) return;
		List<BlockPos> candidates = HazardScan.allTouchingFiresExtinguishable(mc, canSnuff)
			? HazardScan.touchingFires(mc.level, p.blockPosition())
			: HazardScan.upcomingPathFires(mc, canSnuff, nav.routeAhead(FIRE_LOOKAHEAD));
		if (candidates.isEmpty()) return;
		BlockPos extinguished = Moves.extinguishOne(mc, candidates, !walking.getAsBoolean());
		if (extinguished != null) {
			log.log(ActionLog.Source.reflex, "extinguish_fire", Fmt.pos(extinguished));
		}
	}
}
