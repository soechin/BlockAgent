package blockagent.testkit;

import blockagent.game.Inv;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.Item;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import static blockagent.testkit.TestKit.check;

/**
 * 好幾個測試類別共用的小場地與讀取：5x5 柵欄圈、身上某種物品的數量、傳送到起點。
 */
public final class Fixtures {
	private Fixtures() {
	}

	public static int held(TestKit k, Item item) {
		return k.ctx.computeOnClient(mc -> Inv.count(mc.player, item));
	}

	/** 內部 5x5 的圍欄(x=5..9、z=-2..2，相對 c)：柵欄圍在外圈，{@code gate} 為真時西邊正中(x=4、z=0)是柵欄門。 */
	public static void fivePen(TestKit k, BlockPos c, boolean gate) {
		int y = c.getY();
		k.cmd("fill " + (c.getX() + 4) + " " + y + " " + (c.getZ() - 3) + " " + (c.getX() + 10) + " " + y + " " + (c.getZ() + 3) + " minecraft:oak_fence");
		k.cmd("fill " + (c.getX() + 5) + " " + y + " " + (c.getZ() - 2) + " " + (c.getX() + 9) + " " + y + " " + (c.getZ() + 2) + " minecraft:air");
		if (gate) k.cmd("setblock " + TestKit.pos(c.offset(4, 0, 0)) + " minecraft:oak_fence_gate[facing=west]");
	}

	/**
	 * 身體在 {@link #fivePen} 裡：整個碰撞箱在四邊柵欄的中線以內。柵欄柱與門板都跨在格子中線上，身體過不了中線；
	 * 貼著柵欄的小牛中心常落在柵欄格裡，身體其實在欄內。
	 */
	public static boolean inFivePen(Entity e, BlockPos c) {
		AABB b = e.getBoundingBox();
		return insideFivePen(new Vec3(b.minX, 0, b.minZ), c) && insideFivePen(new Vec3(b.maxX, 0, b.maxZ), c);
	}

	/** 點在 {@link #fivePen} 四邊柵欄的中線以內。 */
	public static boolean insideFivePen(Vec3 p, BlockPos c) {
		double mid = 0.5;
		return p.x >= c.getX() + 4 + mid && p.x <= c.getX() + 10 + mid && p.z >= c.getZ() - 3 + mid && p.z <= c.getZ() + 3 + mid;
	}

	public static void teleport(TestKit k, BlockPos pos) {
		k.cmd("tp @p " + TestKit.pos(pos));
		check(k.waitUntil(30, mc -> mc.player.blockPosition().equals(pos)), "測試起點不同：" + k.myPos());
		k.agent().events.drainAll();
	}
}
