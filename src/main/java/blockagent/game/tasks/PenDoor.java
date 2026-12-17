package blockagent.game.tasks;

import blockagent.game.scan.Pens;
import blockagent.core.StuckPolicy;
import blockagent.core.entity.HerdPlan;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import blockagent.game.Fmt;
import blockagent.game.act.UseBlock;
import blockagent.game.nav.Goals;
import blockagent.game.scan.Reach;
import blockagent.game.scan.Sense;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.step.WalkTo;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.phys.AABB;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;

import java.util.Comparator;
import java.util.Objects;

/**
 * 穿過圍欄的柵欄門進去或出來，穿過後隨手關門(livestock 進出畜欄、harvest 與 till_and_plant 進出圍起來的田共用)。
 * 走到門外(內)那格、貼上門板再自己點開門、直直穿過門走到門內(外)那格，再從那一側把門關上。關著的門 Baritone 會亂穿(見 {@link PenGate})，
 * 所以門口這一段不交給 Baritone 規劃，由這裡一步一步走。往外走前先把擋在門口的欄內動物擠開，免得出門時把牠推出去。
 */
public final class PenDoor {
	/** 由使用的任務決定的細節：開門前收起什麼。 */
	public interface Hooks {
		/** 穿門期間每 tick 開始時(開關門與穿門前)。 */
		default void beforeGate(Minecraft mc) {
		}
	}

	private static final Hooks NO_HOOKS = new Hooks() {
	};

	/**
	 * 卡在門格裡往前擠最多多久：取脫困反射判定走路卡住門檻的 4/5(8 秒)，要比那個門檻短，才由任務自己回報過不了門。
	 * 量測(8 個穿門情境各 15 次，10 倍速)：292 次過門最久 52 tick、九成在 13 tick 內，沒有一次到期。
	 */
	private static final int DOORWAY_MAX_TICKS = StuckPolicy.Category.WALK.ticks() * 4 / 5;
	/**
	 * 關門最多點幾次：點下去門沒關上再試一次，還是開著就回報門沒關。量測(8 個穿門情境各 15 次，10 倍速)：352 次關門都是第一次就關上，
	 * 第二次是保險，沒有重現過需要它的情況。
	 */
	private static final int CLOSE_TRIES = 2;
	/**
	 * 出門前最多擠幾次門口的動物：貼著門內那排、正對門的一隻要往旁邊推兩次才離開門口(gametest 實測 herd_lead_into_pen，
	 * 每次推約 0.6–1 格)，再留一次給被擠回來或另一隻。
	 */
	private static final int SHOVE_TRIES = 3;
	/**
	 * 擠一次(走到牠旁邊再穿過牠，約三四格)最多走多久(3 秒)，被牠頂住走不到也照樣接著出門。
	 * 量測(8 個穿門情境各 15 次，10 倍速)：153 次裡中位數 18 tick、最久 32 tick，期限約是最久的兩倍。
	 */
	private static final int SHOVE_MAX_TICKS = 60;
	/**
	 * 記錄過不了門時，離人的包圍盒多近的動物算碰著人(格)：原版互相推擠每 tick 各推 0.05 格
	 * (javap 26.3 {@code Entity.push(Entity)} 乘 0.05)，兩邊一起推一個 tick 最多分開 0.1 格，記錄的那一刻未必還重疊。
	 */
	private static final double TOUCH_MARGIN = 0.1;
	/**
	 * 開門前貼門：身體離門板多近算貼上(格)。碰撞把身體停在門板面上，間隙是 0；留 0.05 格給一 tick 內被動物推擠的小位移。
	 */
	private static final double SNUG_GAP = 0.05;
	/**
	 * 開門前貼門：身體中心離門的中線多近算對正(格)。門口寬 1 格、人寬 0.6 格，偏 0.15 格時較寬那邊的縫是 0.35 格，
	 * 比最窄的牛羊幼崽還窄(javap 26.3 {@code EntityTypes} 牛羊 {@code sized(0.9f, …)}，{@code LivingEntity.getAgeScale} 幼崽 0.5，寬 0.45 格)，
	 * 開門那一刻沒有動物能從人旁邊擠過去。
	 */
	private static final double SNUG_OFF_CENTER = 0.15;
	/**
	 * 開門前貼門最多走多久：走到門口時離門板約 0.84–0.90 格(畜牧情境的 {@code pen_gate_opened} 紀錄)，
	 * 原版走路約 0.22 格/tick，連起步約 5 tick；取 4 倍。被動物擋住走不近時到期就照樣開門。
	 */
	private static final int SNUG_MAX_TICKS = 20;
	/** 離門內(外)那格多近算走到門口(格；同 {@link #reachedFar} 判斷出門的距離)。 */
	private static final double AT_CELL = 1.5;

