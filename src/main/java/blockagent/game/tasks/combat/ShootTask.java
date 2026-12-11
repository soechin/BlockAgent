package blockagent.game.tasks.combat;


import blockagent.game.world.TaskPolicy;
import blockagent.game.step.Steps;
import blockagent.game.step.Step;
import blockagent.game.step.Streak;
import blockagent.core.result.Outcome;
import blockagent.core.combat.RangedFacts.Kind;
import blockagent.game.scan.RangedItems;
import blockagent.game.act.Moves;
import blockagent.game.tasks.Task;
import blockagent.core.combat.Ballistics;
import blockagent.game.Agent;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.world.Projectiles;
import blockagent.game.world.RuleGuard;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.game.scan.Sense;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.TridentItem;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 瞄準射擊與投擲(docs/SPEC.md S4.2n)：照每種投射物的原版彈道算視角，發射後跟著投射物看它打到什麼。
 * 陸地上先停下來再射；在水裡停不下來就把自己的漂移算進去。被反射打斷就結束，回報已經射了幾發。
 */
public final class ShootTask extends Task {
	/** 目標最遠多遠。 */
	public static final double RANGE = 64;
	/** 發射前等自己停下來最多幾 tick。 */
	private static final int SETTLE_TICKS = 5;
	/** 發射後多久還沒看到投射物就算沒射出去。 */
	private static final int SPAWN_TICKS = 20;
	/** 投射物最多追幾 tick(藥水、高弧線飛得久)。 */
	private static final int FLIGHT_TICKS = 200;
	/** 投射物移除封包可能比目標受傷/移除封包早到，最多再等幾 tick 確認命中。 */
	public static final int IMPACT_SYNC_TICKS = 3;
	/** 珍珠消失後等傳送的 tick。 */
	private static final int TELEPORT_TICKS = 20;
	/** 有忠誠的三叉戟飛回來最多等幾 tick。 */
	private static final int LOYALTY_TICKS = 60;
	/** 弩上弦前後、發射前視角要穩定幾 tick(原版弩用伺服器上一 tick 的朝向)。 */
	private static final int CROSSBOW_SETTLE = 2;


	/** 發射計畫：視角、瞄準點、預測打到的東西。 */
	public record Plan(Ballistics.Aim aim, Vec3 point, Projectiles.Hit hit) {
	}

	private final Item item;
	private final Kind kind;
	private final blockagent.core.items.ItemMatcher matcher;
	private final Entity target;
	private final BlockPos block;
	private final int count;
	/** 這一發已經射出去、還沒看完結果。 */
	private boolean airborne;
	/** 不再射下一發(射夠了、目標沒了、沒東西可射)。 */
	private boolean over;
	private int shots, hits;
	private String last;
	private Vec3 landed;
	private Projectile flying;
	private Vec3 flyingLast, flyingVel;
	/** 投射物連續幾個 tick 沒動。 */
	private final Streak still = new Streak();
	/** 投射物消失後等了幾個 tick。 */
	private final Streak gone = new Streak();
	private final Set<Integer> before = new HashSet<>();
	private int targetHurt;
	private Vec3 pearlFrom;
	private String teleported, splash, affected, tridentAt;
	private boolean high;
	/** 丟出去的三叉戟有忠誠(會飛回來)。 */
	private boolean loyal;

	public ShootTask(Agent agent, Item item, blockagent.core.items.ItemMatcher matcher, Entity target, BlockPos block, int count) {
		super(agent, "shoot");
		this.item = item;
		this.kind = RangedItems.kind(item);
		this.matcher = matcher;
		this.target = target;
		this.block = block;
		this.count = count;
		this.timeoutTicks = 20L * 60;
	}

	/** 可以用 shoot 的物品(S4.2n)。 */
	public static boolean supports(Item item) {
		return RangedItems.of(item) != null;
	}

	/** 這種物品出手的彈道；弓用滿弓。 */
	static Ballistics.Model model(Item item) {
		return RangedItems.of(item).model();
	}

	@Override
	public String describe() {
		return "射擊 " + name(item);
	}

	@Override
	public String progress() {
		return "shots=" + shots + "/" + count;
	}

	@Override
	public Progress hudProgress() {
		return new Progress(shots, count);
	}

	// ---- 事前檢查(在 client thread，工具開始前呼叫) ----

