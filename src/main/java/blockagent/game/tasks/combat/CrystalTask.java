package blockagent.game.tasks.combat;


import blockagent.game.tasks.Moves;
import blockagent.game.tasks.Task;
import baritone.api.pathing.goals.GoalBlock;
import blockagent.core.combat.CrystalCover;
import blockagent.core.combat.DragonPolicy;
import blockagent.core.world.Hazards;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.build.Facing;
import blockagent.game.Fmt;
import blockagent.game.scan.HazardScan;
import blockagent.game.Inv;
import blockagent.game.world.OwnershipTracker;
import blockagent.game.world.RuleGuard;
import blockagent.game.scan.SurvivalScan;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.core.result.ToolResult;
import blockagent.game.scan.Sense;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * 近戰打終界水晶(attack target=end_crystal，docs/SPEC.md §4)：水晶一打就爆炸，在打得到的範圍內挑站位，
 * 需要時在站位和水晶之間放一格身上的方塊擋住部分爆炸，確認挨完這一炸血還在停手線以上、不會被推下去才出手。
 * <ol>
 *   <li>挑站位({@link CrystalCover#pick})：水晶周圍 {@link #STANCE_RADIUS} 格、腳在水晶底部那格往下 {@link #STANCE_BELOW} 格到往上
 *   {@link #STANCE_ABOVE} 格之間站得住、不碰火、手搆得到也看得到水晶的格子，離現在的位置近的先算，最多 {@link #MAX_STANCES} 個。</li>
 *   <li>走過去、放擋塊(等伺服器確認)。</li>
 *   <li>照實際的位置和方塊再用 {@link RuleGuard#canMeleeCrystal}(受保護對象檢查跟 shoot 共用)檢查一次才打。</li>
 * </ol>
 * 被反射接手後重新挑站位。打完之後的龍息、龍頭和翅膀交給反射。
 */
public final class CrystalTask extends Task {
	/**
	 * 站位離水晶那一直行的水平範圍(格)：水晶碰撞箱寬 2 格(邊緣離中心 1 格)，手長 3 格，腳在 4 格外時眼睛到碰撞箱已超過 3 格。
	 */
	static final int STANCE_RADIUS = 4;
	/**
	 * 站位腳的高度(相對水晶底部那格)：水晶碰撞箱高 2 格，眼睛比腳高 1.62 格；腳低 3 格時眼睛比水晶底部低 1.4 格，
	 * 再低只剩貼在水晶正下方才搆得到(那裡多半是柱子本身)；腳高 1 格時眼睛已在碰撞箱中段。
	 */
	static final int STANCE_BELOW = 3, STANCE_ABOVE = 1;
	/** 最多算幾個站位：每個站位最多算 1 + 2 × 9 次露出比例(擋塊候選，對角 4 格時)，每次 45 條射線，一 tick 內算得完。 */
	static final int MAX_STANCES = 24;
	/** 挑站位時手長扣掉這麼多(格)：Baritone 停在格子中心附近，偏差在 0.2 格內(經驗值)。 */
	private static final double REACH_MARGIN = 0.2;
	/** 看水晶的點：碰撞箱中心，以及往上、往下各半格(擋塊可能擋住其中一條線)。 */
	private static final double[] AIM_OFFSETS = {0, 0.5, -0.5};
	/** 到了站位卻搆不到、擋塊貼不上時重新挑站位，最多幾次。 */
	private static final int MAX_REPLANS = 3;
	/** 走不過去多久放棄(同 GatewayTask)。 */
	private static final int IDLE_TICKS = 100;
	/** 放擋塊後等伺服器確認的上限(tick)：多人伺服器延遲 1 秒內都等得到(同 StonecutTask 放切石機)。 */
	private static final int PLACE_TICKS = 20;
	/** 打下去後等水晶消失的上限(tick)：攻擊封包、爆炸、移除實體來回一趟(同上)。 */
	private static final int BREAK_TICKS = 20;
	/** 水晶消失後再等幾 tick 讀血量：扣血的封包跟在移除實體之後，同一 tick 或下一 tick 就到(經驗值，多留幾 tick)。 */
	private static final int SETTLE_TICKS = 5;

	private enum Phase {PLAN, WALK, PLACE, CONFIRM, HIT, BROKEN}

	private final EndCrystal crystal;
	private Phase phase = Phase.WALK;
	private CrystalCover.Option option;
	private Item block;
	private CompletableFuture<OwnershipTracker.Confirmation> confirm;
	private long phaseTick;
	private int idleTicks;
	private boolean placed;
	private boolean swung;
	private int replans;
	private double hpBefore;
	private double expected;

	private CrystalTask(Agent agent, EndCrystal crystal, CrystalCover.Option option) {
		super(agent, "attack");
		this.crystal = crystal;
		this.option = option;
	}

	@Override
	public String describe() {
		return "打 終界水晶";
	}

	@Override
	public String progress() {
		Kv kv = Kv.of().put("target", "end_crystal").put("id", crystal.getId()).put("state", phase.name().toLowerCase(java.util.Locale.ROOT));
		if (option != null) {
			kv.put("stance", cellText(option.stance()));
			if (option.cover() != null) kv.put("cover", cellText(option.cover()));
			kv.put("expected_damage", Math.round(option.taken() * 10) / 10.0);
		}
		return kv.toString();
	}

	@Override
	public boolean moves() {
		return true;
	}

	/** attack(target=end_crystal) 的入口：先挑好站位，挑不到直接回錯誤；挑到了才開任務。 */
	public static ToolResult begin(Agent a, Minecraft mc, EndCrystal crystal, Kv who, boolean replace) {
		RuleGuard.Verdict spares = a.guard.crystalBlastSpares(mc.player, crystal);
		if (!spares.allowed()) return ToolResult.error(spares.code(), who, spares.reason(), spares.hint());
		Plan plan = plan(a, mc, crystal);
		if (plan.error() != null) return ToolResult.error(plan.error().code(), who, plan.error().reason(), plan.error().hint());
		CrystalTask task = new CrystalTask(a, crystal, plan.option());
		return a.tasks.start(task, replace, who.put("stance", cellText(plan.option().stance()))
			.put("cover", plan.option().cover() == null ? "none" : cellText(plan.option().cover()))
			.put("expected_damage", Math.round(plan.option().taken() * 10) / 10.0).toString());
	}

	private record Plan(CrystalCover.Option option, RuleGuard.Verdict error) {
	}

	/** 挑站位和擋塊；挑不到時 error 說明為什麼。 */
	private static Plan plan(Agent a, Minecraft mc, EndCrystal crystal) {
		LocalPlayer p = mc.player;
		Level level = mc.level;
		Item block = coverItem(p);
		BlockPos k = crystal.blockPosition();
		List<CrystalCover.Cell> stances = new ArrayList<>();
		CrystalCover.Cell from = cell(p.blockPosition());
		for (BlockPos f : BlockPos.betweenClosed(k.offset(-STANCE_RADIUS, -STANCE_BELOW, -STANCE_RADIUS),
			k.offset(STANCE_RADIUS, STANCE_ABOVE, STANCE_RADIUS))) {
			if (!HazardScan.standable(level, f) || HazardScan.burnTouches(level, f)) continue;
			if (!reaches(p, crystal, eyeAt(p, f))) continue;
			stances.add(cell(f));
		}
		stances.sort(java.util.Comparator.comparingDouble(s -> Math.sqrt(new BlockPos(s.x(), s.y(), s.z()).distSqr(p.blockPosition()))));
		if (stances.size() > MAX_STANCES) stances = new ArrayList<>(stances.subList(0, MAX_STANCES));
		double hp = SurvivalScan.hp(p), stop = SurvivalScan.stopHp(mc);
		var pick = CrystalCover.pick(stances, from, k.getX(), k.getZ(), block != null, hp, stop, new WorldProbe(a, mc, crystal));
		if (pick.best() != null) return new Plan(pick.best(), null);
		CrystalCover.Option least = pick.leastTaken();
		if (least == null) {
			return new Plan(null, new RuleGuard.Verdict(false, ErrorCode.PATH_BLOCKED,
				"no spot within reach of the crystal where you can stand and see it",
				"goto next to the crystal first (on top of its pillar); break iron bars that are in the way"));
		}
		String why = least.blast().pushedIntoDanger() && CrystalCover.survives(hp, stop, least.taken())
			? "the blast would knock you off or into danger from every spot within reach"
			: "even the best spot within reach takes about " + Math.round(least.taken()) + " of your " + Math.round(hp)
			+ " health (stop line " + Math.round(stop) + ")";
		String hint = block == null
			? "bring throwaway blocks (e.g. cobblestone) to put between you and the crystal, or shoot it from more than "
			+ (int) RuleGuard.CRYSTAL_HURT_RADIUS + " blocks"
			: "heal up or wear better armor, or shoot it from more than " + (int) RuleGuard.CRYSTAL_HURT_RADIUS + " blocks";
		return new Plan(null, new RuleGuard.Verdict(false, ErrorCode.INVALID_ARGUMENT, why + (block == null ? "; no blocks to put in between" : ""), hint));
	}

	/** 由世界狀態檢查站位、掩體與爆炸。 */
	private static final class WorldProbe implements CrystalCover.Probe {
		private final Agent agent;
		private final Minecraft mc;
		private final LocalPlayer p;
		private final EndCrystal crystal;

		WorldProbe(Agent agent, Minecraft mc, EndCrystal crystal) {
			this.agent = agent;
			this.mc = mc;
			this.p = mc.player;
			this.crystal = crystal;
		}

		@Override
		public boolean usable(CrystalCover.Cell stance, CrystalCover.Cell cover) {
			BlockPos feet = pos(stance);
			Vec3 eye = eyeAt(p, feet);
			if (cover != null && !placeable(agent, mc, crystal, feet, eye, pos(cover))) return false;
			return aimPoint(p, crystal, eye, cover == null ? null : pos(cover)) != null;
		}

		@Override
		public Hazards.Blast blast(CrystalCover.Cell stance, CrystalCover.Cell cover) {
			return RuleGuard.crystalBlast(p, crystal, boxAt(p, pos(stance)), cover == null ? null : pos(cover));
		}
	}

	// ---- 執行 ----

	@Override
	protected void start(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (p.containerMenu != p.inventoryMenu) p.closeContainer();
		Bari.stopAll();
		enter(Phase.WALK);
	}

	@Override
	protected void tick(Minecraft mc) {
		if (phase != Phase.BROKEN && (crystal.isRemoved() || !crystal.isAlive())) {
			if (swung) {
				enter(Phase.BROKEN);
			} else {
				fail(ErrorCode.NOT_FOUND, "the end crystal is gone");
				return;
			}
		}
		switch (phase) {
			case PLAN -> replan(mc);
			case WALK -> walk(mc);
			case PLACE -> place(mc);
			case CONFIRM -> confirm(mc);
			case HIT -> hit(mc);
			case BROKEN -> broken(mc);
		}
	}

	@Override
	protected void onStop(Minecraft mc) {
		Bari.stopAll();
	}

	/** 反射(進食、自衛、躲龍息)接手過：位置和血量都變了，還沒打下去就重新挑站位。 */
	@Override
	protected void onResume(Minecraft mc) {
		if (swung) return;
		replans = 0;
		enter(Phase.PLAN);
	}

	private void enter(Phase next) {
		phase = next;
		phaseTick = agent.tick();
		idleTicks = 0;
		resetApproach();
	}

	private void replan(Minecraft mc) {
		if (++replans > MAX_REPLANS) {
			fail(ErrorCode.PATH_BLOCKED, "could not settle at a spot within reach of the crystal", "goto next to the crystal first, then attack again");
			return;
		}
		RuleGuard.Verdict spares = agent.guard.crystalBlastSpares(mc.player, crystal);
		if (!spares.allowed()) {
			fail(spares.code(), spares.reason(), spares.hint());
			return;
		}
		Plan plan = plan(agent, mc, crystal);
		if (plan.error() != null) {
			fail(plan.error().code(), plan.error().reason(), plan.error().hint());
			return;
		}
		option = plan.option();
		placed = false;
		markProgress();
		enter(Phase.WALK);
	}

	private void walk(Minecraft mc) {
		LocalPlayer p = mc.player;
		BlockPos stance = pos(option.stance());
		if (p.blockPosition().equals(stance) && p.onGround()) {
			Bari.stopAll();
			markProgress();
			enter(option.cover() == null ? Phase.HIT : Phase.PLACE);
			return;
		}
		trackApproach(mc, stance);
		if (!Bari.isWalking()) {
			if (++idleTicks > IDLE_TICKS) {
				fail(ErrorCode.PATH_BLOCKED, "cannot walk to " + Fmt.pos(stance) + " next to the crystal",
					"goto next to the crystal first, then attack again");
				return;
			}
			path(new GoalBlock(stance));
		} else {
			idleTicks = 0;
		}
	}

	private void place(Minecraft mc) {
		LocalPlayer p = mc.player;
		BlockPos cover = pos(option.cover());
		if (!mc.level.getBlockState(cover).getCollisionShape(mc.level, cover).isEmpty()) {
			enter(Phase.HIT);
			return;
		}
		block = coverItem(p);
		if (block == null) {
			fail(ErrorCode.MISSING_MATERIALS, "ran out of blocks to put between you and the crystal", "bring throwaway blocks (e.g. cobblestone)");
			return;
		}
		Direction support = support(mc.level, cover, p.blockPosition());
		if (support == null || !Moves.canReach(p, cover)) {
			enter(Phase.PLAN);
			return;
		}
		if (!Inv.selectInHandWithOffhand(mc, s -> s.is(block))) {
			fail(ErrorCode.INVALID_ARGUMENT, "could not take " + Inv.id(block) + " into the hand");
			return;
		}
		long mark = agent.guard.blockMark();
		var r = Moves.useOn(mc, cover.relative(support), support.getOpposite());
		var blocked = agent.guard.blockedAfter(mark);
		if (blocked != null) {
			fail(blocked.code(), blocked.reason(), blocked.hint());
			return;
		}
		if (!r.consumesAction()) {
			fail(ErrorCode.INVALID_ARGUMENT, "could not place " + Inv.id(block) + " at " + Fmt.pos(cover));
			return;
		}
		confirm = agent.tracker.confirmPlacement(mc.level, cover, ((BlockItem) block).getBlock());
		enter(Phase.CONFIRM);
	}

	private void confirm(Minecraft mc) {
		if (confirm.isDone()) {
			BlockState st = confirm.join().state();
			if (st == null || st.getCollisionShape(mc.level, pos(option.cover())).isEmpty()) {
				fail(ErrorCode.INVALID_ARGUMENT, "the block at " + Fmt.pos(pos(option.cover())) + " was not placed");
				return;
			}
			placed = true;
			markProgress();
			enter(Phase.HIT);
		} else if (agent.tick() - phaseTick > PLACE_TICKS) {
			fail(ErrorCode.TIMEOUT, "no server confirmation for the block at " + Fmt.pos(pos(option.cover())));
		}
	}

	private void hit(Minecraft mc) {
		if (swung) {
			if (agent.tick() - phaseTick > BREAK_TICKS) fail(ErrorCode.TIMEOUT, "hit the crystal but it did not break");
			return;
		}
		LocalPlayer p = mc.player;
		if (!p.isWithinEntityInteractionRange(crystal, 0)) {
			enter(Phase.PLAN);
			return;
		}
		Vec3 aim = aimPoint(p, crystal, p.getEyePosition(), null);
		if (aim == null) {
			fail(ErrorCode.PATH_BLOCKED, "a block is between your eyes and the crystal", "break it or attack again from another spot");
			return;
		}
		Inv.selectBestWeapon(mc, _ -> true);
		RuleGuard.Verdict v = agent.guard.canAttack(crystal);
		if (!v.allowed()) {
			fail(v.code(), v.reason(), v.hint());
			return;
		}
		expected = RuleGuard.crystalBlast(p, crystal, p.getBoundingBox(), null).taken();
		hpBefore = SurvivalScan.hp(p);
		swung = true;
		Moves.lookAt(p, aim);
		mc.gameMode.attack(p, crystal);
		p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		phaseTick = agent.tick();
		markProgress();
	}

	private void broken(Minecraft mc) {
		if (agent.tick() - phaseTick < SETTLE_TICKS) return;
		double lost = Math.max(0, hpBefore - SurvivalScan.hp(mc.player));
		Kv kv = Kv.of().put("crystal", "destroyed").put("stance", cellText(option.stance()))
			.put("cover", placed ? cellText(option.cover()) : "none")
			.put("hp", Math.round(SurvivalScan.hp(mc.player))).put("lost", Math.round(lost * 10) / 10.0)
			.put("expected_damage", Math.round(expected * 10) / 10.0);
		done(kv.toString());
	}

	// ---- 幾何 ----

	/** 身上(主背包、副手)可以拿來擋的方塊：Baritone 認得的拋棄式方塊，不會掉下來的(沙、礫石放在半空會掉)。 */
	static Item coverItem(LocalPlayer p) {
		List<Item> ok = Bari.throwawayItems();
		for (int i = 0; i < Inv.MAIN_SIZE; i++) {
			if (usableBlock(p.getInventory().getItem(i), ok)) return p.getInventory().getItem(i).getItem();
		}
		return usableBlock(p.getOffhandItem(), ok) ? p.getOffhandItem().getItem() : null;
	}

	private static boolean usableBlock(ItemStack s, List<Item> ok) {
		return !s.isEmpty() && ok.contains(s.getItem()) && s.getItem() instanceof BlockItem bi && !(bi.getBlock() instanceof FallingBlock);
	}

	/** 擋塊放得上去：格子是空的(或可替換)，不跟水晶、站位上的自己或其他擋建築的實體重疊，有可以貼的鄰格，站在站位手搆得到，規矩允許。 */
	private static boolean placeable(Agent agent, Minecraft mc, EndCrystal crystal, BlockPos feet, Vec3 eye, BlockPos cover) {
		LocalPlayer p = mc.player;
		Level level = p.level();
		BlockState st = level.getBlockState(cover);
		if (!st.isAir() && !st.canBeReplaced() || !st.getFluidState().isEmpty()) return false;
		AABB cell = new AABB(cover);
		if (cell.intersects(crystal.getBoundingBox()) || cell.intersects(boxAt(p, feet))) return false;
		if (!Sense.now(mc).in(p, cell, e -> e.blocksBuilding).isEmpty()) return false;
		if (support(level, cover, feet) == null) return false;
		var box = new DragonPolicy.Box(cell.minX, cell.minY, cell.minZ, cell.maxX, cell.maxY, cell.maxZ);
		if (CrystalCover.pointToBox(eye.x, eye.y, eye.z, box) > p.blockInteractionRange() - REACH_MARGIN) return false;
		return agent.guard.canPlaceInto(level, cover).allowed();
	}

	/** 擋塊可以貼的那一面(鄰格是實心、不會被右鍵打開的方塊)；站位的腳和頭兩格不算。 */
	private static Direction support(Level level, BlockPos cover, BlockPos feet) {
		for (Direction d : Direction.values()) {
			BlockPos n = cover.relative(d);
			if (n.equals(feet) || n.equals(feet.above())) continue;
			if (Facing.canPlaceAgainst(level, level.getBlockState(n), n)) return d;
		}
		return null;
	}

	/** 從 eye 看得到的水晶上的點(碰撞箱中心或上下半格；cover 是假設放上的擋塊)；都被擋住回傳 null。 */
	private static Vec3 aimPoint(LocalPlayer p, EndCrystal crystal, Vec3 eye, BlockPos cover) {
		Vec3 c = crystal.getBoundingBox().getCenter();
		for (double dy : AIM_OFFSETS) {
			Vec3 at = c.add(0, dy, 0);
			boolean clear = p.level().clip(new ClipContext(eye, at, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, p)).getType() == HitResult.Type.MISS
				&& (cover == null || !HazardScan.lineHitsCell(eye, at, cover));
			if (clear) return at;
		}
		return null;
	}

	private static boolean reaches(LocalPlayer p, EndCrystal crystal, Vec3 eye) {
		AABB b = crystal.getBoundingBox();
		var box = new DragonPolicy.Box(b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ);
		return CrystalCover.pointToBox(eye.x, eye.y, eye.z, box) <= p.entityInteractionRange() - REACH_MARGIN;
	}

	private static Vec3 eyeAt(LocalPlayer p, BlockPos feet) {
		return new Vec3(feet.getX() + 0.5, feet.getY() + p.getEyeHeight(), feet.getZ() + 0.5);
	}

	/** 站在 feet 那格正中間時的碰撞箱。 */
	private static AABB boxAt(LocalPlayer p, BlockPos feet) {
		double half = p.getBbWidth() / 2.0;
		return new AABB(feet.getX() + 0.5 - half, feet.getY(), feet.getZ() + 0.5 - half,
			feet.getX() + 0.5 + half, feet.getY() + p.getBbHeight(), feet.getZ() + 0.5 + half);
	}

	private static CrystalCover.Cell cell(BlockPos b) {
		return new CrystalCover.Cell(b.getX(), b.getY(), b.getZ());
	}

	private static BlockPos pos(CrystalCover.Cell c) {
		return new BlockPos(c.x(), c.y(), c.z());
	}

	private static String cellText(CrystalCover.Cell c) {
		return Fmt.pos(pos(c));
	}
}
