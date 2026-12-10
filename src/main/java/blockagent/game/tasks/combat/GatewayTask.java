package blockagent.game.tasks.combat;


import blockagent.core.nav.PathRules;
import blockagent.game.act.Moves;
import blockagent.game.tasks.Task;
import baritone.api.pathing.goals.GoalBlock;
import blockagent.core.combat.Ballistics;
import blockagent.core.portal.GatewayShot;
import blockagent.core.items.ItemMatcher;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.Fmt;
import blockagent.game.scan.HazardScan;
import blockagent.game.Inv;
import blockagent.game.world.Projectiles;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.mixin.EndGatewayAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.TheEndGatewayBlockEntity;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 穿過終界折躍門(docs/SPEC.md §4 portal enter)：人走不進門格(上下都是基岩)，丟一顆終界珍珠從側面穿進去，
 * 原版把珍珠送到出口，珍珠落地再把自己拉過去。
 * <ol>
 *   <li>挑出手的位置({@link GatewayShot#plan})：先看現在站的地方，再看門周圍 {@link #NEAR}–{@link #FAR} 格、腳在門格往下
 *   {@link #BELOW} 格到往上 {@link #ABOVE} 格之間站得住的地方；都不行就在同樣的距離內、底下 {@link #PILLAR_MAX} 格內有地面的地方墊高到門格下
 *   {@link #PILLAR_FEET} 格(主島的門浮在島邊、比地面高十幾格，多半要墊高)。
 *   一 tick 算一個位置，最多 {@link #MAX_SPOTS} 個。</li>
 *   <li>走過去、停穩，照實際的位置再算一次；門在珍珠飛到之前都不會冷卻才丟。</li>
 *   <li>位置跳到離門 {@link #ARRIVED_FAR} 格外算穿過去了：等新地方的區塊載入，找回程的門。</li>
 * </ol>
 */
public final class GatewayTask extends Task {
	/** 出手位置離門格的水平距離：模擬過 3 格內只剩貼著縫的角度，20 格外偏差讓打到基岩的機率超過 0.1%。 */
	static final int NEAR = 3, FAR = 20;
	/**
	 * 腳的高度範圍(相對門格)：出手點在眼睛下 0.1 格，腳在門格下 6 格時出手點比門格中心低約 5 格；再低就只剩斜著往上穿的弧線，
	 * 偏一點就打到上下的基岩十字(模擬：低 8 格在 6–25 格外都找不到打到基岩機率 ≤ 0.1% 的角度)。高 1 格時出手點比門格中心高約 2 格。
	 */
	static final int BELOW = 6, ABOVE = 1;
	/** 墊高時腳要到門格下 2 格(出手點比門格中心低約 1 格，模擬過 3–20 格外都丟得進)。 */
	static final int PILLAR_FEET = 2;
	/** 墊高最多幾格(往下找地面的範圍；超過就不算這個位置，要帶的方塊是墊高格數 + 1)。 */
	static final int PILLAR_MAX = 24;
	/**
	 * 出手位置排序(經驗值，分數越低越先試)：高度離「門格下 {@link #PILLAR_FEET} 格」每差 1 格 +{@link #HEIGHT_COST}、
	 * 水平距離離 {@link #BEST_DIST} 格每差 1 格 +{@link #DIST_COST}(模擬裡這附近能選的角度最多)、從現在的位置每走
	 * {@link #WALK_PER_POINT} 格 +1；墊高的位置一律排在地面位置後面(+{@link #PILLAR_COST} 再加墊高格數)，靠近虛空的 +{@link #VOID_PENALTY}。
	 */
	private static final double HEIGHT_COST = 0.5, DIST_COST = 0.3, BEST_DIST = 8, WALK_PER_POINT = 16, PILLAR_COST = 20, VOID_PENALTY = 10;
	private static final double VOID_EDGE = 3;
	/** 最多試幾個出手位置。 */
	static final int MAX_SPOTS = 12;
	/** 傳送後離門這麼遠才算穿過去(主島的門通到 1000 格外；落點在門附近是珍珠沒進門、打到別的地方)。 */
	public static final double ARRIVED_FAR = 128;
	/** 找門的範圍。 */
	public static final int SEARCH = 64;
	/**
	 * 停下來最多等幾 tick、門冷卻最多等幾 tick、到了之後最多等幾 tick 讓回程門的區塊載入(傳送 1000 格後客戶端要重新收區塊)。
	 * 丟出去後最多等珍珠飛到門的 tick 再加 {@link #FLY_MARGIN}：第一次用的門要在 1000 格外生成出口島，伺服器要幾秒。
	 */
	private static final int SETTLE_TICKS = 10, OPEN_WAIT = 120, FLY_MARGIN = 200, ARRIVE_TICKS = 100;
	/** 一 tick 內位置跳超過這麼多格就是被珍珠拉走了(衝刺一 tick 不到 0.3 格，擊退不到 2 格)。 */
	private static final double JUMP = 4;
	/** 伺服器和客戶端門年齡的誤差餘裕(tick)。 */
	private static final int OPEN_MARGIN = 10;
	/** 走不過去多久放棄這個位置。 */
	private static final int IDLE_TICKS = 100;

	private enum Phase {PICK, WALK, SETTLE, AIM, FLY, ARRIVE}

	/** 出手位置：腳的格子、要不要墊高(墊幾格)、排序分數。 */
	record Spot(BlockPos feet, int pillar, double score) {
	}

	private final BlockPos gateway;
	private Phase phase = Phase.PICK;
	private long phaseTick;
	private final List<Spot> spots = new ArrayList<>();
	private int tried;
	private Spot spot;
	private GatewayShot.Plan plan;
	private BlockPos thrownFrom;
	private Vec3 lastPos;
	private int idleTicks;
	private String returnLands;
	private boolean returnOnBedrock;

	public GatewayTask(Agent agent, BlockPos gateway) {
		super(agent, "portal");
		this.gateway = gateway.immutable();
	}

	@Override
	public String describe() {
		return "穿過終界折躍門";
	}

	@Override
	public String progress() {
		String state = switch (phase) {
			case PICK -> "picking_spot";
			case WALK -> "walking";
			case SETTLE, AIM -> "aiming";
			case FLY -> "pearl_flying";
			case ARRIVE -> "arrived";
		};
		return "state=" + state + " gateway=" + Fmt.pos(gateway) + (spot == null ? "" : " spot=" + Fmt.pos(spot.feet()));
	}

	@Override
	public boolean moves() {
		return true;
	}

	/** 選到要從地面墊上去的高處時，尋路放方塊改用 Baritone 的預設成本；否則搜尋會逾時(見 {@link Bari#TALL_CLIMB_BLOCKS})。 */
	@Override
	public PathRules pathRules() {
		Spot chosen = spot;
		return PathRules.FREE.cheapScaffold(chosen != null && chosen.pillar() >= Bari.TALL_CLIMB_BLOCKS);
	}

	// ---- 找門、事前檢查 ----

	/** center 周圍 radius 格內的折躍門(看方塊實體，不掃整塊空間)，近的在前。 */
	public static List<BlockPos> gateways(Level level, BlockPos center, int radius) {
		List<BlockPos> out = new ArrayList<>();
		int cr = (radius >> 4) + 1;
		for (int cx = (center.getX() >> 4) - cr; cx <= (center.getX() >> 4) + cr; cx++) {
			for (int cz = (center.getZ() >> 4) - cr; cz <= (center.getZ() >> 4) + cr; cz++) {
				if (!level.hasChunk(cx, cz)) continue;
				for (BlockEntity be : level.getChunk(cx, cz).getBlockEntities().values()) {
					if (be instanceof TheEndGatewayBlockEntity && be.getBlockPos().closerThan(center, radius)) out.add(be.getBlockPos().immutable());
				}
			}
		}
		out.sort(Comparator.comparingDouble(b -> b.distSqr(center)));
		return out;
	}

	/** 珍珠照這個視角飛 ticks tick 之內會不會穿過某座折躍門；會的話回傳那座門(shoot 不丟這種，交給 portal enter)。 */
	public static BlockPos crossedGateway(LocalPlayer p, Ballistics.Aim aim, int ticks) {
		List<BlockPos> near = gateways(p.level(), p.blockPosition(), (int) ShootTask.RANGE + 8);
		if (near.isEmpty()) return null;
		Vec3 o = Projectiles.origin(p);
		var f = new Ballistics.Flight(Ballistics.THROWN, o.x, o.y, o.z,
			Ballistics.launch(Ballistics.THROWN, aim.yRot(), aim.xRot(), Projectiles.shooterVel(p)), Projectiles.water(p.level()));
		for (int t = 0; t <= ticks; t++) {
			f.step();
			for (BlockPos g : near) {
				if (GatewayShot.sweeps(f.px, f.py, f.pz, f.x, f.y, f.z, g.getX(), g.getY(), g.getZ())) return g;
			}
		}
		return null;
	}

	/** 開工前的檢查：回 null 表示可以開始。 */
	public static blockagent.core.result.ToolResult check(Minecraft mc, BlockPos gateway) {
		LocalPlayer p = mc.player;
		Kv at = Kv.of().put("gateway", Fmt.pos(gateway)).put("kind", "end_gateway");
		if (Inv.countWithOffhand(p, Items.ENDER_PEARL) == 0) {
			return blockagent.core.result.ToolResult.error(ErrorCode.MISSING_MATERIALS, at.put("missing", "ender_pearl:1"),
				"an end gateway is entered by throwing an ender pearl into it", "bring ender pearls (1 each way)");
		}
		if (p.getHealth() <= 6 && !p.getAbilities().instabuild) {
			return blockagent.core.result.ToolResult.error(ErrorCode.INVALID_ARGUMENT, at.put("hp", (int) p.getHealth()), "the pearl landing costs 5 health",
				"eat or heal first");
		}
		return null;
	}

	// ---- 執行 ----

	@Override
	protected void start(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (p.containerMenu != p.inventoryMenu) p.closeContainer();
		Bari.stopAll();
		Level level = mc.level;
		int[] lands = GatewayShot.exitPosition(gateway.getX(), gateway.getY(), gateway.getZ(), level.getMaxY(), level.getMinY(), column(level));
		returnLands = lands[0] + "," + lands[1] + "," + lands[2];
		returnOnBedrock = lands[0] == gateway.getX() && lands[2] == gateway.getZ();
		spots.addAll(spots(mc));
		enter(Phase.PICK);
	}

	@Override
	protected void tick(Minecraft mc) {
		if (!mc.level.getBlockState(gateway).is(Blocks.END_GATEWAY) && phase != Phase.FLY && phase != Phase.ARRIVE) {
			fail(ErrorCode.NOT_FOUND, "the end gateway at " + Fmt.pos(gateway) + " is gone");
			return;
		}
		switch (phase) {
			case PICK -> pick(mc);
			case WALK -> walk(mc);
			case SETTLE -> settle(mc);
			case AIM -> aim(mc);
			case FLY -> fly(mc);
			case ARRIVE -> arrive(mc);
		}
	}

	/** 出手位置候選：現在站的地方(在範圍內的話)、地面上的、墊高的，照分數排。 */
	private List<Spot> spots(Minecraft mc) {
		LocalPlayer p = mc.player;
		Level level = mc.level;
		List<Spot> ground = new ArrayList<>(), pillars = new ArrayList<>();
		int blocks = Inv.count(p, s -> Bari.throwawayItems().contains(s.getItem()));
		int gx = gateway.getX(), gy = gateway.getY(), gz = gateway.getZ();
		for (int dx = -FAR; dx <= FAR; dx++) {
			for (int dz = -FAR; dz <= FAR; dz++) {
				double d = Math.hypot(dx, dz);
				if (d < NEAR || d > FAR) continue;
				int x = gx + dx, z = gz + dz;
				if (!level.isLoaded(new BlockPos(x, gy, z))) continue;
				double edge = HazardScan.voidDistance(p, x + 0.5, z + 0.5);
				BlockPos feet = null;
				for (int y = gy + ABOVE; y >= gy - BELOW; y--) {
					BlockPos b = new BlockPos(x, y, z);
					if (safeFeet(level, b)) {
						feet = b;
						break;
					}
				}
				double walk = Math.sqrt(p.blockPosition().distSqr(new BlockPos(x, gy, z))) / WALK_PER_POINT;
				if (feet != null) {
					int h = gy - feet.getY();
					ground.add(new Spot(feet, 0, Math.abs(h - PILLAR_FEET) * HEIGHT_COST + Math.abs(d - BEST_DIST) * DIST_COST + walk + voidScore(edge)));
					continue;
				}
				BlockPos top = new BlockPos(x, gy - PILLAR_FEET, z);
				if (!open(level, top) || !open(level, top.above())) continue;
				for (int y = gy - PILLAR_FEET - 1; y >= gy - PILLAR_FEET - PILLAR_MAX; y--) {
					BlockPos b = new BlockPos(x, y, z);
					if (!open(level, b)) break;
					if (safeFeet(level, b)) {
						int height = top.getY() - y;
						if (height + 1 <= blocks) {
							pillars.add(new Spot(top, height, PILLAR_COST + height + Math.abs(d - BEST_DIST) * DIST_COST + walk + voidScore(edge)));
						}
						break;
					}
				}
			}
		}
		ground.sort(Comparator.comparingDouble(Spot::score));
		pillars.sort(Comparator.comparingDouble(Spot::score));
		List<Spot> out = new ArrayList<>();
		BlockPos here = p.blockPosition();
		int hd = gy - here.getY();
		if (p.onGround() && hd >= -ABOVE && hd <= BELOW && Math.hypot(here.getX() - gx, here.getZ() - gz) >= NEAR) out.add(new Spot(here, 0, 0));
		out.addAll(ground);
		out.addAll(pillars);
		return out;
	}

	/** 虛空邊緣 {@link #VOID_EDGE} 格內盡量不站(被終界使者打到會被擊退 1–3 格，docs/SPEC.md §7.1)。 */
	private static double voidScore(double edge) {
		return edge < VOID_EDGE ? VOID_PENALTY : 0;
	}

	private static boolean safeFeet(Level level, BlockPos b) {
		return HazardScan.standable(level, b) && !HazardScan.burnTouches(level, b) && !HazardScan.contactTouches(level, b);
	}

	private static boolean open(Level level, BlockPos b) {
		var st = level.getBlockState(b);
		return st.getCollisionShape(level, b).isEmpty() && st.getFluidState().isEmpty();
	}

	/** 一 tick 算一個候選位置；算得出角度就走過去(就在這裡就直接瞄準)。 */
	private void pick(Minecraft mc) {
		LocalPlayer p = mc.player;
		while (tried < spots.size() && tried < MAX_SPOTS) {
			Spot s = spots.get(tried++);
			Vec3 from = s.feet().equals(p.blockPosition()) && s.pillar() == 0 ? Projectiles.origin(p)
				: new Vec3(s.feet().getX() + 0.5, s.feet().getY() + p.getEyeHeight() - 0.1, s.feet().getZ() + 0.5);
			GatewayShot.Plan pl = planFrom(mc, from);
			if (pl == null) return;
			spot = s;
			plan = pl;
			markProgress();
			if (s.feet().equals(p.blockPosition()) && p.onGround()) {
				enter(Phase.SETTLE);
			} else {
				idleTicks = 0;
				resetApproach();
				Bari.applySettings();
				path(new GoalBlock(s.feet()));
				enter(Phase.WALK);
			}
			return;
		}
		fail(ErrorCode.PATH_BLOCKED, "no reachable spot " + NEAR + "-" + FAR + " blocks from the gateway to throw the pearl in without risking its bedrock (tried "
				+ tried + ")",
			"bridge or build to a spot " + NEAR + "-" + FAR + " blocks from the gateway, feet at most " + BELOW + " below and " + ABOVE
				+ " above it (pillaring up from the ground needs its height + 1 throwaway blocks), then portal action=enter again");
	}

	private GatewayShot.Plan planFrom(Minecraft mc, Vec3 from) {
		return GatewayShot.plan(from.x, from.y, from.z, gateway.getX(), gateway.getY(), gateway.getZ(), world(mc.level, gateway),
			Projectiles.water(mc.level));
	}

	private void walk(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (p.blockPosition().equals(spot.feet()) && p.onGround()) {
			Bari.stopAll();
			enter(Phase.SETTLE);
			return;
		}
		trackApproach(mc, spot.feet());
		if (!Bari.isWalking()) {
			if (++idleTicks > IDLE_TICKS) {
				enter(Phase.PICK);
			} else if (idleTicks % 20 == 1) {
				path(new GoalBlock(spot.feet()));
			}
		} else {
			idleTicks = 0;
		}
	}

	/** 停穩後照實際的出手點再算一次。 */
	private void settle(Minecraft mc) {
		LocalPlayer p = mc.player;
		double speed = Math.hypot(p.getX() - p.xo, p.getZ() - p.zo);
		if (speed > 0.01 && agent.tick() - phaseTick < SETTLE_TICKS) return;
		plan = planFrom(mc, Projectiles.origin(p));
		if (plan == null) {
			enter(Phase.PICK);
			return;
		}
		if (!agent.hands.holdBest(mc, Items.ENDER_PEARL, ItemMatcher.ANY)) {
			fail(ErrorCode.MISSING_MATERIALS, "no ender_pearl to throw", "bring ender pearls (1 each way)");
			return;
		}
		enter(Phase.AIM);
	}

	/** 門在珍珠飛到之前都不冷卻、珍珠沒在冷卻才丟。 */
	private void aim(Minecraft mc) {
		LocalPlayer p = mc.player;
		Moves.lookAngles(p, plan.yRot(), plan.xRot());
		boolean open = !(mc.level.getBlockEntity(gateway) instanceof EndGatewayAccessor g)
			|| GatewayShot.openFor(g.blockagent$age(), g.blockagent$cooldown(), plan.ticks(), OPEN_MARGIN);
		boolean ready = !p.getCooldowns().isOnCooldown(p.getMainHandItem());
		if (!open || !ready) {
			if (agent.tick() - phaseTick > OPEN_WAIT) fail(ErrorCode.TIMEOUT, "the gateway stayed on cooldown", "try portal action=enter again");
			return;
		}
		if (!p.getMainHandItem().is(Items.ENDER_PEARL)) {
			fail(ErrorCode.INTERRUPTED, "the ender pearl left the hand");
			return;
		}
		thrownFrom = p.blockPosition();
		lastPos = p.position();
		long mark = agent.guard.blockMark();
		var r = mc.gameMode.useItem(p, InteractionHand.MAIN_HAND);
		var blocked = agent.guard.blockedAfter(mark);
		if (blocked != null) {
			fail(blocked.code(), blocked.reason(), blocked.hint());
			return;
		}
		if (!r.consumesAction()) {
			fail(ErrorCode.INVALID_ARGUMENT, "throwing the ender pearl had no effect");
			return;
		}
		p.swing(InteractionHand.MAIN_HAND, net.minecraft.world.item.component.SwingAnimation.DEFAULT, true);
		markProgress();
		enter(Phase.FLY);
	}

	/** 等自己被拉走：離門很遠是穿過去了，在門附近是珍珠沒進門。 */
	private void fly(Minecraft mc) {
		LocalPlayer p = mc.player;
		Vec3 was = lastPos;
		lastPos = p.position();
		if (lastPos.distanceTo(was) > JUMP) {
			if (Math.sqrt(p.blockPosition().distSqr(gateway)) > ARRIVED_FAR) {
				markProgress();
				enter(Phase.ARRIVE);
			} else {
				fail(ErrorCode.INVALID_ARGUMENT, "the pearl missed the gateway and pulled you to " + Fmt.pos(p.blockPosition()),
					"check get_surroundings (you may be on the gateway's bedrock), then portal action=enter again");
			}
			return;
		}
		if (agent.tick() - phaseTick > plan.ticks() + FLY_MARGIN) {
			fail(ErrorCode.TIMEOUT, "the pearl did not take you through the gateway (it missed or the gateway was cooling down)",
				"portal action=enter again (ender_pearl left: " + Inv.countWithOffhand(p, Items.ENDER_PEARL) + ")");
		}
	}

	/** 到了：等區塊載入，找回程的門(原版把出口門蓋在落點附近、高出地面 10 格)。 */
	private void arrive(Minecraft mc) {
		LocalPlayer p = mc.player;
		List<BlockPos> back = gateways(mc.level, p.blockPosition(), 16);
		if (back.isEmpty() && agent.tick() - phaseTick < ARRIVE_TICKS) return;
		Kv kv = Kv.of().put("from_gateway", Fmt.pos(gateway)).put("thrown_from", Fmt.pos(thrownFrom)).put("arrived", Fmt.pos(p.blockPosition()))
			.put("return_gateway", back.isEmpty() ? "unknown" : Fmt.pos(back.getFirst())).put("chance", Math.round(plan.chance() * 100) / 100.0)
			.put("return_lands", returnLands);
		if (returnOnBedrock) kv.put("return_on_bedrock", true);
		kv.put("ender_pearl_left", Inv.countWithOffhand(p, Items.ENDER_PEARL));
		String hint = "memory_write from_gateway and return_gateway into places; portal action=enter x,y,z=return_gateway to go back (1 ender_pearl)"
			+ (returnOnBedrock ? "; coming back lands on top of from_gateway's bedrock above the void, bridge from there" : "");
		done(kv.quoted("hint", hint).toString());
	}

	/** 照實際的世界回答 {@link GatewayShot.World}：方塊碰撞照珍珠的射線，落點照丟珍珠的規矩。 */
	static GatewayShot.World world(Level level, BlockPos gateway) {
		return new GatewayShot.World() {
			@Override
			public GatewayShot.Hit clip(double ax, double ay, double az, double bx, double by, double bz) {
				BlockHitResult bh = level.clip(new ClipContext(new Vec3(ax, ay, az), new Vec3(bx, by, bz), ClipContext.Block.COLLIDER,
					ClipContext.Fluid.NONE, CollisionContext.empty()));
				if (bh.getType() == HitResult.Type.MISS) return null;
				BlockPos b = bh.getBlockPos();
				Vec3 at = bh.getLocation();
				return new GatewayShot.Hit(b.getX(), b.getY(), b.getZ(), bh.getDirection().get3DDataValue(), at.x, at.y, at.z);
			}

			@Override
			public boolean safeLanding(GatewayShot.Hit hit) {
				BlockPos land = new BlockPos(hit.x(), hit.y(), hit.z()).relative(Direction.from3DDataValue(hit.face()));
				return ShootTask.landingProblem(level, land) == null;
			}

			/** 掉到門下 48 格還沒撞到東西就當成掉進虛空(少模擬一大段空中)。 */
			@Override
			public double floor() {
				return gateway.getY() - 48;
			}
		};
	}

	private static GatewayShot.Column column(Level level) {
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		return new GatewayShot.Column() {
			@Override
			public boolean fullBlock(int x, int y, int z) {
				m.set(x, y, z);
				return level.getBlockState(m).isCollisionShapeFullBlock(level, m);
			}

			@Override
			public boolean bedrock(int x, int y, int z) {
				return level.getBlockState(m.set(x, y, z)).is(Blocks.BEDROCK);
			}
		};
	}

	private void enter(Phase next) {
		phase = next;
		phaseTick = agent.tick();
	}

	@Override
	protected void onStop(Minecraft mc) {
		Bari.stopAll();
	}

	/** 反射之後：還沒丟就重新走到選好的位置；已經丟了就接著等。 */
	@Override
	protected void onResume(Minecraft mc) {
		if (phase == Phase.SETTLE || phase == Phase.AIM) {
			path(new GoalBlock(spot.feet()));
			enter(Phase.WALK);
			return;
		}
		super.onResume(mc);
	}

	@Override
	protected void onShiftTimers(long pausedTicks) {
		phaseTick += pausedTicks;
	}
}