	/**
	 * 瞄準點：生物、水晶是碰撞箱中心。方塊是朝向自己、看得到的那一面中心(頂面看得到時優先)，往方塊裡縮 0.1 格；
	 * 沒有碰撞箱的方塊(按鈕、壓力板)箭會穿過去，瞄它外形的中心。
	 */
	static List<Vec3> points(LocalPlayer p, Entity target, BlockPos block) {
		List<Vec3> out = new ArrayList<>();
		if (target != null) {
			out.add(target.getBoundingBox().getCenter());
			return out;
		}
		Level level = p.level();
		var st = level.getBlockState(block);
		if (st.getCollisionShape(level, block).isEmpty()) {
			var shape = st.getShape(level, block);
			out.add(shape.isEmpty() ? Vec3.atCenterOf(block) : shape.bounds().getCenter().add(Vec3.atLowerCornerOf(block)));
			return out;
		}
		Vec3 o = Projectiles.origin(p), c = Vec3.atCenterOf(block);
		if (o.y > block.getY() + 1) out.add(c.add(0, 0.4, 0));
		Vec3 to = o.subtract(c);
		Direction side = Math.abs(to.x) >= Math.abs(to.z) ? (to.x > 0 ? Direction.EAST : Direction.WEST) : (to.z > 0 ? Direction.SOUTH : Direction.NORTH);
		out.add(c.add(side.getStepX() * 0.4, 0, side.getStepZ() * 0.4));
		if (o.y < block.getY()) out.add(c.add(0, -0.4, 0));
		return out;
	}

	/**
	 * 打到的是不是要打的東西；沒有碰撞箱的方塊，投射物停在這一格(碰到後面的牆或地板)就算。
	 * 藥水碎開的範圍才是重點：在瞄準點 1.5 格內碎開就算(例如瞄殭屍腳下先砸到殭屍)；碰到受保護的生物不算，
	 * 除非是沒有有害效果的藥水(gentle，丟給朋友補血)。
	 */
	static boolean reaches(Level level, Projectiles.Hit hit, Entity target, BlockPos block, Ballistics.Model m, Vec3 point, boolean gentle) {
		if (m == Ballistics.POTION && (hit.entity() == null || gentle || !RuleGuard.blocksShot(hit.entity())) && hit.at().distanceTo(point) <= 1.5) {
			return true;
		}
		if (target != null) return hit.entity() == target;
		if (hit.entity() != null) return false;
		if (block.equals(hit.block())) return true;
		return level.getBlockState(block).getCollisionShape(level, block).isEmpty() && new AABB(block).inflate(0.05).contains(hit.at());
	}

	/**
	 * 找一條打得到的路線：每個瞄準點先試低弧線，被擋再試高弧線。都打不到回 null；
	 * firstBlocked 收集第一個被擋住的路線打到的東西(回報用)。
	 */
	static Plan plan(LocalPlayer p, Ballistics.Model m, Entity target, BlockPos block, Ballistics.Vel me, List<Projectiles.Hit> firstBlocked,
		boolean gentle) {
		for (Vec3 pt : points(p, target, block)) {
			for (boolean high : new boolean[]{false, true}) {
				// 路線擋不擋用目標現在的位置檢查；會動的目標發射時再加前置量
				Ballistics.Aim a = Projectiles.aim(p, m, pt, me, high);
				if (a == null) continue;
				var hit = Projectiles.trace(p, m, a.yRot(), a.xRot(), me);
				if (reaches(p.level(), hit, target, block, m, pt, gentle)) {
					Ballistics.Aim lead = target != null ? Projectiles.aimAt(p, m, target, me, high) : null;
					return new Plan(lead != null ? lead : a, pt, hit);
				}
				if (firstBlocked != null && firstBlocked.isEmpty()) firstBlocked.add(hit);
			}
		}
		return null;
	}

	private static String describe(Projectiles.Hit hit) {
		if (hit.entity() != null) return Fmt.entityId(hit.entity()) + "@" + Fmt.pos(hit.entity().blockPosition());
		return hit.block() != null ? Fmt.pos(hit.block()) : "nothing";
	}

