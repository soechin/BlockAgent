package blockagent.game.tasks.move;

import blockagent.game.Agent;
import blockagent.game.act.Confirm;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.tasks.EntityTask;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;

/** 坐上船、礦車等載具(mount)。坐上去之後由掌舵的人決定往哪走；這一版不會自己開船。 */
public final class MountTask extends EntityTask {
	public MountTask(Agent agent, Entity target) {
		super(agent, "mount", target);
	}

	@Override
	public String describe() {
		return "坐上 " + hudName();
	}

	@Override
	public String progress() {
		return "target=" + targetName + (moves() ? " state=walking" : " state=mounting");
	}

	/** 走近 → 按右鍵 → 等自己的載具變成它；途中已經坐上去就算完成。 */
	@Override
	protected Step flow(Minecraft mc) {
		// 空手比較不會變成對載具用物品；沒有空格也照樣試
		Step ride = Steps.perform(use().preferring(ItemStack::isEmpty).until(Confirm.MOUNTED, m -> m.player.getVehicle() == target)
			.failing("right-clicking " + targetName + " had no effect (full, or not rideable)", "did not get on " + targetName + " (maybe full)"));
		return Steps.until(m -> m.player.getVehicle() == target, Steps.seq(approach(), ride));
	}

	@Override
	protected String result(Minecraft mc) {
		var driver = target.getControllingPassenger();
		return driver == null || driver == mc.player ? "" : "driver=" + driver.getName().getString();
	}
}
