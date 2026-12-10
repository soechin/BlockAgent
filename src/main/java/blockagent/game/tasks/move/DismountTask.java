package blockagent.game.tasks.move;


import blockagent.core.result.Outcome;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.act.Body;
import blockagent.game.tasks.Task;
import blockagent.game.Agent;
import blockagent.core.result.ErrorCode;
import net.minecraft.client.Minecraft;

/** 從載具下來(dismount)：跟玩家一樣按住蹲下鍵，通常一兩個 tick 就下來。 */
public final class DismountTask extends Task {
	/** 蹲下鍵最多按這麼久：下載具是伺服器收到蹲下後下一個 tick 的事，1 秒還沒下來就是下不來。 */
	private static final int MAX_TICKS = 20;

	public DismountTask(Agent agent) {
		super(agent, "dismount");
	}

	@Override
	public String describe() {
		return "從載具下來";
	}

	@Override
	public String progress() {
		return "action=sneak";
	}

	@Override
	protected void start(Minecraft mc) {
		if (mc.player.getVehicle() == null) done("note=not_riding");
	}

	/** 按住蹲下鍵直到不在載具上。 */
	@Override
	protected Step flow(Minecraft mc) {
		Step off = Wait.until(m -> m.player.getVehicle() == null).atMost(MAX_TICKS)
			.orFail(_ -> Outcome.timeout(ErrorCode.INVALID_ARGUMENT, "still riding after sneaking for 1 s"));
		return Steps.during(off, _ -> {
			agent.body.press(Body.Key.SNEAK);
			return Outcome.PENDING;
		});
	}

	@Override
	protected String result(Minecraft mc) {
		return "dismounted=true";
	}
}
