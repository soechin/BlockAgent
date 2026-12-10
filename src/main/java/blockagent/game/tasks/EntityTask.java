package blockagent.game.tasks;

import blockagent.game.world.TaskPolicy;
import blockagent.core.nav.PathRules;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import blockagent.game.Agent;
import blockagent.game.act.UseEntity;
import blockagent.game.step.Step;
import blockagent.game.step.WalkToEntity;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;

/** 先走到生物或載具旁邊，再對它按右鍵的任務(use_on_entity、mount、barter、trade)共用的目標、走近與互動。 */
public abstract class EntityTask extends Task {
	protected final Entity target;
	protected final String targetName;

	protected EntityTask(Agent agent, String name, Entity target) {
		super(agent, name);
		this.target = target;
		this.targetName = BuiltInRegistries.ENTITY_TYPE.getKey(target.getType()).getPath() + " id=" + target.getId();
	}

	/** 目標在遊戲語言裡的名稱(給 HUD)；targetName 是給 AI 的 ID，不能換。 */
	protected String hudName() {
		return target.getName().getString();
	}

	/** 走近生物只用走的：不墊方塊翻過柵欄、不挖開圍欄或牆。 */
	@Override
	protected TaskPolicy.Builder declare() {
		return super.declare().path(PathRules.FREE.walkOnly());
	}

	/** 目標還在嗎。 */
	protected boolean present(Minecraft mc) {
		return WalkToEntity.present(mc, target);
	}

	/** 走到碰得到目標的地方；牠不見了就以 NOT_FOUND 失敗。 */
	protected Step approach() {
		return new WalkToEntity(this, target, mc -> UseEntity.inReach(mc.player, target),
			_ -> Outcome.unmet(ErrorCode.NOT_FOUND, targetName + " is no longer nearby"));
	}

	/** 對目標按右鍵的動作，由任務接著指定手上拿什麼、憑什麼算成功。 */
	protected UseEntity use() {
		return new UseEntity(agent.guard, agent.hands, target);
	}
}