	/** 開工前的檢查(S4.2n)：回 null 表示可以開始；out 收集開工回覆。 */
	public static blockagent.core.result.ToolResult check(Agent a, Minecraft mc, Item item, blockagent.core.items.ItemMatcher matcher, Entity target,
		BlockPos block, int count, Kv out) {
		LocalPlayer p = mc.player;
		Kv at = Kv.of().put("item", Inv.id(item)).put("target", target != null ? Fmt.entityId(target) + " " + target.getId() : Fmt.pos(block));
		Kind kind = RangedItems.kind(item);
		if (Inv.countWithOffhand(p, item, matcher) == 0) {
			return blockagent.core.result.ToolResult.error(ErrorCode.MISSING_MATERIALS, at.put("missing", Inv.id(item) + ":1"), "no " + Inv.id(item)
				+ (matcher.isAny() ? "" : " matching " + matcher), null);
		}
		ItemStack stack = Inv.stackAt(p, Inv.findBestWithOffhand(p, item, matcher));
		boolean creative = p.getAbilities().instabuild;
		boolean arrows = creative || Inv.count(p, s -> s.is(ItemTags.ARROWS)) > 0 || p.getOffhandItem().is(ItemTags.ARROWS);
		if (kind == Kind.BOW && !arrows) return invalid(ErrorCode.MISSING_MATERIALS, at.put("missing", "arrow:1"), "no arrows", null);
		if (kind == Kind.CROSSBOW) {
			var loaded = stack.get(DataComponents.CHARGED_PROJECTILES);
			if (loaded != null && !loaded.isEmpty() && !loaded.items().getFirst().item().is(ItemTags.ARROWS)) {
				return invalid(ErrorCode.INVALID_ARGUMENT, at, "the crossbow is loaded with fireworks", "shoot only fires arrows");
			}
			if (!CrossbowItem.isCharged(stack)) {
				if (p.getOffhandItem().is(Items.FIREWORK_ROCKET)) {
					return invalid(ErrorCode.INVALID_ARGUMENT, at, "a firework rocket in the offhand would be loaded first", "move it out of the offhand");
				}
				if (!arrows) return invalid(ErrorCode.MISSING_MATERIALS, at.put("missing", "arrow:1"), "no arrows to load", null);
			}
		}
		if (kind == Kind.TRIDENT && has(stack, Enchantments.RIPTIDE)) {
			return invalid(ErrorCode.INVALID_ARGUMENT, at, "a riptide trident launches you instead of flying", "use a trident without riptide");
		}
		boolean pearl = RangedItems.teleports(item);
		if (pearl && target != null) return invalid(ErrorCode.INVALID_ARGUMENT, at, "ender pearls aim at a block", "pass the block to land on as x,y,z");
		if (pearl && count != 1) return invalid(ErrorCode.INVALID_ARGUMENT, at, "throw one ender pearl at a time", "count=1");
		if (pearl && p.getHealth() <= 6 && !creative) {
			return invalid(ErrorCode.INVALID_ARGUMENT, at.put("hp", (int) p.getHealth()), "landing costs 5 health", "eat or heal first");
		}
		if (pearl && p.getCooldowns().isOnCooldown(stack)) return invalid(ErrorCode.INVALID_ARGUMENT, at, "ender pearl is on cooldown", "try again in a second");
		Vec3 o = Projectiles.origin(p);
		Vec3 aimAt = target != null ? target.getBoundingBox().getCenter() : Vec3.atCenterOf(block);
		double dist = o.distanceTo(aimAt);
		if (dist > RANGE) return invalid(ErrorCode.INVALID_ARGUMENT, at.put("dist", (int) dist), "target is farther than " + (int) RANGE + " blocks", "move closer");
		if (target != null) {
			// 路線上的朋友由拋物線檢查判斷(可以從頭上拋過去)，這裡只擋目標本身
			if (RuleGuard.isProtectedEntity(target)) {
				return invalid(ErrorCode.RULE_PROTECTED_ENTITY, at, "players, pets and villagers are protected (" + RuleGuard.describe(target) + ")", null);
			}
			if (!blockagent.game.combat.Bow.canShoot(target)) {
				return invalid(ErrorCode.INVALID_ARGUMENT, at, "endermen dodge and breezes deflect projectiles", "fight it up close");
			}
			if (target instanceof EndCrystal crystal) {
				var verdict = a.guard.canShootCrystal(p, crystal);
				if (!verdict.allowed()) return invalid(verdict.code(), at, verdict.reason(), verdict.hint());
			}
		}
		Ballistics.Model m = model(item);
		List<Projectiles.Hit> blockedBy = new ArrayList<>();
		Plan plan = plan(p, m, target, block, Projectiles.shooterVel(p), blockedBy, RuleGuard.harmlessPotion(stack));
		if (plan == null) {
			Entity first = blockedBy.isEmpty() ? null : blockedBy.getFirst().entity();
			if (first != null && RuleGuard.blocksShot(first)) {
				return invalid(ErrorCode.RULE_PROTECTED_ENTITY, at.put("blocked_by", describe(blockedBy.getFirst())),
					RuleGuard.describe(first) + " is in the line of fire", "move so the line of fire is clear");
			}
			if (blockedBy.isEmpty()) {
				double range = Ballistics.maxRange(m, aimAt.y - o.y);
				return invalid(ErrorCode.INVALID_ARGUMENT, at.put("dist", (int) Math.hypot(aimAt.x - o.x, aimAt.z - o.z)).put("max_range", (int) range),
					"too far for this projectile", "move closer");
			}
			return invalid(ErrorCode.PATH_BLOCKED, at.put("blocked_at", describe(blockedBy.getFirst())), "the shot would hit something else first",
				"move to where the line of fire is clear");
		}
		if (pearl) {
			BlockPos gateway = GatewayTask.crossedGateway(p, plan.aim(), plan.hit().ticks());
			if (gateway != null) {
				return invalid(ErrorCode.INVALID_ARGUMENT, at.put("gateway", Fmt.pos(gateway)), "the pearl would fly through an end gateway",
					"portal action=enter x,y,z=" + Fmt.pos(gateway) + " to go through it");
			}
			var err = pearlLanding(mc, plan.hit(), at);
			if (err != null) return err;
		}
		var splash = RuleGuard.canSplashPotion(p, plan.hit().at(), stack);
		if (!splash.allowed()) {
			return invalid(splash.code(), at.put("splash", Fmt.pos(BlockPos.containing(plan.hit().at()))), splash.reason(), splash.hint());
		}
		out.put("item", Inv.id(item)).put("target", target != null ? target.getId() + " " + Fmt.entityId(target) : Fmt.pos(block))
			.put("dist", round(dist)).put("arc", plan.aim().high() ? "high" : "low").put("flight_ticks", plan.aim().ticks())
			.put("expect", Fmt.pos(BlockPos.containing(plan.hit().at())));
		return null;
	}

