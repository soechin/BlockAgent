package blockagent.game.reflex;

import blockagent.game.scan.RangedItems;
import blockagent.core.combat.Gaze;
import blockagent.game.ActionLog;
import blockagent.core.Session;
import blockagent.game.scan.Sense;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.List;

/**
 * 不跟終界使者對上眼(docs/SPEC.md §8)：每次送視角給伺服器前({@code LocalPlayer.sendPosition})，
 * 如果這個視角會被原版當成盯著某隻還沒生氣的終界使者，就只把送出去的俯仰角偏開一點，送完再換回來。
 * 畫面、客戶端的瞄準和挖方塊都照原本的視角，伺服器上近戰、挖掘、放方塊不看視角，所以都不受影響。
 * 原版要連續盯著好幾 tick 才會生氣(javap 26.3 {@code EndermanLookForPlayerGoal.start}：{@code adjustedTickDelay(5)}，
 * 期間 {@code canContinueToUse} 每 tick 重新檢查)，每 tick 都偏開就不會累積到。
 */
public final class GazeGuard {
	/** 終界使者找盯著牠的玩家的範圍(javap 26.3 {@code Enderman.createAttributes}：{@code FOLLOW_RANGE} 64)。 */
	private static final double RANGE = 64;

	private final Session session;
	private final ActionLog log;
	private float savedPitch;
	private boolean swapped;
	private boolean avoiding;

	public GazeGuard(Session session, ActionLog log) {
		this.session = session;
		this.log = log;
	}

	/** {@code sendPosition} 開頭：需要的話把俯仰角換成避開的角度。 */
	public void beforeSend(LocalPlayer p) {
		swapped = false;
		if (!session.isRunning() || exempt(p)) {
			avoiding = false;
			return;
		}
		List<Gaze.Eye> eyes = new ArrayList<>();
		for (Enderman e : Sense.live(p.level(), Enderman.class, p.getBoundingBox().inflate(RANGE), _ -> true)) {
			if (e.isCreepy() || !e.isAlive() || e.distanceToSqr(p) > RANGE * RANGE) continue;
			eyes.add(new Gaze.Eye(e.getX() - p.getX(), e.getEyeY() - p.getEyeY(), e.getZ() - p.getZ()));
		}
		float pitch = p.getXRot();
		float safe = eyes.isEmpty() ? pitch : Gaze.safePitch(p.getYRot(), pitch, eyes);
		boolean now = safe != pitch;
		if (now && !avoiding) {
			log.log(ActionLog.Source.reflex, "gaze_avoid", "endermen=" + eyes.size() + " pitch_offset=" + (safe - pitch));
		}
		avoiding = now;
		if (!now) return;
		savedPitch = pitch;
		swapped = true;
		p.setXRot(safe);
	}

	/** {@code sendPosition} 結束：換回原本的俯仰角。 */
	public void afterSend(LocalPlayer p) {
		if (!swapped) return;
		swapped = false;
		p.setXRot(savedPitch);
	}

	/**
	 * 不偏的情況：戴著雕刻南瓜等偽裝(原版 {@code PLAYER_NOT_WEARING_DISGUISE_ITEM})、創造或旁觀(終界使者不找)、
	 * 正在拉弓/蓄力三叉戟或拿著上好箭的弩(放箭的方向用伺服器上的視角，偏了會射歪)。
	 */
	private static boolean exempt(LocalPlayer p) {
		if (!LivingEntity.PLAYER_NOT_WEARING_DISGUISE_ITEM.test(p) || p.isCreative() || p.isSpectator()) return true;
		if (p.isUsingItem()) {
			ItemStack use = p.getUseItem();
			if (RangedItems.isWeapon(use)) return true;
		}
		return CrossbowItem.isCharged(p.getMainHandItem()) || CrossbowItem.isCharged(p.getOffhandItem());
	}
}
