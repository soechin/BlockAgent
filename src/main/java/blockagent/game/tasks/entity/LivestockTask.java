package blockagent.game.tasks.entity;

import blockagent.game.tasks.Pickup;

import blockagent.core.combat.Strike;
import blockagent.game.step.Kit;
import blockagent.game.scan.Pens;
import blockagent.game.tasks.PenGate;
import blockagent.game.tasks.PenDoor;
import blockagent.core.entity.Loot;
import blockagent.game.world.TaskPolicy;
import blockagent.core.result.Outcome;
import blockagent.game.act.Confirm;
import blockagent.game.act.UseEntity;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.step.WalkToEntity;
import blockagent.core.nav.Goal;
import blockagent.game.nav.Goals;
import blockagent.core.nav.PathRules;
import blockagent.game.act.Moves;
import blockagent.game.tasks.Task;
import blockagent.core.entity.LivestockPlan;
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
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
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
	/** 剪毛要帶的剪刀；工具的事前檢查讀同一個。 */
	public static final Item SHEARS = Items.SHEARS;
	public enum Action {CULL, SHEAR, BREED}

	/**
	 * 走向一隻動物最多花多久(20 秒)，再久多半被別的動物或地形擋住，換下一隻。量測(9 個帶動物與畜牧情境各 20 次，5×5 的圍欄，10 倍速)：140 次最久 17 tick，沒有一次到期。
	 * 設計取捨：期限是給大圍欄留的，照走路每 tick 約 0.22 格({@code Survival.WALK_SPEED})夠走 80 多格；大圍欄裡沒有量過。
	 */
	private static final int ACQUIRE_MAX_TICKS = 400;
	/**
	 * 繁殖時走向一隻動物最多花多久(10 秒)：餵過的動物求偶 600 tick(javap 26.3 {@code Animal.setInLove}，同 {@code LivestockPlan.LOVE_DURATION_TICKS})。
	 * 設計取捨：取三分之一，第 2 隻最慢在第 1 隻的求偶剩 400 tick 時餵到，兩隻還有時間走到一起。
	 */
	private static final int BREED_ACQUIRE_MAX_TICKS = 200;
	/**
	 * 打一隻最多花多久(20 秒)：受驚亂跑的動物在圍欄裡追得到，打不死多半是被規矩擋下或打不到。
	 * 量測(9 個帶動物與畜牧情境各 20 次，5×5 的圍欄，10 倍速)：40 次中位數 29 tick、最久 66 tick，沒有一次到期；期限約是最久的 6 倍。
	 */
	private static final int STRIKE_MAX_TICKS = 400;
	/**
	 * 連續多久沒撿到新的掉落物就不撿了(10 秒)，撿到一個就重算；只算真的在撿的時間，不含開關門。
	 * 量測(9 個帶動物與畜牧情境各 20 次，5×5 的圍欄，10 倍速)：140 次裡整批撿完最久 54 tick，沒有一次到期；留下掉落物的 2 次都是走不到，不是時間到。
	 */
	private static final int COLLECT_MAX_TICKS = 200;
	/** 目標動物移動超過這麼遠才換目的地(格)。設計取捨：容許一格移動加一格抖動，減少重新尋路；代價是最多追到牠 2 格前的位置，比伸手距離短，到了仍碰得到。 */
	private static final double RETARGET_DISTANCE = 2;
	/** 原版橫掃的範圍：目標碰撞箱往旁邊放大 1 格、上下 0.25 格(同 {@link RuleGuard#protectedNearTarget})。 */
	private static final double SWEEP_XZ = 1.0, SWEEP_Y = 0.25;
	/**
	 * 看旁邊有沒有會被橫掃到的動物時再多看這麼遠(格)：客戶端看到的動物位置落後伺服器幾 tick，受驚亂跑的牛在客戶端離目標 1.43 格、
	 * 伺服器端已在 1 格內被掃到(gametest 實測差約半格)。設計取捨：取實測差距的兩倍；放寬會讓旁邊有動物時更常改用跳起來砍(人不在地上不會橫掃)，一隻要打比較久。
	 */
	private static final double SWEEP_MARGIN = 1.0;
	/** 這一隻不做了、也不記原因(湊對的時限過了、整批做不下去)。 */
	/** 結果裡 {@code escaped_animals}、{@code drops_left} 最多列幾個：沿用 drops_left 原本的 5 個，讓結果維持一行，多的只算進數量。 */
	private static final int MAX_LISTED = 5;
	private static final Outcome DROP = Outcome.changed(ErrorCode.INTERRUPTED, "");

	/** 圍欄裡的這種動物：成年的、幼年的、可以剪的(只有剪羊毛時)。 */
	public record Census(List<Animal> adults, List<Animal> babies, List<Animal> shearable) {
	}

	private final ClientLevel level;
	private final String type;
	private final Pens.Pen pen;
	private final Action action;
	private final int wanted;
	private final int keep;
	private final Predicate<ItemStack> lure;
	private final Predicate<ItemStack> food;
	/** 開工時已經在圍欄裡：不進出圍欄、不開關門。 */
	private final boolean startedInside;
	/** 開工時圍欄裡所有動物的 ID(算逃出去幾隻)。 */
	private final Set<Integer> animalsAtStart;
	/** 已經記過跑出圍欄的動物(每隻只記第一次)。 */
	private final Set<Integer> reportedLeaving = new HashSet<>();
	/** 上一個 tick 看到的柵欄門開關(還沒看過是 null)，門被打開或關上時記一筆。 */
	private Boolean gateWasOpen;
	/** 從柵欄門進出(圍欄沒有門時為 null：只會發生在開工時已經在裡面)。 */
	private final PenDoor door;

	/** 做到哪一段(給進度顯示)。 */
	private String state;
	private int handled;
	private final Set<Integer> killed = new HashSet<>();
	private final Set<Integer> bred = new HashSet<>();
	private final Set<Integer> skipped = new HashSet<>();
	private final Map<String, Integer> skipReasons = new TreeMap<>();
	private final Map<Integer, Vec3> drops = new HashMap<>();
	private final LinkedHashMap<String, Integer> picked = new LinkedHashMap<>();
	private final List<BlockPos> dropsLeft = new ArrayList<>();
	/** 正在處理的這一隻。 */
	private Animal target;
	/** 已經打過、還沒確認死了沒的那一隻(被打斷後回來接著打，死了照算)。 */
	private Animal struck;
	/** 餵了、還在等愛心確認的那一隻。 */
	private Animal feeding;
	/** 一對裡已經餵好的第 1 隻，與餵好的遊戲 tick(發情的時限由伺服器照算，被打斷的時間不扣)。 */
	private Animal firstMate;
	private long firstMateAt;
	private int fedTotal;
	/** 剛動手：這段時間在 {@link #dropsNear}(或正在處理的那一隻)旁邊生成的物品算這一下掉的。 */
	private boolean dropsExpected;
	private Vec3 dropsNear;
	private int pickups;
	/** 整批做完或做不下去了(被打斷後回來不再進圍欄)。 */
	private boolean workDone;
	private String stopped;
	private boolean gateLeftOpen;
	private String resultText = "";

	public LivestockTask(Kit kit, ClientLevel level, String type, Pens.Pen pen, Action action, int wanted, int keep,
						 Predicate<ItemStack> lure, Predicate<ItemStack> food, boolean startedInside, Set<Integer> animalsAtStart) {
		super(kit, "livestock");
		events.whenLoveHearts(this::onLoveHearts);
		events.whenItemSpawned(this::onItemSpawn);
		events.whenItemPickedUp(this::onItemPickedUp);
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
		door = pen.gate() == null ? null : new PenDoor(this, level, pen, new PenDoor.Hooks() {
			@Override
			public void beforeGate(Minecraft mc) {
				putLureAway(mc);
			}
		});
		state = startedInside ? "work" : "enter";
	}

	// ---- 圍欄裡的動物 ----

	private static String typeId(Entity e) {
		return BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString();
	}

	/** 圍欄裡這種、不受保護的動物(寵物等交給守門員判斷的一律不算)。 */
	public static Census census(Minecraft mc, String type, Pens.Pen pen) {
		List<Animal> adults = new ArrayList<>(), babies = new ArrayList<>(), shearable = new ArrayList<>();
		for (Entity e : Sense.now(mc).in(mc.player, penArea(pen), x -> x.isAlive() && typeId(x).equals(type))) {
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
	public static Set<Integer> animalsInside(Minecraft mc, Pens.Pen pen) {
		Set<Integer> ids = new HashSet<>();
		for (Entity e : Sense.now(mc).in(mc.player, penArea(pen), x -> x instanceof Animal && x.isAlive() && HerdTask.penned(x, pen))) {
			ids.add(e.getId());
		}
		return ids;
	}

	private static net.minecraft.world.phys.AABB penArea(Pens.Pen pen) {
		var b = pen.area();
		return new net.minecraft.world.phys.AABB(b.minX(), b.minY() - 1, b.minZ(), b.maxX() + 1, b.maxY() + 2, b.maxZ() + 1);
	}

	// ---- 任務 ----

	private String doneKey() {
		return switch (action) {
			case CULL -> "killed";
			case SHEAR -> "sheared";
			case BREED -> "pairs";
		};
	}

	/** 只用走的、不衝刺：不翻過或挖開圍欄，也不驚動欄裡的動物。由 {@link PenDoor} 穿門關門時導航不自己關門。 */
	@Override
	protected TaskPolicy.Builder declare() {
		return super.declare().path(() -> PathRules.FREE.walkOnly().noSprint().closesDoors(door == null || !door.handling()));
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
			.put(doneKey(), handled + "/" + wanted).put("phase", state).toString();
	}

	/**
	 * 進圍欄(進來後關門才開工) → 一隻一隻處理、每隻做完撿牠的掉落物 → 出圍欄關門(開工時就在圍欄裡的只從裡面把門關上) → 回報。
	 * 被打斷後回來：還沒做完就照當下的位置重新進圍欄，已經處理的不重做；做完了就只收尾。
	 */
	@Override
	protected Step flow(Minecraft mc) {
		Step work = Steps.defer(() -> workDone ? null : Steps.seq(
			Steps.defer(() -> startedInside ? null : Steps.seq(label("enter"), door.cross(true))),
			label("work"),
			Steps.loop(this::nextAnimal),
			Steps.run(_ -> workDone = true)));
		Step all = Steps.seq(work, Steps.defer(this::leave), Steps.defer(() -> Steps.result(conclude(Minecraft.getInstance()))));
		Step watched = Steps.during(all, Wait.until(m -> {
			noteAnimalsLeaving(m);
			noteGateChange(m);
			return false;
		}));
		return Steps.guard(m -> m.level == level ? Outcome.OK : Outcome.changed(ErrorCode.INTERRUPTED, "dimension changed"), watched);
	}

	/**
	 * 開工時在圍欄裡的動物(沒被宰掉的)第一次出現在圍欄外時記下來：牠在哪(精確座標，看得出在門板哪一側)、當時在哪個階段、
	 * 人在哪、門開著沒有(沒門的圍欄不記)，分辨是進欄、做事還是出欄時跑掉的。結果照舊在結案時算 {@code escaped=}。
	 */
	private void noteAnimalsLeaving(Minecraft mc) {
		if (pen == null || mc.player == null) return;
		Set<Integer> inside = null;
		for (int id : animalsAtStart) {
			if (killed.contains(id) || reportedLeaving.contains(id)) continue;
			if (inside == null) inside = animalsInside(mc, pen);
			Entity a = level.getEntity(id);
			if (inside.contains(id) || a == null || !a.isAlive()) continue;
			reportedLeaving.add(id);
			kit.log.log(blockagent.game.ActionLog.Source.ai, "animal_left_pen", "id=" + id + " type=" + typeId(a).replace("minecraft:", "")
				+ " baby=" + (a instanceof net.minecraft.world.entity.LivingEntity l && l.isBaby()) + " pos=" + blockagent.game.Fmt.exact(a.position()) + " phase=" + state
				+ " player=" + blockagent.game.Fmt.exact(mc.player.position()) + (pen.gate() == null ? "" : " gate_open=" + PenGate.isOpen(level, pen.gate()))
				+ held(mc));
		}
	}

	/** 柵欄門被打開或關上時記下當時的階段與人的精確位置，查是誰在什麼時候開了門。沒門的圍欄不記。 */
	private void noteGateChange(Minecraft mc) {
		if (pen == null || pen.gate() == null || mc.player == null) return;
		boolean open = PenGate.isOpen(level, pen.gate());
		if (gateWasOpen != null && gateWasOpen != open) {
			kit.log.log(blockagent.game.ActionLog.Source.ai, "pen_gate_changed", "open=" + open + " phase=" + state
				+ " player=" + blockagent.game.Fmt.exact(mc.player.position()) + " nav=" + blockagent.game.Fmt.pos(kit.nav.feet()) + held(mc));
		}
		gateWasOpen = open;
	}

	/** 主手與副手拿著什麼(查動物是不是被手上的引誘食物帶出門)。 */
	private static String held(Minecraft mc) {
		return " held=" + typeKey(mc.player.getMainHandItem()) + "/" + typeKey(mc.player.getOffhandItem());
	}

	private static String typeKey(net.minecraft.world.item.ItemStack st) {
		return st.isEmpty() ? "empty" : BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
	}

	@Override
	protected String result(Minecraft mc) {
		return resultText;
	}

	private Step label(String name) {
		return Steps.run(_ -> state = name);
	}

	/** 這一隻不做了，原因記進 {@code skipped=}。 */
	private static Outcome skip(String reason) {
		return Outcome.changed(ErrorCode.INTERRUPTED, reason);
	}

	/** 整批做不下去了(沒剪刀、沒食物)。 */
	private Outcome halt(String why) {
		stopped = why;
		workDone = true;
		return DROP;
	}

	/** 開門前收起動物會跟的主副手食物(原版主手、副手都會引誘，javap 26.3 TemptGoal.shouldFollow)。 */
	private void putLureAway(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (lure.test(p.getOffhandItem())) kit.hands.emptyOffhand(mc, lure);
		if (lure.test(p.getMainHandItem())) kit.hands.hold(mc, lure.negate());
	}

	// ---- 進出圍欄 ----

	/** 收尾：出圍欄關門，或在圍欄裡開工的只從裡面把門關上；門還開著時回報 {@code gate_open}。 */
	private Step leave() {
		Minecraft mc = Minecraft.getInstance();
		if (door == null) return null;
		// 被打斷後人已經在外面、門也關著：不必再進出
		if (!startedInside && !door.holds(mc.player) && !PenGate.isOpen(level, pen.gate())) return null;
		state = startedInside ? "close" : "exit";
		Step pass = Steps.mapFailure(door.cross(startedInside), o -> new Outcome(o.kind(), o.code(), o.reason() + "; " + summary(mc), o.hint()));
		return Steps.seq(pass, Steps.run(_ -> gateLeftOpen = door.leftOpen()));
	}

	// ---- 宰殺/剪毛/繁殖 ----

	/** 收到伺服器的愛心粒子事件(EntityEvent.IN_LOVE_HEARTS)：確認剛餵下的動物真的進入發情。 */
	private void onLoveHearts(Entity entity) {
		if (action != Action.BREED || feeding == null || entity.getId() != feeding.getId()) return;
		Animal confirmed = feeding;
		feeding = null;
		bred.add(confirmed.getId());
		fedTotal++;
		markProgress();
		if (firstMate == null) {
			firstMate = confirmed;
			firstMateAt = kit.tick();
		} else {
			handled++;
			firstMate = null;
		}
	}

	private boolean mateWaiting() {
		return firstMate != null && firstMate.isAlive() && HerdTask.penned(firstMate, pen)
			&& kit.tick() - firstMateAt <= LivestockPlan.LOVE_MATE_WINDOW_TICKS;
	}

	/** 下一隻要處理的動物與牠的一輪；做完或沒有可做的回 null。 */
	private Step nextAnimal() {
		Minecraft mc = Minecraft.getInstance();
		if (workDone) return null;
		feeding = null;
		dropsExpected = false;
		target = null;
		if (firstMate != null && !mateWaiting()) firstMate = null;
		Animal next = null;
		if (struck != null) {
			Animal hit = struck;
			if (hit.isDeadOrDying()) return Steps.seq(Steps.run(_ -> countKill(hit)), Steps.defer(() -> collect(hit.position())));
			if (WalkToEntity.present(mc, hit) && HerdTask.penned(hit, pen)) next = hit;
			else struck = null;
		}
		if (next == null) next = action == Action.BREED ? pickBreedTarget(mc, census(mc, type, pen)) : pickTarget(mc, census(mc, type, pen));
		if (next == null) return null;
		Animal animal = next;
		target = animal;
		resetApproach();
		markProgress();
		Step round = switch (action) {
			case CULL -> cull(animal);
			case SHEAR -> shear(animal);
			case BREED -> feed(animal);
		};
		return Steps.mapFailure(round, o -> {
			if (o.kind() != Outcome.Kind.CHANGED) return o;
			if (!o.reason().isEmpty()) {
				skipped.add(animal.getId());
				skipReasons.merge(o.reason(), 1, Integer::sum);
			}
			if (struck == animal) struck = null;
			return Outcome.OK;
		});
	}

	/** 走到碰得到牠的地方；牠不見了、離開圍欄或一直走不到就略過。 */
	private Step approach(Animal a, int maxTicks) {
		Step walk = new WalkToEntity(this, a, m -> UseEntity.inReach(m.player, a), _ -> skip("gone"))
			.retargetBeyond(RETARGET_DISTANCE).unreachable(_ -> skip("unreachable"));
		return Steps.within(maxTicks, Steps.guard(_ -> HerdTask.penned(a, pen) ? Outcome.OK : skip("left_pen"), walk), _ -> skip("unreachable"));
	}

	/** 挑最近的下一隻(宰殺、剪毛)；做完或沒有可做的回 null。 */
	private Animal pickTarget(Minecraft mc, Census c) {
		int left = action == Action.CULL ? LivestockPlan.cullQuota(c.adults().size(), keep, wanted - handled) : wanted - handled;
		List<Animal> pool = action == Action.CULL ? c.adults() : c.shearable();
		Animal next = left <= 0 ? null : pool.stream().filter(a -> !skipped.contains(a.getId()))
			.min(Comparator.comparingDouble(a -> a.distanceToSqr(mc.player))).orElse(null);
		if (next == null) {
			if (left > 0) stopped = action == Action.CULL ? "no_more_adults" : "no_more_to_shear";
			else if (action == Action.CULL && handled < wanted) stopped = "kept_breeders";
		}
		return next;
	}

	/**
	 * 成對挑選要繁殖的成年動物：已餵完第 1 隻({@link #firstMate})時優先找牠原版配對方形範圍(±8 格)內最近的補位配偶；
	 * 開始新的一對時先確認剩餘食物與成年候選足以成對，並優先挑身邊 ±8 格內就有配偶的個體。
	 */
	private Animal pickBreedTarget(Minecraft mc, Census c) {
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
				return null;
			}
			var box = firstMate.getBoundingBox().inflate(LivestockPlan.PARTNER_RANGE);
			Animal mate = ready.stream().filter(a -> a != firstMate && box.intersects(a.getBoundingBox()))
				.min(Comparator.comparingDouble(a -> a.distanceToSqr(firstMate)))
				.orElseGet(() -> ready.stream().filter(a -> a != firstMate)
					.min(Comparator.comparingDouble(a -> a.distanceToSqr(firstMate))).orElse(null));
			if (mate == null) {
				stopped = "no_mate_ready";
				firstMate = null;
				return null;
			}
			return mate;
		}
		if (handled >= wanted) {
			return null;
		}
		if (foodCount < (creative ? 1 : 2)) {
			stopped = "out_of_food";
			return null;
		}
		if (ready.size() < 2) {
			stopped = skipReasons.containsKey("not_ready") ? "no_mate_ready" : "no_more_adults";
			return null;
		}
		Animal first = ready.stream()
			.filter(a -> {
				var box = a.getBoundingBox().inflate(LivestockPlan.PARTNER_RANGE);
				return ready.stream().anyMatch(other -> other != a && box.intersects(other.getBoundingBox()));
			})
			.min(Comparator.comparingDouble(a -> a.distanceToSqr(p)))
			.orElseGet(() -> ready.stream().min(Comparator.comparingDouble(a -> a.distanceToSqr(p))).orElseThrow());
		return first;
	}

	// ---- 宰殺 ----

	/** 走過去 → 打到牠死(跑開就再追) → 撿掉落物。 */
	private Step cull(Animal a) {
		Step kill = Steps.loop(() -> {
			Minecraft mc = Minecraft.getInstance();
			if (a.isDeadOrDying() || !WalkToEntity.present(mc, a)) return null;
			if (!HerdTask.penned(a, pen)) return Steps.result(skip("left_pen"));
			if (mc.player.isWithinEntityInteractionRange(a, 0)) return strike(a);
			return new WalkToEntity(this, a, m -> m.player.isWithinEntityInteractionRange(a, 0), _ -> Outcome.OK)
				.retargetBeyond(RETARGET_DISTANCE).unreachable(_ -> skip("unreachable"));
		});
		return Steps.seq(
			Steps.defer(() -> struck == a ? null : approach(a, ACQUIRE_MAX_TICKS)),
			Steps.within(STRIKE_MAX_TICKS, kill, _ -> skip("not_killed")),
			_ -> struck == a && a.isDeadOrDying() ? Outcome.OK : skip("gone"),
			Steps.run(_ -> countKill(a)),
			Steps.defer(() -> collect(a.position())));
	}

	private void countKill(Animal a) {
		struck = null;
		killed.add(a.getId());
		handled++;
		markProgress();
	}

	/**
	 * 打一下：優先用斧頭(不會橫掃)，沒有才用劍；用劍而目標旁邊還有別的動物時只出跳劈(暴擊不橫掃)，
	 * 免得打到要留的種畜或幼崽。打出去、或牠跑出攻擊距離就結束這一步。
	 */
	private Step strike(Animal a) {
		boolean[] jumpedForCrit = {false};
		return mc -> {
			LocalPlayer p = mc.player;
			if (a.isDeadOrDying() || !p.isWithinEntityInteractionRange(a, 0)) return Outcome.OK;
			if (!kit.hands.holdWeapon(mc, s -> s.is(ItemTags.AXES))) kit.hands.holdWeapon(mc, s -> true);
			Moves.lookAt(p, a.getBoundingBox().getCenter());
			float cd = p.getAttackStrengthScale(0);
			boolean sword = p.getMainHandItem().is(ItemTags.SWORDS);
			boolean crowded = sword && !Sense.now(mc).in(a, a.getBoundingBox().inflate(SWEEP_XZ + SWEEP_MARGIN, SWEEP_Y + SWEEP_MARGIN, SWEEP_XZ + SWEEP_MARGIN),
				e -> e != p && e instanceof LivingEntity && e.isAlive()).isEmpty();
			if (crowded) {
				if (jumpedForCrit[0] && !p.onGround()) {
					// 掉進水槽或抓到梯子時 fallDistance 歸零等不到暴擊；人不在地上不會橫掃，直接砍
					boolean noCrit = p.isInLiquid() || p.onClimbable();
					if (!noCrit && !Strike.critReady(p.onGround(), p.fallDistance, cd)) return Outcome.PENDING;
					if (noCrit && cd < 0.9f) return Outcome.PENDING;
				} else {
					jumpedForCrit[0] = false;
					if (p.onGround() && cd >= 0.9f) {
						p.setSprinting(false);
						p.jumpFromGround();
						jumpedForCrit[0] = true;
					}
					return Outcome.PENDING;
				}
			} else if (cd < 0.9f) {
				return Outcome.PENDING;
			}
			var v = kit.guard.canAttack(a);
			if (!v.allowed()) {
				kit.log.log(blockagent.game.ActionLog.Source.ai, "livestock_hold", v.reason());
				return skip("blocked");
			}
			kit.attack.strike(mc, a, blockagent.game.ActionLog.Source.ai);
			struck = a;
			dropsExpected = true;
			markProgress();
			return Outcome.OK;
		};
	}

	// ---- 剪毛 ----

	/** 走過去 → 拿剪刀剪 → 撿羊毛。 */
	private Step shear(Animal a) {
		UseEntity cut = new UseEntity(kit.guard, kit.hands, a).holding(s -> s.is(SHEARS), ErrorCode.MISSING_MATERIALS, "no shears");
		return Steps.seq(
			approach(a, ACQUIRE_MAX_TICKS),
			_ -> a instanceof Sheep sheep && sheep.readyForShearing() ? Outcome.OK : skip("already_sheared"),
			Steps.run(_ -> dropsExpected = true),
			Steps.mapFailure(Steps.perform(cut), o -> switch (o.kind()) {
				case UNMET -> o.code() == ErrorCode.MISSING_MATERIALS ? halt("out_of_shears") : skip("unreachable");
				case REFUSED -> skip("blocked");
				default -> skip("no_effect");
			}),
			Steps.run(_ -> {
				// 剪過的羊要等伺服器同步才看得出來，先記下不再挑牠
				skipped.add(a.getId());
				handled++;
				markProgress();
			}),
			Steps.defer(() -> collect(a.position())));
	}

	// ---- 繁殖 ----

	/**
	 * 走過去 → 拿繁殖食物餵 → 等伺服器的愛心確認(客戶端對冷卻中的成年動物也回報這一下被接受，{@link #onLoveHearts} 才算數)。
	 * 餵的是一對裡的第 2 隻時，第 1 隻的時限過了就不餵了。
	 */
	private Step feed(Animal a) {
		boolean second = firstMate != null;
		UseEntity give = new UseEntity(kit.guard, kit.hands, a).holding(food, ErrorCode.MISSING_MATERIALS, "no breeding food")
			.until(Confirm.LOVE_HEARTS, _ -> feeding != a);
		Step round = Steps.seq(
			approach(a, BREED_ACQUIRE_MAX_TICKS),
			_ -> a.isBaby() ? skip("baby") : Outcome.OK,
			Steps.run(_ -> feeding = a),
			Steps.mapFailure(Steps.perform(give), o -> {
				feeding = null;
				return switch (o.kind()) {
					case UNMET -> o.code() == ErrorCode.MISSING_MATERIALS ? outOfFood() : skip("unreachable");
					case REFUSED -> skip("blocked");
					default -> skip(!a.isAlive() ? "gone" : HerdTask.penned(a, pen) ? "not_ready" : "left_pen");
				};
			}));
		return second ? Steps.guard(_ -> bred.contains(a.getId()) || mateWaiting() ? Outcome.OK : DROP, round) : round;
	}

	private Outcome outOfFood() {
		firstMate = null;
		return halt("out_of_food");
	}

	// ---- 撿掉落物 ----

	/** 這次動手後在目標旁邊新出現的物品(OwnershipTracker 通知)。 */
	private void onItemSpawn(ItemEntity item) {
		if (!dropsExpected) return;
		Vec3 near = target != null ? target.position() : dropsNear;
		if (near != null && item.position().distanceToSqr(near) <= Loot.RADIUS_SQUARED) drops.put(item.getId(), item.position());
	}

	private void onItemPickedUp(ItemEntity item, int amount) {
		if (drops.remove(item.getId()) == null) return;
		picked.merge(Inv.id(item.getItem().getItem()), amount, Integer::sum);
		pickups++;
		markProgress();
	}

	/** 等掉落物生成，再把圍欄裡撿得到的撿完；連續 {@link #COLLECT_MAX_TICKS} 沒撿到新的、或走不到，剩下的記進 {@code drops_left}。 */
	private Step collect(Vec3 at) {
		Step pick = Steps.progressing(COLLECT_MAX_TICKS, _ -> pickups, 0, Steps.loop(this::nextDrop), _ -> DROP);
		return Steps.seq(
			Steps.run(_ -> {
				drops.values().removeIf(v -> v.distanceToSqr(at) > Loot.RADIUS_SQUARED);
				dropsNear = at;
				target = null;
				dropsExpected = true;
				state = "collect";
				walk().halt();
			}),
			Wait.until(_ -> true).atLeast(Loot.SPAWN_TICKS),
			Steps.run(_ -> dropsExpected = false),
			Steps.mapFailure(pick, _ -> {
				noteLeftovers();
				return Outcome.OK;
			}),
			label("work"));
	}

	/** 走去撿最近的一個；沒有撿得到的回 null。 */
	private Step nextDrop() {
		Minecraft mc = Minecraft.getInstance();
		ItemEntity closest = null;
		Goal closestGoal = null;
		for (int id : List.copyOf(drops.keySet())) {
			if (!(level.getEntity(id) instanceof ItemEntity item) || !item.isAlive()) {
				drops.remove(id);
				continue;
			}
			if (closest != null && item.distanceToSqr(mc.player) >= closest.distanceToSqr(mc.player)) continue;
			Goal g = pickupGoal(item);
			if (g != null) {
				closest = item;
				closestGoal = g;
			}
		}
		if (closest == null) return null;
		ItemEntity drop = closest;
		Goal goal = closestGoal;
		// 掉落物換了位置就重新挑、重新規劃
		BlockPos at = drop.blockPosition();
		// 走不到或撿不起來的記進 drops_left，接著撿別的
		return Steps.until(_ -> !drop.blockPosition().equals(at), Pickup.walk(this, goal, drop, _ -> {
			leave(drop);
			return Outcome.OK;
		}));
	}

	/** 站在圍欄裡撿得到它的格子(含卡在柵欄格縫裡、從裡面撿得到的)；彈出圍欄外的不追，繞出去撿要多開關一次門，回報 drops_left。 */
	private Goal pickupGoal(ItemEntity item) {
		return Goals.pickup(level, item, q -> pen.area().contains(q.getX(), q.getY(), q.getZ()));
	}

	/** 還沒撿的都記進 drops_left。 */
	private void noteLeftovers() {
		for (int id : List.copyOf(drops.keySet())) {
			if (level.getEntity(id) instanceof ItemEntity item && item.isAlive()) leave(item);
		}
		drops.clear();
	}

	/** 不撿這個了：記進 drops_left，寫一筆 {@code livestock_drop_left}(精確位置、圍欄裡有沒有撿得到它的格子，查 R84 的漏撿)。 */
	private void leave(ItemEntity item) {
		drops.remove(item.getId());
		dropsLeft.add(item.blockPosition());
		kit.log.log(blockagent.game.ActionLog.Source.ai, "livestock_drop_left", "pos=" + Fmt.exact(item.position())
			+ " reachable_from_pen=" + (pickupGoal(item) != null) + " player=" + Fmt.exact(Minecraft.getInstance().player.position()));
	}

	// ---- 結果 ----

	private String summary(Minecraft mc) {
		Census c = census(mc, type, pen);
		Set<Integer> now = animalsInside(mc, pen);
		List<Entity> escaped = animalsAtStart.stream().filter(id -> !killed.contains(id) && !now.contains(id))
			.map(level::getEntity).filter(java.util.Objects::nonNull).toList();
		noteLeftovers();
		Kv kv = Kv.of().put(doneKey(), handled).put("requested", wanted);
		if (action == Action.BREED && fedTotal != handled * 2) kv.put("fed", fedTotal);
		if (!picked.isEmpty()) kv.put("picked", Kv.counts(picked));
		kv.put("adults_left", c.adults().size()).put("babies_left", c.babies().size());
		if (action == Action.SHEAR) kv.put("unsheared", c.shearable().size());
		if (!escaped.isEmpty()) {
			kv.put("escaped", escaped.size()).put("escaped_animals", String.join(";", escaped.stream().limit(MAX_LISTED)
				.map(e -> typeId(e).replace("minecraft:", "") + "@" + Fmt.pos(e.blockPosition())).toList()));
		}
		kv.putIf(!skipReasons.isEmpty(), "skipped", Kv.counts(skipReasons));
		if (!dropsLeft.isEmpty()) kv.put("drops_left", String.join(";", dropsLeft.stream().distinct().limit(MAX_LISTED).map(Fmt::pos).toList()));
		kv.putIf(gateLeftOpen, "gate_open", true).putIf(stopped != null, "stopped", stopped);
		if (!escaped.isEmpty()) kv.quoted("hint", "escaped_animals are outside the pen; herd can bring them back with their food or a lead");
		return kv.toString();
	}

	/** 一隻都沒處理到就是失敗；有處理到就回報統計。 */
	private Outcome conclude(Minecraft mc) {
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
			return Outcome.unmet(ErrorCode.PATH_BLOCKED, reason + "; " + text).hint(hint);
		}
		resultText = text;
		return Outcome.OK;
	}
}
