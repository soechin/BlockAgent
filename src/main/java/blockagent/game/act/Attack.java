package blockagent.game.act;

import blockagent.game.ActionLog;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.component.SwingAnimation;

import java.util.function.LongSupplier;

/**
 * 近戰出手(對實體按左鍵)的唯一出口：送出攻擊並揮手；打的是活的東西就記一筆，等伺服器的受傷封包確認({@link AttackConfirm})。
 * 要不要打、何時打、出手前的準備(視角、武器、放下盾牌)由呼叫端決定；准不准打先問守門員({@code RuleGuard.canAttack})，
 * 送出時 Mixin 還會再擋一次。只在 client thread 呼叫。
 */
public final class Attack {
	private final AttackConfirm confirm;
	private final ActionLog log;
	private final LongSupplier clock;

	public Attack(AttackConfirm confirm, ActionLog log, LongSupplier clock) {
		this.confirm = confirm;
		this.log = log;
		this.clock = clock;
	}

	/** 打 {@code target} 一下。 */
	public void strike(Minecraft mc, Entity target, ActionLog.Source source) {
		strike(mc, target, target, source);
	}

	/** 打 {@code target} 一下，受傷算在 {@code body} 身上(打龍的部位時，伺服器回的受傷封包記在龍本體)。 */
	public void strike(Minecraft mc, Entity target, Entity body, ActionLog.Source source) {
		LocalPlayer p = mc.player;
		if (body instanceof LivingEntity) confirm.recordAttack(body.getId(), clock.getAsLong(), source, log);
		mc.gameMode.attack(p, target);
		p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
	}

	/** 先把現在的視角送給伺服器再打：被打回去的投射物往伺服器收到攻擊時玩家看的方向飛。 */
	public void strikeFacing(Minecraft mc, Entity target, ActionLog.Source source) {
		LocalPlayer p = mc.player;
		p.connection.send(new ServerboundMovePlayerPacket.Rot(p.getYRot(), p.getXRot(), p.onGround(), p.horizontalCollision));
		strike(mc, target, source);
	}
}
