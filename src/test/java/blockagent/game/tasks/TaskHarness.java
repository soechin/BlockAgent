package blockagent.game.tasks;

import blockagent.Config;
import blockagent.core.Event;
import blockagent.core.EventQueue;
import blockagent.core.IdleTracker;
import blockagent.core.OwnershipLedger;
import blockagent.core.Session;
import blockagent.core.body.Channel;
import blockagent.core.body.Claims;
import blockagent.core.result.ToolResult;
import blockagent.core.world.BlockClassifier;
import blockagent.game.ActionLog;
import blockagent.game.act.ArcheryLog;
import blockagent.game.act.Attack;
import blockagent.game.act.AttackConfirm;
import blockagent.game.act.Body;
import blockagent.game.act.FillCommands;
import blockagent.game.act.Hands;
import blockagent.game.act.Moves;
import blockagent.game.act.Occupancy;
import blockagent.game.nav.FakeNav;
import blockagent.game.nav.Nav;
import blockagent.game.nav.Walks;
import blockagent.game.scan.BlazeWatch;
import blockagent.game.scan.BurnEdges;
import blockagent.game.scan.DangerZones;
import blockagent.game.scan.Observation;
import blockagent.game.scan.SwingWatch;
import blockagent.game.step.Kit;
import blockagent.game.step.ReflexLink;
import blockagent.game.world.Carryover;
import blockagent.game.world.OwnershipTracker;
import blockagent.game.world.RuleGuard;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 不進遊戲跑真正的任務排程。排程器、底座({@link Kit})裡的元件、通道、事件佇列與工作階段都是正式類別；
 * 換掉的只有外面的環境：時鐘({@link #tick})、導航({@link FakeNav})、排程器向遊戲問的事({@link TaskWorld})
 * 與反射仲裁({@link ReflexLink})。交給任務與步驟的 {@link Minecraft} 是 null。
 *
 * <p>反射那一邊只照 {@code Reflexes} 的兩條接手路徑動通道與排程器，不替任務做任何決定：
 * 反射開始時通道與任務重疊就暫停任務({@link #reflexBegins})；原本並行、任務後來要用反射拿著的通道時，
 * 出口丟出 {@code Preempted}，排程器回頭要求暫停({@link ReflexLink#pauseTask})。
 */
public final class TaskHarness {
	/** 現在是第幾 tick；{@link #tick()} 每次加一，測試也可以直接往前撥(任務被暫停的期間)。 */
	public long tick;
	/** 每個 tick 在排程器推進之前要做的事(假客戶端在這裡送達伺服器的回應)。 */
	public Runnable beforeTick = () -> { };
	/** 排程器與任務對外做的事，照發生的順序。 */
	public final List<String> calls = new ArrayList<>();
	/** 任務失敗時記給規劃看的那一行。 */
	final List<String> problems = new ArrayList<>();
	final Session session = new Session();
	final EventQueue events = new EventQueue(() -> tick * 50);
	public final FakeNav nav = new FakeNav();
	final Claims claims = new Claims();
	public final Kit kit;
	/** 自己放的方塊的帳(正式由放置確認寫入)：案例要「這座是自己放的」時直接記一筆。 */
	public final OwnershipLedger ledger;
	public final TaskRunner runner;
	/** 交給任務與步驟的客戶端；只驗排程時是 null。 */
	public Minecraft client;
	/** 玩家坐著的載具；null 是沒坐著。 */
	String riding;
	ResourceKey<Level> dimension = Level.OVERWORLD;
	/** 正拿著身體、工具不能搶的反射；null 是沒有。 */
	String holdingReflex;
	private boolean reflexActive;
	private boolean reflexPausedTask;

	/** 用正式導航跑任務流程時，拿骨架的零件建出導航。 */
	@FunctionalInterface
	public interface NavFactory {
		Nav create(Claims claims, Body body, Hands hands, RuleGuard guard, OwnershipTracker tracker, ActionLog log);
	}

	/** 任務推進之後、按鍵送出之前要做的事(接了正式導航時在這裡推進它)。 */
	public Runnable afterTasks = () -> { };

	public TaskHarness() {
		this(null);
	}

	/** {@code realNav} 不是 null 時，任務走的是它建出來的導航，{@link #nav} 這個腳本化的替身不會被用到。 */
	public TaskHarness(NavFactory realNav) {
		Config config = new Config();
		ActionLog log = new ActionLog();
		ledger = new OwnershipLedger();
		RuleGuard guard = new RuleGuard(session, naturalBlocks(), ledger, () -> tick, this::policy, this::taskId, log, events, problems::add);
		OwnershipTracker tracker = new OwnershipTracker(ledger, guard, () -> tick, events, this::taskEvents, _ -> { }, _ -> { });
		Occupancy busy = new Occupancy();
		Body body = new Body(claims);
		Hands hands = new Hands(() -> _ -> false, List::of, () -> false, busy, () -> tick, claims);
		Nav walker = realNav == null ? nav : realNav.create(claims, body, hands, guard, tracker, log);
		Walks walks = new Walks(walker, () -> tick, claims);
		// 轉頭前的鉤子是全域的(正式由 Agent 設)：接到這個骨架上，否則會留著別的測試設的那一個
		Moves.beforeAim(() -> {
			claims.need(Channel.LOOK);
			if (walks.any()) walks.release();
		});
		Moves.navAimValidator((holder, version) -> {
			claims.need(Channel.LOOK);
			return walks.isCurrent(holder, version);
		});
		kit = new Kit(() -> tick, config, claims, body, hands, busy,
			new Attack(new AttackConfirm(), log, () -> tick), new ArcheryLog(log), new FillCommands(() -> tick), walker, walks,
			guard, tracker, log, events, new Observation(() -> tick, guard, events, log, () -> "", () -> 0),
			new DangerZones(), new BurnEdges(), new BlazeWatch(), new SwingWatch(), new Carryover(), () -> false);
		runner = new TaskRunner(kit, new World(), session, new IdleTracker(() -> tick * 50, 60_000), problems::add, () -> "");
		runner.attach(new Reflex());
		session.enterWorld();
		session.toggle("test");
	}

	/** 正式的天然方塊清單：規矩用它分辨天然地形與別人蓋的東西。 */
	private static BlockClassifier naturalBlocks() {
		try (var in = TaskHarness.class.getResourceAsStream("/blockagent/natural_blocks.json")) {
			return BlockClassifier.fromJson(in);
		} catch (java.io.IOException e) {
			throw new java.io.UncheckedIOException(e);
		}
	}

	private blockagent.game.world.TaskPolicy policy() {
		return runner.policy();
	}

	private long taskId() {
		Task t = runner.current();
		return t == null ? 0 : t.id();
	}

	private blockagent.game.world.WorldEvents taskEvents() {
		return runner.events();
	}

	public ToolResult start(Task task) {
		return runner.start(task, false, "");
	}

	/** 把任務的期限縮到現在：下一個 tick 照正式的逾時流程結案(設定檔的期限以分鐘計，測試不必真的等那麼久)。 */
	public void expire(Task task) {
		task.timeoutTicks = 0;
	}

	/** 過一個 tick：排程器推進目前的任務。 */
	public void tick() {
		tick++;
		beforeTick.run();
		runner.tick(client);
		afterTasks.run();
		// 與 Agent 的 tick 結尾相同：這一 tick 要按的移動鍵一次按下，沒人要的放開
		if (client != null) kit.body.commit(client);
	}

	public void ticks(int n) {
		for (int i = 0; i < n; i++) tick();
	}

	/** 佇列裡的事件全部取出(之後再呼叫只會拿到新的)。 */
	public List<Event> drain() {
		return events.drainAll();
	}

	/** 反射開始並拿走這些通道：與任務這一 tick 用的通道重疊就暫停任務。 */
	public void reflexBegins(Set<Channel> channels) {
		reflexActive = true;
		claims.take(channels);
		if (Channel.overlap(channels, runner.uses())) reflexPausedTask = runner.suspend();
	}

	/** 反射結束：通道還回來，被它暫停的任務恢復。 */
	public void reflexEnds() {
		reflexActive = false;
		claims.giveBack();
		if (reflexPausedTask) runner.resume();
		reflexPausedTask = false;
	}

	private final class World implements TaskWorld {
		@Override
		public Minecraft client() {
			return client;
		}

		@Override
		public String riding() {
			return riding;
		}

		@Override
		public ResourceKey<Level> dimension() {
			return dimension;
		}

		@Override
		public void handOver(Set<Channel> channels) {
			calls.add("handOver " + channels);
		}
	}

	private final class Reflex implements ReflexLink {
		@Override
		public void dropUnstuck(Minecraft mc, String how) {
			calls.add("dropUnstuck " + how);
		}

		@Override
		public String holdingReflex() {
			return holdingReflex;
		}

		@Override
		public void pauseTask() {
			if (!reflexActive || reflexPausedTask) return;
			reflexPausedTask = runner.suspend();
		}
	}
}