	private final Task task;
	private final ClientLevel level;
	private final Pens.Pen pen;
	private final Hooks hooks;
	/** 門內那格(從門往欄內一步)。 */
	private final BlockPos inner;
	private boolean leftOpen;
	/** 正在由這裡穿門或關門；這段時間導航不自己關門(見 {@link blockagent.core.nav.PathRules#closesDoors})，免得兩邊搶著點同一扇門。 */
	private boolean handling;

	public PenDoor(Task task, ClientLevel level, Pens.Pen pen) {
		this(task, level, pen, NO_HOOKS);
	}

	/** {@code pen} 要有柵欄門({@link Pens.Pen#gate()} 不是 null)。 */
	public PenDoor(Task task, ClientLevel level, Pens.Pen pen, Hooks hooks) {
		this.task = task;
		this.level = level;
		this.pen = pen;
		this.hooks = hooks;
		int[] out = pen.out(pen.gate());
		this.inner = pen.gate().offset(-out[0], 0, -out[1]);
	}

	public Pens.Pen pen() {
		return pen;
	}

	/** 這格(方塊座標)在圍欄裡；人或動物的身體在不在裡面用 {@link #holds}。 */
	public boolean contains(BlockPos feet) {
		return pen.area().contains(feet.getX(), feet.getY(), feet.getZ());
	}

	/** 這個實體的身體在圍欄裡(碰撞箱在柵欄哪一側，見 {@link Pens#holds})。 */
	public boolean holds(Entity e) {
		return Pens.holds(pen.area(), e);
	}

	/** 正在由這裡穿門或關門(用這個門的任務據此宣告導航不自己關門)。 */
	public boolean handling() {
		return handling;
	}

	/** 上一次穿門結束時門還開著(關不上或走不到關門的位置)。 */
	public boolean leftOpen() {
		return leftOpen;
	}

	/**
	 * 穿門再關門的步驟：{@code in} 為真時往欄內走；已經在那一側就只把門關上。走不到門口或穿不過去以 {@code PATH_BLOCKED} 失敗；
	 * 門關不上不算失敗，記在 {@link #leftOpen}。每一步都看當下的位置與門的開關決定，被打斷後重做一次會接著做完。
	 */
	public Step cross(boolean in) {
		int[] openTicks = {0};
		boolean[] wasOpen = {PenGate.isOpen(level, pen.gate())};
		Step through = Steps.seq(Steps.run(mc -> {
			leftOpen = false;
			logDoor(mc, in, "start", "");
		}), Steps.defer(() -> in ? null : clearDoorway()), Steps.loop(() -> toFarSide(in)), Steps.run(_ -> {
			task.walk().halt();
			task.markProgress();
		}), close(in), Steps.run(mc -> {
			task.markProgress();
			logDoor(mc, in, "end", " open_ticks=" + openTicks[0]);
		}));
		return handled(Steps.during(through, mc -> {
			hooks.beforeGate(mc);
			boolean open = PenGate.isOpen(level, pen.gate());
			if (open) openTicks[0]++;
			if (open && !wasOpen[0]) logOpened(mc, in);
			wasOpen[0] = open;
			return Outcome.PENDING;
		}));
	}

	/** {@code body} 進行期間標記 {@link #handling}：做完、失敗或被放棄都收掉。 */
	private Step handled(Step body) {
		Step marked = Steps.seq(Steps.run(_ -> handling = true), Steps.mapFailure(body, o -> {
			handling = false;
			return o;
		}), Steps.run(_ -> handling = false));
		return Steps.onRelease(marked, _ -> handling = false);
	}

