package blockagent.game.tasks;

import blockagent.core.Ballistics;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.Projectiles;
import blockagent.game.RuleGuard;
import blockagent.game.UseKey;
import blockagent.mcp.ErrorCode;
import blockagent.mcp.Kv;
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
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.EnderpearlItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.LingeringPotionItem;
import net.minecraft.world.item.ThrowablePotionItem;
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
	static final int IMPACT_SYNC_TICKS = 3;
	/** 珍珠消失後等傳送的 tick。 */
	private static final int TELEPORT_TICKS = 20;
	/** 有忠誠的三叉戟飛回來最多等幾 tick。 */
	private static final int LOYALTY_TICKS = 60;
	/** 弩上弦前後、發射前視角要穩定幾 tick(原版弩用伺服器上一 tick 的朝向)。 */
	private static final int CROSSBOW_SETTLE = 2;
	/** 終界水晶 6 級爆炸：傷害半徑 12、空氣中爆炸射線最遠約 10.4 格；爆炸抗性 ≥ 26 的方塊炸不壞。 */
	public static final double CRYSTAL_HURT_RADIUS = 12;
	static final double CRYSTAL_BLOCK_RADIUS = 10, CRYSTAL_UNBREAKABLE = 26;
	/** 噴濺藥水的範圍(原版 ThrownSplashPotion：碰撞箱往外 4×2×4、距離 4 格內)；滯留雲半徑 3 多算 1 格。 */
	public static final double SPLASH_RADIUS = 4;
	static final double LINGER_RADIUS = 4;

	enum Kind {BOW, CROSSBOW, TRIDENT, THROW}

	private enum Phase {SETTLE, DRAW, CHARGE, AIM, TRACK, AFTER}

	/** 發射計畫：視角、瞄準點、預測打到的東西。 */
	public record Plan(Ballistics.Aim aim, Vec3 point, Projectiles.Hit hit) {
	}

	private final Item item;
	private final Kind kind;
	private final blockagent.core.ItemMatcher matcher;
	private final Entity target;
	private final BlockPos block;
	private final int count;
	private Phase phase = Phase.SETTLE;
	private long phaseTick;
	private int shots, hits;
	private String last;
	private Vec3 landed;
	private Projectile flying;
	private Vec3 flyingLast, flyingVel;
	private int stillTicks;
	private int goneTicks;
	private final Set<Integer> before = new HashSet<>();
	private int targetHurt;
	private Vec3 pearlFrom;
	private String teleported, splash, affected, tridentAt;
	private boolean high;
	/** 丟出去的三叉戟有忠誠(會飛回來)。 */
	private boolean loyal;
	private float aimYaw, aimPitch;

	public ShootTask(Agent agent, Item item, blockagent.core.ItemMatcher matcher, Entity target, BlockPos block, int count) {
		super(agent, "shoot");
		this.item = item;
		this.kind = kindOf(item);
		this.matcher = matcher;
		this.target = target;
		this.block = block;
		this.count = count;
		this.timeoutTicks = 20L * 60;
	}

	static Kind kindOf(Item item) {
		if (item instanceof BowItem) return Kind.BOW;
		if (item instanceof CrossbowItem) return Kind.CROSSBOW;
		if (item instanceof TridentItem) return Kind.TRIDENT;
		return Projectiles.isThrowable(item) ? Kind.THROW : null;
	}

	/** 可以用 shoot 的物品(S4.2n)。 */
	public static boolean supports(Item item) {
		return kindOf(item) != null;
	}

	/** 這種物品出手的彈道；弓用滿弓。 */
	static Ballistics.Model model(Item item) {
		return switch (kindOf(item)) {
			case BOW -> Ballistics.ARROW;
			case CROSSBOW -> Ballistics.CROSSBOW_ARROW;
			case TRIDENT -> Ballistics.TRIDENT;
			case THROW -> Projectiles.throwModel(item);
		};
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
	public static blockagent.mcp.ToolResult check(Agent a, Minecraft mc, Item item, blockagent.core.ItemMatcher matcher, Entity target,
		BlockPos block, int count, Kv out) {
		LocalPlayer p = mc.player;
		Kv at = Kv.of().put("item", Inv.id(item)).put("target", target != null ? Fmt.entityId(target) + " " + target.getId() : Fmt.pos(block));
		Kind kind = kindOf(item);
		if (Inv.countWithOffhand(p, item, matcher) == 0) {
			return blockagent.mcp.ToolResult.error(ErrorCode.MISSING_MATERIALS, at.put("missing", Inv.id(item) + ":1"), "no " + Inv.id(item)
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
		boolean pearl = item instanceof EnderpearlItem;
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
				var err = crystalCheck(a, mc, crystal, at);
				if (err != null) return err;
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
			var err = pearlLanding(mc, plan.hit(), at);
			if (err != null) return err;
		}
		if (item instanceof ThrowablePotionItem && !RuleGuard.harmlessPotion(stack)) {
			var err = splashCheck(mc, plan.hit().at(), item instanceof LingeringPotionItem ? LINGER_RADIUS : SPLASH_RADIUS, at);
			if (err != null) return err;
		}
		out.put("item", Inv.id(item)).put("target", target != null ? target.getId() + " " + Fmt.entityId(target) : Fmt.pos(block))
			.put("dist", round(dist)).put("arc", plan.aim().high() ? "high" : "low").put("flight_ticks", plan.aim().ticks())
			.put("expect", Fmt.pos(BlockPos.containing(plan.hit().at())));
		return null;
	}

	private static double round(double v) {
		return Math.round(v * 10) / 10.0;
	}

	private static blockagent.mcp.ToolResult invalid(ErrorCode code, Kv at, String reason, String hint) {
		return blockagent.mcp.ToolResult.error(code, at, reason, hint);
	}

	private static boolean has(ItemStack s, net.minecraft.resources.ResourceKey<net.minecraft.world.item.enchantment.Enchantment> key) {
		for (var e : s.getEnchantments().keySet()) if (e.is(key)) return true;
		return false;
	}

	/** 終界水晶(S4.2n)：自己和受保護的生物要在 12 格外，10 格內不能有炸得壞、又不能破壞的方塊。 */
	private static blockagent.mcp.ToolResult crystalCheck(Agent a, Minecraft mc, EndCrystal crystal, Kv at) {
		Vec3 c = crystal.position();
		if (mc.player.position().distanceTo(c) < CRYSTAL_HURT_RADIUS) {
			return invalid(ErrorCode.INVALID_ARGUMENT, at.put("dist", round(mc.player.position().distanceTo(c))),
				"too close to the end crystal; it explodes when hit", "step back to at least 12 blocks");
		}
		for (Entity e : mc.level.getEntities(crystal, crystal.getBoundingBox().inflate(CRYSTAL_HURT_RADIUS), RuleGuard::isProtectedEntity)) {
			if (e.position().distanceTo(c) < CRYSTAL_HURT_RADIUS) {
				return invalid(ErrorCode.RULE_PROTECTED_ENTITY, at.put("near", Fmt.entityId(e)), RuleGuard.describe(e) + " is within the explosion",
					"wait until they move away");
			}
		}
		BlockPos center = BlockPos.containing(c);
		int r = (int) CRYSTAL_BLOCK_RADIUS;
		for (BlockPos b : BlockPos.betweenClosed(center.offset(-r, -r, -r), center.offset(r, r, r))) {
			if (b.distSqr(center) > CRYSTAL_BLOCK_RADIUS * CRYSTAL_BLOCK_RADIUS) continue;
			var st = mc.level.getBlockState(b);
			if (st.isAir() || !st.getFluidState().isEmpty() || st.getBlock().getExplosionResistance() >= CRYSTAL_UNBREAKABLE) continue;
			var v = a.guard.canBreak(mc.level, b);
			if (!v.allowed()) {
				return invalid(ErrorCode.RULE_PROTECTED_BLOCK, at.put("block", RuleGuard.shortId(st) + "@" + Fmt.pos(b.immutable())),
					"the crystal's explosion would break blocks you may not break", "leave this crystal alone");
			}
		}
		return null;
	}

	/** 珍珠落點(S4.2n)：上方 2 格要空著；落點是岩漿、往下 4 格都沒有實心方塊(虛空邊緣)不丟。 */
	private static blockagent.mcp.ToolResult pearlLanding(Minecraft mc, Projectiles.Hit hit, Kv at) {
		Level level = mc.level;
		BlockPos land = hit.block() == null ? BlockPos.containing(hit.at()) : hit.block().relative(hit.face());
		at.put("landing", Fmt.pos(land));
		if (!open(level, land) || !open(level, land.above())) return invalid(ErrorCode.INVALID_ARGUMENT, at, "no room to stand at the landing spot", "aim at another block");
		for (int dy = 0; dy <= 4; dy++) {
			BlockPos b = land.below(dy);
			var st = level.getBlockState(b);
			if (st.getFluidState().is(FluidTags.LAVA)) return invalid(ErrorCode.INVALID_ARGUMENT, at, "the pearl would land in lava", "aim at another block");
			if (!st.getFluidState().isEmpty() || !st.getCollisionShape(level, b).isEmpty()) return null;
		}
		return invalid(ErrorCode.INVALID_ARGUMENT, at, "nothing solid within 4 blocks below the landing spot", "aim at solid ground");
	}

	private static boolean open(Level level, BlockPos b) {
		var st = level.getBlockState(b);
		return st.getCollisionShape(level, b).isEmpty() && !st.getFluidState().is(FluidTags.LAVA);
	}

	/** 有害藥水的範圍內不能有受保護的生物，自己也不行。 */
	private static blockagent.mcp.ToolResult splashCheck(Minecraft mc, Vec3 land, double radius, Kv at) {
		at.put("splash", Fmt.pos(BlockPos.containing(land)));
		AABB area = new AABB(land, land).inflate(radius, 2, radius);
		if (mc.player.getBoundingBox().intersects(area) && mc.player.position().distanceTo(land) < radius) {
			return invalid(ErrorCode.INVALID_ARGUMENT, at, "you would be inside the harmful potion's area", "step back or aim farther");
		}
		for (Entity e : mc.level.getEntities(mc.player, area, RuleGuard::isProtectedEntity)) {
			if (e.position().distanceTo(land) < radius) {
				return invalid(ErrorCode.RULE_PROTECTED_ENTITY, at.put("near", Fmt.entityId(e)), RuleGuard.describe(e) + " is within the harmful potion's area",
					"aim where no player, pet or villager is close");
			}
		}
		return null;
	}

	// ---- 執行 ----

	@Override
	protected void start(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (p.containerMenu != p.inventoryMenu) p.closeContainer();
		if (!Inv.selectBestInHand(mc, item, matcher)) {
			fail(ErrorCode.INVALID_ARGUMENT, "could not take " + Inv.id(item) + " into the hand");
			return;
		}
		Bari.stopAll();
		releaseKeys(mc);
		enter(Phase.SETTLE);
	}

	@Override
	protected void tick(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (target != null && phase != Phase.TRACK && phase != Phase.AFTER && (!target.isAlive() || target.isRemoved())) {
			finish();
			return;
		}
		switch (phase) {
			case SETTLE -> settle(mc, p);
			case DRAW -> draw(mc, p);
			case CHARGE -> charge(mc, p);
			case AIM -> fireWhenSteady(mc, p);
			case TRACK -> track(mc, p);
			case AFTER -> after(p);
		}
	}

	/** 陸地上等自己停下來(最多 5 tick)；在水裡、冰上停不下來就不等，直接補償漂移(S4.2n)。 */
	private void settle(Minecraft mc, LocalPlayer p) {
		releaseKeys(mc);
		double speed = Math.hypot(p.getX() - p.xo, p.getZ() - p.zo);
		boolean drifting = p.isInWater() || agent.tick() - phaseTick >= SETTLE_TICKS;
		if (speed > 0.01 && !drifting) return;
		if (!Inv.selectBestInHand(mc, item, matcher)) {
			fail(ErrorCode.INTERRUPTED, "the " + Inv.id(item) + " is no longer in the inventory");
			return;
		}
		switch (kind) {
			case BOW, TRIDENT -> {
				if (!aim(p)) return;
				loyal = kind == Kind.TRIDENT && has(p.getMainHandItem(), Enchantments.LOYALTY);
				UseKey.startUsing(mc, InteractionHand.MAIN_HAND);
				enter(Phase.DRAW);
			}
			case CROSSBOW -> {
				if (CrossbowItem.isCharged(p.getMainHandItem())) {
					enter(Phase.AIM);
				} else {
					UseKey.startUsing(mc, InteractionHand.MAIN_HAND);
					enter(Phase.CHARGE);
				}
			}
			case THROW -> fireThrow(mc, p);
		}
	}

	/** 照最新的位置重新算視角並轉頭；打不到或被擋就失敗。 */
	private boolean aim(LocalPlayer p) {
		List<Projectiles.Hit> blockedBy = new ArrayList<>();
		Plan plan = plan(p, model(item), target, block, Projectiles.shooterVel(p), blockedBy, RuleGuard.harmlessPotion(p.getMainHandItem()));
		if (plan == null) {
			UseKey.cancelUse(Minecraft.getInstance());
			if (blockedBy.isEmpty()) fail(ErrorCode.INVALID_ARGUMENT, "the target moved out of range after " + shots + " shot(s)");
			else fail(ErrorCode.PATH_BLOCKED, "the line of fire got blocked at " + describe(blockedBy.getFirst()) + " after " + shots + " shot(s)",
				"move to where the line of fire is clear");
			return false;
		}
		high = plan.aim().high();
		p.setYRot(plan.aim().yRot());
		p.setXRot(Math.max(-90f, Math.min(90f, plan.aim().xRot())));
		p.yRotO = p.getYRot();
		p.xRotO = p.getXRot();
		return true;
	}

	/** 弓拉滿 20 tick、三叉戟拉 10 tick 才放；期間每 tick 重新瞄準。 */
	private void draw(Minecraft mc, LocalPlayer p) {
		UseKey.holdOff(mc);
		if (!p.isUsingItem()) {
			if (agent.tick() - phaseTick > 5) fail(ErrorCode.INVALID_ARGUMENT, "could not draw the " + Inv.id(item));
			return;
		}
		if (!aim(p)) return;
		int need = kind == Kind.BOW ? blockagent.game.combat.Bow.FULL_DRAW : TridentItem.THROW_THRESHOLD_TIME;
		if (p.getTicksUsingItem() < need) return;
		beforeFire(mc, p);
		long mark = agent.guard.blockMark();
		// 放弓封包沒有視角，先同步瞄準方向
		syncRotation(p);
		UseKey.release(mc);
		if (blocked(mark)) return;
		fired(p);
	}

	/** 弩上弦：按住到上好箭，放開，再等視角穩定後發射。 */
	private void charge(Minecraft mc, LocalPlayer p) {
		UseKey.holdOff(mc);
		if (CrossbowItem.isCharged(p.getMainHandItem())) {
			UseKey.release(mc);
			enter(Phase.AIM);
			return;
		}
		if (!p.isUsingItem() && agent.tick() - phaseTick > 5) fail(ErrorCode.INVALID_ARGUMENT, "could not load the crossbow");
	}

	/** 弩：視角連續 2 tick 變化不超過 4° 才發射(原版弩用伺服器上一 tick 的朝向)。 */
	private void fireWhenSteady(Minecraft mc, LocalPlayer p) {
		if (!aim(p)) return;
		boolean steady = Math.abs(net.minecraft.util.Mth.wrapDegrees(p.getYRot() - aimYaw)) <= 4 && Math.abs(p.getXRot() - aimPitch) <= 4;
		syncRotation(p);
		if (!steady) {
			aimYaw = p.getYRot();
			aimPitch = p.getXRot();
			phaseTick = agent.tick();
			return;
		}
		if (agent.tick() - phaseTick < CROSSBOW_SETTLE) return;
		beforeFire(mc, p);
		long mark = agent.guard.blockMark();
		var r = mc.gameMode.useItem(p, InteractionHand.MAIN_HAND);
		if (blocked(mark)) return;
		if (!r.consumesAction()) {
			fail(ErrorCode.INVALID_ARGUMENT, "the crossbow did not fire");
			return;
		}
		fired(p);
	}

	/** 丟擲物：使用封包帶著視角，按一下就飛出去。 */
	private void fireThrow(Minecraft mc, LocalPlayer p) {
		if (!aim(p)) return;
		beforeFire(mc, p);
		if (item instanceof EnderpearlItem) pearlFrom = p.position();
		long mark = agent.guard.blockMark();
		var r = mc.gameMode.useItem(p, InteractionHand.MAIN_HAND);
		if (blocked(mark)) return;
		if (!r.consumesAction()) {
			fail(ErrorCode.INVALID_ARGUMENT, "throwing the " + Inv.id(item) + " had no effect");
			return;
		}
		p.swing(InteractionHand.MAIN_HAND, net.minecraft.world.item.component.SwingAnimation.DEFAULT, true);
		fired(p);
	}

	private boolean blocked(long mark) {
		var v = agent.guard.blockedAfter(mark);
		if (v == null) return false;
		fail(v.code(), v.reason() + " (after " + shots + " shot(s))", v.hint());
		return true;
	}

	/** 發射前記下附近已有的投射物和目標的受傷狀態，好認出自己這一發。 */
	private void beforeFire(Minecraft mc, LocalPlayer p) {
		before.clear();
		for (Projectile e : mc.level.getEntitiesOfClass(Projectile.class, p.getBoundingBox().inflate(RANGE))) before.add(e.getId());
		targetHurt = target instanceof LivingEntity le ? le.hurtTime : 0;
	}

	private void fired(LocalPlayer p) {
		shots++;
		flying = null;
		flyingLast = Projectiles.origin(p);
		flyingVel = null;
		stillTicks = 0;
		goneTicks = 0;
		markProgress();
		enter(Phase.TRACK);
	}

	/** 跟著自己射出去的投射物，直到它消失或停住。 */
	private void track(Minecraft mc, LocalPlayer p) {
		if (target instanceof LivingEntity le && le.hurtTime > targetHurt) targetHurt = 99;
		if (flying == null) {
			for (Projectile e : mc.level.getEntitiesOfClass(Projectile.class, p.getBoundingBox().inflate(8))) {
				if (!before.contains(e.getId()) && e.getOwner() == p) {
					flying = e;
					break;
				}
			}
			if (flying == null && agent.tick() - phaseTick > SPAWN_TICKS) {
				fail(ErrorCode.INVALID_ARGUMENT, "no projectile appeared after shot " + shots);
			}
			return;
		}
		boolean gone = flying.isRemoved();
		if (!gone) {
			Vec3 now = flying.position();
			stillTicks = now.distanceToSqr(flyingLast) < 1e-4 ? stillTicks + 1 : 0;
			if (flying.getDeltaMovement().lengthSqr() > 1e-6) flyingVel = flying.getDeltaMovement();
			flyingLast = now;
		}
		boolean stuck = stillTicks >= 3;
		boolean timedOut = agent.tick() - phaseTick > FLIGHT_TICKS;
		if (shouldWaitImpactSync(gone, stuck, timedOut, target != null, targetHit(), goneTicks)) {
			if (gone) goneTicks++;
			return;
		}
		resolve(mc, p, stuck);
	}

	/** 追蹤階段是否繼續等待：仍在飛行時持續追蹤；有目標且投射物剛消失但目標狀態尚未同步時，給封包最多 IMPACT_SYNC_TICKS 的緩衝。 */
	static boolean shouldWaitImpactSync(boolean gone, boolean stuck, boolean timedOut, boolean hasTarget, boolean targetHit, int goneTicks) {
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
			for (LivingEntity e : mc.level.getEntitiesOfClass(LivingEntity.class, new AABB(flyingLast, flyingLast).inflate(1.5))) {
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
		if (item instanceof ThrowablePotionItem) {
			splash = Fmt.pos(BlockPos.containing(flyingLast));
			Set<String> types = new LinkedHashSet<>();
			for (LivingEntity e : mc.level.getEntitiesOfClass(LivingEntity.class, new AABB(flyingLast, flyingLast).inflate(SPLASH_RADIUS, 2, SPLASH_RADIUS))) {
				if (e.position().distanceTo(flyingLast) < SPLASH_RADIUS) types.add(e == p ? "self" : BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath());
			}
			affected = types.isEmpty() ? "none" : String.join(",", types);
		}
		if (kind == Kind.TRIDENT && stuck) tridentAt = Fmt.pos(BlockPos.containing(flyingLast));
		enter(Phase.AFTER);
	}

	/** 投射物最後的位置沿著飛行方向往前一點，撞到的方塊。 */
	private static BlockPos blockAt(Level level, Vec3 at, Vec3 vel) {
		if (vel == null) return null;
		Vec3 dir = vel.normalize();
		var hit = level.clip(new ClipContext(at.subtract(dir.scale(0.5)), at.add(dir.scale(1.5)), ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE,
			net.minecraft.world.phys.shapes.CollisionContext.empty()));
		return hit.getType() == HitResult.Type.BLOCK ? hit.getBlockPos() : null;
	}

	/** 珍珠等傳送、有忠誠的三叉戟等飛回來，然後射下一發或結束。 */
	private void after(LocalPlayer p) {
		long waited = agent.tick() - phaseTick;
		if (pearlFrom != null && teleported == null) {
			if (p.position().distanceTo(pearlFrom) > 1.5) {
				teleported = Fmt.pos(BlockPos.containing(pearlFrom)) + "->" + Fmt.pos(p.blockPosition());
			} else if (waited < TELEPORT_TICKS) {
				return;
			}
		}
		if (kind == Kind.TRIDENT && loyal) {
			// 有忠誠的會自己飛回來(插在地上時也會)
			if (!flying.isRemoved() && waited < LOYALTY_TICKS) return;
			if (flying.isRemoved()) tridentAt = null;
		}
		boolean targetDone = target != null && (!target.isAlive() || target.isRemoved());
		if (shots >= count || targetDone || !canShootAgain(p)) {
			finish();
			return;
		}
		enter(Phase.SETTLE);
	}

	/** 還有東西可以射：丟擲物、三叉戟還在背包；弓有箭；弩上好箭或有箭可以上。 */
	private boolean canShootAgain(LocalPlayer p) {
		if (Inv.countWithOffhand(p, item, matcher) == 0) return false;
		if (kind != Kind.BOW && kind != Kind.CROSSBOW || p.getAbilities().instabuild) return true;
		if (kind == Kind.CROSSBOW && Inv.find(p, s -> s.getItem() instanceof CrossbowItem && CrossbowItem.isCharged(s)) >= 0) return true;
		return Inv.count(p, s -> s.is(ItemTags.ARROWS)) > 0 || p.getOffhandItem().is(ItemTags.ARROWS);
	}

	private void finish() {
		Kv kv = Kv.of().put("item", Inv.id(item)).put("shots", shots).put("hits", hits).put("last", last == null ? "none" : last);
		if (landed != null && last != null && last.equals("miss")) kv.put("landed", Fmt.pos(BlockPos.containing(landed)));
		if (target instanceof LivingEntity le) kv.put("target_alive", le.isAlive() && !le.isRemoved()).put("target_hp", round(Math.max(0, le.getHealth())));
		if (target instanceof EndCrystal) kv.put("target_alive", !target.isRemoved());
		kv.put("arc", high ? "high" : "low").put("splash", splash).put("affected", affected).put("teleported", teleported).put("trident_at", tridentAt);
		String hint = tridentAt != null ? "the trident stays where it landed; goto trident_at to pick it up"
			: kind == Kind.BOW || kind == Kind.CROSSBOW ? "arrows are not picked up automatically" : null;
		if (hint != null) kv.quoted("hint", hint);
		done(kv.toString());
	}

	private static void syncRotation(LocalPlayer p) {
		p.connection.send(new ServerboundMovePlayerPacket.Rot(p.getYRot(), p.getXRot(), p.onGround(), p.horizontalCollision));
	}

	private static void releaseKeys(Minecraft mc) {
		mc.options.keyUp.setDown(false);
		mc.options.keyDown.setDown(false);
		mc.options.keyLeft.setDown(false);
		mc.options.keyRight.setDown(false);
		mc.options.keyJump.setDown(false);
		mc.options.keySprint.setDown(false);
		if (mc.player != null) mc.player.setSprinting(false);
	}

	private void enter(Phase next) {
		phase = next;
		phaseTick = agent.tick();
		if (next == Phase.AIM) {
			aimYaw = Float.NaN;
			aimPitch = Float.NaN;
		}
	}

	@Override
	protected void onStop(Minecraft mc) {
		var p = mc.player;
		if (p != null && p.isUsingItem() && (phase == Phase.DRAW || phase == Phase.CHARGE)) UseKey.cancelUse(mc);
		else mc.options.keyUse.setDown(false);
	}

	/** 被反射打斷就結束(S4.2n)，不在反射之後自己接著射。 */
	@Override
	protected void onSuspend(Minecraft mc) {
		onStop(mc);
		fail(ErrorCode.INTERRUPTED, "interrupted by a reflex after " + shots + " shot(s)", "check get_surroundings, then shoot again if still needed");
	}

	@Override
	protected void onShiftTimers(long pausedTicks) {
		phaseTick += pausedTicks;
	}
}
