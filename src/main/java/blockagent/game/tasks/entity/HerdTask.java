package blockagent.game.tasks.entity;


import blockagent.game.step.Kit;
import blockagent.game.scan.Pens;
import blockagent.game.tasks.PenGate;
import blockagent.game.tasks.PenDoor;
import blockagent.game.world.TaskPolicy;
import blockagent.core.result.Outcome;
import blockagent.game.act.Confirm;
import blockagent.game.act.UseBlock;
import blockagent.game.act.UseEntity;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.step.WalkTo;
import blockagent.game.step.WalkToEntity;
import java.util.function.Supplier;
import java.util.function.ToDoubleFunction;
import blockagent.game.nav.Goals;
import blockagent.core.nav.PathRules;
import blockagent.game.scan.Reach;
import blockagent.game.tasks.Task;
import blockagent.core.entity.HerdPlan;
import blockagent.core.entity.HerdPlan.Pace;
import blockagent.core.StuckPolicy;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.world.RuleGuard;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.game.scan.Sense;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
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
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;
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
	/** 用栓繩牽的時候要帶的栓繩；工具的事前檢查讀同一個。 */
	public static final Item LEAD = Items.LEAD;
	public enum Method {FOOD, LEAD}

	/** 找動物的半徑(32 格)。設計取捨：帶回圍欄的路越長越容易跟丟；多遠開始常跟丟沒有量過，更遠的動物要 AI 先走近再叫。 */
	public static final int SEARCH_RANGE = 32;
	/** 一次最多帶幾隻。設計取捨：限 16 隻以減少門口擁擠，代價是多跑幾趟；幾隻開始會堵住門口沒有量過(測試一次只帶 1–2 隻)。 */
	public static final int MAX_COUNT = 16;
	/** 圍欄離玩家最遠多遠(64 格)。設計取捨：帶隊步調慢，太遠的圍欄要 AI 先 goto 過去再叫；純粹是參數範圍。 */
	public static final int MAX_PEN_DISTANCE = 64;
	/** 同一隻跟丟幾次就放棄牠。設計取捨：容許一次暫時被擋，第二次還跟丟就換目標；代價是只是運氣不好跟丟兩次的動物會被留下，回報裡列為 lost。 */
	private static final int MAX_LOSSES = 2;
	/** 目標動物移動超過這麼遠才換目的地(格)。設計取捨：容許一格移動加一格抖動，減少重算；代價是最多追到牠 2 格前的位置，比伸手距離短，到了仍碰得到。 */
	private static final double RETARGET_DISTANCE = 2;
	/**
	 * 走向一隻動物並讓牠跟上最多花多久(20 秒)：要容得下引誘中斷後原版的冷靜期({@link HerdPlan#TEMPT_CALM_DOWN_TICKS} = 100 tick)再重來一次。
	 * 量測(9 個帶動物與畜牧情境各 20 次，5×5 的圍欄，10 倍速)：145 次最久 26 tick，沒有一次到期，也沒有遇到冷靜期。
	 */
	private static final int ACQUIRE_MAX_TICKS = 400;
	/**
	 * 停下來等落後的動物最多多久，再久多半被地形卡住，算跟丟：取脫困反射判定走路卡住門檻的 4/5(8 秒)，
	 * 要比那個門檻短，站著等時才由任務自己算跟丟，不會先被當成卡住。這段期限只在 8 秒內最遠那隻連 1 格都沒走近時才到：
	 * 實測(herd_sheep_through_gate 原速 5 次，暫時把羊放到離圍欄約 30 格處)，用小麥帶的原版羊每次都落後到 7 格外停下兩次，
	 * 每次 24 tick 就走回 4 格內(1 秒走近約 2.5 格)，沒有一次到期；拴繩牽的牛(herd_lead_into_pen，同樣放遠 5 次)被繩子拉著，沒有停下來等過。
	 * 常駐的 herd_waits_for_stragglers(羊翻過 3 格高的土丘時落後)原速 8 次每次停下等 1 次、30–42 tick，10 倍速 10 次共 17 次、25–42 tick，
	 * 都跟上了；期限約是最久的 4 倍，不調。到期的只有不跟了或被地形卡住的；
	 * 原版引誘中斷後冷靜 100 tick 才會再跟({@code TemptGoal.stop} 的 {@code reducedTickDelay(100)}，目標每 2 tick 檢查一次)，也在期限內。
	 */
	private static final int WAIT_MAX_TICKS = StuckPolicy.Category.WALK.ticks() * 4 / 5;
	/** 進圍欄後等跟隨的動物進門最多多久(同上，短於脫困反射的門檻)。 */
	private static final int SETTLE_MAX_TICKS = WAIT_MAX_TICKS;
	/**
	 * 撿回解下的拴繩合計最多多久(5 秒)，逾時留在地上。量測(牽繩的情境 45 次，10 倍速)：多數在 18 tick 內，
	 * 有 4 次要 62–66 tick，沒有一次到期；期限是量到最久的 1.5 倍，是這一組期限裡餘裕最小的。
	 */
	private static final int COLLECT_MAX_TICKS = 100;
	/** 一次呼叫最多跑幾輪(帶一批進圍欄算一輪)：設計取捨，額外留三輪給跟丟後重找，限制走不通時的空轉；用完就以 max_rounds 停下。 */
	private static final int EXTRA_ROUNDS = 3;
	/** 圍欄外的跟隨動物這麼久(遊戲 tick)幾乎沒動就算卡在門口：1 秒。設計取捨：太短會把短暫的推擠當成卡住而頻繁換邊，太長則每次卡住多等；沒有量過。 */
	private static final int JAM_TICKS = 20;
	/** 「幾乎沒動」：{@link #JAM_TICKS} 內移動不到這麼遠(格)，頂在柵欄上的抖動約 0.1 格(gametest 實測)。 */
	private static final double JAM_MOVE = 0.3;
	/** 站到門內一側後停多久讓另一側的動物擠過門(遊戲 tick)：2 秒，羊走過門約半秒(gametest 實測)。 */
	private static final int NUDGE_HOLD_TICKS = 40;
	/** 每次進圍欄最多換幾次站位。設計取捨：兩側各一次加一次重試；用完還打不開僵局就照原本的逾時算 stuck_outside。 */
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

	/** 整個任務停在這裡(原因已記在 {@link #stopped})。 */
	private static final Outcome HALT = Outcome.changed(ErrorCode.INTERRUPTED, "halt");
	/** 這一段不做了，接著做下一段。 */
	private static final Outcome SKIP = Outcome.changed(ErrorCode.INTERRUPTED, "skip");

	/** 找得到的動物：可以帶的、已在圍欄裡的數量，與不碰的原因統計。 */
	public record Survey(List<Entity> candidates, Set<Integer> penned, Map<String, Integer> skipped) {
	}

	private final ClientLevel level;
	private final String type;
	private final Pens.Pen pen;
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
	/** 從柵欄門出去並關門(圍欄沒有柵欄門時為 null)。 */
	private final PenDoor door;
	private List<Entity> batch = List.of();
	/** 做到哪一段(給進度顯示)。 */
	private String state = "pick";
	private Pace pace = Pace.WALK;
	private int visit;
	private int rounds;
	private int brought;
	private final Map<Integer, Vec3> jamFrom = new HashMap<>();
	private boolean leadConflict;
	/** 不再帶下一批了，與原因(正常做完是 null)。 */
	private boolean finished;
	private String stopped;
	private String resultText = "";

	public HerdTask(Kit kit, ClientLevel level, String type, Pens.Pen pen, Method method, Predicate<ItemStack> lure, int count,
					boolean tie, Set<Integer> pennedAtStart) {
		super(kit, "herd");
		this.level = level;
		this.type = type;
		this.pen = pen;
		this.method = method;
		this.lure = lure;
		this.count = count;
		this.tie = tie;
		this.pennedAtStart = Set.copyOf(pennedAtStart);
		this.door = pen.gate() == null ? null : new PenDoor(this, level, pen);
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
	public static boolean penned(Entity e, Pens.Pen pen) {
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
	public static Survey survey(Minecraft mc, String type, Pens.Pen pen, Set<Integer> exclude) {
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

	// ---- 任務 ----

	/** 只用走的、不衝刺：不翻過或挖開圍欄，也不把跟著的動物甩開。 */
	@Override
	protected TaskPolicy.Builder declare() {
		return super.declare().path(PathRules.FREE.walkOnly().noSprint());
	}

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
			.putIf(tie, "tied", tiedCount()).put("phase", state).put("followers", followers.size()).toString();
	}

	/**
	 * 一批一輪：挑動物 → 一隻一隻帶上(引誘或上拴繩) → 帶到圍欄(從門進去站到最裡面，或走到柵欄柱旁) → 等牠們進來 →
	 * 放開(收起食物，或綁到柱子上、解開拴繩並撿回) → 走出門關上。帶夠了、沒有可帶的或做不下去就回報。
	 * 被打斷後回來：還跟著的動物接著帶去圍欄；沒有跟著的而人還在圍欄裡就先出來關門。
	 */
	@Override
	protected Step flow(Minecraft mc) {
		Step work = Steps.defer(() -> finished ? null : Steps.mapFailure(Steps.loop(this::nextRound), o -> o.equals(HALT) ? Outcome.OK : o));
		Step all = Steps.seq(work, Steps.defer(() -> Steps.result(conclude(Minecraft.getInstance()))));
		return Steps.guard(m -> m.level == level ? Outcome.OK : Outcome.changed(ErrorCode.INTERRUPTED, "dimension changed"), all);
	}

	@Override
	protected String result(Minecraft mc) {
		return resultText;
	}

	private Step label(String name) {
		return Steps.run(_ -> {
			state = name;
			markProgress();
		});
	}

	/** 不再帶下一批，以 {@code why} 收工。 */
	private Outcome halt(String why) {
		stopped = why;
		finished = true;
		return HALT;
	}

	/** 這隻帶不了：記下原因，換下一隻。 */
	private static Outcome lost(String reason) {
		return Outcome.changed(ErrorCode.NOT_FOUND, reason);
	}

	/** 量到新高就記一次進展(站著等的時候才不會被當成卡住)。 */
	private ToDoubleFunction<Minecraft> marking(ToDoubleFunction<Minecraft> measure, double gain) {
		double[] best = {Double.NEGATIVE_INFINITY};
		return m -> {
			double v = measure.applyAsDouble(m);
			if (v > best[0] + gain) {
				best[0] = v;
				markProgress();
			}
			return v;
		};
	}

	private boolean holdLure(Minecraft mc) {
		return lure.test(mc.player.getOffhandItem()) || kit.hands.hold(mc, lure);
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

	// ---- 步調 ----

	private double farthest(Minecraft mc) {
		return followers.stream().mapToDouble(f -> f.distanceTo(mc.player)).max().orElse(0);
	}

	/** 依最遠那隻跟隨的動物決定現在該走還是該等。 */
	private Pace paceNow(Minecraft mc) {
		HerdPlan.Gait gait = method == Method.FOOD ? HerdPlan.lure()
			: HerdPlan.lead(followers.stream().mapToDouble(f -> ((Leashable) f).leashElasticDistance()).max().orElse(Leashable.LEASH_ELASTIC_DIST),
			followers.stream().mapToDouble(f -> ((Leashable) f).leashSnapDistance()).min().orElse(Leashable.LEASH_TOO_FAR_DIST));
		pace = HerdPlan.pace(pace, farthest(mc), gait);
		return pace;
	}

	/**
	 * 照跟隨動物的步調走到 {@code arrived}：落後太遠就停下來等牠靠近，跟上了再走。
	 * 等了 {@link #WAIT_MAX_TICKS} 牠都沒有再靠近 1 格：食物引誘就把牠算跟丟；拴繩則繼續等，拉得過來就跟上，扯斷了算 leash_broke。
	 * 每次停下等都寫一行 {@code herd_wait} 進行動記錄(等了幾 tick、最遠那隻開始與結束時多遠、跟上了還是到期)，回報給 AI 的不變。
	 */
	private Step paced(Predicate<Minecraft> arrived, Supplier<Step> walk) {
		return Steps.loop(() -> {
			Minecraft mc = Minecraft.getInstance();
			if (arrived.test(mc)) return null;
			if (paceNow(mc) == Pace.WALK) return Steps.until(m -> arrived.test(m) || paceNow(m) == Pace.WAIT, walk.get());
			long start = mc.level.getGameTime();
			double from = farthest(mc);
			Step caughtUp = Steps.seq(Wait.until(m -> paceNow(m) == Pace.WALK), Steps.run(m -> logWait(m, start, from, "caught_up")));
			return Steps.progressing(WAIT_MAX_TICKS, marking(m -> -farthest(m), 1), 1, caughtUp, m -> {
				logWait(m, start, from, "expired");
				Entity far = followers.stream().max(Comparator.comparingDouble(f -> f.distanceTo(m.player))).orElse(null);
				if (method == Method.FOOD && far != null) lose(far, FELL_BEHIND);
				pace = Pace.WALK;
				return Outcome.OK;
			});
		});
	}

	private void logWait(Minecraft mc, long start, double from, String end) {
		kit.log.log(blockagent.game.ActionLog.Source.ai, "herd_wait", blockagent.game.ActionLog.Ids.task(id()),
			String.format(java.util.Locale.ROOT, "ticks=%d farthest_from=%.2f farthest_to=%.2f end=%s", mc.level.getGameTime() - start, from, farthest(mc), end));
	}

	// ---- 一輪 ----

	private boolean insidePen(Entity e) {
		BlockPos b = e.blockPosition();
		return pen.area().contains(b.getX(), b.getY(), b.getZ());
	}

	/** 下一輪；帶夠了、沒有可帶的或做不下去回 null。 */
	private Step nextRound() {
		Minecraft mc = Minecraft.getInstance();
		if (finished) return null;
		dropStragglers(mc);
		if (followers.isEmpty()) {
			// 上一輪收尾到一半被打斷：人還在圍欄裡就先出來關門
			if (door != null && insidePen(mc.player)) return leave();
			String why = pickBatch(mc);
			if (batch.isEmpty()) {
				stopped = why;
				finished = true;
				return null;
			}
		}
		boolean viaGate = door != null;
		Step tend = m -> {
			if (method == Method.FOOD && !holdLure(m)) return halt("out_of_food");
			dropStragglers(m);
			return Outcome.PENDING;
		};
		Step bring = Steps.seq(label("gather"), Steps.loop(this::nextSeek),
			_ -> followers.isEmpty() ? SKIP : Outcome.OK,
			label("deliver"), deliver(),
			Steps.defer(() -> viaGate ? Steps.seq(label("settle"), settle()) : null));
		Step release = Steps.defer(() -> {
			if (viaGate && method == Method.FOOD) return foodExit();
			return viaGate && !tie ? letGo() : tieUp();
		});
		// 放開之後這一批就不再是跟著的了(留在名單裡下一輪會又把牠們帶一次)
		Step round = Steps.seq(Steps.during(bring, tend), release, Steps.run(_ -> followers.clear()), Steps.defer(() -> viaGate ? leave() : null));
		return Steps.mapFailure(round, o -> o.equals(SKIP) ? Outcome.OK : o);
	}

	/** 挑這一輪要帶的動物(由近到遠排好走訪順序)；不必再帶時 {@link #batch} 是空的，回傳停下的原因(帶夠了是 null)。 */
	private String pickBatch(Minecraft mc) {
		batch = List.of();
		if (leadConflict) return LEAD_CONFLICT;
		Survey s = survey(mc, type, pen, givenUp);
		brought = (int) s.penned().stream().filter(id -> !pennedAtStart.contains(id)).count();
		if (completed() >= count) return null;
		if (rounds >= count + EXTRA_ROUNDS) return "max_rounds";
		int want = count - completed();
		if (method == Method.LEAD) {
			want = Math.min(want, Inv.countWithOffhand(mc.player, LEAD));
			if (want == 0) return "out_of_leads";
		}
		if (s.candidates().isEmpty()) return "no_more_animals";
		List<Entity> chosen = s.candidates().subList(0, Math.min(want, s.candidates().size()));
		List<double[]> at = chosen.stream().map(e -> new double[]{e.getX(), e.getZ()}).toList();
		batch = HerdPlan.visitOrder(mc.player.getX(), mc.player.getZ(), at).stream().map(chosen::get).toList();
		visit = 0;
		rounds++;
		pace = Pace.WALK;
		return null;
	}

	// ---- 帶上動物 ----

	private Step walkToward(Entity seek) {
		return new WalkToEntity(this, seek, _ -> false, _ -> Outcome.OK).retargetBeyond(RETARGET_DISTANCE).unreachable(_ -> lost(UNREACHABLE));
	}

	/** 這一批裡下一隻要帶上的；都看過了回 null。 */
	private Step nextSeek() {
		while (visit < batch.size()) {
			Entity e = batch.get(visit);
			if (present(e) && !followers.contains(e) && !givenUp.contains(e.getId())) break;
			visit++;
		}
		if (visit >= batch.size()) return null;
		Entity seek = batch.get(visit);
		Step take = Steps.within(ACQUIRE_MAX_TICKS, method == Method.FOOD ? lureIn(seek) : leash(seek),
			_ -> lost(method == Method.FOOD ? NOT_FOLLOWING : UNREACHABLE));
		return Steps.seq(Steps.mapFailure(take, o -> {
			if (o.kind() != Outcome.Kind.CHANGED || o.code() != ErrorCode.NOT_FOUND) return o;
			lose(seek, o.reason());
			return Outcome.OK;
		}), Steps.run(_ -> {
			visit++;
			markProgress();
		}));
	}

	/** 拿著食物走到牠被引誘、跟上來的距離內。 */
	private Step lureIn(Entity seek) {
		Predicate<Minecraft> following = m -> !present(seek) || seek.distanceTo(m.player) <= HerdPlan.LURE_RESUME;
		return Steps.seq(paced(following, () -> walkToward(seek)), Steps.run(_ -> {
			if (present(seek)) followers.add(seek);
		}));
	}

	/** 走到碰得到牠的地方上拴繩，等伺服器同步牠被自己牽著。 */
	private Step leash(Entity seek) {
		Predicate<Minecraft> ready = m -> !present(seek) || leashedTo(seek, m.player) || UseEntity.inReach(m.player, seek);
		Step tieOn = Steps.defer(() -> {
			Minecraft mc = Minecraft.getInstance();
			if (!present(seek) || leashedTo(seek, mc.player)) return null;
			UseEntity click = new UseEntity(kit.guard, kit.hands, seek).holding(s -> s.is(LEAD), ErrorCode.MISSING_MATERIALS, "no lead")
				.until(Confirm.LEASHED, m -> leashedTo(seek, m.player));
			taskLeads.add(seek.getId());
			return Steps.mapFailure(Steps.perform(click), o -> {
				if (o.kind() != Outcome.Kind.TIMEOUT) taskLeads.remove(seek.getId());
				return switch (o.kind()) {
					// 拴繩拿不出來：這隻先不帶，不算跟丟
					case UNMET -> o.code() == ErrorCode.MISSING_MATERIALS ? Outcome.OK : lost(UNREACHABLE);
					case REFUSED -> lost("blocked");
					default -> lost(CANNOT_LEASH);
				};
			});
		});
		return Steps.seq(paced(ready, () -> walkToward(seek)), tieOn, Steps.run(m -> {
			if (present(seek) && leashedTo(seek, m.player)) followers.add(seek);
		}));
	}

	// ---- 帶到圍欄 ----

	/**
	 * 圍欄的門關著、自己在外面又搆得到：先自己點開。貼著門板走到門那一格時 Baritone 以為已經走過門，
	 * 不會再開門而卡住(gametest 實測)。
	 */
	private boolean gateInWay(Minecraft mc) {
		BlockPos g = pen.gate();
		return !insidePen(mc.player) && !isOpen(g) && level.getBlockState(g).is(BlockTags.FENCE_GATES) && Reach.canReach(mc.player, g);
	}

	/** 帶著動物走到圍欄：有柵欄門就進去站到最裡面的站位，沒有就走到柵欄柱旁。跟著的動物都跟丟了這一輪就不做了。 */
	private Step deliver() {
		boolean viaGate = door != null;
		BlockPos dest = viaGate ? pen.spot() : pen.post();
		boolean[] stoppedInside = {false};
		Predicate<Minecraft> arrived = viaGate
			? m -> insidePen(m.player) && (stoppedInside[0] || m.player.blockPosition().closerThan(pen.spot(), 1.5))
			: m -> Reach.canReach(m.player, pen.post());
		Supplier<Step> walk = () -> Steps.loop(() -> {
			Minecraft mc = Minecraft.getInstance();
			if (arrived.test(mc)) return null;
			if (viaGate && gateInWay(mc)) return door.open();
			return Steps.until(m -> viaGate && gateInWay(m), WalkTo.toward(this, Goals.near(dest, viaGate ? 0 : 2), dest, arrived, m -> {
				// 進了圍欄但走不到站位：就在這裡等牠們進來
				if (viaGate && insidePen(m.player)) {
					stoppedInside[0] = true;
					return Outcome.OK;
				}
				return Outcome.unmet(ErrorCode.PATH_BLOCKED, (viaGate ? "cannot walk into the pen through the gate at " + Fmt.pos(pen.gate())
					: "cannot reach the fence post at " + Fmt.pos(pen.post())) + "; " + summary(m, null))
					.hint("check the gate and the way to the pen with inspect_area");
			}));
		});
		return Steps.guard(_ -> followers.isEmpty() ? SKIP : Outcome.OK, paced(arrived, walk));
	}

	// ---- 等牠們進圍欄 ----

	private int inside() {
		return (int) followers.stream().filter(f -> penned(f, pen)).count();
	}

	private List<Entity> outside() {
		return followers.stream().filter(f -> !penned(f, pen)).toList();
	}

	/** 站在圍欄裡等跟隨的動物進門；{@link #SETTLE_MAX_TICKS} 都沒有再進來一隻，還在外面的算卡在門外。 */
	private Step settle() {
		Step wait = Steps.progressing(SETTLE_MAX_TICKS, marking(_ -> inside(), 0), 0, Steps.until(_ -> outside().isEmpty(), unjam()), _ -> Outcome.OK);
		return Steps.seq(wait, Steps.run(_ -> {
			for (Entity f : List.copyOf(followers)) {
				if (penned(f, pen)) continue;
				lastLoss.put(f.getId(), STUCK_OUTSIDE);
				if (method == Method.FOOD) lose(f, STUCK_OUTSIDE);
			}
		}));
	}

	/** 等 {@code who} 這些動物 {@link #JAM_TICKS} 內幾乎都沒動。 */
	private Step untilStill(Supplier<List<Entity>> who) {
		int[] moves = {0};
		ToDoubleFunction<Minecraft> moved = _ -> {
			boolean any = false;
			for (Entity f : who.get()) {
				if (present(f) && jamFrom.computeIfAbsent(f.getId(), _ -> f.position()).distanceTo(f.position()) > JAM_MOVE) any = true;
			}
			if (any) {
				jamFrom.clear();
				moves[0]++;
			}
			return moves[0];
		};
		return Steps.seq(Steps.run(_ -> jamFrom.clear()), Steps.progressing(JAM_TICKS, moved, 0, Wait.until(_ -> false), _ -> Outcome.OK));
	}

	private static HerdPlan.Position feetPosition(Entity animal) {
		return new HerdPlan.Position(animal.getX(), animal.getY(), animal.getZ());
	}

	/** 走到站在 {@code cell} 上；走不到就留在原地。 */
	private Step standOn(BlockPos cell) {
		return WalkTo.onto(this, cell, m -> m.player.blockPosition().equals(cell), _ -> Outcome.OK);
	}

	/**
	 * 門口的僵局：兩隻並排擠在門口時一左一右，各自頂在兩旁柵欄伸向門的連接段上，誰也進不來(gametest 實測)。
	 * 外面的動物一陣子都沒動，就站到離其中一隻夠近(牠停下讓路)、離其他隻夠遠(牠們繼續擠)的格子，另一隻便擠得過門；
	 * 停一會兒或有動物進來後回原本的站位。每次進圍欄最多換邊 {@link #MAX_NUDGES} 次。
	 */
	private Step unjam() {
		int[] nudges = {0};
		return Steps.loop(() -> {
			if (nudges[0] >= MAX_NUDGES) return Wait.until(_ -> false);
			return Steps.seq(untilStill(this::outside), Steps.defer(() -> {
				List<Entity> out = outside();
				HerdPlan.Cell cell = null;
				for (Entity keep : out) {
					var others = out.stream().filter(f -> f != keep).map(HerdTask::feetPosition).toList();
					cell = HerdPlan.nudgeSpot(pen.standable(), feetPosition(keep), others);
					if (cell != null) break;
				}
				if (cell == null) return null;
				BlockPos nudge = new BlockPos(cell.x(), cell.y(), cell.z());
				int before = inside();
				nudges[0]++;
				markProgress();
				Step aside = Steps.seq(standOn(nudge), Wait.until(_ -> true).atLeast(NUDGE_HOLD_TICKS));
				return Steps.seq(Steps.until(_ -> inside() > before, aside), standOn(pen.spot()));
			}));
		});
	}

	// ---- 放開：食物引誘 ----

	/**
	 * 還拿著食物時先從裡面把門關上，再走到門邊那格等跟過來的動物停下(停在比自己更裡面)，之後收起食物。動物停在離自己 2.5 格處，
	 * 原本會擋在自己與門之間，走出去時被推出門外(gametest 實測)。門搆不到、站在門那格或關不上時不先關，直接收起食物。
	 * 收起食物引誘馬上停，原版還要冷靜一陣子才會再被引誘，走出門時不會跟出來。
	 */
	private Step foodExit() {
		BlockPos g = pen.gate();
		Step shut = Steps.defer(() -> {
			LocalPlayer p = Minecraft.getInstance().player;
			if (!isOpen(g)) return null;
			if (!Reach.canReach(p, g) || PenGate.standingIn(p, g)) return Steps.result(SKIP);
			return Steps.mapFailure(door.shut(g, true), _ -> SKIP);
		});
		Step withdraw = Steps.defer(() -> {
			LocalPlayer p = Minecraft.getInstance().player;
			List<Entity> herd = followers.stream().filter(this::present).toList();
			double[] c = herd.isEmpty() ? new double[]{p.getX(), p.getZ()}
				: new double[]{herd.stream().mapToDouble(Entity::getX).average().orElseThrow(), herd.stream().mapToDouble(Entity::getZ).average().orElseThrow()};
			HerdPlan.Cell e = HerdPlan.exitSpot(pen.standable(), new HerdPlan.Cell(g.getX(), g.getY(), g.getZ()), pen.out(g), c);
			if (e == null) return null;
			BlockPos dest = new BlockPos(e.x(), e.y(), e.z());
			Step stand = WalkTo.onto(this, dest, m -> m.player.blockPosition().equals(dest), _ -> SKIP);
			return Steps.within(SETTLE_MAX_TICKS, Steps.seq(stand, untilStill(() -> followers)), _ -> Outcome.OK);
		});
		Step keepLure = m -> holdLure(m) ? Outcome.PENDING : halt("out_of_food");
		Step inPen = Steps.seq(label("shut"), shut, label("withdraw"), Steps.during(withdraw, keepLure));
		return Steps.seq(Steps.mapFailure(inPen, o -> o.equals(SKIP) ? Outcome.OK : o), Steps.run(this::putLureAway));
	}

	private void putLureAway(Minecraft mc) {
		if (lure.test(mc.player.getOffhandItem())) kit.hands.emptyOffhand(mc, lure);
		kit.hands.hold(mc, lure.negate());
	}

	// ---- 放開：拴繩 ----

	private boolean allTied() {
		return followers.stream().allMatch(f -> tiedAt(f, pen.post()));
	}

	private void noteNotTied() {
		followers.forEach(f -> lastLoss.put(f.getId(), NOT_TIED));
	}

	/** 走到柵欄柱旁把牽著的動物綁上去；沒綁成的解開拴繩並撿回。 */
	private Step tieUp() {
		BlockPos post = pen.post();
		Step reach = WalkTo.toward(this, Goals.near(post, 2), post, m -> Reach.canReach(m.player, post), _ -> {
			noteNotTied();
			return SKIP;
		});
		Step clear = m -> {
			if (!hasLeadConflict(m.player, post)) return Outcome.OK;
			leadConflict = true;
			followers.forEach(f -> lastLoss.put(f.getId(), LEAD_CONFLICT));
			// 只解開這個任務繫上的拴繩，玩家原本牽著的動物繼續留在手上。
			followers.removeIf(f -> !taskLeads.contains(f.getId()) || RuleGuard.isProtectedEntity(f));
			return SKIP;
		};
		boolean[] unanswered = {false};
		// 拿拴繩或空手點柱子：手上是方塊時客戶端會先預測放方塊
		UseBlock click = new UseBlock(kit.guard, kit.tracker, kit.hands, post, _ -> allTied()).holding(s -> s.is(LEAD), ItemStack::isEmpty)
			.confirmedWithin(Confirm.LEASH_MOVED);
		Step knot = Steps.mapFailure(Steps.perform(click), o -> {
			if (o.kind() == Outcome.Kind.REFUSED) return o;
			if (o.kind() == Outcome.Kind.UNMET) {
				noteNotTied();
				return SKIP;
			}
			// 客戶端沒把這一下當成有效，伺服器仍可能綁上：照樣等同步
			unanswered[0] = o.kind() == Outcome.Kind.REJECTED;
			return Outcome.OK;
		});
		Step sync = Steps.defer(() -> unanswered[0] ? Wait.until(_ -> allTied()).atMost(Confirm.LEASH_MOVED.ticks()) : null);
		Step tally = Steps.run(_ -> {
			for (Entity f : List.copyOf(followers)) {
				if (tiedAt(f, post)) confirmedTies.add(f.getId());
				else lastLoss.put(f.getId(), NOT_TIED);
			}
			followers.removeIf(f -> tiedAt(f, post));
		});
		Step tying = Steps.seq(label("tie"), reach, Steps.run(_ -> walk().halt()), clear, knot, sync, tally);
		return Steps.seq(Steps.mapFailure(tying, o -> o.equals(SKIP) ? Outcome.OK : o), Steps.defer(() -> followers.isEmpty() ? null : letGo()));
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

	/** 解開還牽在自己手上的拴繩(原版對牽著的動物按右鍵，拴繩掉在地上)，再把掉在圍欄裡的拴繩撿回來。 */
	private Step letGo() {
		Step unleash = Steps.within(ACQUIRE_MAX_TICKS, Steps.loop(() -> {
			LocalPlayer p = Minecraft.getInstance().player;
			followers.removeIf(f -> !present(f) || !leashedTo(f, p));
			if (followers.isEmpty()) return null;
			Entity f = followers.stream().min(Comparator.comparingDouble(e -> e.distanceTo(p))).orElseThrow();
			UseEntity off = new UseEntity(kit.guard, kit.hands, f).preferring(s -> s.is(LEAD) || s.isEmpty())
				.until(Confirm.LEASH_MOVED, m -> !leashedTo(f, m.player));
			Step one = Steps.seq(
				new WalkToEntity(this, f, m -> UseEntity.inReach(m.player, f), _ -> Outcome.OK).unreachable(_ -> SKIP),
				Steps.perform(off));
			// 解不開的(走不到、這一下沒被接受)不再試
			return Steps.seq(Steps.mapFailure(one, _ -> Outcome.OK), Steps.run(_ -> {
				followers.remove(f);
				markProgress();
			}));
		}), _ -> Outcome.OK);
		Step collect = Steps.within(COLLECT_MAX_TICKS, Steps.mapFailure(Steps.loop(this::nextLead), o -> o.equals(SKIP) ? Outcome.OK : o), _ -> Outcome.OK);
		return Steps.seq(label("unleash"), unleash, label("collect"), collect);
	}

	/** 走去撿圍欄裡最近的一條掉在地上的拴繩；沒有了回 null。 */
	private Step nextLead() {
		Minecraft mc = Minecraft.getInstance();
		HerdPlan.Pen b = pen.area();
		AABB box = new AABB(b.minX(), b.minY() - 1, b.minZ(), b.maxX() + 1, b.maxY() + 2, b.maxZ() + 1).inflate(1);
		ItemEntity lead = Sense.now(mc).in(ItemEntity.class, box, i -> i.isAlive() && i.getItem().is(LEAD)).stream()
			.min(Comparator.comparingDouble(i -> i.distanceTo(mc.player))).orElse(null);
		if (lead == null) return null;
		BlockPos at = lead.blockPosition();
		return Steps.until(_ -> !lead.isAlive() || !lead.blockPosition().equals(at), WalkTo.toward(this, Goals.near(at, 0), at, _ -> false, _ -> SKIP));
	}

	// ---- 出圍欄 ----

	/** 走出柵欄門並關上，再把圍欄邊上其他開著的柵欄門(Baritone 走過時打開的)關好；走不出去就失敗。 */
	private Step leave() {
		Step out = Steps.mapFailure(door.cross(false),
			o -> new Outcome(o.kind(), o.code(), o.reason() + "; " + summary(Minecraft.getInstance(), null), o.hint()));
		Step others = Steps.loop(() -> {
			LocalPlayer p = Minecraft.getInstance().player;
			BlockPos g = pen.gates().stream().filter(q -> isOpen(q) && !stuckGates.contains(q))
				.min(Comparator.comparingDouble(q -> q.distSqr(p.blockPosition()))).orElse(null);
			if (g == null) return null;
			return Steps.seq(Steps.mapFailure(door.shut(g, false), _ -> Outcome.OK), Steps.run(_ -> {
				if (isOpen(g)) stuckGates.add(g);
			}));
		});
		return Steps.seq(label("exit"), out, Steps.run(_ -> {
			if (door.leftOpen()) stuckGates.add(pen.gate());
		}), label("close"), others);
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

	/** 一隻都沒帶進去(綁上)就是失敗；有帶到就回報統計。 */
	private Outcome conclude(Minecraft mc) {
		String text = summary(mc, stopped);
		if (completed() == 0) {
			String reason = tie ? "tied none to the fence post" : "brought none into the pen";
			String hint = leadConflict ? "the fence would also tie animals outside this batch; move or secure those animals first"
				: "lost= says why: out_of_lure_range/fell_behind/stuck_outside = clear the way or walk them closer first; "
					+ "not_following = hold a food it likes; cannot_leash = this animal takes no lead; not_tied = check the fence post";
			return Outcome.unmet(ErrorCode.PATH_BLOCKED, reason + "; " + text).hint(hint);
		}
		resultText = text;
		return Outcome.OK;
	}
}