	/** 穿門開始與結束時記下人、門與門口附近的動物(查動物是不是趁穿門時跑出去)。 */
	private void logDoor(Minecraft mc, boolean in, String phase, String extra) {
		BlockPos g = pen.gate();
		StringBuilder near = new StringBuilder();
		for (Animal a : Sense.now(mc).in(Animal.class, new AABB(g).inflate(HerdPlan.DOORWAY_RADIUS, 1, HerdPlan.DOORWAY_RADIUS), Animal::isAlive)) {
			if (!near.isEmpty()) near.append(';');
			near.append(a.getId()).append(':').append(Fmt.exact(a.position())).append(':').append(holds(a) ? "inside" : "outside");
		}
		task.kit.log.log(blockagent.game.ActionLog.Source.ai, "pen_door", blockagent.game.ActionLog.Ids.task(task.id()),
			"phase=" + phase + " dir=" + (in ? "in" : "out") + " player=" + Fmt.exact(mc.player.position()) + " gate_open=" + PenGate.isOpen(level, g)
				+ (phase.equals("end") ? " left_open=" + leftOpen : "") + extra + " animals_near_gate=" + (near.isEmpty() ? "none" : near));
	}

	/**
	 * 門剛被打開的那一 tick：人的身體離門板多遠(沿著進出的方向，負的表示已經擠進門板的位置)，
	 * 門口 {@link HerdPlan#DOORWAY_RADIUS} 內每隻動物的位置、碰撞箱有沒有碰到通道(門格與門內那格，動物出門要經過的地方)、
	 * 這一 tick 走了多遠({@code step})與其中朝門外的分量({@code out}，正的是往外走)。
	 * 查進欄時動物怎麼趁門開著走出去(R84)：通道上靜止的動物不會出去，要看開門時誰正在走。
	 */
	private void logOpened(Minecraft mc, boolean in) {
		BlockPos g = pen.gate();
		int[] out = pen.out(g);
		LocalPlayer p = mc.player;
		double gap = plankGap(mc);
		AABB lane = new AABB(g).minmax(new AABB(inner));
		StringBuilder near = new StringBuilder();
		for (Animal a : Sense.now(mc).in(Animal.class, new AABB(g).inflate(HerdPlan.DOORWAY_RADIUS, 1, HerdPlan.DOORWAY_RADIUS), Animal::isAlive)) {
			double dx = a.getX() - a.xo, dz = a.getZ() - a.zo;
			if (!near.isEmpty()) near.append(';');
			near.append(String.format(java.util.Locale.ROOT, "%d:%s:lane=%s:step=%.2f:out=%+.2f", a.getId(), Fmt.exact(a.position()),
				a.getBoundingBox().intersects(lane), Math.hypot(dx, dz), dx * out[0] + dz * out[1]));
		}
		task.kit.log.log(blockagent.game.ActionLog.Source.ai, "pen_gate_opened", blockagent.game.ActionLog.Ids.task(task.id()),
			String.format(java.util.Locale.ROOT, "dir=%s player=%s plank_gap=%.2f animals=%s", in ? "in" : "out", Fmt.exact(p.position()), gap,
				near.isEmpty() ? "none" : near));
	}

	/** 身體中心離門的中線多遠(格，橫著進出方向量)。 */
	private double offCenter(Minecraft mc) {
		BlockPos g = pen.gate();
		return pen.out(g)[0] != 0 ? Math.abs(mc.player.getZ() - (g.getZ() + 0.5)) : Math.abs(mc.player.getX() - (g.getX() + 0.5));
	}

	/** 身體離門板多遠(格，沿著進出的方向；負的表示和門板重疊)，門板見 {@link PenGate#closedPlank}；不是柵欄門時當作已貼上。 */
	private double plankGap(Minecraft mc) {
		BlockPos g = pen.gate();
		AABB plank = PenGate.closedPlank(mc.level, g), body = mc.player.getBoundingBox();
		if (plank == null) return 0;
		Direction.Axis axis = pen.out(g)[0] != 0 ? Direction.Axis.X : Direction.Axis.Z;
		return Math.max(plank.min(axis) - body.max(axis), body.min(axis) - plank.max(axis));
	}

	// ---- 擠開門口 ----

