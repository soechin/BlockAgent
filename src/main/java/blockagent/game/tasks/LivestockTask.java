package blockagent.game.tasks;

import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalNear;
import blockagent.core.CombatPolicy;
import blockagent.core.LivestockPlan;
import blockagent.core.StuckPolicy;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.RuleGuard;
import blockagent.mcp.ErrorCode;
import blockagent.mcp.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * livestock：在圍欄裡一次處理一批同種動物(宰殺取肉、剪羊毛、餵食繁殖)，像玩家一樣從柵欄門進去、隨手關門，
 * 每處理一隻就撿完牠的掉落物(繁殖沒有掉落物)，做完走出門再關上。開工時已經在圍欄裡就不進出、做完留在裡面。
 * 進門與出門前都先收起主副手的引誘與繁殖食物；宰殺只殺成年的並留下種畜({@link LivestockPlan#cullQuota})，
 * 手上是劍而旁邊還有別的動物時只出跳劈，原版暴擊不觸發橫掃(javap 26.3 {@code Player.isSweepAttack}：
 * 蓄滿、非暴擊、在地上、慢速、主手劍才橫掃)。繁殖以伺服器廣播的 {@code EntityEvent.IN_LOVE_HEARTS} 確認發情。
 */
public final class LivestockTask extends Task {
	public enum Action {CULL, SHEAR, BREED}

	/** 走向一隻動物最多花多久(20 秒；經驗值，同 herd)，再久多半被別的動物或地形擋住，換下一隻。 */
	private static final int ACQUIRE_MAX_TICKS = 400;
	/** 繁殖時走向一隻動物最多花多久(10 秒；經驗值，短於原版發情 30 秒，免得第 2 隻走太久錯過第 1 隻)。 */
	private static final int BREED_ACQUIRE_MAX_TICKS = 200;
	/** 餵食後等伺服器廣播愛心事件({@code EntityEvent.IN_LOVE_HEARTS})最多多久(1 秒；經驗值，同 {@link PenGate#CONFIRM_TICKS})。 */
	private static final int FEED_CONFIRM_TICKS = 20;
	/** 打一隻最多花多久(20 秒；經驗值)：受驚亂跑的動物在圍欄裡追得到，打不死多半是被規矩擋下或打不到。 */
	private static final int STRIKE_MAX_TICKS = 400;
	/** 撿一批掉落物最多花多久(10 秒；經驗值)，撿到一個就重算；只算真的在撿的時間，不含開關門。 */
	private static final int COLLECT_MAX_TICKS = 200;
	/** 重新規劃路線的最短間隔：動物會移動，每秒重算一次就夠(經驗值，同 herd)。 */
	private static final int REPATH_TICKS = 20;
	/** 目標動物移動超過這麼遠才換目的地(格；經驗值，同 herd，避免每 tick 重新尋路打斷走路)。 */
	private static final double RETARGET_DISTANCE = 2;
	/** 卡在門格裡往前擠最多多久：取脫困反射判定走路卡住門檻的 4/5(8 秒；經驗值，同 herd 等落後動物)。 */
	private static final int DOORWAY_MAX_TICKS = StuckPolicy.Category.WALK.ticks() * 4 / 5;
	/** 原版橫掃的範圍：目標碰撞箱往旁邊放大 1 格、上下 0.25 格(同 {@link RuleGuard#protectedNearTarget})。 */
	private static final double SWEEP_XZ = 1.0, SWEEP_Y = 0.25;
	/**
	 * 看旁邊有沒有會被橫掃到的動物時再多看這麼遠(格)：客戶端看到的動物位置落後伺服器幾 tick，受驚亂跑的牛在客戶端離目標 1.43 格、
	 * 伺服器端已在 1 格內被掃到(gametest 實測差約半格)，留一倍餘裕(經驗值)。
	 */
	private static final double SWEEP_MARGIN = 1.0;
	/**
	 * 開門前等欄內動物離門那格中心至少這麼遠(水平，格；經驗值)：貼在門邊的動物會在門一開時跟人在門口換位子溜出去，
	 * 關門前等門板讓開的那段時間就走掉了(gametest 實測，溜出去的牛開門時離門中心約 1.15 格，開門時 1.66 格的小牛幾秒內就走到門邊)。
	 * 2 格涵蓋門內那格與左右兩格。
	 */
	private static final double GATE_CLEAR_DISTANCE = 2.0;
	/** 開門前最多等門口的動物走開多久(5 秒；經驗值)，之後照開。 */
	private static final int GATE_WAIT_MAX_TICKS = 100;

	private enum Phase {ENTER, SHUT, WORK, COLLECT, EXIT, CLOSE}

	/** 圍欄裡的這種動物：成年的、幼年的、可以剪的(只有剪羊毛時)。 */
	public record Census(List<Animal> adults, List<Animal> babies, List<Animal> shearable) {
	}

	private final ClientLevel level;
	private final String type;
	private final HerdTask.Pen pen;
	private final Action action;
	private final int wanted;
	private final int keep;
	private final Predicate<ItemStack> lure;
	private final Predicate<ItemStack> food;
	/** 開工時已經在圍欄裡：不進出圍欄、不開關門。 */
	private final boolean startedInside;
	/** 開工時圍欄裡所有動物的 ID(算逃出去幾隻)。 */
	private final Set<Integer> animalsAtStart;
	private final BlockPos inner;

	private Phase phase;
	private int phaseTicks;
	private int handled;
	private final Set<Integer> killed = new HashSet<>();
	private final Set<Integer> bred = new HashSet<>();
	private final Set<Integer> skipped = new HashSet<>();
	private final Map<String, Integer> skipReasons = new TreeMap<>();
	private final Map<Integer, Vec3> drops = new HashMap<>();
	private final LinkedHashMap<String, Integer> picked = new LinkedHashMap<>();
	private final List<BlockPos> dropsLeft = new ArrayList<>();
	private Animal target;
	private long targetSince;
	private Animal feeding;
	private long fedSentAt;
	private Animal firstMate;
	private long firstMateAt;
	private int fedTotal;
	private long actedAt = -1;
	private Vec3 actedAtPos;
	private boolean attacked;
	private boolean jumpedForCrit;
	private int collectTicks;
	private BlockPos gateClicked;
	private long gateClickedAt;
	private Goal goal;
	private BlockPos goalPos;
	private long lastPathTick = Long.MIN_VALUE / 2;
	private int pathFailures;
	private int doorwayTicks;
	private int gateWaitTicks;
	private boolean forwardHeld;
	private String stopped;
	private boolean gateLeftOpen;

	public LivestockTask(Agent agent, ClientLevel level, String type, HerdTask.Pen pen, Action action, int wanted, int keep,
						 Predicate<ItemStack> lure, Predicate<ItemStack> food, boolean startedInside, Set<Integer> animalsAtStart) {
		super(agent, "livestock");
		this.level = level;
		this.type = type;
		this.pen = pen;
		this.action = action;
		this.wanted = wanted;
		this.keep = keep;
		this.lure = lure == null ? s -> false : lure;
		this.food = food == null ? s -> false : food;
		this.startedInside = startedInside;
		this.animalsAtStart = Set.copyOf(animalsAtStart);
		if (pen.gate() != null) {
			int[] out = pen.out(pen.gate());
			inner = pen.gate().offset(-out[0], 0, -out[1]);
		} else {
			inner = null;
		}
		phase = startedInside ? Phase.WORK : Phase.ENTER;
	}

	// ---- 圍欄裡的動物 ----

	private static String typeId(Entity e) {
		return BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString();
	}

	/** 圍欄裡這種、不受保護的動物(寵物等交給守門員判斷的一律不算)。 */
	public static Census census(Minecraft mc, String type, HerdTask.Pen pen) {
		List<Animal> adults = new ArrayList<>(), babies = new ArrayList<>(), shearable = new ArrayList<>();
		for (Entity e : mc.level.getEntities(mc.player, penArea(pen), x -> x.isAlive() && typeId(x).equals(type))) {
			if (!(e instanceof Animal a) || RuleGuard.isProtectedEntity(e) || !HerdTask.penned(e, pen)) continue;
			if (a.isBaby()) {
				babies.add(a);
			} else {
				adults.add(a);
				// 剪過了沒有由實體資料同步(javap 26.3 Sheep.isSheared 讀 DATA_WOOL_ID)，客戶端看得到
				if (a instanceof Sheep s && s.readyForShearing()) shearable.add(a);
			}
		}
		return new Census(adults, babies, shearable);
	}

	/** 圍欄裡所有動物的 ID(不分種類；算有沒有趁開門跑出去)。 */
	public static Set<Integer> animalsInside(Minecraft mc, HerdTask.Pen pen) {
		Set<Integer> ids = new HashSet<>();
		for (Entity e : mc.level.getEntities(mc.player, penArea(pen), x -> x instanceof Animal && x.isAlive() && HerdTask.penned(x, pen))) {
			ids.add(e.getId());
		}
		return ids;
	}

	private static net.minecraft.world.phys.AABB penArea(HerdTask.Pen pen) {
		var b = pen.area();
		return new net.minecraft.world.phys.AABB(b.minX(), b.minY() - 1, b.minZ(), b.maxX() + 1, b.maxY() + 2, b.maxZ() + 1);
	}

	private boolean insidePen(Entity e) {
		BlockPos b = e.blockPosition();
		return pen.area().contains(b.getX(), b.getY(), b.getZ());
	}

	// ---- 任務 ----

	private String doneKey() {
		return switch (action) {
			case CULL -> "killed";
			case SHEAR -> "sheared";
			case BREED -> "pairs";
		};
	}

	@Override
	public String describe() {
		String what = BuiltInRegistries.ENTITY_TYPE.getValue(net.minecraft.resources.Identifier.parse(type)).getDescription().getString();
		return switch (action) {
			case CULL -> "宰殺 " + what;
			case SHEAR -> "剪 " + what + " 的毛";
			case BREED -> "繁殖 " + what;
		};
	}

	@Override
	public Progress hudProgress() {
		return new Progress(handled, wanted);
	}

	@Override
	public String progress() {
		return Kv.of().put("action", action.name().toLowerCase(java.util.Locale.ROOT)).put("target", type.replace("minecraft:", ""))
			.put(doneKey(), handled + "/" + wanted).put("phase", phase.name().toLowerCase(java.util.Locale.ROOT)).toString();
	}

	@Override
	public boolean moves() {
		return true;
	}

	/** 在圍欄裡不衝刺(撞開動物)、不挖不放(挖穿柵欄或墊方塊翻過去，動物會從缺口跑掉)。 */
	@Override
	public void adjustBaritone(baritone.api.Settings s) {
		s.allowSprint.value = false;
		s.allowBreak.value = false;
		s.allowPlace.value = false;
	}

	@Override
	protected void tick(Minecraft mc) {
		if (mc.level != level) {
			fail(ErrorCode.INTERRUPTED, "dimension changed");
			return;
		}
		phaseTicks++;
		switch (phase) {
			case ENTER -> enterPen(mc);
			case SHUT -> shut(mc);
			case WORK -> work(mc);
			case COLLECT -> collect(mc);
			case EXIT -> exitPen(mc);
			case CLOSE -> close(mc);
		}
	}

	private void enter(Phase next) {
		phase = next;
		phaseTicks = 0;
		gateClicked = null;
		feeding = null;
		jumpedForCrit = false;
		doorwayTicks = 0;
		gateWaitTicks = 0;
		releaseForward(Minecraft.getInstance());
		stopWalking();
		resetApproach();
		markProgress();
	}

	// ---- 走路 ----

	private void stopWalking() {
		if (goal != null || Bari.busy()) Bari.stopAll();
		goal = null;
		goalPos = null;
	}

	/**
	 * 往 {@code pos} 附近走；目的地移動不到 {@code tolerance} 格又還在走就不重算。
	 * 走不到(Baritone 停了又沒到)累計到上限回 false。
	 */
	private boolean walk(BlockPos pos, Goal g, double tolerance) {
		boolean retarget = goalPos == null || Math.sqrt(pos.distSqr(goalPos)) > tolerance;
		if (!retarget && (Bari.busy() || agent.tick() - lastPathTick < REPATH_TICKS)) return true;
		if (!retarget && StuckPolicy.isExhausted(++pathFailures)) return false;
		if (retarget) {
			pathFailures = 0;
			resetApproach();
		}
		goalPos = pos;
		goal = g;
		lastPathTick = agent.tick();
		path(g);
		return true;
	}

	/** 走到某一格(進出門時的門內、門外那格：都是直直穿過門，不讓 Baritone 斜著擠過門格)。 */
	private boolean walkTo(Minecraft mc, BlockPos cell) {
		trackApproach(mc, cell);
		return walk(cell, new GoalBlock(cell), 0);
	}

	/**
	 * 穿過門口到門內(外)那格：還沒進門格時由 Baritone 走到門口；身體已在門格裡就看著那格自己往前走，把擋在門口的動物擠開
	 * (Baritone 不把動物當障礙，被擋住或被擠到門格側邊就規劃不出路，gametest 實測)。走不過去回 false。
	 */
	private boolean passDoor(Minecraft mc, BlockPos cell) {
		LocalPlayer p = mc.player;
		if (!PenGate.standingIn(p, pen.gate())) {
			releaseForward(mc);
			return walkTo(mc, cell);
		}
		if (++doorwayTicks > DOORWAY_MAX_TICKS) {
			releaseForward(mc);
			return false;
		}
		stopWalking();
		trackApproach(mc, cell);
		if (agent.control.userLooking()) {
			releaseForward(mc);
			return true;
		}
		Moves.lookAtWithPitch(p, Vec3.atCenterOf(cell), 0);
		mc.options.keyUp.setDown(true);
		forwardHeld = true;
		return true;
	}

	private void releaseForward(Minecraft mc) {
		if (forwardHeld && mc != null && mc.options != null) mc.options.keyUp.setDown(false);
		forwardHeld = false;
	}

	/** 開門前收起動物會跟的主副手食物(原版主手、副手都會引誘，javap 26.3 TemptGoal.shouldFollow)。 */
	private void putLureAway(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (lure.test(p.getOffhandItem())) Inv.pullOffhandToMain(mc, lure);
		if (lure.test(p.getMainHandItem())) Inv.selectInHand(mc, lure.negate());
	}

	// ---- 進圍欄 ----

	/** 收起引誘食物 → 走到門外那格 → 自己開門 → 走到門內那格；進來後關門({@link #shut})。 */
	private void enterPen(Minecraft mc) {
		putLureAway(mc);
		LocalPlayer p = mc.player;
		BlockPos g = pen.gate();
		if (insidePen(p) && !PenGate.standingIn(p, g)) {
			enter(Phase.SHUT);
			return;
		}
		if (awaitingGate(g, true)) return;
		boolean atDoor = p.blockPosition().equals(pen.outside()) || PenGate.standingIn(p, g);
		if (!atDoor && !PenGate.isOpen(level, g)) {
			if (!walkTo(mc, pen.outside())) fail(ErrorCode.PATH_BLOCKED, "cannot reach the gate at " + Fmt.pos(g), "check the way to the pen with inspect_area");
			return;
		}
		if (!PenGate.isOpen(level, g)) {
			if (!waitGateClear(mc, g)) clickGate(mc, g);
			return;
		}
		if (!passDoor(mc, inner)) {
			fail(ErrorCode.PATH_BLOCKED, "cannot walk into the pen through the gate at " + Fmt.pos(g), "animals may be crowding the gate; check the gate with inspect_area");
		}
	}

	/** 進來後從裡面把門關上(等擋在門板上的動物讓開，最多 {@link PenGate#CLEAR_MAX_TICKS})。 */
	private void shut(Minecraft mc) {
		LocalPlayer p = mc.player;
		BlockPos g = pen.gate();
		if (awaitingGate(g, false)) return;
		if (!PenGate.isOpen(level, g)) {
			enter(Phase.WORK);
			return;
		}
		if (PenGate.standingIn(p, g) || !Moves.canReach(p, g)) {
			if (!walkTo(mc, inner)) enter(Phase.WORK);
			return;
		}
		stopWalking();
		if (PenGate.panelBlocked(mc, g) && phaseTicks <= PenGate.CLEAR_MAX_TICKS) return;
		clickGate(mc, g);
	}

	/** 開門前等門口的欄內動物走開(最多 {@link #GATE_WAIT_MAX_TICKS})；還要等回 true。 */
	private boolean waitGateClear(Minecraft mc, BlockPos g) {
		if (gateWaitTicks >= GATE_WAIT_MAX_TICKS) return false;
		double cx = g.getX() + 0.5, cz = g.getZ() + 0.5;
		boolean crowded = !level.getEntities(mc.player, new AABB(g).inflate(GATE_CLEAR_DISTANCE, 1, GATE_CLEAR_DISTANCE),
			e -> e instanceof Animal && e.isAlive() && HerdTask.penned(e, pen)
				&& Math.hypot(e.getX() - cx, e.getZ() - cz) < GATE_CLEAR_DISTANCE).isEmpty();
		if (!crowded) return false;
		// 等待是刻意的：別讓脫困反射當成卡住
		if (gateWaitTicks++ == 0) markProgress();
		stopWalking();
		return true;
	}

	private void clickGate(Minecraft mc, BlockPos g) {
		stopWalking();
		PenGate.click(mc, g);
		gateClicked = g;
		gateClickedAt = agent.tick();
	}

	/** 剛點了門、還在等方塊更新成 {@code open}：等到了或等太久都結束等待；還在等回 true。 */
	private boolean awaitingGate(BlockPos g, boolean open) {
		if (gateClicked == null) return false;
		if (PenGate.isOpen(level, g) != open && agent.tick() - gateClickedAt <= PenGate.CONFIRM_TICKS) return true;
		gateClicked = null;
		markProgress();
		return false;
	}

	// ---- 宰殺/剪毛/繁殖 ----

	/** 收到伺服器的愛心粒子事件(EntityEvent.IN_LOVE_HEARTS)：確認剛餵下的動物真的進入發情。 */
	public void onLoveHearts(Entity entity) {
		if (action != Action.BREED || feeding == null || entity.getId() != feeding.getId()) return;
		Animal confirmed = feeding;
		feeding = null;
		target = null;
		bred.add(confirmed.getId());
		fedTotal++;
		markProgress();
		if (firstMate == null) {
			firstMate = confirmed;
			firstMateAt = agent.tick();
		} else {
			handled++;
			firstMate = null;
		}
	}

	private void work(Minecraft mc) {
		if (action == Action.BREED) {
			if (feeding != null) {
				if (!feeding.isAlive() || !HerdTask.penned(feeding, pen)) {
					Animal gone = feeding;
					feeding = null;
					skip(gone, gone.isAlive() ? "left_pen" : "gone");
					return;
				}
				if (agent.tick() - fedSentAt <= FEED_CONFIRM_TICKS) return;
				Animal unready = feeding;
				feeding = null;
				skip(unready, "not_ready");
				return;
			}
			if (firstMate != null && (!firstMate.isAlive() || !HerdTask.penned(firstMate, pen)
				|| agent.tick() - firstMateAt > LivestockPlan.LOVE_MATE_WINDOW_TICKS)) {
				firstMate = null;
				target = null;
				stopWalking();
			}
		}
		if (target == null || !target.isAlive() && !(action == Action.CULL && attacked)) {
			if (!pickTarget(mc)) return;
		}
		if (action == Action.CULL && attacked && target.isDeadOrDying()) {
			killed.add(target.getId());
			handled++;
			startCollect(target.position());
			return;
		}
		if (!target.isAlive() || !HerdTask.penned(target, pen)) {
			skip(target.isAlive() ? "left_pen" : "gone");
			return;
		}
		LocalPlayer p = mc.player;
		int limit = action == Action.BREED ? BREED_ACQUIRE_MAX_TICKS : (attacked ? STRIKE_MAX_TICKS : ACQUIRE_MAX_TICKS);
		if (agent.tick() - targetSince > limit) {
			skip(attacked ? "not_killed" : "unreachable");
			return;
		}
		if (!p.isWithinEntityInteractionRange(target, 0)) {
			jumpedForCrit = false;
			trackApproach(mc, target.position());
			if (!walk(target.blockPosition(), new GoalNear(target.blockPosition(), 1), RETARGET_DISTANCE)) skip("unreachable");
			return;
		}
		stopWalking();
		switch (action) {
			case CULL -> strike(mc, p);
			case SHEAR -> shear(mc, p);
			case BREED -> breed(mc, p);
		}
	}

	/** 挑最近的下一隻；做完或沒有可做的就出圍欄關門。沒挑到回 false。 */
	private boolean pickTarget(Minecraft mc) {
		target = null;
		attacked = false;
		jumpedForCrit = false;
		Census c = census(mc, type, pen);
		if (action == Action.BREED) return pickBreedTarget(mc, c);
		int left = action == Action.CULL ? LivestockPlan.cullQuota(c.adults().size(), keep, wanted - handled) : wanted - handled;
		List<Animal> pool = action == Action.CULL ? c.adults() : c.shearable();
		Animal next = left <= 0 ? null : pool.stream().filter(a -> !skipped.contains(a.getId()))
			.min(Comparator.comparingDouble(a -> a.distanceToSqr(mc.player))).orElse(null);
		if (next == null) {
			if (left > 0) stopped = action == Action.CULL ? "no_more_adults" : "no_more_to_shear";
			else if (action == Action.CULL && handled < wanted) stopped = "kept_breeders";
			enter(startedInside ? Phase.CLOSE : Phase.EXIT);
			return false;
		}
		return beginTarget(next);
	}

	/**
	 * 成對挑選要繁殖的成年動物：已餵完第 1 隻({@link #firstMate})時優先找牠原版配對方形範圍(±8 格)內最近的補位配偶；
	 * 開始新的一對時先確認剩餘食物與成年候選足以成對，並優先挑身邊 ±8 格內就有配偶的個體。
	 */
	private boolean pickBreedTarget(Minecraft mc, Census c) {
		LocalPlayer p = mc.player;
		boolean creative = p.getAbilities().instabuild;
		int foodCount = Inv.countWithOffhand(p, food);
		List<Animal> ready = c.adults().stream()
			.filter(a -> !skipped.contains(a.getId()) && !bred.contains(a.getId()))
			.toList();
		if (firstMate != null) {
			if (foodCount < 1) {
				stopped = "out_of_food";
				firstMate = null;
				enter(startedInside ? Phase.CLOSE : Phase.EXIT);
				return false;
			}
			var box = firstMate.getBoundingBox().inflate(LivestockPlan.PARTNER_RANGE);
			Animal mate = ready.stream().filter(a -> a != firstMate && box.intersects(a.getBoundingBox()))
				.min(Comparator.comparingDouble(a -> a.distanceToSqr(firstMate)))
				.orElseGet(() -> ready.stream().filter(a -> a != firstMate)
					.min(Comparator.comparingDouble(a -> a.distanceToSqr(firstMate))).orElse(null));
			if (mate == null) {
				stopped = "no_mate_ready";
				firstMate = null;
				enter(startedInside ? Phase.CLOSE : Phase.EXIT);
				return false;
			}
			return beginTarget(mate);
		}
		if (handled >= wanted) {
			enter(startedInside ? Phase.CLOSE : Phase.EXIT);
			return false;
		}
		if (foodCount < (creative ? 1 : 2)) {
			stopped = "out_of_food";
			enter(startedInside ? Phase.CLOSE : Phase.EXIT);
			return false;
		}
		if (ready.size() < 2) {
			stopped = skipReasons.containsKey("not_ready") ? "no_mate_ready" : "no_more_adults";
			enter(startedInside ? Phase.CLOSE : Phase.EXIT);
			return false;
		}
		Animal first = ready.stream()
			.filter(a -> {
				var box = a.getBoundingBox().inflate(LivestockPlan.PARTNER_RANGE);
				return ready.stream().anyMatch(other -> other != a && box.intersects(other.getBoundingBox()));
			})
			.min(Comparator.comparingDouble(a -> a.distanceToSqr(p)))
			.orElseGet(() -> ready.stream().min(Comparator.comparingDouble(a -> a.distanceToSqr(p))).orElseThrow());
		return beginTarget(first);
	}

	private boolean beginTarget(Animal next) {
		target = next;
		targetSince = agent.tick();
		resetApproach();
		markProgress();
		return true;
	}

	private void skip(String reason) {
		skip(target, reason);
	}

	private void skip(Animal who, String reason) {
		if (who != null) skipped.add(who.getId());
		skipReasons.merge(reason, 1, Integer::sum);
		target = null;
		stopWalking();
	}

	/**
	 * 打一下：優先用斧頭(不會橫掃)，沒有才用劍；用劍而目標旁邊還有別的動物時只出跳劈(暴擊不橫掃)，
	 * 免得打到要留的種畜或幼崽。
	 */
	private void strike(Minecraft mc, LocalPlayer p) {
		if (!Inv.selectBestWeapon(mc, s -> s.is(ItemTags.AXES))) Inv.selectBestWeapon(mc, s -> true);
		Moves.lookAt(p, target.getBoundingBox().getCenter());
		float cd = p.getAttackStrengthScale(0);
		boolean sword = p.getMainHandItem().is(ItemTags.SWORDS);
		boolean crowded = sword && !level.getEntities(target, target.getBoundingBox().inflate(SWEEP_XZ + SWEEP_MARGIN, SWEEP_Y + SWEEP_MARGIN, SWEEP_XZ + SWEEP_MARGIN),
			e -> e != p && e instanceof LivingEntity && e.isAlive()).isEmpty();
		if (crowded) {
			if (jumpedForCrit && !p.onGround()) {
				// 掉進水槽或抓到梯子時 fallDistance 歸零等不到暴擊；人不在地上不會橫掃，直接砍
				boolean noCrit = p.isInLiquid() || p.onClimbable();
				if (!noCrit && !CombatPolicy.critReady(p.onGround(), p.fallDistance, cd)) return;
				if (noCrit && cd < 0.9f) return;
			} else {
				jumpedForCrit = false;
				if (p.onGround() && cd >= 0.9f) {
					p.setSprinting(false);
					p.jumpFromGround();
					jumpedForCrit = true;
				}
				return;
			}
		} else if (cd < 0.9f) {
			return;
		}
		jumpedForCrit = false;
		var v = agent.guard.canAttack(target);
		if (!v.allowed()) {
			skip("blocked");
			agent.log.log(blockagent.game.ActionLog.Source.ai, "livestock_hold", v.reason());
			return;
		}
		mc.gameMode.attack(p, target);
		p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		if (!attacked) targetSince = agent.tick();
		attacked = true;
		actedAt = agent.tick();
		actedAtPos = target.position();
		markProgress();
	}

	private void shear(Minecraft mc, LocalPlayer p) {
		if (!(target instanceof Sheep sheep) || !sheep.readyForShearing()) {
			skip("already_sheared");
			return;
		}
		if (!Inv.selectInHand(mc, s -> s.is(Items.SHEARS))) {
			stopped = "out_of_shears";
			enter(startedInside ? Phase.CLOSE : Phase.EXIT);
			return;
		}
		var v = agent.guard.canInteract(target);
		if (!v.allowed()) {
			skip("blocked");
			return;
		}
		Moves.lookAt(p, target.getBoundingBox().getCenter());
		InteractionResult r = mc.gameMode.interact(p, target, new EntityHitResult(target, target.getBoundingBox().getCenter()), InteractionHand.MAIN_HAND);
		if (!r.consumesAction()) {
			skip("no_effect");
			return;
		}
		p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		// 剪過的羊要等伺服器同步才看得出來，先記下不再挑牠
		skipped.add(target.getId());
		handled++;
		actedAt = agent.tick();
		startCollect(target.position());
	}

	/** 餵食繁殖：切出繁殖食物、過守門員、按右鍵後等待伺服器的愛心粒子確認(客戶端對冷卻中成年動物也回 CONSUME)。 */
	private void breed(Minecraft mc, LocalPlayer p) {
		if (target.isBaby()) {
			skip("baby");
			return;
		}
		if (!Inv.selectInHandWithOffhand(mc, food)) {
			stopped = "out_of_food";
			firstMate = null;
			enter(startedInside ? Phase.CLOSE : Phase.EXIT);
			return;
		}
		var v = agent.guard.canInteract(target);
		if (!v.allowed()) {
			skip("blocked");
			return;
		}
		Moves.lookAt(p, target.getBoundingBox().getCenter());
		InteractionResult r = mc.gameMode.interact(p, target, new EntityHitResult(target, target.getBoundingBox().getCenter()), InteractionHand.MAIN_HAND);
		if (!r.consumesAction()) {
			skip("not_ready");
			return;
		}
		p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		feeding = target;
		fedSentAt = agent.tick();
		markProgress();
	}

	// ---- 撿掉落物 ----

	private void startCollect(Vec3 at) {
		actedAtPos = at;
		long now = agent.tick();
		drops.values().removeIf(v -> v.distanceToSqr(at) > HuntTask.DROP_RADIUS_SQUARED);
		target = null;
		attacked = false;
		actedAt = now;
		collectTicks = 0;
		enter(Phase.COLLECT);
	}

	/** 這次動手後在目標旁邊新出現的物品(OwnershipTracker 通知)。 */
	public void onItemSpawn(ItemEntity item) {
		if (actedAt < 0 || agent.tick() - actedAt > HuntTask.DROP_SPAWN_TICKS) return;
		Vec3 near = target != null ? target.position() : actedAtPos;
		if (near != null && item.position().distanceToSqr(near) <= HuntTask.DROP_RADIUS_SQUARED) drops.put(item.getId(), item.position());
	}

	public void onItemPickedUp(ItemEntity item, int amount) {
		if (drops.remove(item.getId()) == null) return;
		picked.merge(Inv.id(item.getItem().getItem()), amount, Integer::sum);
		collectTicks = 0;
		markProgress();
	}

	private void collect(Minecraft mc) {
		if (agent.tick() - actedAt < HuntTask.DROP_SPAWN_TICKS) return; // 等掉落物生成
		ItemEntity closest = null;
		Goal closestGoal = null;
		for (int id : List.copyOf(drops.keySet())) {
			if (!(level.getEntity(id) instanceof ItemEntity item) || !item.isAlive()) {
				drops.remove(id);
				continue;
			}
			if (closest != null && item.distanceToSqr(mc.player) >= closest.distanceToSqr(mc.player)) continue;
			// 只站在圍欄裡撿(含卡在柵欄格縫裡、從裡面撿得到的)；彈出圍欄外的不追，繞出去撿要多開關一次門，回報 drops_left
			Goal g = Moves.pickupGoal(level, item, q -> pen.area().contains(q.getX(), q.getY(), q.getZ()));
			if (g != null) {
				closest = item;
				closestGoal = g;
			}
		}
		if (closest == null || ++collectTicks > COLLECT_MAX_TICKS) {
			if (closest != null) noteLeftovers();
			enter(Phase.WORK);
			return;
		}
		trackApproach(mc, closest.position());
		if (!walk(closest.blockPosition(), closestGoal, 0)) {
			noteLeftovers();
			enter(Phase.WORK);
		}
	}

	private void noteLeftovers() {
		for (int id : drops.keySet()) {
			if (level.getEntity(id) instanceof ItemEntity item && item.isAlive()) dropsLeft.add(item.blockPosition());
		}
		drops.clear();
	}

	// ---- 出圍欄 ----

	/** 收起引誘與繁殖食物 → 走到門內那格 → 開門 → 走到門外那格。 */
	private void exitPen(Minecraft mc) {
		putLureAway(mc);
		LocalPlayer p = mc.player;
		BlockPos g = pen.gate();
		BlockPos b = p.blockPosition();
		if (!insidePen(p) && !pen.area().onEdge(b.getX(), b.getY(), b.getZ()) && b.closerThan(pen.outside(), 1.5)) {
			enter(Phase.CLOSE);
			return;
		}
		if (awaitingGate(g, true)) return;
		if (!PenGate.isOpen(level, g)) {
			// 開門不怕身體碰到門那格(關著的門板只有中間一條，人可以半個身子貼進門格)；會卡住的是關門
			if (Moves.canReach(p, g) && insidePen(p) && b.closerThan(inner, 1.5)) {
				if (!waitGateClear(mc, g)) clickGate(mc, g);
			} else if (!walkTo(mc, inner)) {
				fail(ErrorCode.PATH_BLOCKED, "cannot walk back to the gate at " + Fmt.pos(g) + "; " + summary(mc), "check the gate with inspect_area");
			}
			return;
		}
		if (!passDoor(mc, pen.outside())) {
			fail(ErrorCode.PATH_BLOCKED, "cannot walk out of the pen through the gate at " + Fmt.pos(g) + "; " + summary(mc), "check the gate with inspect_area");
		}
	}

	/** 關上柵欄門(在圍欄裡開工時從裡面關，不出去)，然後結束。 */
	private void close(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (gateClicked != null) {
			if (awaitingGate(gateClicked, false)) return;
			gateLeftOpen = PenGate.isOpen(level, pen.gate());
			finish(mc);
			return;
		}
		BlockPos g = pen.gate();
		if (g == null || !PenGate.isOpen(level, g)) {
			finish(mc);
			return;
		}
		putLureAway(mc);
		if (!Moves.canReach(p, g) || PenGate.standingIn(p, g)) {
			// 站在門那一格關門會把自己卡在門裡：退到門內(外)那格；已經在那格身體還碰到門，再退一格
			int[] out = pen.out(g);
			int dir = startedInside ? -1 : 1;
			BlockPos back = g.offset(out[0] * dir, 0, out[1] * dir);
			if (p.blockPosition().equals(back)) back = back.offset(out[0] * dir, 0, out[1] * dir);
			if (!walkTo(mc, back)) finish(mc);
			return;
		}
		stopWalking();
		if (PenGate.panelBlocked(mc, g) && phaseTicks <= PenGate.CLEAR_MAX_TICKS) return;
		clickGate(mc, g);
	}

	// ---- 結果 ----

	private String summary(Minecraft mc) {
		Census c = census(mc, type, pen);
		Set<Integer> now = animalsInside(mc, pen);
		long escaped = animalsAtStart.stream().filter(id -> !killed.contains(id) && !now.contains(id) && level.getEntity(id) != null).count();
		for (int id : drops.keySet()) {
			if (level.getEntity(id) instanceof ItemEntity item && item.isAlive()) dropsLeft.add(item.blockPosition());
		}
		drops.clear();
		Kv kv = Kv.of().put(doneKey(), handled).put("requested", wanted);
		if (action == Action.BREED && fedTotal != handled * 2) kv.put("fed", fedTotal);
		if (!picked.isEmpty()) kv.put("picked", Kv.counts(picked));
		kv.put("adults_left", c.adults().size()).put("babies_left", c.babies().size());
		if (action == Action.SHEAR) kv.put("unsheared", c.shearable().size());
		kv.putIf(escaped > 0, "escaped", escaped).putIf(!skipReasons.isEmpty(), "skipped", Kv.counts(skipReasons));
		if (!dropsLeft.isEmpty()) kv.put("drops_left", String.join(";", dropsLeft.stream().distinct().limit(5).map(Fmt::pos).toList()));
		return kv.putIf(gateLeftOpen, "gate_open", true).putIf(stopped != null, "stopped", stopped).toString();
	}

	private void finish(Minecraft mc) {
		stopWalking();
		String text = summary(mc);
		if (handled == 0) {
			String reason = switch (action) {
				case CULL -> "killed none";
				case SHEAR -> "sheared none";
				case BREED -> "bred no pairs";
			};
			String hint = action == Action.BREED
				? "skipped= says why: not_ready = animals are still on breeding cooldown or already in love; unreachable = clear the way inside the pen; blocked = a rule stopped it"
				: "skipped= says why: unreachable = clear the way inside the pen; blocked = a rule stopped it; not_killed = bring a better weapon";
			fail(ErrorCode.PATH_BLOCKED, reason + "; " + text, hint);
			return;
		}
		done(text);
	}

	@Override
	protected void onStop(Minecraft mc) {
		releaseForward(mc);
		Bari.stopAll();
		goal = null;
		goalPos = null;
	}

	/** 反射接手後(自衛、進食)重新規劃路線；點門、跳劈、等待愛心確認從頭來。 */
	@Override
	protected void onResume(Minecraft mc) {
		goal = null;
		goalPos = null;
		gateClicked = null;
		feeding = null;
		jumpedForCrit = false;
		phaseTicks = 0;
		gateWaitTicks = 0;
	}

	@Override
	protected void onShiftTimers(long pausedTicks) {
		if (actedAt >= 0) actedAt += pausedTicks;
		targetSince += pausedTicks;
		gateClickedAt += pausedTicks;
		lastPathTick += pausedTicks;
		// firstMateAt 不平移：反射暫停期間伺服器的發情計時(600 tick)仍照常遞減
	}
}
