package blockagent.game.tasks.entity;


import blockagent.game.scan.Reach;
import blockagent.game.act.Moves;
import blockagent.game.tasks.Task;
import baritone.api.pathing.goals.GoalNear;
import blockagent.core.entity.HerdPlan;
import blockagent.core.entity.HerdPlan.Pace;
import blockagent.core.world.Hazards;
import blockagent.core.entity.PenScan;
import blockagent.core.StuckPolicy;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.Fmt;
import blockagent.game.scan.HazardScan;
import blockagent.game.Inv;
import blockagent.game.world.RuleGuard;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.game.scan.Sense;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.camel.Camel;
import net.minecraft.world.entity.animal.chicken.Chicken;
import net.minecraft.world.entity.animal.cow.AbstractCow;
import net.minecraft.world.entity.animal.equine.AbstractHorse;
import net.minecraft.world.entity.animal.equine.Llama;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.animal.rabbit.Rabbit;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.entity.decoration.LeashFenceKnotEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * herd：把附近一種未馴服的動物帶進圍欄。手持牠愛吃的食物慢慢走(原版 {@code TemptGoal})，或用拴繩牽(原版 {@code Leashable})，
 * 走路時看落後那隻的距離決定走或等({@link HerdPlan#pace})。有柵欄門就從門進去、站到離門最遠處等牠們進來，
 * 放開(收起食物或解開拴繩)後走出門並關上；{@code tie} 時把拴繩綁在圍欄的柵欄柱上。
 * 寵物、已經被牽著或綁著的動物不碰；柵欄門照一般門使用。
 */
public final class HerdTask extends Task {
	public enum Method {FOOD, LEAD}

	/** 找動物的半徑：帶回圍欄的路不要長到一路上頻頻跟丟(經驗值；use_on_entity 找單隻是 48)。 */
	public static final int SEARCH_RANGE = 32;
	/** 一次最多帶幾隻(經驗值：一群太大時擠在門口與窄路上容易卡住，分次呼叫)。 */
	public static final int MAX_COUNT = 16;
	/** 圍欄離玩家最遠多遠：帶隊步調慢，太遠的圍欄分段 goto 過去再叫(經驗值)。 */
	public static final int MAX_PEN_DISTANCE = 64;
	/** 同一隻跟丟幾次就放棄(經驗值：第二次還跟丟多半是地形卡住或牠不吃這套)。 */
	private static final int MAX_LOSSES = 2;
	/** 重新規劃路線的最短間隔：動物會移動，每秒重算一次就夠(經驗值，同 follow)。 */
	private static final int REPATH_TICKS = 20;
	/** 目標動物移動超過這麼遠才換目的地(格；經驗值，避免每 tick 重新尋路)。 */
	private static final double RETARGET_DISTANCE = 2;
	/** 走向一隻動物最多花多久(20 秒)：含被引誘中斷後原版的冷靜期(經驗值)。 */
	private static final int ACQUIRE_MAX_TICKS = 400;
	/** 上拴繩後等伺服器同步牽繩狀態多久(1 秒；經驗值，涵蓋一般延遲)。 */
	private static final int LEASH_CONFIRM_TICKS = 20;
	/**
	 * 停下來等落後的動物最多多久，再久多半被地形卡住，算跟丟：取脫困反射判定走路卡住門檻的 4/5(8 秒)，
	 * 站著等時才不會被當成卡住(經驗值)。
	 */
	private static final int WAIT_MAX_TICKS = StuckPolicy.Category.WALK.ticks() * 4 / 5;
	/** 進圍欄後等跟隨的動物進門最多多久(同上，短於脫困反射的門檻)。 */
	private static final int SETTLE_MAX_TICKS = WAIT_MAX_TICKS;
	/** 綁柵欄柱、解拴繩後等伺服器同步多久(2 秒；經驗值)。 */
	private static final int TIE_CONFIRM_TICKS = 40;
	/** 撿解下來的拴繩最多花多久(5 秒；經驗值)。 */
	private static final int COLLECT_MAX_TICKS = 100;
	/** 一次呼叫最多跑幾輪(帶一批進圍欄算一輪)：要帶的數量再加幾輪補跟丟的(經驗值)。 */
	private static final int EXTRA_ROUNDS = 3;
	/** 圍欄外的跟隨動物這麼久(遊戲 tick)幾乎沒動就算卡在門口：1 秒，被引誘的動物每 tick 都在走(經驗值)。 */
	private static final int JAM_TICKS = 20;
	/** 「幾乎沒動」：{@link #JAM_TICKS} 內移動不到這麼遠(格)，頂在柵欄上的抖動約 0.1 格(gametest 實測)。 */
	private static final double JAM_MOVE = 0.3;
	/** 站到門內一側後停多久讓另一側的動物擠過門(遊戲 tick)：2 秒，羊走過門約半秒(gametest 實測)。 */
	private static final int NUDGE_HOLD_TICKS = 40;
	/** 每次進圍欄最多換邊幾次，打不開僵局就照原本的逾時算 stuck_outside(經驗值)。 */
	private static final int MAX_NUDGES = 3;

	static final String GONE = "gone";
	static final String OUT_OF_LURE_RANGE = "out_of_lure_range";
	static final String LEASH_BROKE = "leash_broke";
	static final String NOT_FOLLOWING = "not_following";
	static final String CANNOT_LEASH = "cannot_leash";
	static final String UNREACHABLE = "unreachable";
	static final String FELL_BEHIND = "fell_behind";
	static final String STUCK_OUTSIDE = "stuck_outside";
	static final String NOT_TIED = "not_tied";
	private static final String LEAD_CONFLICT = "lead_conflict";

	private enum Phase {PICK, GATHER, DELIVER, SETTLE, SHUT, WITHDRAW, TIE, UNLEASH, COLLECT, EXIT, CLOSE}

	/**
	 * 圍欄：內部範圍(長方形或從欄內往外找到的形狀)、柵欄門(可能沒有)與各門往外的方向、從哪個門進出與門外那格、進去後站哪、綁拴繩的柱子(可能沒有)，
	 * 以及圍欄裡站得住的格子(動物擠在門口時從中挑一格站過去打破僵局)。
	 */
	public record Pen(HerdPlan.Pen area, List<BlockPos> gates, Map<BlockPos, int[]> exits, BlockPos gate, BlockPos outside, BlockPos spot,
		BlockPos post, List<HerdPlan.Cell> standable) {
		/** 從欄內穿過柵欄門 {@code g} 往外的那一步 {@code {dx, dz}}。 */
		public int[] out(BlockPos g) {
			return exits.get(g);
		}
	}

	/** 找得到的動物：可以帶的、已在圍欄裡的數量，與不碰的原因統計。 */
	public record Survey(List<Entity> candidates, Set<Integer> penned, Map<String, Integer> skipped) {
	}

	private final ClientLevel level;
	private final String type;
	private final Pen pen;
	private final Method method;
	private final Predicate<ItemStack> lure;
	private final int count;
	/** 牽到後綁在柵欄柱上，不解開拴繩(只在用拴繩時)。 */
	private final boolean tie;
	private final Set<Integer> pennedAtStart;
	private final Set<Integer> givenUp = new HashSet<>();
	private final Set<Integer> confirmedTies = new HashSet<>();
	private final Set<Integer> taskLeads = new HashSet<>();
	private final Map<Integer, Integer> losses = new HashMap<>();
	private final Map<Integer, String> lastLoss = new HashMap<>();
	private final List<Entity> followers = new ArrayList<>();
	private final Set<BlockPos> stuckGates = new HashSet<>();
	private List<Entity> batch = List.of();
	private Phase phase = Phase.PICK;
	private Pace pace = Pace.WALK;
	private int visit;
	private int rounds;
	private int phaseTicks;
	private int waitTicks;
	private double waitBest = Double.POSITIVE_INFINITY;
	private BlockPos goalPos;
	private int goalRadius;
	private long lastPathTick = Long.MIN_VALUE / 2;
	private int pathFailures;
	private long actedAt = -1;
	private Entity acting;
	private BlockPos gateClicked;
	private long gateOpenedAt = Long.MIN_VALUE / 2;
	private int brought;
	private int settleIn;
	private int jamTicks;
	private final Map<Integer, net.minecraft.world.phys.Vec3> jamFrom = new HashMap<>();
	private BlockPos nudge;
	private int nudgeHeld;
	private int nudges;
	private boolean returning;
	private boolean leadConflict;

	public HerdTask(Agent agent, ClientLevel level, String type, Pen pen, Method method, Predicate<ItemStack> lure, int count,
					boolean tie, Set<Integer> pennedAtStart) {
		super(agent, "herd");
		this.level = level;
		this.type = type;
		this.pen = pen;
		this.method = method;
		this.lure = lure;
		this.count = count;
		this.tie = tie;
		this.pennedAtStart = Set.copyOf(pennedAtStart);
	}

	// ---- 原版規則 ----

	/**
	 * 手持什麼會引誘這隻動物跟著走(javap 26.3 各類 {@code registerGoals} 的 {@code TemptGoal} 條件)；
	 * 靠 brain 感應器引誘的(駱駝、山羊、犰狳…)與沒有引誘目標的回 null，只能用拴繩。
	 */
	public static Predicate<ItemStack> lure(Entity e) {
		if (e instanceof AbstractCow) return s -> s.is(ItemTags.COW_FOOD);
		if (e instanceof Sheep) return s -> s.is(ItemTags.SHEEP_FOOD);
		if (e instanceof Pig) return s -> s.is(ItemTags.PIG_FOOD) || s.is(Items.CARROT_ON_A_STICK);
		if (e instanceof Chicken) return s -> s.is(ItemTags.CHICKEN_FOOD);
		if (e instanceof Rabbit) return s -> s.is(ItemTags.RABBIT_FOOD);
		if (e instanceof Llama) return s -> s.is(ItemTags.LLAMA_TEMPT_ITEMS);
		if (e instanceof AbstractHorse && !(e instanceof Camel)) return s -> s.is(ItemTags.HORSE_TEMPT_ITEMS);
		return null;
	}

	/** 原版引誘範圍(屬性 {@code tempt_range}，預設 10)。 */
	private static double temptRange(Entity e) {
		return e instanceof Animal a ? a.getAttributeValue(Attributes.TEMPT_RANGE) : 0;
	}

	private static boolean leashedTo(Entity e, Entity holder) {
		return e instanceof Leashable l && l.isLeashed() && l.getLeashHolder() == holder;
	}

	private static boolean tiedAt(Entity e, BlockPos post) {
		return post != null && e instanceof Leashable l && l.isLeashed() && l.getLeashHolder() instanceof LeashFenceKnotEntity knot
			&& knot.getPos().equals(post);
	}

	/** 在圍欄裡(或綁在圍欄的柱子上)。 */
	public static boolean penned(Entity e, Pen pen) {
		BlockPos b = e.blockPosition();
		return pen.area().contains(b.getX(), b.getY(), b.getZ()) || tiedAt(e, pen.post());
	}

	private static String typeId(Entity e) {
		return BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString();
	}

	/**
	 * 找 {@link #SEARCH_RANGE} 內這種動物：寵物、村民這類受保護對象、已經被牽著或綁著、騎乘中的不碰；
	 * 已在圍欄裡的另外記下；其餘(不在 {@code exclude} 裡)由近到遠是可以帶的。
	 */
	public static Survey survey(Minecraft mc, String type, Pen pen, Set<Integer> exclude) {
		LocalPlayer p = mc.player;
		List<Entity> candidates = new ArrayList<>();
		Set<Integer> penned = new HashSet<>();
		Map<String, Integer> skipped = new TreeMap<>();
		AABB area = p.getBoundingBox().inflate(SEARCH_RANGE).minmax(new AABB(pen.area().minX(), pen.area().minY(), pen.area().minZ(),
			pen.area().maxX() + 1, pen.area().maxY() + 1, pen.area().maxZ() + 1).inflate(Leashable.LEASH_TOO_FAR_DIST));
		for (Entity e : Sense.now(mc).in(p, area, x -> x.isAlive() && typeId(x).equals(type))) {
			boolean near = e.distanceTo(p) <= SEARCH_RANGE;
			if (!(e instanceof Animal) || RuleGuard.isProtectedEntity(e)) {
				if (near) skipped.merge(e instanceof Animal ? "pet" : "not_animal", 1, Integer::sum);
			} else if (penned(e, pen)) {
				penned.add(e.getId());
			} else if (!near || exclude.contains(e.getId())) {
				continue;
			} else if (e instanceof Leashable l && l.isLeashed() && l.getLeashHolder() != p) {
				skipped.merge("leashed_by_others", 1, Integer::sum);
			} else if (e.isPassenger() || e.isVehicle()) {
				skipped.merge("riding", 1, Integer::sum);
			} else {
				candidates.add(e);
			}
		}
		candidates.sort(Comparator.comparingDouble(e -> e.distanceTo(p)));
		return new Survey(candidates, penned, skipped);
	}

	/** 給 {@link PenScan} 查方塊：碰撞、液體，加上柵欄與圍牆(FENCE)、柵欄門(GATE)。 */
	public static PenScan.World penWorld(Level level) {
		Hazards.Terrain t = HazardScan.terrain(level);
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		return new PenScan.World() {
			@Override
			public PenScan.Wall wall(int x, int y, int z) {
				BlockState st = level.getBlockState(m.set(x, y, z));
				if (st.is(BlockTags.FENCE_GATES)) return PenScan.Wall.GATE;
				return st.is(BlockTags.FENCES) || st.is(BlockTags.WALLS) ? PenScan.Wall.FENCE : PenScan.Wall.NONE;
			}

			@Override
			public boolean loaded(int x, int y, int z) {
				return t.loaded(x, y, z);
			}

			@Override
			public boolean solid(int x, int y, int z) {
				return t.solid(x, y, z);
			}

			@Override
			public boolean fluid(int x, int y, int z) {
				return t.fluid(x, y, z);
			}

			@Override
			public boolean water(int x, int y, int z) {
				return t.water(x, y, z);
			}
		};
	}

	/** from/to 指的畜欄({@link PenScan#locate})：剛好一個就用它的形狀，沒有就用 from/to 這塊長方形，好幾個時 {@code pen} 為 null。 */
	public static PenScan.Located locate(Level level, HerdPlan.Pen box) {
		return PenScan.locate(penWorld(level), box);
	}

	/** {@code at}(動物腳下那格)所在的畜欄；不在圍起來的範圍裡回 null。 */
	public static HerdPlan.Pen penAround(Level level, BlockPos at) {
		PenScan.Result r = PenScan.around(penWorld(level), at.getX(), at.getY(), at.getZ());
		return r == null || !r.enclosed() ? null : HerdPlan.Pen.of(r.cells());
	}

	/**
	 * 看圍欄的邊：找柵欄門與柵欄柱，挑從哪個門進出、進去站哪。
	 * 門往外的方向要能從欄內直直穿過門走出去，兩個方向都行時照柵欄門的通行方向(FACING 的軸)。
	 * 挑門的順序：門外通到自己所在的另一個畜欄 → 門外是開放的 → 門外是別的畜欄(兩欄之間的隔間門)，同一類挑近的。
	 * 沒有能直直穿過的柵欄門時 {@code gate} 等為 null；沒有能綁的柱子時 {@code post} 為 null。
	 */
	public static Pen inspect(ClientLevel level, HerdPlan.Pen area, BlockPos from) {
		List<BlockPos> gates = new ArrayList<>();
		Map<BlockPos, int[]> exits = new HashMap<>();
		BlockPos post = null;
		for (BlockPos q : BlockPos.betweenClosed(area.minX() - 1, area.minY(), area.minZ() - 1, area.maxX() + 1, area.maxY(), area.maxZ() + 1)) {
			BlockState st = level.getBlockState(q);
			boolean edge = area.onEdge(q.getX(), q.getY(), q.getZ());
			if (edge && st.is(BlockTags.FENCE_GATES)) {
				boolean alongX = st.getValue(FenceGateBlock.FACING).getAxis() == Direction.Axis.X;
				int[] out = area.outward(q.getX(), q.getY(), q.getZ(), alongX);
				if (out != null) {
					gates.add(q.immutable());
					exits.put(q.immutable(), out);
				}
			}
			if (st.is(BlockTags.FENCES) && (edge || area.contains(q.getX(), q.getY(), q.getZ()))
				&& (post == null || q.distSqr(from) < post.distSqr(from))) {
				post = q.immutable();
			}
		}
		PenScan.World w = penWorld(level);
		Map<BlockPos, Integer> rank = new HashMap<>();
		for (BlockPos g : gates) rank.put(g, gateRank(w, g.offset(exits.get(g)[0], 0, exits.get(g)[1]), from));
		gates.sort(Comparator.comparingInt((BlockPos g) -> rank.get(g)).thenComparingDouble(g -> g.distSqr(from)));
		BlockPos gate = gates.isEmpty() ? null : gates.getFirst();
		BlockPos outside = null, spot = null;
		List<HerdPlan.Cell> standable = new ArrayList<>();
		if (gate != null) {
			int[] out = exits.get(gate);
			outside = gate.offset(out[0], 0, out[1]);
			for (BlockPos q : BlockPos.betweenClosed(area.minX(), area.minY(), area.minZ(), area.maxX(), area.maxY(), area.maxZ())) {
				if (area.contains(q.getX(), q.getY(), q.getZ()) && HazardScan.standable(level, q)) standable.add(new HerdPlan.Cell(q.getX(), q.getY(), q.getZ()));
			}
			HerdPlan.Cell c = HerdPlan.standSpot(standable, new HerdPlan.Cell(gate.getX(), gate.getY(), gate.getZ()), out, area.center());
			spot = c == null ? null : new BlockPos(c.x(), c.y(), c.z());
		}
		return new Pen(area, List.copyOf(gates), Map.copyOf(exits), gate, outside, spot, post, List.copyOf(standable));
	}

	/** 門外那格通到哪：0 = 自己所在的另一個畜欄，1 = 開放的地方(或站不住)，2 = 別的畜欄(隔間門)。 */
	private static int gateRank(PenScan.World w, BlockPos outside, BlockPos from) {
		PenScan.Result r = PenScan.around(w, outside.getX(), outside.getY(), outside.getZ());
		if (r == null || !r.enclosed()) return 1;
		return r.covers(from.getX(), from.getY(), from.getZ()) ? 0 : 2;
	}

	// ---- 任務 ----

	@Override
	public String describe() {
		return "帶 " + type.replace("minecraft:", "") + " 進圍欄";
	}

	@Override
	public Progress hudProgress() {
		return new Progress(completed(), count);
	}

	@Override
	public String progress() {
		return Kv.of().put("target", type.replace("minecraft:", "")).put("brought", brought + "/" + count)
			.putIf(tie, "tied", tiedCount()).put("phase", phase.name().toLowerCase(java.util.Locale.ROOT)).put("followers", followers.size()).toString();
	}

	@Override
	public boolean moves() {
		return true;
	}

	/** 帶著動物時 Baritone 不衝刺(動物跟不上)、不挖不放(挖穿或墊高的路動物走不過來)。 */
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
		if (phase == Phase.GATHER || phase == Phase.DELIVER || phase == Phase.SETTLE) {
			if (method == Method.FOOD && !holdLure(mc)) return;
			dropStragglers(mc);
		} else if (phase == Phase.WITHDRAW && !holdLure(mc)) {
			return;
		}
		switch (phase) {
			case PICK -> pick(mc);
			case GATHER -> gather(mc);
			case DELIVER -> deliver(mc);
			case SETTLE -> settle(mc);
			case SHUT -> shut(mc);
			case WITHDRAW -> withdraw(mc);
			case TIE -> tieToPost(mc);
			case UNLEASH -> unleash(mc);
			case COLLECT -> collect(mc);
			case EXIT -> exit(mc);
			case CLOSE -> close(mc);
		}
	}

	private void enter(Phase next) {
		phase = next;
		phaseTicks = 0;
		actedAt = -1;
		acting = null;
		settleIn = 0;
		jamTicks = 0;
		jamFrom.clear();
		nudge = null;
		nudges = 0;
		returning = false;
		stopWalking();
		markProgress();
	}

	private boolean holdLure(Minecraft mc) {
		if (lure.test(mc.player.getOffhandItem()) || agent.hands.hold(mc, lure)) return true;
		finish(mc, "out_of_food");
		return false;
	}

	private boolean present(Entity e) {
		return level.getEntity(e.getId()) == e && e.isAlive();
	}

	private void lose(Entity e, String reason) {
		followers.remove(e);
		lastLoss.put(e.getId(), reason);
		if (losses.merge(e.getId(), 1, Integer::sum) >= MAX_LOSSES || GONE.equals(reason)) givenUp.add(e.getId());
	}

	/** 跟丟的動物：不見了、走出引誘範圍、拴繩斷了。 */
	private void dropStragglers(Minecraft mc) {
		for (Entity f : List.copyOf(followers)) {
			if (!present(f)) lose(f, GONE);
			else if (method == Method.FOOD && f.distanceTo(mc.player) > temptRange(f)) lose(f, OUT_OF_LURE_RANGE);
			else if (method == Method.LEAD && !leashedTo(f, mc.player)) lose(f, LEASH_BROKE);
		}
	}

	/** 依最遠那隻跟隨的動物決定這 tick 能不能走；停下來等太久就把那隻算跟丟。 */
	private boolean paced(Minecraft mc) {
		Entity far = followers.stream().max(Comparator.comparingDouble(f -> f.distanceTo(mc.player))).orElse(null);
		double d = far == null ? 0 : far.distanceTo(mc.player);
		HerdPlan.Gait gait = method == Method.FOOD ? HerdPlan.lure()
			: HerdPlan.lead(followers.stream().mapToDouble(f -> ((Leashable) f).leashElasticDistance()).max().orElse(Leashable.LEASH_ELASTIC_DIST),
			followers.stream().mapToDouble(f -> ((Leashable) f).leashSnapDistance()).min().orElse(Leashable.LEASH_TOO_FAR_DIST));
		Pace next = HerdPlan.pace(pace, d, gait);
		if (next == Pace.WAIT && pace == Pace.WALK) {
			stopWalking();
			waitTicks = 0;
			waitBest = d;
		}
		pace = next;
		if (pace == Pace.WALK) return true;
		if (d + 1 <= waitBest) {
			waitBest = d;
			waitTicks = 0;
			markProgress();
		} else if (++waitTicks > WAIT_MAX_TICKS) {
			// 食物引誘：卡在後面的那隻先放下；拴繩：繼續走，拉得過來就跟上，扯斷了算 leash_broke
			if (method == Method.FOOD) lose(far, FELL_BEHIND);
			pace = Pace.WALK;
		}
		return false;
	}

	private void stopWalking() {
		if (goalPos != null || Bari.busy()) Bari.stopAll();
		goalPos = null;
	}

	/** 走向 {@code dest}；走不到(Baritone 停了又沒到)累計到上限回 false。 */
	private boolean walk(BlockPos dest, int radius) {
		boolean retarget = goalPos == null || goalRadius != radius || Math.sqrt(dest.distSqr(goalPos)) > RETARGET_DISTANCE;
		if (!retarget && (Bari.busy() || agent.tick() - lastPathTick < REPATH_TICKS)) return true;
		if (!retarget && StuckPolicy.isExhausted(++pathFailures)) return false;
		if (retarget) {
			pathFailures = 0;
			resetApproach();
		}
		goalPos = dest;
		goalRadius = radius;
		lastPathTick = agent.tick();
		path(new GoalNear(dest, radius));
		return true;
	}

	private void pick(Minecraft mc) {
		if (leadConflict) {
			finish(mc, LEAD_CONFLICT);
			return;
		}
		Survey s = survey(mc, type, pen, givenUp);
		brought = (int) s.penned().stream().filter(id -> !pennedAtStart.contains(id)).count();
		if (completed() >= count) {
			finish(mc, null);
			return;
		}
		if (rounds >= count + EXTRA_ROUNDS) {
			finish(mc, "max_rounds");
			return;
		}
		int want = count - completed();
		if (method == Method.LEAD) {
			want = Math.min(want, Inv.countWithOffhand(mc.player, Items.LEAD));
			if (want == 0) {
				finish(mc, "out_of_leads");
				return;
			}
		}
		if (s.candidates().isEmpty()) {
			finish(mc, "no_more_animals");
			return;
		}
		List<Entity> chosen = s.candidates().subList(0, Math.min(want, s.candidates().size()));
		List<double[]> at = chosen.stream().map(e -> new double[]{e.getX(), e.getZ()}).toList();
		batch = HerdPlan.visitOrder(mc.player.getX(), mc.player.getZ(), at).stream().map(chosen::get).toList();
		visit = 0;
		rounds++;
		followers.clear();
		pace = Pace.WALK;
		enter(Phase.GATHER);
	}

	private void gather(Minecraft mc) {
		if (visit >= batch.size()) {
			enter(followers.isEmpty() ? Phase.PICK : Phase.DELIVER);
			return;
		}
		Entity seek = batch.get(visit);
		if (!present(seek) || followers.contains(seek) || givenUp.contains(seek.getId())) {
			nextVisit();
			return;
		}
		if (phaseTicks > ACQUIRE_MAX_TICKS) {
			lose(seek, method == Method.FOOD ? NOT_FOLLOWING : UNREACHABLE);
			nextVisit();
			return;
		}
		LocalPlayer p = mc.player;
		if (method == Method.FOOD && seek.distanceTo(p) <= HerdPlan.LURE_RESUME || method == Method.LEAD && leashedTo(seek, p)) {
			followers.add(seek);
			nextVisit();
			return;
		}
		if (method == Method.LEAD && acting == seek) {
			if (agent.tick() - actedAt > LEASH_CONFIRM_TICKS) {
				lose(seek, CANNOT_LEASH);
				nextVisit();
			}
			return;
		}
		if (!paced(mc)) return;
		if (method == Method.LEAD && p.hasLineOfSight(seek) && p.isWithinEntityInteractionRange(seek, 0)) {
			stopWalking();
			InteractionHand hand = InteractionHand.MAIN_HAND;
			if (!agent.hands.hold(mc, s -> s.is(Items.LEAD))) {
				if (!p.getOffhandItem().is(Items.LEAD)) {
					nextVisit();
					return;
				}
				hand = InteractionHand.OFF_HAND;
			}
			long mark = agent.guard.blockMark();
			if (!use(mc, seek, hand).consumesAction()) {
				var v = agent.guard.blockedAfter(mark);
				lose(seek, v != null ? "blocked" : CANNOT_LEASH);
				nextVisit();
				return;
			}
			taskLeads.add(seek.getId());
			acting = seek;
			actedAt = agent.tick();
			return;
		}
		trackApproach(mc, seek.position());
		if (!walk(seek.blockPosition(), 1)) {
			lose(seek, UNREACHABLE);
			nextVisit();
		}
	}

	private void nextVisit() {
		visit++;
		phaseTicks = 0;
		acting = null;
		markProgress();
	}

	private InteractionResult use(Minecraft mc, Entity e, InteractionHand hand) {
		LocalPlayer p = mc.player;
		Moves.lookAt(p, e.getBoundingBox().getCenter());
		InteractionResult r = mc.gameMode.interact(p, e, new EntityHitResult(e, e.getBoundingBox().getCenter()), hand);
		if (r.consumesAction()) p.swing(hand, net.minecraft.world.item.component.SwingAnimation.DEFAULT, true);
		return r;
	}

	private boolean insidePen(Entity e) {
		BlockPos b = e.blockPosition();
		return pen.area().contains(b.getX(), b.getY(), b.getZ());
	}

	private void deliver(Minecraft mc) {
		if (followers.isEmpty()) {
			enter(Phase.PICK);
			return;
		}
		LocalPlayer p = mc.player;
		boolean viaGate = pen.gate() != null;
		boolean arrived = viaGate ? insidePen(p) && (p.blockPosition().closerThan(pen.spot(), 1.5) || !Bari.busy() && goalPos != null)
			: Reach.canReach(p, pen.post());
		if (arrived) {
			enter(viaGate ? Phase.SETTLE : Phase.TIE);
			return;
		}
		if (!paced(mc)) return;
		if (viaGate && !insidePen(p) && openGate(mc)) return;
		BlockPos dest = viaGate ? pen.spot() : pen.post();
		trackApproach(mc, dest);
		if (!walk(dest, viaGate ? 0 : 2)) {
			fail(ErrorCode.PATH_BLOCKED, (viaGate ? "cannot walk into the pen through the gate at " + Fmt.pos(pen.gate())
				: "cannot reach the fence post at " + Fmt.pos(pen.post())) + "; " + summary(mc, null),
				"check the gate and the way to the pen with inspect_area");
		}
	}

	private void settle(Minecraft mc) {
		List<Entity> out = followers.stream().filter(f -> !penned(f, pen)).toList();
		int in = followers.size() - out.size();
		if (in > settleIn) {
			// 又進來一隻：等待時間重算；在門邊等的話回到原本的站位，讓還在外面的跟進來
			settleIn = in;
			phaseTicks = 0;
			markProgress();
			if (nudge != null) {
				nudge = null;
				returning = true;
			}
		}
		if (!out.isEmpty() && pen.gate() != null && unjam(mc, out)) return;
		if (!out.isEmpty() && phaseTicks <= SETTLE_MAX_TICKS) return;
		for (Entity f : List.copyOf(followers)) {
			if (!penned(f, pen)) {
				lastLoss.put(f.getId(), STUCK_OUTSIDE);
				if (method == Method.FOOD) lose(f, STUCK_OUTSIDE);
			}
		}
		enter(method == Method.FOOD ? Phase.SHUT : tie ? Phase.TIE : Phase.UNLEASH);
	}

	/**
	 * 食物引誘：還拿著食物時先從裡面把門關上，再走到門邊讓動物跟到比自己更裡面的地方({@link #withdraw})，
	 * 之後收起食物開門出去、出去後馬上關門。動物停在離自己 2.5 格處，原本會擋在自己與門之間，
	 * 走出去時被推出門外(gametest 實測)。門搆不到或站在門那格時不先關。
	 */
	private void shut(Minecraft mc) {
		LocalPlayer p = mc.player;
		BlockPos g = pen.gate();
		if (gateClicked != null) {
			if (isOpen(g) && agent.tick() - actedAt <= PenGate.CONFIRM_TICKS) return;
			gateClicked = null;
			enter(isOpen(g) ? Phase.EXIT : Phase.WITHDRAW);
			if (phase == Phase.EXIT) putLureAway(mc);
			return;
		}
		if (!isOpen(g)) {
			enter(Phase.WITHDRAW);
			return;
		}
		if (!Reach.canReach(p, g) || PenGate.standingIn(p, g)) {
			putLureAway(mc);
			return;
		}
		stopWalking();
		if (PenGate.panelBlocked(mc, g) && phaseTicks <= PenGate.CLEAR_MAX_TICKS) return;
		PenGate.click(mc, g);
		gateClicked = g;
		actedAt = agent.tick();
	}

	/** 門關著時拿著食物走到門邊那格，等跟過來的動物停下(停在比自己更裡面)，再收起食物出去。 */
	private void withdraw(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (actedAt < 0) {
			List<Entity> herd = followers.stream().filter(this::present).toList();
			double[] c = herd.isEmpty() ? new double[]{p.getX(), p.getZ()}
				: new double[]{herd.stream().mapToDouble(Entity::getX).average().orElseThrow(), herd.stream().mapToDouble(Entity::getZ).average().orElseThrow()};
			HerdPlan.Cell g = new HerdPlan.Cell(pen.gate().getX(), pen.gate().getY(), pen.gate().getZ());
			HerdPlan.Cell e = HerdPlan.exitSpot(pen.standable(), g, pen.out(pen.gate()), c);
			if (e == null) {
				putLureAway(mc);
				return;
			}
			BlockPos dest = new BlockPos(e.x(), e.y(), e.z());
			if (!p.blockPosition().equals(dest)) {
				trackApproach(mc, dest);
				if (!walk(dest, 0)) putLureAway(mc);
				return;
			}
			stopWalking();
			actedAt = agent.tick();
			jamFrom.clear();
			return;
		}
		boolean moved = false;
		for (Entity f : followers) {
			if (present(f) && jamFrom.computeIfAbsent(f.getId(), _ -> f.position()).distanceTo(f.position()) > JAM_MOVE) moved = true;
		}
		if (moved) {
			jamFrom.clear();
			actedAt = agent.tick();
		}
		if (agent.tick() - actedAt >= JAM_TICKS || phaseTicks > SETTLE_MAX_TICKS) putLureAway(mc);
	}

	/** 收起食物：引誘馬上停，原版還要冷靜一陣子才會再被引誘，走出門時不會跟出來。 */
	private void putLureAway(Minecraft mc) {
		if (lure.test(mc.player.getOffhandItem())) agent.hands.emptyOffhand(mc, lure);
		agent.hands.hold(mc, lure.negate());
		enter(Phase.EXIT);
	}

	/**
	 * 門口的僵局：兩隻並排擠在門口時一左一右，各自頂在兩旁柵欄伸向門的連接段上，誰也進不來(gametest 實測)。
	 * 外面的動物一陣子都沒動，就站到離其中一隻夠近(牠停下讓路)、離其他隻夠遠(牠們繼續擠)的格子，另一隻便擠得過門；
	 * 停一會兒或有動物進來後回原本的站位。還在處理時回 true。
	 */
	private boolean unjam(Minecraft mc, List<Entity> out) {
		LocalPlayer p = mc.player;
		if (nudge != null) {
			if (!p.blockPosition().equals(nudge)) {
				trackApproach(mc, nudge);
				if (walk(nudge, 0)) return true;
			} else {
				stopWalking();
				if (++nudgeHeld <= NUDGE_HOLD_TICKS) return true;
			}
			nudge = null;
			returning = true;
		}
		if (returning) {
			if (!p.blockPosition().equals(pen.spot())) {
				trackApproach(mc, pen.spot());
				if (walk(pen.spot(), 0)) return true;
			}
			stopWalking();
			returning = false;
			jamTicks = 0;
			jamFrom.clear();
		}
		boolean moved = false;
		for (Entity f : out) {
			if (jamFrom.computeIfAbsent(f.getId(), _ -> f.position()).distanceTo(f.position()) > JAM_MOVE) moved = true;
		}
		if (moved) {
			jamFrom.clear();
			jamTicks = 0;
			return false;
		}
		if (++jamTicks < JAM_TICKS || nudges >= MAX_NUDGES) return false;
		HerdPlan.Cell cell = null;
		for (Entity keep : out) {
			List<double[]> others = out.stream().filter(f -> f != keep).map(f -> new double[]{f.getX(), f.getZ()}).toList();
			cell = HerdPlan.nudgeSpot(pen.standable(), new double[]{keep.getX(), keep.getZ()}, others);
			if (cell != null) break;
		}
		if (cell == null) return false;
		nudge = new BlockPos(cell.x(), cell.y(), cell.z());
		nudgeHeld = 0;
		nudges++;
		jamTicks = 0;
		jamFrom.clear();
		markProgress();
		return true;
	}

	private void tieToPost(Minecraft mc) {
		LocalPlayer p = mc.player;
		BlockPos post = pen.post();
		if (actedAt < 0) {
			if (!Reach.canReach(p, post)) {
				trackApproach(mc, post);
				if (!walk(post, 2)) {
					followers.forEach(f -> lastLoss.put(f.getId(), NOT_TIED));
					enter(Phase.UNLEASH);
				}
				return;
			}
			stopWalking();
			if (hasLeadConflict(p, post)) {
				leadConflict = true;
				followers.forEach(f -> lastLoss.put(f.getId(), LEAD_CONFLICT));
				// 只解開這個任務繫上的拴繩，玩家原本牽著的動物繼續留在手上。
				followers.removeIf(f -> !taskLeads.contains(f.getId()) || RuleGuard.isProtectedEntity(f));
				enter(Phase.UNLEASH);
				return;
			}
			// 拿拴繩或空手點柱子：手上是方塊時客戶端會先預測放方塊
			if (!agent.hands.hold(mc, s -> s.is(Items.LEAD)) && !agent.hands.hold(mc, ItemStack::isEmpty)) {
				followers.forEach(f -> lastLoss.put(f.getId(), NOT_TIED));
				enter(Phase.UNLEASH);
				return;
			}
			long mark = agent.guard.blockMark();
			Moves.useOn(mc, post, Reach.faceToward(p, post));
			var v = agent.guard.blockedAfter(mark);
			if (v != null) {
				fail(v.code(), v.reason(), v.hint());
				return;
			}
			actedAt = agent.tick();
			return;
		}
		boolean allTied = followers.stream().allMatch(f -> tiedAt(f, post));
		if (!allTied && agent.tick() - actedAt <= TIE_CONFIRM_TICKS) return;
		for (Entity f : List.copyOf(followers)) {
			if (tiedAt(f, post)) confirmedTies.add(f.getId());
			else lastLoss.put(f.getId(), NOT_TIED);
		}
		followers.removeIf(f -> tiedAt(f, post));
		enter(followers.isEmpty() ? (pen.gate() != null ? Phase.EXIT : Phase.PICK) : Phase.UNLEASH);
	}

	/**
	 * 26.3 LeadItem.bindPlayerMobs 一次轉移柱子附近所有可綁且牽在玩家手上的動物。
	 * 尚未有繩結時，用 LeashFenceKnotEntity.recalculateBoundingBox 的中心及 Leashable.leashDistanceTo 判斷距離。
	 */
	private boolean hasLeadConflict(LocalPlayer player, BlockPos post) {
		var knot = LeashFenceKnotEntity.getKnot(level, post).orElse(null);
		Vec3 center = Vec3.atCenterOf(post);
		Vec3 knotCenter = new Vec3(center.x, post.getY() + LeashFenceKnotEntity.OFFSET_Y + EntityTypes.LEASH_KNOT.getHeight() / 2, center.z);
		return !Leashable.leashableInArea(level, center, leash -> {
			Entity entity = (Entity) leash;
			if (leash.getLeashHolder() != player || followers.contains(entity) && !RuleGuard.isProtectedEntity(entity)) return false;
			return knot != null ? leash.canHaveALeashAttachedTo(knot)
				: leash.canBeLeashed() && entity.getBoundingBox().getCenter().distanceTo(knotCenter) <= leash.leashSnapDistance();
		}).isEmpty();
	}

	/** 解開還牽在自己手上的拴繩(原版對牽著的動物按右鍵，拴繩掉在地上)。 */
	private void unleash(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (acting != null) {
			if (!leashedTo(acting, p) || agent.tick() - actedAt > TIE_CONFIRM_TICKS) {
				followers.remove(acting);
				acting = null;
				markProgress();
			}
			return;
		}
		followers.removeIf(f -> !present(f) || !leashedTo(f, p));
		if (followers.isEmpty() || phaseTicks > ACQUIRE_MAX_TICKS) {
			enter(Phase.COLLECT);
			return;
		}
		Entity f = followers.stream().min(Comparator.comparingDouble(e -> e.distanceTo(p))).orElseThrow();
		if (p.hasLineOfSight(f) && p.isWithinEntityInteractionRange(f, 0)) {
			stopWalking();
			agent.hands.hold(mc, s -> s.is(Items.LEAD) || s.isEmpty());
			if (use(mc, f, InteractionHand.MAIN_HAND).consumesAction()) {
				acting = f;
				actedAt = agent.tick();
			} else {
				followers.remove(f);
			}
			return;
		}
		if (!walk(f.blockPosition(), 1)) followers.remove(f);
	}

	/** 撿回解下來掉在圍欄裡的拴繩。 */
	private void collect(Minecraft mc) {
		HerdPlan.Pen b = pen.area();
		AABB box = new AABB(b.minX(), b.minY() - 1, b.minZ(), b.maxX() + 1, b.maxY() + 2, b.maxZ() + 1).inflate(1);
		ItemEntity lead = Sense.now(mc).in(ItemEntity.class, box, i -> i.isAlive() && i.getItem().is(Items.LEAD)).stream()
			.min(Comparator.comparingDouble(i -> i.distanceTo(mc.player))).orElse(null);
		if (lead == null || phaseTicks > COLLECT_MAX_TICKS || !walk(lead.blockPosition(), 0)) {
			enter(pen.gate() != null ? Phase.EXIT : Phase.PICK);
		}
	}

	private void exit(Minecraft mc) {
		LocalPlayer p = mc.player;
		BlockPos b = p.blockPosition();
		if (!insidePen(p) && !pen.area().onEdge(b.getX(), b.getY(), b.getZ()) && b.closerThan(pen.outside(), 1.5)) {
			enter(Phase.CLOSE);
			return;
		}
		if (openGate(mc)) return;
		trackApproach(mc, pen.outside());
		if (!walk(pen.outside(), 0)) {
			fail(ErrorCode.PATH_BLOCKED, "cannot walk out of the pen through the gate at " + Fmt.pos(pen.gate()) + "; " + summary(mc, null),
				"check the gate with inspect_area");
		}
	}

	/**
	 * 要穿過的門關著又搆得到就自己先開：貼著門板走到門那一格時 Baritone 以為已經走過門，不會再開門而卡住(gametest 實測)。
	 * 這一 tick 點了門回 true。
	 */
	private boolean openGate(Minecraft mc) {
		LocalPlayer p = mc.player;
		BlockPos g = pen.gate();
		if (isOpen(g) || !level.getBlockState(g).is(BlockTags.FENCE_GATES) || !Reach.canReach(p, g)
			|| agent.tick() - gateOpenedAt <= PenGate.CONFIRM_TICKS) {
			return false;
		}
		stopWalking();
		PenGate.click(mc, g);
		gateOpenedAt = agent.tick();
		return true;
	}

	/** 關上圍欄邊上開著的柵欄門(含 Baritone 走過時打開的)。 */
	private void close(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (gateClicked != null) {
			if (!isOpen(gateClicked) || agent.tick() - actedAt > PenGate.CONFIRM_TICKS) {
				if (isOpen(gateClicked)) stuckGates.add(gateClicked);
				gateClicked = null;
				markProgress();
			}
			return;
		}
		BlockPos g = pen.gates().stream().filter(q -> isOpen(q) && !stuckGates.contains(q))
			.min(Comparator.comparingDouble(q -> q.distSqr(p.blockPosition()))).orElse(null);
		if (g == null) {
			enter(Phase.PICK);
			return;
		}
		// 站在門那一格關門會把自己卡在門裡，先退到門外那格
		// 身體還碰到門那格就先退開：關上後站在門格裡，Baritone 不會開自己腳下的門，下一輪就走不進去(gametest 實測)
		boolean inGate = PenGate.standingIn(p, g);
		if (!Reach.canReach(p, g) || inGate) {
			int[] out = pen.out(g);
			int back = inGate && p.blockPosition().equals(g.offset(out[0], 0, out[1])) ? 2 : 1;
			if (!walk(g.offset(out[0] * back, 0, out[1] * back), 0)) stuckGates.add(g);
			return;
		}
		stopWalking();
		if (PenGate.panelBlocked(mc, g) && phaseTicks <= PenGate.CLEAR_MAX_TICKS) return;
		PenGate.click(mc, g);
		gateClicked = g;
		actedAt = agent.tick();
	}

	private boolean isOpen(BlockPos g) {
		return PenGate.isOpen(level, g);
	}

	private int tiedCount() {
		return (int) confirmedTies.stream().filter(id -> tiedAt(level.getEntity(id), pen.post())).count();
	}

	private int completed() {
		return tie ? tiedCount() : brought;
	}

	/** 結果摘要：帶進幾隻、跟丟的原因、本來在圍欄裡又跑出去的、還牽在手上的拴繩。 */
	private String summary(Minecraft mc, String stopped) {
		Survey s = survey(mc, type, pen, Set.of());
		brought = (int) s.penned().stream().filter(id -> !pennedAtStart.contains(id)).count();
		Map<String, Integer> reasons = new TreeMap<>();
		lastLoss.forEach((id, r) -> {
			boolean delivered = tie ? tiedAt(level.getEntity(id), pen.post()) : s.penned().contains(id);
			if (!delivered) reasons.merge(r, 1, Integer::sum);
		});
		long escaped = pennedAtStart.stream().filter(id -> !s.penned().contains(id) && level.getEntity(id) != null).count();
		int leashed = Leashable.leashableLeashedTo(mc.player).size();
		Kv kv = Kv.of().put("brought", brought).put("requested", count).put("inside", s.penned().size())
			.putIf(tie, "tied", tiedCount()).putIf(!reasons.isEmpty(), "lost", Kv.counts(reasons)).putIf(escaped > 0, "escaped", escaped)
			.putIf(leashed > 0, "still_leashed", leashed).putIf(stopped != null, "stopped", stopped);
		return kv.toString();
	}

	private void finish(Minecraft mc, String stopped) {
		stopWalking();
		String text = summary(mc, stopped);
		if (completed() == 0) {
			String reason = tie ? "tied none to the fence post" : "brought none into the pen";
			String hint = leadConflict ? "the fence would also tie animals outside this batch; move or secure those animals first"
				: "lost= says why: out_of_lure_range/fell_behind/stuck_outside = clear the way or walk them closer first; "
					+ "not_following = hold a food it likes; cannot_leash = this animal takes no lead; not_tied = check the fence post";
			fail(ErrorCode.PATH_BLOCKED, reason + "; " + text, hint);
			return;
		}
		done(text);
	}

	@Override
	protected void onStop(Minecraft mc) {
		Bari.stopAll();
		goalPos = null;
	}

	/** 反射接手後(自衛、進食)重新規劃路線；動作中的那一下從頭來。 */
	@Override
	protected void onResume(Minecraft mc) {
		goalPos = null;
		pace = Pace.WALK;
		if (acting != null && phase == Phase.GATHER) {
			acting = null;
		}
		gateClicked = null;
		actedAt = phase == Phase.TIE ? -1 : actedAt;
		phaseTicks = 0;
	}

	@Override
	protected void onShiftTimers(long pausedTicks) {
		if (actedAt >= 0) actedAt += pausedTicks;
		lastPathTick += pausedTicks;
	}
}