	/**
	 * 人在欄內時把擋在門口的欄內動物一隻隻擠開(由離門近的開始)，最多 {@link #SHOVE_TRIES} 次。牽繩帶進來的動物停在拴繩鬆弛的距離內，
	 * 常停在門內那格；人出門時穿過牠會把牠推出門外(gametest 實測，herd_lead_into_pen)。門開著(herd 進欄時不關門)就先從裡面關上再擠。
	 * 擠不動或沒有走法就照常出門。
	 */
	private Step clearDoorway() {
		int[] tries = {0};
		boolean[] shutFirst = {false};
		return Steps.loop(() -> {
			LocalPlayer p = Minecraft.getInstance().player;
			if (tries[0] >= SHOVE_TRIES || !holds(p)) return null;
			HerdPlan.Shove s = nextShove();
			// 門開著就先從裡面關上：走去牠旁邊時難免先碰到牠，門板擋著才不會反而把牠推出門外
			if (s != null && !shutFirst[0] && PenGate.isOpen(level, pen.gate())) {
				shutFirst[0] = true;
				return Steps.mapFailure(shutting(pen.gate(), true), _ -> Outcome.OK);
			}
			if (s == null) return null;
			tries[0]++;
			BlockPos from = new BlockPos(s.from().x(), s.from().y(), s.from().z()), to = new BlockPos(s.to().x(), s.to().y(), s.to().z());
			task.kit.log.log(blockagent.game.ActionLog.Source.ai, "pen_shove", blockagent.game.ActionLog.Ids.task(task.id()),
				"try=" + tries[0] + " from=" + Fmt.pos(from) + " to=" + Fmt.pos(to));
			Step walk = Steps.seq(WalkTo.onto(task, from, m -> m.player.blockPosition().equals(from), _ -> Outcome.OK),
				WalkTo.onto(task, to, m -> m.player.blockPosition().equals(to), _ -> Outcome.OK));
			return Steps.seq(Steps.within(SHOVE_MAX_TICKS, walk, _ -> Outcome.OK), Steps.run(_ -> {
				task.walk().halt();
				task.markProgress();
			}));
		});
	}

	/** 下一隻要擠開的門口動物的走法；門口沒有動物或都沒有走法回 null。 */
	private HerdPlan.Shove nextShove() {
		BlockPos g = pen.gate();
		HerdPlan.Cell gate = new HerdPlan.Cell(g.getX(), g.getY(), g.getZ());
		AABB near = new AABB(g).inflate(HerdPlan.DOORWAY_RADIUS, 1, HerdPlan.DOORWAY_RADIUS);
		return Sense.now(Minecraft.getInstance()).in(Animal.class, near, a -> a.isAlive() && holds(a) && HerdPlan.inDoorway(gate, a.getX(), a.getZ()))
			.stream().sorted(Comparator.comparingDouble(a -> a.distanceToSqr(Vec3.atCenterOf(g))))
			.map(a -> HerdPlan.shoveRoute(pen.standable(), gate, pen.out(g), new double[]{a.getX(), a.getZ()}))
			.filter(Objects::nonNull).findFirst().orElse(null);
	}

	// ---- 穿門 ----

	/** 已經在要去的那一側：往裡走時人在欄內、身體沒碰到門；往外走時人在門外那格附近。 */
	private boolean reachedFar(LocalPlayer p, boolean in) {
		BlockPos b = p.blockPosition();
		if (in) return holds(p) && !PenGate.standingIn(p, pen.gate());
		return !contains(b) && !pen.area().onEdge(b.getX(), b.getY(), b.getZ()) && b.closerThan(pen.outside(), AT_CELL);
	}

	/**
	 * 站在門口開得到門：往裡走時站在門外那格(或已經擠進門格)；往外走時在欄內門邊(或從裡面擠進門格)。
	 * 開門不怕身體碰到門那格(關著的門板只有中間一條，人可以半個身子貼進門格)；會卡住的是關門。
	 */
	private boolean atDoor(LocalPlayer p, boolean in) {
		BlockPos b = p.blockPosition();
		if (in) return b.equals(pen.outside()) || PenGate.standingIn(p, pen.gate());
		// 被擠進門格、貼在門板內側時腳下那格算門格，身體其實在欄內門邊
		return Reach.canReach(p, pen.gate()) && (contains(b) && b.closerThan(inner, AT_CELL) || PenGate.standingIn(p, pen.gate()) && holds(p));
	}

	private static Outcome blocked(String why, String advice) {
		return Outcome.unmet(ErrorCode.PATH_BLOCKED, why).hint(advice);
	}