	private static double round(double v) {
		return Math.round(v * 10) / 10.0;
	}

	private static blockagent.core.result.ToolResult invalid(ErrorCode code, Kv at, String reason, String hint) {
		return blockagent.core.result.ToolResult.error(code, at, reason, hint);
	}

	private static boolean has(ItemStack s, net.minecraft.resources.ResourceKey<net.minecraft.world.item.enchantment.Enchantment> key) {
		for (var e : s.getEnchantments().keySet()) if (e.is(key)) return true;
		return false;
	}

	/** 珍珠落點(S4.2n)：上方 2 格要空著；落點是岩漿、往下 4 格都沒有實心方塊(虛空邊緣)不丟。 */
	private static blockagent.core.result.ToolResult pearlLanding(Minecraft mc, Projectiles.Hit hit, Kv at) {
		BlockPos land = hit.block() == null ? BlockPos.containing(hit.at()) : hit.block().relative(hit.face());
		at.put("landing", Fmt.pos(land));
		String problem = landingProblem(mc.level, land);
		return problem == null ? null : invalid(ErrorCode.INVALID_ARGUMENT, at, problem, problem.startsWith("nothing solid") ? "aim at solid ground" : "aim at another block");
	}

	/** 珍珠落在 land 這格時，玩家被拉過去站不站得住(丟珍珠和穿折躍門共用)；沒問題回 null，有問題回原因。 */
	public static String landingProblem(Level level, BlockPos land) {
		if (!open(level, land) || !open(level, land.above())) return "no room to stand at the landing spot";
		for (int dy = 0; dy <= 4; dy++) {
			BlockPos b = land.below(dy);
			var st = level.getBlockState(b);
			if (st.getFluidState().is(FluidTags.LAVA)) return "the pearl would land in lava";
			if (!st.getFluidState().isEmpty() || !st.getCollisionShape(level, b).isEmpty()) return null;
		}
		return "nothing solid within 4 blocks below the landing spot";
	}

	private static boolean open(Level level, BlockPos b) {
		var st = level.getBlockState(b);
		return st.getCollisionShape(level, b).isEmpty() && !st.getFluidState().is(FluidTags.LAVA);
	}

	// ---- 執行 ----

	@Override
	protected void start(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (p.containerMenu != p.inventoryMenu) p.closeContainer();
		if (!agent.hands.holdBest(mc, item, matcher)) {
			fail(ErrorCode.INVALID_ARGUMENT, "could not take " + Inv.id(item) + " into the hand");
			return;
		}
		standStill(mc);
	}

