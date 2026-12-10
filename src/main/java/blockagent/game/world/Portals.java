package blockagent.game.world;


import blockagent.game.Agent;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.build.BuildPreflight;
import blockagent.game.build.BuildTarget;
import blockagent.game.scan.AreaInspection;
import blockagent.core.items.ItemMatcher;
import blockagent.core.portal.EndPortalPlanner;
import blockagent.core.portal.PortalPlanner;
import blockagent.game.tasks.build.BuildTask;
import blockagent.game.tasks.build.CommandBuildTask;
import blockagent.game.tasks.combat.EndPortalTask;
import blockagent.game.tasks.combat.GatewayTask;
import blockagent.game.tasks.combat.NetherPortalTask;
import blockagent.game.tasks.Task;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.core.result.ToolResult;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EndPortalFrameBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * portal 工具(docs/SPEC.md S4.2k)：事前檢查，通過後交給 {@link NetherPortalTask}(地獄門)或 {@link EndPortalTask}(終界門)。
 * build 只蓋地獄門、fill 只嵌終界之眼，不讓模組猜門的種類；enter 兩種門和終界折躍門({@link GatewayTask})都能進。
 */
public final class Portals {
	/** enter 給的座標離折躍門幾格內算這座門(可能給的是門上下的基岩十字，十字最遠離門格 2 格)。 */
	static final int GATEWAY_SLACK = 2;
	/** enter 沒給座標時找傳送門的範圍。 */
	static final int SEARCH_RADIUS = 16;
	/** 四個角落墊腳用的方塊，依序挑背包裡有的(原版不在乎角落是什麼)。 */
	private static final List<Item> CORNER_FILLERS = List.of(Items.COBBLESTONE, Items.COBBLED_DEEPSLATE, Items.NETHERRACK,
		Items.BLACKSTONE, Items.STONE, Items.DEEPSLATE, Items.DIRT, Items.OAK_PLANKS, Items.SPRUCE_PLANKS, Items.BIRCH_PLANKS);
	private static final BuildTarget OBSIDIAN = new BuildTarget(Blocks.OBSIDIAN.defaultBlockState(), Set.of());

	private Portals() {
	}

