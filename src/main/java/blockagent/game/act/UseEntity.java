package blockagent.game.act;

import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import blockagent.game.world.RuleGuard;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.BlockAttachedEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * 看著生物或載具按右鍵(剪羊毛、餵食、上船、給豬布林金錠、開村民的交易畫面)，等呼叫端指定的結果出現。
 * 失敗分四種：碰不到或手上拿不到要用的東西({@code UNMET})、被規矩擋下({@code REFUSED})、這一下沒被接受({@code REJECTED})、
 * 期限內沒看到結果({@code TIMEOUT})。規矩由 {@code MultiPlayerGameModeMixin.interact} 檢查。
 */
public final class UseEntity extends Action {
	private final RuleGuard guard;
	private final Hands hands;
	private final Entity target;
	private Confirm confirmation = Confirm.ENTITY_ACCEPTED;
	private Predicate<Minecraft> done;
	private Predicate<ItemStack> item;
	private boolean itemRequired;
	private boolean trade;
	private ErrorCode missingCode = ErrorCode.MISSING_MATERIALS;
	private String missingReason = "nothing suitable to hold for this";
	private String noEffectReason = "right-clicking it had no effect";
	private String expiredReason = "nothing happened after right-clicking it";

	public UseEntity(RuleGuard guard, Hands hands, Entity target) {
		this.guard = guard;
		this.hands = hands;
		this.target = target;
	}

	/** 碰得到也看得到：在互動距離內，視線沒被擋住。 */
	public static boolean inReach(LocalPlayer p, Entity target) {
		return p.isWithinEntityInteractionRange(target, 0) && canSee(p, target);
	}

	/**
	 * 拴繩結等 {@link BlockAttachedEntity} 位於所附方塊內，原版 {@code hasLineOfSight} 以 COLLIDER 射向中心會被該方塊擋住；
	 * 改以視線到外框表面的 OUTLINE 射線判斷，只放行未撞到其他方塊(或僅碰到目標本身所占格)的情況。
	 */
	private static boolean canSee(LocalPlayer p, Entity target) {
		if (p.hasLineOfSight(target)) return true;
		if (!(target instanceof BlockAttachedEntity attached)) return false;
		Vec3 eye = p.getEyePosition();
		Vec3 center = target.getBoundingBox().getCenter();
		Vec3 surface = target.getBoundingBox().clip(eye, center).orElse(center);
		var hit = p.level().clip(new ClipContext(eye, surface, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
		return hit.getType() == HitResult.Type.MISS || hit.getBlockPos().equals(attached.getPos());
	}

	/**
	 * 憑什麼算成功、最多等多久；送出前 {@code done} 就成立表示不必再按。
	 * 沒指定時，這一下被接受就算成功({@link Confirm#ENTITY_ACCEPTED})。
	 */
	public UseEntity until(Confirm confirmation, Predicate<Minecraft> done) {
		this.confirmation = confirmation;
		this.done = done;
		return this;
	}

	/** 按的時候主手要拿這個(手上的東西決定按下去的效果；主背包沒有就把副手的換過來)；拿不到就以 {@code code}、{@code reason} 失敗。 */
	public UseEntity holding(Predicate<ItemStack> item, ErrorCode code, String reason) {
		this.item = item;
		this.itemRequired = true;
		this.missingCode = code;
		this.missingReason = reason;
		return this;
	}

	/** 能拿就拿(例如上船前換成空手，免得變成對載具用物品)；拿不到照樣按。 */
	public UseEntity preferring(Predicate<ItemStack> item) {
		this.item = item;
		this.itemRequired = false;
		return this;
	}

	/** 這一下是對村民或流浪商人開交易畫面：規矩只放行這一次({@link RuleGuard#openingTrade})。 */
	public UseEntity asTrade() {
		this.trade = true;
		return this;
	}

	/**
	 * @param noEffect 這一下沒被接受時的失敗原因
	 * @param expired  期限內沒看到結果時的失敗原因
	 */
	public UseEntity failing(String noEffect, String expired) {
		this.noEffectReason = noEffect;
		this.expiredReason = expired;
		return this;
	}

	@Override
	protected Confirm confirmation() {
		return confirmation;
	}

	@Override
	protected boolean alreadyDone(Minecraft mc) {
		return done != null && done.test(mc);
	}

	@Override
	protected Outcome check(Minecraft mc) {
		if (!inReach(mc.player, target)) return Outcome.unmet(ErrorCode.PATH_BLOCKED, "out of reach; walk closer first");
		if (item != null && !hands.holdOrFromOffhand(mc, item) && itemRequired) return Outcome.unmet(missingCode, missingReason);
		return Outcome.OK;
	}

	@Override
	protected Outcome send(Minecraft mc) {
		LocalPlayer p = mc.player;
		long mark = guard.blockMark();
		Vec3 center = target.getBoundingBox().getCenter();
		Moves.lookAt(p, center);
		EntityHitResult hit = new EntityHitResult(target, center);
		Supplier<InteractionResult> click = () -> mc.gameMode.interact(p, target, hit, InteractionHand.MAIN_HAND);
		InteractionResult r = trade ? RuleGuard.openingTrade(target, click) : click.get();
		if (r.consumesAction()) {
			p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
			return Outcome.OK;
		}
		RuleGuard.Verdict v = guard.blockedAfter(mark);
		if (v != null) return Outcome.refused(v.code(), v.reason()).hint(v.hint());
		return Outcome.rejected(ErrorCode.INVALID_ARGUMENT, noEffectReason);
	}

	@Override
	protected Outcome confirm(Minecraft mc) {
		return done == null || done.test(mc) ? Outcome.OK : Outcome.PENDING;
	}

	@Override
	protected Outcome expired(Minecraft mc) {
		return Outcome.timeout(ErrorCode.INVALID_ARGUMENT, expiredReason);
	}
}