	/** 一發一發射：站定、出手、跟著投射物看打到什麼、收尾；目標在出手前沒了就不射了。 */
	@Override
	protected Step flow(Minecraft mc) {
		return Steps.loop(() -> over ? null
			: Steps.seq(Steps.until(_ -> targetGone(), Steps.seq(new Settle(), Steps.defer(this::loose))), new Track(), new After()));
	}

	private boolean targetGone() {
		return target != null && (!target.isAlive() || target.isRemoved());
	}

	/** 這種物品怎麼出手。 */
	private Step loose() {
		LocalPlayer p = Minecraft.getInstance().player;
		return switch (kind) {
			case BOW, TRIDENT -> new Draw();
			case CROSSBOW -> CrossbowItem.isCharged(p.getMainHandItem()) ? new Steady() : Steps.seq(new Load(), new Steady());
			case THROW -> this::fireThrow;
		};
	}

	/** 陸地上等自己停下來(最多 5 tick)；在水裡、冰上停不下來就不等，直接補償漂移。 */
	private final class Settle implements Step {
		private int waited;

		@Override
		public Outcome tick(Minecraft mc) {
			LocalPlayer p = mc.player;
			standStill(mc);
			double speed = Math.hypot(p.getX() - p.xo, p.getZ() - p.zo);
			boolean drifting = p.isInWater() || waited++ >= SETTLE_TICKS;
			if (speed > 0.01 && !drifting) return Outcome.PENDING;
			if (!agent.hands.holdBest(mc, item, matcher)) {
				return Outcome.lost(ErrorCode.INTERRUPTED, "the " + Inv.id(item) + " is no longer in the inventory");
			}
			return Outcome.OK;
		}
	}

	/** 照最新的位置重新算視角並轉頭；打不到或被擋時回傳失敗的原因，瞄好了回傳 null。 */
	private Outcome aim(LocalPlayer p) {
		List<Projectiles.Hit> blockedBy = new ArrayList<>();
		Plan plan = plan(p, model(item), target, block, Projectiles.shooterVel(p), blockedBy, RuleGuard.harmlessPotion(p.getMainHandItem()));
		if (plan == null) {
			agent.hands.cancelUse(Minecraft.getInstance());
			if (blockedBy.isEmpty()) return Outcome.unmet(ErrorCode.INVALID_ARGUMENT, "the target moved out of range after " + shots + " shot(s)");
			return Outcome.unmet(ErrorCode.PATH_BLOCKED, "the line of fire got blocked at " + describe(blockedBy.getFirst()) + " after " + shots + " shot(s)")
				.hint("move to where the line of fire is clear");
		}
		high = plan.aim().high();
		Moves.lookAngles(p, plan.aim().yRot(), plan.aim().xRot());
		return null;
	}

	/** 使用鍵按到一半被放棄：拉著的弓、上到一半的弩收掉，不放出去。 */
	private void abandonUse(Minecraft mc) {
		if (mc.player != null && mc.player.isUsingItem()) agent.hands.cancelUse(mc);
	}

	/** 弓拉滿 20 tick、三叉戟拉 10 tick 才放；期間每 tick 重新瞄準。 */
	private final class Draw implements Step {
		private boolean started;
		private int ticks;

		@Override
		public Outcome tick(Minecraft mc) {
			LocalPlayer p = mc.player;
			if (!started) {
				Outcome off = aim(p);
				if (off != null) return off;
				started = true;
				loyal = kind == Kind.TRIDENT && has(p.getMainHandItem(), Enchantments.LOYALTY);
				agent.hands.startUsing(mc, InteractionHand.MAIN_HAND);
				return Outcome.PENDING;
			}
			ticks++;
			agent.hands.keepUsing(mc);
			if (!p.isUsingItem()) {
				return ticks > 5 ? Outcome.rejected(ErrorCode.INVALID_ARGUMENT, "could not draw the " + Inv.id(item)) : Outcome.PENDING;
			}
			Outcome off = aim(p);
			if (off != null) return off;
			int need = kind == Kind.BOW ? blockagent.game.combat.Bow.FULL_DRAW : TridentItem.THROW_THRESHOLD_TIME;
			if (p.getTicksUsingItem() < need) return Outcome.PENDING;
			Outcome refused = beforeFire(mc, p);
			if (refused != null) return refused;
			long mark = agent.guard.blockMark();
			// 放弓封包沒有視角，先同步瞄準方向
			syncRotation(p);
			agent.hands.stopUsing(mc);
			Outcome stopped = blocked(mark);
			return stopped != null ? stopped : fired(p);
		}

