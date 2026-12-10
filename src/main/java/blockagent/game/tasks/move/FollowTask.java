package blockagent.game.tasks.move;


import blockagent.core.result.Outcome;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.step.WalkToEntity;
import blockagent.core.nav.Goal;
import blockagent.game.nav.Goals;
import blockagent.game.tasks.Task;
import blockagent.core.StuckPolicy;
import blockagent.game.Agent;
import blockagent.game.Fmt;
import blockagent.core.result.ErrorCode;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;

/**
 * 跟著一位玩家走(follow)。只在 AI 呼叫時開始，時間到、對方不見、stop、暫停或接手就停(需求 M2.5：不做自動跟隨)。
 */
public final class FollowTask extends Task {
	private static final int REPATH_INTERVAL = 20;

	private final String playerName;
	private final int distance;
	private final int maxSec;
	private double lastDistance = -1;
	/** 對方上次明顯換位置時在哪、那之後自己離他最近多近、自己上次明顯移動時在哪(判斷有沒有進展)。 */
	private BlockPos failureTarget;
	private BlockPos movementAnchor;
	private double bestDistance = Double.POSITIVE_INFINITY;
	private boolean reached;

	public FollowTask(Agent agent, String playerName, int distance, int maxSec) {
		super(agent, "follow");
		this.playerName = playerName;
		this.distance = distance;
		this.maxSec = maxSec;
	}

	@Override
	public String describe() {
		return "跟著 " + playerName + "(保持約 " + distance + " 格)";
	}

	@Override
	public String progress() {
		return "player=" + playerName + " followed=" + elapsed() / 20 + "/" + maxSec + "s" + (lastDistance < 0 ? "" : " dist=" + Math.round(lastDistance));
	}

	public static Player findPlayer(Minecraft mc, String name) {
		for (Player p : mc.level.players()) {
			if (p != mc.player && p.getName().getString().equalsIgnoreCase(name)) return p;
		}
		return null;
	}

	private boolean close(Minecraft mc, Player target) {
		return mc.player.distanceTo(target) <= distance + 1.5 && Math.abs(target.blockPosition().getY() - mc.player.blockPosition().getY()) <= 1;
	}

	private Outcome gone() {
		return Outcome.unmet(ErrorCode.NOT_FOUND, playerName + " is no longer nearby (offline, other dimension, or out of range)");
	}

	private Outcome cannotFollow(Minecraft mc, Player target) {
		BlockPos here = mc.player.blockPosition(), at = target.blockPosition();
		return Outcome.unmet(ErrorCode.PATH_BLOCKED, unreachable(here, at, at.getY() - here.getY()))
			.hint("ask the player to come closer or find stairs or another route");
	}

	/**
	 * 時間到之前：對方在跟隨距離內就站著等，離開了就往他那裡走(只認跟他差不多高的落腳處)。
	 * 一直沒有進展(見 {@link #watch})或對方不見了就失敗；時間到時曾經跟上過就算完成。
	 */
	@Override
	protected Step flow(Minecraft mc) {
		Step follow = Steps.loop(() -> {
			Minecraft m = Minecraft.getInstance();
			Player target = findPlayer(m, playerName);
			if (target == null) return Steps.result(gone());
			if (close(m, target)) {
				return Wait.until(x -> {
					Player t = findPlayer(x, playerName);
					return t == null || !close(x, t);
				});
			}
			return new WalkToEntity(this, target, x -> close(x, target), _ -> gone())
				.goal(at -> new Goal.Within(Goals.near(at, distance), (_, y, _) -> Math.abs(y - at.getY()) <= 1), REPATH_INTERVAL)
				.retargetBeyond(1);
		});
		return Steps.seq(Steps.until(_ -> elapsed() >= maxSec * 20L, Steps.during(follow, this::watch)), m -> {
			if (reached) return Outcome.OK;
			Player target = findPlayer(m, playerName);
			return target == null ? gone() : cannotFollow(m, target);
		});
	}

	/**
	 * 每 tick 記下有沒有進展：對方換了位置、自己離他更近、或自己真的在移動(繞路、爬樓梯也算，避免只因暫時沒接近就判成死路)。
	 * 沒跟上又太久沒有進展就失敗。
	 */
	private Outcome watch(Minecraft mc) {
		Player target = findPlayer(mc, playerName);
		if (target == null) return gone();
		lastDistance = mc.player.distanceTo(target);
		BlockPos at = target.blockPosition();
		BlockPos here = mc.player.blockPosition();
		boolean close = close(mc, target);
		if (close || failureTarget == null || at.distSqr(failureTarget) > 4) {
			failureTarget = at;
			bestDistance = lastDistance;
			movementAnchor = here;
			markProgress();
		} else if (lastDistance < bestDistance - 0.5) {
			bestDistance = lastDistance;
			movementAnchor = here;
			markProgress();
		} else if (here.distSqr(movementAnchor) > 4) {
			movementAnchor = here;
			markProgress();
		}
		reached |= close;
		if (!close && StuckPolicy.isStalled(StuckPolicy.Category.WALK, ticksSinceProgress())) return cannotFollow(mc, target);
		return Outcome.PENDING;
	}

	private String unreachable(BlockPos here, BlockPos there, int height) {
		return "could not get within following distance of " + playerName + "; self=" + Fmt.pos(here)
			+ " target=" + Fmt.pos(there) + " delta_y=" + height;
	}
}