	/** 到另一側之前的下一段：門關著就走到門口把它點開，開著就穿過去。已經在另一側回 null。 */
	private Step toFarSide(boolean in) {
		Minecraft mc = Minecraft.getInstance();
		BlockPos g = pen.gate();
		if (reachedFar(mc.player, in)) return null;
		if (!PenGate.isOpen(level, g)) {
			BlockPos cell = in ? pen.outside() : inner;
			return Steps.seq(
				WalkTo.toward(task, Goals.at(cell), cell, m -> atDoor(m.player, in), m -> {
					logBlocked(m, in, "door");
					return in ? blocked("cannot reach the gate at " + Fmt.pos(g), "check the way to the pen with inspect_area")
						: blocked("cannot walk back to the gate at " + Fmt.pos(g), "check the gate with inspect_area");
				}),
				Steps.run(_ -> task.walk().halt()),
				snugUp(),
				click(g, true),
				Steps.run(_ -> task.markProgress()));
		}
		BlockPos cell = in ? inner : pen.outside();
		if (!PenGate.standingIn(mc.player, g)) {
			// 還沒進門格：由 Baritone 走到門口
			return Steps.until(m -> reachedFar(m.player, in) || PenGate.standingIn(m.player, g) || !PenGate.isOpen(level, g),
				WalkTo.toward(task, Goals.at(cell), cell, _ -> false, m -> cannotPass(m, in, "approach")));
		}
		// 身體已在門格裡：看著那格自己往前走，把擋在門口的動物擠開
		// (Baritone 不把動物當障礙，被擋住或被擠到門格側邊就規劃不出路，gametest 實測)
		Step push = Steps.until(m -> reachedFar(m.player, in) || !PenGate.standingIn(m.player, g) || !PenGate.isOpen(level, g), m -> {
			task.trackApproach(m, cell);
			task.pressToward(m, Vec3.atCenterOf(cell));
			return Outcome.PENDING;
		});
		return Steps.within(DOORWAY_MAX_TICKS, push, m -> cannotPass(m, in, "push"));
	}

	/**
	 * 開門前看著門中央往前走到身體貼上門板、對正門的中線，開門那一刻人已經堵在門口：進欄時欄內的動物不容易從人旁邊走出去，
	 * 出欄時人站在通道上的動物和門之間，不會從後面把牠推出門(R84，行動紀錄看到人從門側邊開門、把通道上的牛推出去)。
	 * 走不近(被動物擋住、使用者在看別處)到期也照樣開門。
	 */
	private Step snugUp() {
		Vec3 center = Vec3.atCenterOf(pen.gate());
		Step press = m -> {
			task.pressToward(m, center);
			return Outcome.PENDING;
		};
		return Steps.within(SNUG_MAX_TICKS, Steps.until(m -> plankGap(m) <= SNUG_GAP && offCenter(m) <= SNUG_OFF_CENTER, press), _ -> Outcome.OK);
	}


	/**
	 * 過不了門：回報給 AI 的原因不變，卡在哪一段(走向門口的 approach、門格裡往前擠的 push)、
	 * 人的位置、門格裡有幾隻動物與碰著人的動物只寫進行動記錄，供事後分辨是被動物擋住還是卡在門旁的柵欄。
	 * 碰著人的動物照原版推擠的範圍算(javap 26.3 {@code LivingEntity.pushEntities} 取 {@code getBoundingBox()})再放寬 {@link #TOUCH_MARGIN}：
	 * 站在門內那格的動物不在門格裡，也能把人頂到門旁的柵欄上(離線重現，{@code LivestockTaskFlowTest})。
	 */
	private Outcome cannotPass(Minecraft mc, boolean in, String stage) {
		logBlocked(mc, in, stage);
		return blocked("cannot walk " + (in ? "into" : "out of") + " the pen through the gate at " + Fmt.pos(pen.gate()),
			"something may be crowding the gate; check the gate with inspect_area");
	}