		@Override
		public void release(Minecraft mc) {
			abandonUse(mc);
		}
	}

	/** 弩上弦：按住到上好箭再放開。 */
	private final class Load implements Step {
		private boolean started;
		private int ticks;

		@Override
		public Outcome tick(Minecraft mc) {
			LocalPlayer p = mc.player;
			if (!started) {
				started = true;
				agent.hands.startUsing(mc, InteractionHand.MAIN_HAND);
				return Outcome.PENDING;
			}
			ticks++;
			agent.hands.keepUsing(mc);
			if (CrossbowItem.isCharged(p.getMainHandItem())) {
				agent.hands.stopUsing(mc);
				return Outcome.OK;
			}
			return !p.isUsingItem() && ticks > 5 ? Outcome.rejected(ErrorCode.INVALID_ARGUMENT, "could not load the crossbow") : Outcome.PENDING;
		}

		@Override
		public void release(Minecraft mc) {
			abandonUse(mc);
		}
	}

	/** 弩：視角連續 2 tick 變化不超過 4° 才發射(原版弩用伺服器上一 tick 的朝向)。 */
	private final class Steady implements Step {
		private float aimYaw = Float.NaN, aimPitch = Float.NaN;
		private final Streak steadyFor = new Streak();

		@Override
		public Outcome tick(Minecraft mc) {
			LocalPlayer p = mc.player;
			Outcome off = aim(p);
			if (off != null) return off;
			boolean steady = Math.abs(net.minecraft.util.Mth.wrapDegrees(p.getYRot() - aimYaw)) <= 4 && Math.abs(p.getXRot() - aimPitch) <= 4;
			syncRotation(p);
			if (!steady) {
				aimYaw = p.getYRot();
				aimPitch = p.getXRot();
				steadyFor.reset();
				return Outcome.PENDING;
			}
			if (steadyFor.count(true) < CROSSBOW_SETTLE) return Outcome.PENDING;
			Outcome refused = beforeFire(mc, p);
			if (refused != null) return refused;
			long mark = agent.guard.blockMark();
			boolean used = agent.hands.useOnce(mc, InteractionHand.MAIN_HAND);
			Outcome stopped = blocked(mark);
			if (stopped != null) return stopped;
			if (!used) return Outcome.rejected(ErrorCode.INVALID_ARGUMENT, "the crossbow did not fire");
			return fired(p);
		}
	}

	/** 丟擲物：使用封包帶著視角，按一下就飛出去。 */
	private Outcome fireThrow(Minecraft mc) {
		LocalPlayer p = mc.player;
		Outcome off = aim(p);
		if (off != null) return off;
		Outcome refused = beforeFire(mc, p);
		if (refused != null) return refused;
		if (RangedItems.teleports(item)) pearlFrom = p.position();
		long mark = agent.guard.blockMark();
		boolean used = agent.hands.useOnce(mc, InteractionHand.MAIN_HAND);
		Outcome stopped = blocked(mark);
		if (stopped != null) return stopped;
		if (!used) return Outcome.rejected(ErrorCode.INVALID_ARGUMENT, "throwing the " + Inv.id(item) + " had no effect");
		p.swing(InteractionHand.MAIN_HAND, net.minecraft.world.item.component.SwingAnimation.DEFAULT, true);
		return fired(p);
	}

	/** 出手被規矩擋下時回傳那個原因，沒有回傳 null。 */
	private Outcome blocked(long mark) {
		var v = agent.guard.blockedAfter(mark);
		return v == null ? null : Outcome.refused(v.code(), v.reason() + " (after " + shots + " shot(s))").hint(v.hint());
	}

	/** 發射前記下附近已有的投射物和目標的受傷狀態，好認出自己這一發；不能射時回傳原因。 */
	private Outcome beforeFire(Minecraft mc, LocalPlayer p) {
		if (target instanceof EndCrystal crystal) {
			var verdict = agent.guard.canShootCrystal(p, crystal);
			if (!verdict.allowed()) {
				agent.guard.reportBlocked("shoot", verdict);
				agent.hands.cancelUse(mc);
				return Outcome.refused(verdict.code(), verdict.reason() + " (after " + shots + " shot(s))").hint(verdict.hint());
			}
		}
		before.clear();
		for (Projectile e : Sense.now(mc).around(Projectile.class, RANGE, _ -> true)) before.add(e.getId());
		targetHurt = target instanceof LivingEntity le ? le.hurtTime : 0;
		return null;
	}