	/**
	 * @param origin 框架左下角(底框那一層)；null 時放在面前 3 格、正對自己
	 * @param axis   "x"、"z" 或 null(依面向)
	 */
	public static ToolResult build(Agent a, Minecraft mc, BlockPos origin, String axis, boolean replace) {
		LocalPlayer p = mc.player;
		if (mc.level.dimension().equals(Level.END)) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("dim", "the_end"), "nether portals do not light in the End");
		}
		// 防呆：想開終界門卻蓋了地獄門(使用者決定，2026-11-30)
		BlockPos endFrame = origin != null && mc.level.getBlockState(origin).is(Blocks.END_PORTAL_FRAME) ? origin : nearestBlock(mc, Blocks.END_PORTAL_FRAME);
		if (endFrame != null) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("end_portal_frame", Fmt.pos(endFrame)),
				"end portal frames nearby; build only makes nether portals", "use action=fill to insert ender eyes");
		}
		Direction facing = p.getDirection();
		boolean alongX = axis == null ? facing.getAxis() == Direction.Axis.Z : axis.equals("x");
		if (origin == null) {
			BlockPos front = p.blockPosition().relative(facing, 3);
			origin = alongX ? front.offset(-1, 0, 0) : front.offset(0, 0, -1);
		}
		var layout = PortalPlanner.layout(origin.getX(), origin.getY(), origin.getZ(), alongX);
		String axisName = alongX ? "x" : "z";
		BlockPos base = pos(layout.base());
		Kv at = Kv.of().put("origin", Fmt.pos(origin)).put("axis", axisName);
		Item igniter = igniter(p);
		if (igniter == null) {
			return ToolResult.error(ErrorCode.MISSING_TOOL, at.put("need", "flint_and_steel"), "no flint_and_steel or fire_charge",
				"craft flint_and_steel (iron_ingot + flint)");
		}
		if (mc.level.getBlockState(base.above()).is(Blocks.NETHER_PORTAL)) {
			return ToolResult.ok(Kv.of("OK done").put("task", "portal").put("portal", Fmt.pos(base.above()))
				.put("axis", axisName).put("note", "already lit"));
		}
		Map<BlockPos, BuildTarget> cells = new LinkedHashMap<>();
		for (var c : layout.frame()) cells.put(pos(c), OBSIDIAN);
		for (var c : layout.interior()) cells.put(pos(c), BuildPreflight.AIR);
		// 角落已經是實心方塊就留著；空著的才補，讓上框和側框有地方貼
		List<BlockPos> openCorners = new ArrayList<>();
		for (var c : layout.corners()) {
			BlockState st = mc.level.getBlockState(pos(c));
			if (st.isAir() || st.canBeReplaced()) openCorners.add(pos(c));
		}
		if (!openCorners.isEmpty()) {
			int obsidianNeeded = 0;
			for (var c : layout.frame()) if (!mc.level.getBlockState(pos(c)).is(Blocks.OBSIDIAN)) obsidianNeeded++;
			Item filler = cornerFiller(mc, openCorners.size(), obsidianNeeded);
			if (filler == null) {
				return ToolResult.error(ErrorCode.MISSING_MATERIALS, at.put("missing", "cobblestone:" + openCorners.size()),
					"the frame corners need " + openCorners.size() + " plain blocks to build against",
					"carry cobblestone, netherrack, dirt or similar (or 4 extra obsidian)");
			}
			BuildTarget corner = new BuildTarget(((net.minecraft.world.item.BlockItem) filler).getBlock().defaultBlockState(), Set.of());
			for (BlockPos c : openCorners) cells.put(c, corner);
		}
		BlockPos min = pos(layout.corners().get(0)), max = pos(layout.corners().get(3));
		var design = new BuildPreflight.Design(cells, AreaInspection.Region.between(min, max), null, Set.of());
		var check = BuildPreflight.inspect(a, mc, design);
		at.put("matching", check.existing() + "/" + cells.size());
		if (!check.blockers().isEmpty()) {
			return ToolResult.error(ErrorCode.PATH_BLOCKED, at.raw(check.skipped(6)), "some portal cells are blocked or unsupported",
				"pick another spot with x,y,z on flat ground, or clear those cells");
		}
		if (!check.missing().isEmpty()) {
			return ToolResult.error(ErrorCode.MISSING_MATERIALS, at.put("missing", check.missingList()), "not enough materials",
				"a portal needs " + PortalPlanner.OBSIDIAN + " obsidian (mine with a diamond pickaxe, or pour water on lava sources)");
		}
		Task frame = null;
		if (!check.nothingToDo()) {
			frame = check.commands()
				? new CommandBuildTask(a, mc.level, "portal", "傳送門框", check.targets(), check.previous(), true, check.doors())
				: new BuildTask(a, "portal", "傳送門框", min, max, check.targets(), check.clearing(), check.demolish(),
					check.doors(), cells.keySet());
		}
		String scaffolds = frame instanceof BuildTask ? BuildTask.scaffoldPlan(mc, a.nav.scaffoldItems()) : null;
		Set<BlockPos> keep = new java.util.HashSet<>();
		for (var c : layout.frame()) keep.add(pos(c));
		for (var c : layout.corners()) keep.add(pos(c));
		return a.tasks.start(NetherPortalTask.build(a, frame, base, axisName, keep, ignites(layout, alongX)), replace,
			at.raw(check.work()).put("igniter", Inv.id(igniter)).raw(scaffolds).toString());
	}

	/**
	 * @param target 指定的傳送門格；null 時找 {@link #SEARCH_RADIUS} 格內最近的地獄門或終界門，都沒有再找
	 *               {@link GatewayTask#SEARCH} 格內最近的折躍門
	 */
	public static ToolResult enter(Agent a, Minecraft mc, BlockPos target, boolean replace) {
		LocalPlayer p = mc.player;
		BlockPos gateway = gateway(mc, target);
		if (gateway != null) {
			// 折躍門傳送的是珍珠，不看玩家自己的傳送門冷卻
			ToolResult refused = GatewayTask.check(mc, gateway);
			if (refused != null) return refused;
			return a.tasks.start(new GatewayTask(a, gateway), replace, Kv.of().put("portal", Fmt.pos(gateway)).put("kind", "end_gateway").toString());
		}
		if (p.isOnPortalCooldown()) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("portal_cooldown", p.getPortalCooldown()),
				"portal cooldown is active; the portal will not send you yet", "stay outside the portal until portal_cooldown in get_self is 0");
		}
		BlockPos portal;
		if (target != null) {
			portal = mc.level.getBlockState(target).is(Blocks.END_PORTAL) ? target : floorOf(mc.level, target);
		} else {
			BlockPos nether = nearest(mc);
			BlockPos end = nearestBlock(mc, Blocks.END_PORTAL);
			BlockPos me = p.blockPosition();
			portal = nether == null ? end : end == null || nether.distSqr(me) <= end.distSqr(me) ? nether : end;
		}
		if (portal != null && mc.level.getBlockState(portal).is(Blocks.END_PORTAL)) {
			BlockPos center = endPortalCenter(mc.level, portal);
			return a.tasks.start(EndPortalTask.enter(a, center), replace, Kv.of().put("portal", Fmt.pos(center)).put("kind", "end").toString());
		}
		if (portal == null || !mc.level.getBlockState(portal).is(Blocks.NETHER_PORTAL)) {
			return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("radius", SEARCH_RADIUS)
					.put("target", target == null ? null : Fmt.pos(target)),
				target == null ? "no lit portal within " + SEARCH_RADIUS + " blocks and no end gateway within " + GatewayTask.SEARCH : "no lit portal or end gateway at " + Fmt.pos(target),
				"portal action=build (nether) or action=fill (end) first, or goto a known portal");
		}
		return a.tasks.start(NetherPortalTask.enter(a, portal), replace, Kv.of().put("portal", Fmt.pos(portal)).put("kind", "nether").toString());
	}

	/** fill：把終界之眼嵌進附近一圈門框的空格，等門亮起來(S4.2k)。 */
	public static ToolResult fill(Agent a, Minecraft mc, BlockPos target, boolean replace) {
		LocalPlayer p = mc.player;
		List<EndPortalPlanner.Frame> frames = target != null ? frames(mc.level, target, 4) : frames(mc.level, p.blockPosition(), SEARCH_RADIUS);
		EndPortalPlanner.Ring ring = EndPortalPlanner.find(frames);
		if (ring == null) {
			return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("radius", SEARCH_RADIUS).put("target", target == null ? null : Fmt.pos(target)),
				"no end_portal_frame nearby", "find_blocks type=end_portal_frame, then goto within " + SEARCH_RADIUS + " blocks of the frames");
		}
		BlockPos center = new BlockPos(ring.center().x(), ring.center().y(), ring.center().z());
		Kv at = Kv.of().put("portal", Fmt.pos(center)).put("eyes", ring.eyes() + "/" + EndPortalPlanner.FRAMES);
		if (mc.level.getBlockState(center).is(Blocks.END_PORTAL)) {
			return ToolResult.ok(Kv.of("OK done").put("task", "portal").add(at).put("lit", true).put("note", "already lit"));
		}
		if (!ring.complete()) {
			var m = ring.missing().getFirst();
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, at.put("frames", ring.frames().size() + "/" + EndPortalPlanner.FRAMES)
					.put("missing_at", m.x() + "," + m.y() + "," + m.z()),
				"the frame ring is incomplete; the portal cannot light");
		}
		int need = ring.empty().size();
		int have = Inv.countWithOffhand(p, Items.ENDER_EYE);
		if (have < (Creative.isCreative(mc) ? 1 : need)) {
			return ToolResult.error(ErrorCode.MISSING_MATERIALS, at.put("missing", "ender_eye:" + (need - have)),
				"not enough ender eyes for the empty frames", "craft ender_eye (ender_pearl + blaze_powder)");
		}
		return a.tasks.start(EndPortalTask.fill(a, center), replace, at.put("to_fill", need).toString());
	}

	/** use_item 嵌一顆後附上的門框狀態：eyes=N/12(剛嵌的算進去；伺服器確認前客戶端還沒變)。 */
	public static String frameStatus(Level level, BlockPos frame, boolean justInserted) {
		EndPortalPlanner.Ring ring = EndPortalPlanner.find(frames(level, frame, 4));
		if (ring == null || !ring.complete()) return "";
		int eyes = ring.eyes() + (justInserted && !level.getBlockState(frame).getValue(EndPortalFrameBlock.HAS_EYE) ? 1 : 0);
		Kv kv = Kv.of().put("eyes", Math.min(eyes, EndPortalPlanner.FRAMES) + "/" + EndPortalPlanner.FRAMES);
		if (justInserted && eyes >= EndPortalPlanner.FRAMES) kv.quoted("hint", "all frames filled; the portal lights now (portal action=enter)");
		return kv.toString();
	}

	/** center 周圍 r 格內(同高 ±1)的終界門框。 */
	public static List<EndPortalPlanner.Frame> frames(Level level, BlockPos center, int r) {
		List<EndPortalPlanner.Frame> out = new ArrayList<>();
		for (BlockPos q : BlockPos.betweenClosed(center.offset(-r, -r, -r), center.offset(r, r, r))) {
			BlockState st = level.getBlockState(q);
			if (!st.is(Blocks.END_PORTAL_FRAME)) continue;
			Direction f = st.getValue(EndPortalFrameBlock.FACING);
			out.add(new EndPortalPlanner.Frame(q.getX(), q.getY(), q.getZ(), f.getStepX(), f.getStepZ(), st.getValue(EndPortalFrameBlock.HAS_EYE)));
		}
		return out;
	}

	/**
	 * 終界門 3×3 的中間那格：附近 2 格內門格的平均位置。
	 * 若平均位置不是 {@code END_PORTAL}(例如終界主島出口噴泉正中央是基岩柱)，改回傳原本實際的門格 {@code any}。
	 */
	public static BlockPos endPortalCenter(Level level, BlockPos any) {
		long sx = 0, sz = 0;
		int n = 0;
		for (BlockPos q : BlockPos.betweenClosed(any.offset(-2, 0, -2), any.offset(2, 0, 2))) {
			if (!level.getBlockState(q).is(Blocks.END_PORTAL)) continue;
			sx += q.getX();
			sz += q.getZ();
			n++;
		}
		if (n == 0) return any;
		BlockPos avg = new BlockPos(Math.round((float) sx / n), any.getY(), Math.round((float) sz / n));
		return level.getBlockState(avg).is(Blocks.END_PORTAL) ? avg : any;
	}

	/** 每格框塊朝門裡的那一面：底框朝上、頂框朝下、側框朝內。底框排前面(站在地上最好點)。 */
	private static List<NetherPortalTask.Ignite> ignites(PortalPlanner.Layout layout, boolean alongX) {
		Set<BlockPos> interior = new java.util.HashSet<>();
		for (var c : layout.interior()) interior.add(pos(c));
		List<NetherPortalTask.Ignite> out = new ArrayList<>();
		Direction[] faces = alongX
			? new Direction[]{Direction.UP, Direction.EAST, Direction.WEST, Direction.DOWN}
			: new Direction[]{Direction.UP, Direction.SOUTH, Direction.NORTH, Direction.DOWN};
		for (Direction face : faces) {
			for (var c : layout.frame()) {
				BlockPos p = pos(c);
				if (interior.contains(p.relative(face))) out.add(new NetherPortalTask.Ignite(p, face));
			}
		}
		return out;
	}

	private static BlockPos pos(PortalPlanner.Cell c) {
		return new BlockPos(c.x(), c.y(), c.z());
	}

	static Item igniter(LocalPlayer p) {
		if (Inv.countWithOffhand(p, Items.FLINT_AND_STEEL, ItemMatcher.ANY) > 0) return Items.FLINT_AND_STEEL;
		if (Inv.countWithOffhand(p, Items.FIRE_CHARGE, ItemMatcher.ANY) > 0) return Items.FIRE_CHARGE;
		return null;
	}

	/** 背包裡夠補角落的第一種方塊；都沒有時，多出來的黑曜石夠也行。 */
	private static Item cornerFiller(Minecraft mc, int corners, int obsidianNeeded) {
		boolean creative = Creative.isCreative(mc);
		for (Item item : CORNER_FILLERS) {
			int have = Inv.count(mc.player, item);
			if (have >= corners || (creative && have > 0)) return item;
		}
		int obsidian = Inv.count(mc.player, Items.OBSIDIAN);
		return obsidian >= obsidianNeeded + corners || (creative && obsidian > 0) ? Items.OBSIDIAN : null;
	}

	/** 最近一格傳送門，取那一欄最底下站得進去的格子。 */
	private static BlockPos nearest(Minecraft mc) {
		BlockPos me = mc.player.blockPosition();
		BlockPos best = null;
		double bestDist = Double.MAX_VALUE;
		for (BlockPos q : BlockPos.betweenClosed(me.offset(-SEARCH_RADIUS, -SEARCH_RADIUS, -SEARCH_RADIUS),
			me.offset(SEARCH_RADIUS, SEARCH_RADIUS, SEARCH_RADIUS))) {
			if (!mc.level.getBlockState(q).is(Blocks.NETHER_PORTAL) || mc.level.getBlockState(q.below()).is(Blocks.NETHER_PORTAL)) continue;
			double d = q.distSqr(me);
			if (d < bestDist) {
				bestDist = d;
				best = q.immutable();
			}
		}
		return best;
	}

	/** {@link #SEARCH_RADIUS} 格內最近的某種方塊；沒有回傳 null。 */
	/** enter 要進的折躍門：指定的格子 {@link #GATEWAY_SLACK} 格內有就用它；沒指定時附近沒有地獄門和終界門才找折躍門。 */
	private static BlockPos gateway(Minecraft mc, BlockPos target) {
		if (target != null) {
			var near = GatewayTask.gateways(mc.level, target, GATEWAY_SLACK + 1);
			return near.isEmpty() || near.getFirst().distManhattan(target) > GATEWAY_SLACK ? null : near.getFirst();
		}
		if (nearest(mc) != null || nearestBlock(mc, Blocks.END_PORTAL) != null) return null;
		var near = GatewayTask.gateways(mc.level, mc.player.blockPosition(), GatewayTask.SEARCH);
		return near.isEmpty() ? null : near.getFirst();
	}

	private static BlockPos nearestBlock(Minecraft mc, net.minecraft.world.level.block.Block block) {
		BlockPos me = mc.player.blockPosition();
		BlockPos best = null;
		double bestDist = Double.MAX_VALUE;
		for (BlockPos q : BlockPos.betweenClosed(me.offset(-SEARCH_RADIUS, -SEARCH_RADIUS, -SEARCH_RADIUS),
			me.offset(SEARCH_RADIUS, SEARCH_RADIUS, SEARCH_RADIUS))) {
			if (!mc.level.getBlockState(q).is(block)) continue;
			double d = q.distSqr(me);
			if (d < bestDist) {
				bestDist = d;
				best = q.immutable();
			}
		}
		return best;
	}

	/** 指定的格子往下找到傳送門那一欄的最底格(站得進去的那格)。 */
	private static BlockPos floorOf(Level level, BlockPos target) {
		BlockPos q = target;
		while (level.getBlockState(q.below()).is(Blocks.NETHER_PORTAL)) q = q.below();
		return q;
	}
}