	/**
	 * 過不了門時寫進行動記錄：卡在哪一段(走到門口的 door、門格裡往前擠的 push)、人的精確位置、身體在欄內嗎、碰不碰到門格、
	 * 門格裡與碰著人的動物數。導航為什麼停下由它自己的 nav_trip 記錄。
	 */
	private void logBlocked(Minecraft mc, boolean in, String stage) {
		BlockPos g = pen.gate();
		Vec3 at = mc.player.position();
		int animals = Sense.now(mc).in(Animal.class, new AABB(g), Animal::isAlive).size();
		int touching = Sense.now(mc).in(Animal.class, mc.player.getBoundingBox().inflate(TOUCH_MARGIN, 0, TOUCH_MARGIN), Animal::isAlive).size();
		task.kit.log.log(blockagent.game.ActionLog.Source.ai, "gate_blocked", blockagent.game.ActionLog.Ids.task(task.id()),
			String.format(java.util.Locale.ROOT,
				"gate=%s dir=%s stage=%s player=%.2f,%.2f,%.2f inside=%s in_gate_cell=%s gate_open=%s animals_in_gate=%d animals_touching=%d",
				Fmt.pos(g), in ? "in" : "out", stage, at.x, at.y, at.z, holds(mc.player), PenGate.standingIn(mc.player, g),
				PenGate.isOpen(level, g), animals, touching));
	}

	// ---- 關門 ----

	/** 關門時站得對：搆得到門、身體不碰到門那一格(站在門格裡關門會把自己卡在門裡)。 */
	private static boolean canClose(LocalPlayer p, BlockPos g) {
		return Reach.canReach(p, g) && !PenGate.standingIn(p, g);
	}

	/** 從這一側把門關上；關不上就記下門還開著。 */
	private Step close(boolean in) {
		return Steps.mapFailure(shutting(pen.gate(), in), _ -> {
			leftOpen = true;
			return Outcome.OK;
		});
	}

	/**
	 * 把圍欄邊上的門 {@code g} 關上：先退到搆得到、身體不碰到門的地方({@code fromInside} 時往欄內退，否則往外退)，
	 * 站好就關，不等擋在門板上的動物讓開：10 倍速下 5 個 livestock 情境各 50 次的 A/B，關門前等牠讓開(最多 2 秒)時有動物溜出去 11 次、
	 * 不等 4 次(各 250 次)，等待沒有幫助。門本來就關著就不動；走不到或關不上就失敗。
	 */
	public Step shut(BlockPos g, boolean fromInside) {
		return handled(shutting(g, fromInside));
	}

	/** {@link #shut} 本身；{@link #cross} 裡面用這個，標記由外層管。 */
	private Step shutting(BlockPos g, boolean fromInside) {
		Step stepBack = Steps.loop(() -> {
			LocalPlayer p = Minecraft.getInstance().player;
			if (canClose(p, g)) return null;
			// 退到門內(外)那格；已經在那格身體還碰到門，再退一格
			int[] out = pen.out(g);
			int dir = fromInside ? -1 : 1;
			BlockPos first = g.offset(out[0] * dir, 0, out[1] * dir);
			BlockPos back = p.blockPosition().equals(first) ? first.offset(out[0] * dir, 0, out[1] * dir) : first;
			return WalkTo.toward(task, Goals.at(back), back, m -> canClose(m.player, g) || m.player.blockPosition().equals(back),
				_ -> Outcome.unmet(ErrorCode.PATH_BLOCKED, "cannot step back from the gate"));
		});
		return Steps.defer(() -> !PenGate.isOpen(level, g) ? null : Steps.seq(
			stepBack,
			Steps.run(_ -> task.walk().halt()),
			Steps.retry(CLOSE_TRIES, () -> click(g, false))));
	}

	/** 門關著又搆得到時先把它點開(沒開成不算失敗，由呼叫端照當下的狀況再來)。 */
	public Step open() {
		return Steps.seq(Steps.run(_ -> task.walk().halt()), click(pen.gate(), true));
	}

	/** 對著門按右鍵，等它變成 {@code open}。 */
	private Step click(BlockPos g, boolean open) {
		Step press = Steps.perform(new UseBlock(task.kit.guard, task.kit.tracker, task.kit.hands, g, state -> PenGate.matches(state, open)).serverConfirmed());
		if (!open) return press;
		// 開門：這一下沒開成(點到擠在門口的動物)不算失敗，等一下照當下的狀況再來；被規矩擋下才失敗
		return Steps.seq(Steps.mapFailure(press, o -> o.kind() == Outcome.Kind.REFUSED ? o : Outcome.OK),
			Wait.until(_ -> PenGate.isOpen(level, g)).atMost(PenGate.CONFIRM_TICKS));
	}
}