	private Outcome fired(LocalPlayer p) {
		shots++;
		flying = null;
		flyingLast = Projectiles.origin(p);
		flyingVel = null;
		still.reset();
		gone.reset();
		airborne = true;
		markProgress();
		return Outcome.OK;
	}

	/** 跟著自己射出去的投射物，直到它消失或停住。 */
	private final class Track implements Step {
		/** 出手後過了幾 tick。 */
		private int ticks;

		@Override
		public Outcome tick(Minecraft mc) {
			if (!airborne) return Outcome.OK;
			LocalPlayer p = mc.player;
			int since = ticks++;
			if (target instanceof LivingEntity le && le.hurtTime > targetHurt) targetHurt = 99;
			if (flying == null) {
				for (Projectile e : Sense.now(mc).around(Projectile.class, 8, _ -> true)) {
					if (!before.contains(e.getId()) && e.getOwner() == p) {
						flying = e;
						break;
					}
				}
				if (flying == null && since > SPAWN_TICKS) {
					return Outcome.rejected(ErrorCode.INVALID_ARGUMENT, "no projectile appeared after shot " + shots);
				}
				return Outcome.PENDING;
			}
			boolean removed = flying.isRemoved();
			if (!removed) {
				Vec3 now = flying.position();
				still.count(now.distanceToSqr(flyingLast) < 1e-4);
				if (flying.getDeltaMovement().lengthSqr() > 1e-6) flyingVel = flying.getDeltaMovement();
				flyingLast = now;
			}
			boolean stuck = still.length() >= 3;
			boolean timedOut = since > FLIGHT_TICKS;
			if (shouldWaitImpactSync(removed, stuck, timedOut, target != null, targetHit(), gone.length())) {
				if (removed) gone.count(true);
				return Outcome.PENDING;
			}
			resolve(mc, p, stuck);
			return Outcome.OK;
		}
	}

	/** 追蹤階段是否繼續等待：仍在飛行時持續追蹤；有目標且投射物剛消失但目標狀態尚未同步時，給封包最多 IMPACT_SYNC_TICKS 的緩衝。 */
	public static boolean shouldWaitImpactSync(boolean gone, boolean stuck, boolean timedOut, boolean hasTarget, boolean targetHit, int goneTicks) {
		if (!gone && !stuck && !timedOut) return true;
		return gone && hasTarget && !targetHit && !timedOut && goneTicks < IMPACT_SYNC_TICKS;
	}

	private boolean targetHit() {
		if (target == null) return false;
		if (target instanceof LivingEntity le) return targetHurt == 99 || !le.isAlive() || le.isRemoved();
		return target instanceof EndCrystal && target.isRemoved();
	}

	/** 看這一發打到什麼。 */
	private void resolve(Minecraft mc, LocalPlayer p, boolean stuck) {
		boolean hitTarget = targetHit();
		Entity hitOther = null;
		if (!hitTarget) {
			for (LivingEntity e : Sense.now(mc).in(LivingEntity.class, new AABB(flyingLast, flyingLast).inflate(1.5), _ -> true)) {
				if (e != p && e.hurtTime >= 8) {
					hitOther = e;
					break;
				}
			}
		}
		landed = flyingLast;
		if (hitTarget) {
			hits++;
			last = "hit:" + target.getId() + " " + Fmt.entityId(target);
		} else if (hitOther != null) {
			last = "hit:" + hitOther.getId() + " " + Fmt.entityId(hitOther);
		} else {
			BlockPos b = blockAt(mc.level, flyingLast, flyingVel);
			last = b == null ? "miss" : "block:" + Fmt.pos(b);
			if (b != null && b.equals(block)) hits++;
		}
		if (RangedItems.splashes(item)) {
			splash = Fmt.pos(BlockPos.containing(flyingLast));
			Set<String> types = new LinkedHashSet<>();
			for (LivingEntity e : Sense.now(mc).in(LivingEntity.class, new AABB(flyingLast, flyingLast).inflate(RuleGuard.POTION_AREA_RADIUS, RuleGuard.POTION_AREA_HEIGHT, RuleGuard.POTION_AREA_RADIUS), _ -> true)) {
				if (e.position().distanceTo(flyingLast) < RuleGuard.POTION_AREA_RADIUS) types.add(e == p ? "self" : BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath());
			}
			affected = types.isEmpty() ? "none" : String.join(",", types);
		}
		if (kind == Kind.TRIDENT && stuck) tridentAt = Fmt.pos(BlockPos.containing(flyingLast));
	}

