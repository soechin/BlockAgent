package blockagent.game.combat;

import blockagent.core.Ballistics;
import blockagent.game.Inv;
import blockagent.game.Projectiles;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.component.DataComponents;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.ItemStack;

/** 弓與弩(docs/SPEC.md S9.1b、S9.1c)：有沒有弓和箭、怎麼瞄準、彈道會不會被擋。 */
public final class Bow {
	/** 蓄力滿的 tick 數。 */
	public static final int FULL_DRAW = 20;

	private Bow() {
	}

	public static boolean isBow(ItemStack s) {
		return s.getItem() instanceof BowItem;
	}

	/** 終界使者會閃箭、旋風人會把箭反彈回來(原版 Breeze.deflection)：都不射。 */
	public static boolean canShoot(Entity target) {
		return !(target instanceof Enderman || target instanceof net.minecraft.world.entity.monster.breeze.Breeze);
	}

	/** 自動射擊只選已裝一支箭的弩，使用同一條投射物路線檢查。 */
	static boolean loadedArrowCrossbow(ItemStack stack) {
		var loaded = stack.get(DataComponents.CHARGED_PROJECTILES);
		return stack.getItem() instanceof CrossbowItem && loaded != null && loaded.size() == 1
			&& loaded.items().getFirst().item().is(ItemTags.ARROWS);
	}

	/** 已裝箭的弩，或背包有弓也有箭(創造模式不用箭)。 */
	public static boolean ready(Player p) {
		if (Inv.find(p, Bow::loadedArrowCrossbow) >= 0) return true;
		return bowAndAmmo(p);
	}

	static boolean bowAndAmmo(Player p) {
		if (Inv.find(p, Bow::isBow) < 0) return false;
		return p.getAbilities().instabuild || Inv.count(p, s -> s.is(ItemTags.ARROWS)) > 0 || p.getOffhandItem().is(ItemTags.ARROWS);
	}

	/**
	 * 轉頭瞄準(S9.1b)：照這種投射物的彈道算視角，加上目標移動的前置量，並補償自己這一 tick 的移動(S4.2n；弩不必)。
	 * 打不到(太遠)回傳 false，不轉頭。
	 */
	static boolean aim(LocalPlayer p, Entity target, Ballistics.Model m) {
		Ballistics.Aim sol = Projectiles.aimAt(p, m, target, Projectiles.shooterVel(p), false);
		if (sol == null) return false;
		p.setYRot(sol.yRot());
		p.setXRot(Mth.clamp(sol.xRot(), -90f, 90f));
		p.yRotO = p.getYRot();
		p.xRotO = p.getXRot();
		return true;
	}

	/**
	 * 照瞄準目標中心的彈道射出去，會不會先撞到方塊(例如頭上的屋頂、中間的牆，docs/REVIEW.md M14)。
	 * 先碰到別的實體算打得到(受保護的另外由守門員擋)；打不到(太遠)或先撞到方塊回傳 false。
	 */
	static boolean hasClearShot(LocalPlayer p, Entity target, Ballistics.Model m) {
		Ballistics.Vel me = Projectiles.shooterVel(p);
		Ballistics.Aim sol = Projectiles.aim(p, m, target.getBoundingBox().getCenter(), me, false);
		if (sol == null) return false;
		var hit = Projectiles.trace(p, m, sol.yRot(), sol.xRot(), me);
		return hit.entity() != null || hit.block() == null && hit.at().distanceToSqr(target.getBoundingBox().getCenter()) < 4;
	}

	/** 戰鬥用的彈道：上好箭的弩，或滿弓。 */
	static Ballistics.Model model(boolean crossbow) {
		return crossbow ? Ballistics.CROSSBOW_ARROW : Ballistics.ARROW;
	}
}