	/** 投射物最後的位置沿著飛行方向往前一點，撞到的方塊。 */
	private static BlockPos blockAt(Level level, Vec3 at, Vec3 vel) {
		if (vel == null) return null;
		Vec3 dir = vel.normalize();
		var hit = level.clip(new ClipContext(at.subtract(dir.scale(0.5)), at.add(dir.scale(1.5)), ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE,
			net.minecraft.world.phys.shapes.CollisionContext.empty()));
		return hit.getType() == HitResult.Type.BLOCK ? hit.getBlockPos() : null;
	}

	/** 珍珠等傳送、有忠誠的三叉戟等飛回來，然後決定要不要射下一發。 */
	private final class After implements Step {
		private int waited;

		@Override
		public Outcome tick(Minecraft mc) {
			if (!airborne) {
				// 出手前目標就沒了
				over = true;
				return Outcome.OK;
			}
			LocalPlayer p = mc.player;
			int since = waited++;
			if (pearlFrom != null && teleported == null) {
				if (p.position().distanceTo(pearlFrom) > 1.5) {
					teleported = Fmt.pos(BlockPos.containing(pearlFrom)) + "->" + Fmt.pos(p.blockPosition());
				} else if (since < TELEPORT_TICKS) {
					return Outcome.PENDING;
				}
			}
			if (kind == Kind.TRIDENT && loyal) {
				// 有忠誠的會自己飛回來(插在地上時也會)
				if (!flying.isRemoved() && since < LOYALTY_TICKS) return Outcome.PENDING;
				if (flying.isRemoved()) tridentAt = null;
			}
			airborne = false;
			over = shots >= count || targetGone() || !canShootAgain(p);
			return Outcome.OK;
		}
	}

	/** 還有東西可以射：丟擲物、三叉戟還在背包；弓有箭；弩上好箭或有箭可以上。 */
	private boolean canShootAgain(LocalPlayer p) {
		if (Inv.countWithOffhand(p, item, matcher) == 0) return false;
		if (kind != Kind.BOW && kind != Kind.CROSSBOW || p.getAbilities().instabuild) return true;
		if (kind == Kind.CROSSBOW && Inv.find(p, RangedItems::loadedCrossbow) >= 0) return true;
		return Inv.count(p, s -> s.is(ItemTags.ARROWS)) > 0 || p.getOffhandItem().is(ItemTags.ARROWS);
	}

	@Override
	protected String result(Minecraft mc) {
		Kv kv = Kv.of().put("item", Inv.id(item)).put("shots", shots).put("hits", hits).put("last", last == null ? "none" : last);
		if (landed != null && last != null && last.equals("miss")) kv.put("landed", Fmt.pos(BlockPos.containing(landed)));
		if (target instanceof LivingEntity le) kv.put("target_alive", le.isAlive() && !le.isRemoved()).put("target_hp", round(Math.max(0, le.getHealth())));
		if (target instanceof EndCrystal) kv.put("target_alive", !target.isRemoved());
		kv.put("arc", high ? "high" : "low").put("splash", splash).put("affected", affected).put("teleported", teleported).put("trident_at", tridentAt);
		String hint = tridentAt != null ? "the trident stays where it landed; goto trident_at to pick it up"
			: kind == Kind.BOW || kind == Kind.CROSSBOW ? "arrows are not picked up automatically" : null;
		if (hint != null) kv.quoted("hint", hint);
		return kv.toString();
	}

	private static void syncRotation(LocalPlayer p) {
		p.connection.send(new ServerboundMovePlayerPacket.Rot(p.getYRot(), p.getXRot(), p.onGround(), p.horizontalCollision));
	}

	/** 站定：這一 tick 什麼移動鍵都不按，也不衝刺。 */
	private void standStill(Minecraft mc) {
		agent.body.cancelAll();
		if (mc.player != null) mc.player.setSprinting(false);
	}

	/** 步驟放掉之後使用鍵不留著。 */
	@Override
	protected void tidy(Minecraft mc) {
		agent.hands.letGo(mc);
		super.tidy(mc);
	}

	/** 被反射打斷就結束，不在反射之後自己接著射。 */
	@Override
	protected TaskPolicy.Builder declare() {
		return super.declare().endsWhenInterrupted(() -> Outcome.changed(ErrorCode.INTERRUPTED, "interrupted by a reflex after " + shots + " shot(s)")
			.hint("check get_surroundings, then shoot again if still needed"));
	}
}
