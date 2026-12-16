package blockagent.testkit;

import blockagent.core.Session;
import blockagent.game.Agent;
import blockagent.game.reflex.Reflexes;
import com.mojang.authlib.GameProfile;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.gametest.v1.world.TestWorldSave;
import net.fabricmc.fabric.api.entity.FakePlayer;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.ChatType;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.OutgoingChatMessage;
import net.minecraft.network.chat.PlayerChatMessage;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoRemovePacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.monster.skeleton.Skeleton;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.presets.WorldPreset;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.minecraft.world.phys.Vec3;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 只在開發環境存在的測試功能(docs/SPEC.md S10.1、M8.1)。全部在伺服器端執行，不是 MCP 工具。
 * <p>
 * 所有遊戲測試共同的簡化(各情境的「簡化：」只寫自己另外的)：
 * <ul>
 *   <li>世界是 Fabric 預設的超平坦世界(另外指定原版地形的除外)；難度簡單、固定白天、晴天、不自然生怪也不生動物。</li>
 *   <li>場地是 {@link #flatArena}：一片石頭地板，上面清空 7 格高；方塊、怪、物品多半用指令直接放或直接給。</li>
 *   <li>AI 由 {@link McpTestClient} 直接打 MCP，不經過模型；按鍵和滑鼠由測試 API 送。</li>
 *   <li>朋友是伺服器的假玩家，不會自己動；方塊用伺服器直接放的，模組看來就是「別人的」。</li>
 *   <li>每個情境結束時收拾場地(見 {@link #cleanUp})，下一個情境從乾淨的場地開始。</li>
 * </ul>
 */
@SuppressWarnings("UnstableApiUsage")
public final class TestKit {
	/** 送給伺服器的操作次數(mixin.ActionCounter)。 */
	public static final java.util.concurrent.atomic.AtomicInteger ACTIONS = new java.util.concurrent.atomic.AtomicInteger();

	public final ClientGameTestContext ctx;
	public final TestSingleplayerContext sp;
	public final TestServerContext server;
	public McpTestClient ai;
	private final List<FakePlayer> spawnedFriends = new ArrayList<>();

	public TestKit(ClientGameTestContext ctx, TestSingleplayerContext sp) throws Exception {
		this.ctx = ctx;
		this.sp = sp;
		this.server = sp.getServer();
		sp.getConnection().waitForChunksRender();
		this.ai = McpTestClient.fromRuntimeFile();
		difficulty("easy");
		cmd("gamemode survival @a");
		cmd("gamerule advance_time false");
		cmd("gamerule advance_weather false");
		cmd("time set 1000");
		cmd("weather clear");
		cmd("gamerule spawn_monsters false");
		cmd("gamerule spawn_mobs false");
		if (fastTicks()) speedUp();
	}

	/** 原版每秒 20 個 tick。 */
	private static final int NORMAL_TICK_RATE = 20;
	/** 量實際 tick 速度時數幾個 tick。 */
	private static final int RATE_SAMPLE_TICKS = 100;

	/** -PtestTickRate=N：遊戲每秒跑幾個 tick(預設 20)。大於 20 時伺服器與客戶端一起加速，等待與逾時都數 tick，所以情境本身不用改。 */
	public static int tickRate() {
		String raw = System.getProperty("blockagent.test.tickRate");
		if (raw == null || raw.isBlank()) return NORMAL_TICK_RATE;
		try {
			return Math.max(NORMAL_TICK_RATE, Integer.parseInt(raw.strip()));
		} catch (NumberFormatException ignored) {
			return NORMAL_TICK_RATE;
		}
	}

	public static boolean fastTicks() {
		return tickRate() > NORMAL_TICK_RATE;
	}

	/** 伺服器用 {@code /tick rate}，客戶端靠測試套件的 Mixin 跟上；關掉垂直同步，免得被螢幕更新率卡住。印出實際跑到的速度。 */
	private void speedUp() {
		ctx.runOnClient(mc -> mc.options.enableVsync().set(false));
		cmd("tick rate " + tickRate());
		long start = System.nanoTime();
		ctx.waitTicks(RATE_SAMPLE_TICKS);
		double seconds = (System.nanoTime() - start) / 1e9;
		System.out.println("[tick rate] 目標 " + tickRate() + "，實測 " + Math.round(RATE_SAMPLE_TICKS / seconds));
	}

	/** 共享原版固定種子世界(含結構，供要塞、終界主島與自然地形共用)。 */
	public static final String DEFAULT_VANILLA_SEED = "blockagent-end-1";

	public enum PoolKind {FLAT, VANILLA}

	/** 建立指定種子與結構開關的原版地形世界工廠。 */
	public static WorldFactory vanillaWorld(String seed, boolean structures) {
		return w -> w.worldBuilder()
			.adjustSettings(creator -> {
				Holder<WorldPreset> normal = creator.getSettings().worldgenLoadContext()
					.lookupOrThrow(Registries.WORLD_PRESET).getOrThrow(WorldPresets.NORMAL);
				creator.setWorldType(new WorldCreationUiState.WorldTypeEntry(normal));
				creator.setSeed(seed);
				creator.setGenerateStructures(structures);
			})
			.create();
	}

	/**
	 * 整輪共享世界池：最多維持 1 個超平坦快測世界與 1 個固定種子原版世界，場地之間只重置玩家與代理狀態不重開世界；
	 * 單一情境失敗或工作階段結束時自動淘汰重建，避免殘留污染後續案例。
	 */
	private static final class WorldPool {
		private static PoolKind activeKind;
		private static TestSingleplayerContext activeSp;
		private static TestKit activeKit;
		private static final Map<PoolKind, TestWorldSave> SAVED = new EnumMap<>(PoolKind.class);
		private static final Map<PoolKind, BlockPos> SPAWNS = new EnumMap<>(PoolKind.class);

		static TestKit acquire(ClientGameTestContext ctx, PoolKind kind) throws Exception {
			if (activeKind == kind && activeSp != null && activeKit != null) {
				if (activeKit.agent().session.state() == Session.State.ENDED) {
					evict(kind);
				} else {
					activeKit.resetForArena(kind, SPAWNS.get(kind));
					return activeKit;
				}
			}
			if (activeSp != null) suspend();
			TestWorldSave save = SAVED.get(kind);
			TestSingleplayerContext sp;
			boolean reopened = save != null;
			if (reopened) {
				System.out.println("[pool] reopen " + kind);
				sp = save.open();
			} else {
				System.out.println("[pool] create " + kind);
				sp = kind == PoolKind.FLAT ? ctx.worldBuilder().create() : vanillaWorld(DEFAULT_VANILLA_SEED, true).create(ctx);
				SAVED.put(kind, sp.getWorldSave());
			}
			TestKit kit = new TestKit(ctx, sp);
			activeKind = kind;
			activeSp = sp;
			activeKit = kit;
			if (!reopened) {
				SPAWNS.put(kind, kit.myPos().immutable());
			} else {
				kit.resetForArena(kind, SPAWNS.get(kind));
			}
			return kit;
		}

		static void suspend() {
			if (activeSp == null) return;
			try {
				if (activeKit != null) activeKit.removeSpawnedFriends(0);
				activeSp.close();
			} catch (Exception e) {
				System.out.println("[warn] 暫存關閉共享世界失敗：" + e);
				if (activeKind != null) SAVED.remove(activeKind);
			}
			activeSp = null;
			activeKit = null;
			activeKind = null;
		}

		static void evict(PoolKind kind) {
			if (kind == null) return;
			if (activeKind == kind && activeSp != null) {
				try {
					if (activeKit != null) activeKit.removeSpawnedFriends(0);
					activeSp.close();
				} catch (Exception e) {
					System.out.println("[warn] 淘汰關閉共享世界失敗：" + e);
				}
				activeSp = null;
				activeKit = null;
				activeKind = null;
			}
			SAVED.remove(kind);
			SPAWNS.remove(kind);
		}

		static void closeAll() {
			suspend();
			SAVED.clear();
			SPAWNS.clear();
		}
	}

	/** 在開啟獨立世界或專用伺服器前，暫時關閉目前開啟的共享世界(保留存檔供後續重開)。 */
	public static void suspendWorldPool() {
		WorldPool.suspend();
	}

	/** 結束整輪測試時關閉所有共享世界。 */
	public static void closeWorldPool() {
		WorldPool.closeAll();
	}

	/** 在同一共享世界中切換場地前，重置維度、實體、假朋友、玩家數值、遊戲規則與代理工作階段。 */
	void resetForArena(PoolKind kind, BlockPos spawn) throws Exception {
		this.ai = McpTestClient.fromRuntimeFile();
		ctx.runOnClient(mc -> agent().resetInWorld());
		ctx.setScreen(() -> null);
		ctx.waitTicks(2);
		removeSpawnedFriends(0);
		cmd("kill @e[type=!minecraft:player]");
		boolean inOverworld = ctx.computeOnClient(mc -> mc.level != null && mc.level.dimension() == Level.OVERWORLD);
		BlockPos target = spawn != null ? spawn : new BlockPos(0, 64, 0);
		if (!inOverworld) {
			cmd("execute in minecraft:overworld run tp @p " + pos(target));
			check(waitUntil(20 * 10, mc -> mc.level != null && mc.level.dimension() == Level.OVERWORLD), "共享世界回主世界逾時");
			cmd("kill @e[type=!minecraft:player]");
		}
		cmd("gamemode survival @a");
		cmd("effect clear @p");
		onServer(s -> {
			var p = me(s);
			p.setHealth(p.getMaxHealth());
			p.setAbsorptionAmount(0);
			p.getFoodData().setFoodLevel(20);
			p.getFoodData().setSaturation(5);
			p.setAirSupply(p.getMaxAirSupply());
			p.clearFire();
			p.resetFallDistance();
			p.setDeltaMovement(Vec3.ZERO);
		});
		clearInventory();
		if (kind == PoolKind.FLAT) {
			cmd("fill " + (target.getX() - 16) + " " + target.getY() + " " + (target.getZ() - 16) + " "
				+ (target.getX() + 16) + " " + (target.getY() + 16) + " " + (target.getZ() + 16) + " minecraft:air");
			cmd("fill " + (target.getX() - 16) + " " + (target.getY() - 1) + " " + (target.getZ() - 16) + " "
				+ (target.getX() + 16) + " " + (target.getY() - 1) + " " + (target.getZ() + 16) + " minecraft:stone");
		}
		cmd("tp @p " + pos(target));
		difficulty("easy");
		cmd("gamerule advance_time false");
		cmd("gamerule advance_weather false");
		cmd("time set 1000");
		cmd("weather clear");
		cmd("gamerule spawn_monsters false");
		cmd("gamerule spawn_mobs false");
		cmd("gamerule mob_griefing true");
		ctx.waitTicks(4);
		ctx.runOnClient(mc -> agent().resetInWorld());
		ctx.waitTicks(1);
	}

	int spawnedFriendCount() {
		return spawnedFriends.size();
	}

	/** 只留下最早生出的 keep 個假玩家朋友，其他的移出世界。 */
	void removeSpawnedFriends(int keep) {
		if (spawnedFriends.size() <= keep) return;
		List<FakePlayer> extra = spawnedFriends.subList(keep, spawnedFriends.size());
		List<FakePlayer> list = new ArrayList<>(extra);
		extra.clear();
		onServer(s -> {
			List<UUID> uuids = new ArrayList<>();
			int[] ids = new int[list.size()];
			int idx = 0;
			for (FakePlayer fp : list) {
				if (fp == null) continue;
				uuids.add(fp.getUUID());
				ids[idx++] = fp.getId();
				if (fp.level() instanceof ServerLevel lvl) {
					lvl.removePlayerImmediately(fp, Entity.RemovalReason.DISCARDED);
				}
			}
			if (!uuids.isEmpty()) {
				s.getPlayerList().broadcastAll(new ClientboundPlayerInfoRemovePacket(uuids));
			}
			if (idx > 0) {
				s.getPlayerList().broadcastAll(new ClientboundRemoveEntitiesPacket(java.util.Arrays.copyOf(ids, idx)));
			}
		});
		ctx.waitTicks(2);
	}

	/** -Dblockagent.test.only=A,B 時，只跑列出的測試。 */
	public static boolean skip(String name) {
		String only = System.getProperty("blockagent.test.only");
		if (only == null || only.isBlank()) return false;
		boolean skip = !java.util.Arrays.asList(only.split(",")).contains(name);
		if (skip) System.out.println("[skip] " + name);
		return skip;
	}

	/** -Dblockagent.test.case=a,b 時，類別裡只跑列出的情境；沒給就全部跑。 */
	public static boolean runCase(String name) {
		if (DEFERRED.contains(name) || !inShard(name)) return false;
		Set<String> wanted = wantedCases();
		if (wanted == null) return true;
		boolean run = wanted.contains(name);
		if (!run) System.out.println("[skip] case " + name);
		return run;
	}

	/**
	 * -PtestCase 點名的情境；沒給是 null。{@code @nav} 代表整份導航驗收題庫({@link NavAcceptance})，
	 * {@code @build}、{@code @mine}、{@code @herd}、{@code @livestock} 代表大型任務的驗收題庫({@link TaskAcceptance})。
	 */
	static Set<String> wantedCases() {
		String only = System.getProperty("blockagent.test.case");
		if (only == null || only.isBlank()) return null;
		Set<String> wanted = new java.util.LinkedHashSet<>();
		for (String name : only.split(",")) {
			if (NavAcceptance.GROUP.equals(name)) wanted.addAll(NavAcceptance.CASES);
			else if (TaskAcceptance.GROUPS.containsKey(name)) wanted.addAll(TaskAcceptance.GROUPS.get(name));
			else wanted.add(name);
		}
		wanted.removeIf(name -> !inShard(name));
		return wanted;
	}

	/**
	 * -PtestShard=i/n：同時開 n 個客戶端分攤情境時，這個客戶端是第 i 個(從 0 起)，只跑名稱雜湊落在自己這一份的情境。
	 * 沒給就全部都是自己的。
	 */
	static boolean inShard(String name) {
		String shard = System.getProperty("blockagent.test.shard");
		if (shard == null || shard.isBlank()) return true;
		String[] parts = shard.split("/");
		return Math.floorMod(name.hashCode(), Integer.parseInt(parts[1])) == Integer.parseInt(parts[0]);
	}

	/** 交給下一輪原速驗證。 */
	static final Set<String> DEFERRED = deferred();

	private static Set<String> deferred() {
		String names = System.getProperty("blockagent.test.defer", "");
		return names.isBlank() ? Set.of() : Set.of(names.split(","));
	}

	/** -PtestCase 點名了、這次卻沒有跑到的情境(名稱打錯、改了名，或所在的類別被 -PtestOnly 排除)。 */
	static List<String> casesNotRun() {
		Set<String> wanted = wantedCases();
		if (wanted == null) return List.of();
		return wanted.stream().filter(name -> !STARTED.contains(name) && !DEFERRED.contains(name)).toList();
	}

	/** 耗時的情境要明講才跑：-PtestOnly 列了這個類別、給了 -PtestCase，或 -PcombatTest=true。 */
	static boolean optedIn() {
		String only = System.getProperty("blockagent.test.only");
		String cases = System.getProperty("blockagent.test.case");
		return only != null && !only.isBlank() || cases != null && !cases.isBlank()
			|| "true".equalsIgnoreCase(System.getProperty("blockagent.test.combat"));
	}

	/** -PtestRepeat=N：單一情境重複執行次數(預設 1)，供壓測與穩定度驗證。 */
	static int repeatCount() {
		String raw = System.getProperty("blockagent.test.repeat");
		if (raw == null || raw.isBlank()) return 1;
		try {
			return Math.max(1, Integer.parseInt(raw.strip()));
		} catch (NumberFormatException ignored) {
			return 1;
		}
	}

	public interface WorldFactory {
		TestSingleplayerContext create(ClientGameTestContext ctx);
	}

	/** 開好世界後的場地設定，回傳場地中心。 */
	public interface Setup {
		BlockPos open(TestKit k) throws Exception;
	}

	public interface Case {
		void run(TestKit k, BlockPos c) throws Exception;
	}

	/** 自己開關世界的情境。 */
	public interface WorldCase {
		void run(ClientGameTestContext ctx) throws Exception;
	}

	/** 由外部管理世界或專用伺服器生命週期的單一情境。 */
	public interface Step {
		void run() throws Exception;
	}

	/** 這次執行所有類別失敗的情境，由 {@link ReportGameTest} 最後報。 */
	static final List<String> FAILURES = new java.util.concurrent.CopyOnWriteArrayList<>();

	/** 這次執行開始跑過的情境名稱。 */
	private static final Set<String> STARTED = java.util.concurrent.ConcurrentHashMap.newKeySet();

	/**
	 * 一個測試類別的情境：照順序跑，失敗就記下來、後面照跑，最後一起報。
	 * 情境名稱給 -PtestCase 用，所有類別裡不重複。
	 */
	public static final class Suite {
		private final ClientGameTestContext ctx;
		private final String name;
		private final boolean skipped;
		private final List<String> failures = new java.util.ArrayList<>();

		public Suite(ClientGameTestContext ctx, String name) {
			this.ctx = ctx;
			this.name = name;
			this.skipped = skip(name);
		}

		/** 共享超平坦世界。 */
		public Arena arena(Setup setup) {
			return new Arena(PoolKind.FLAT, null, setup, false);
		}

		/** 共享固定種子原版世界(含結構)。 */
		public Arena vanillaArena(Setup setup) {
			return new Arena(PoolKind.VANILLA, null, setup, false);
		}

		/** 獨立自訂世界(不進共享池)。 */
		public Arena arena(WorldFactory world, Setup setup) {
			return new Arena(null, world, setup, false);
		}

		/** 耗時的共享超平坦場地：要明講才跑(見 {@link #optedIn})。 */
		public Arena optInArena(Setup setup) {
			return new Arena(PoolKind.FLAT, null, setup, true);
		}

		/** 耗時的共享原版場地：要明講才跑(見 {@link #optedIn})。 */
		public Arena optInVanillaArena(Setup setup) {
			return new Arena(PoolKind.VANILLA, null, setup, true);
		}

		public Arena optInArena(WorldFactory world, Setup setup) {
			return new Arena(null, world, setup, true);
		}

		/** 耗時的戰鬥場地：共用 {@link #fightArena}，每個情境結束後由 {@link #fightCleanUp} 收拾。 */
		public Arena optInFightArena() {
			return optInArena(TestKit::fightArena).afterEach(TestKit::fightCleanUp);
		}

		public boolean willRun(String caseName) {
			return !skipped && runCase(caseName);
		}

		public boolean willRunAny(String... caseNames) {
			if (skipped) return false;
			Set<String> wanted = wantedCases();
			if (wanted == null) return true;
			for (String c : caseNames) if (wanted.contains(c)) return true;
			return false;
		}

		public void run(String caseName, Step body) {
			if (skipped || !runCase(caseName)) return;
			STARTED.add(caseName);
			System.out.println("[case] " + caseName);
			CaseTimer timer = new CaseTimer();
			try {
				if (repeatCount() > 1) {
					throw new IllegalArgumentException(caseName + " 會改變世界或連線，不能在同一個環境重複跑，請分次執行");
				}
				body.run();
				System.out.println("[pass] " + caseName);
			} catch (AssertionError | Exception e) {
				fail(caseName, e);
			}
			timer.lap(CaseTimer.Part.BODY);
			System.out.println(timer.report(caseName));
		}

		public void test(String caseName, WorldCase body) {
			run(caseName, () -> {
				suspendWorldPool();
				body.run(ctx);
			});
		}

		private void fail(String caseName, Throwable e) {
			failures.add(caseName + "：" + e);
			System.out.println("[FAIL] " + caseName + "：" + e);
			e.printStackTrace(System.out);
		}

		/**
		 * 印出這個類別的結果，失敗記到 {@link #FAILURES}。不在這裡丟錯：丟錯會中止整個 runClientGameTest，後面的類別就不跑了；
		 * 最後由 {@link ReportGameTest} 一起報。
		 */
		public void finish() {
			if (failures.isEmpty()) return;
			System.out.println("[FAIL] " + name + " 有 " + failures.size() + " 個情境失敗");
			for (String f : failures) FAILURES.add(name + "/" + f);
		}

		/**
		 * 同一個世界和場地設定的一組情境。第一個要跑的情境才取得或建立世界；
		 * 情境失敗後立刻關閉並淘汰該世界，下一個情境從全新世界重開，不受失敗留下的狀態影響。
		 * 通過的情境留下的狀態，在下一個情境開始前(或場地結束時)恢復到場地設定完的樣子；
		 * 收拾時任務或反射停不下來，印一行 {@code [settle-timeout]} 並淘汰世界，下一個情境同樣從全新世界重開。
		 * 用 {@link #continues} 登記的情境接著上一個情境的狀態做，開始前不恢復。
		 */
		public final class Arena implements AutoCloseable {
			private final PoolKind poolKind;
			private final WorldFactory world;
			private final Setup setup;
			private final boolean optIn;
			private boolean optInNoted;
			private boolean fresh;
			private Case after;
			private TestSingleplayerContext sp;
			private TestKit k;
			private BlockPos c;
			/** 場地設定完的狀態：通過的情境留下的東西恢復到這裡(失敗的情境整個世界淘汰，不必恢復)。 */
			private CaseState state;
			/** 通過了、留下的狀態還沒恢復的情境；沒有是 null。 */
			private String unclosed;
			/** 收拾時等任務與反射停下的上限；{@link #settleWithin} 改短來模擬停不下來。 */
			private int settleTicks = CaseState.SETTLE_TICKS;
			private boolean simulated;
			/** 最近一次收拾時停不下來的內容(同 {@code [settle-timeout]} 那行)；沒有是 null。 */
			String lastSettleTimeout;

			Arena(PoolKind poolKind, WorldFactory world, Setup setup, boolean optIn) {
				this.poolKind = poolKind;
				this.world = world;
				this.setup = setup;
				this.optIn = optIn;
			}

			/** 每個情境通過後的收拾(失敗的情境會關掉並淘汰世界，下一個重開)。 */
			public Arena afterEach(Case after) {
				this.after = after;
				return this;
			}

			/**
			 * 自我測試用：收拾時只等 ticks 就當作停不下來，驗證清理逾時的處理。印出的 {@code [settle-timeout]} 標上
			 * {@code simulated=true}，{@code bin/verify} 不把它當成警告。
			 */
			Arena settleWithin(int ticks) {
				settleTicks = ticks;
				simulated = true;
				return this;
			}

			/** 要驗證剛進世界的狀態時，重複前先關掉上一個世界。 */
			public Arena freshOnRepeat() {
				fresh = true;
				return this;
			}

			public void test(String caseName, Case body) {
				run(caseName, body, false);
			}

			/**
			 * 接著上一個情境的狀態做的情境：開始前不恢復上一個情境留下的狀態。單獨點名或上一個情境失敗(換了新世界)時，
			 * 它要自己把前面的步驟補做完。
			 */
			public void continues(String caseName, Case body) {
				run(caseName, body, true);
			}

			private void run(String caseName, Case body, boolean continues) {
				if (skipped || !runCase(caseName)) return;
				if (optIn && !optedIn()) {
					if (!optInNoted) System.out.println("[skip] " + name + " 的耗時情境(加 -PtestOnly=" + name + "、-PtestCase=... 或 -PcombatTest=true 才跑)");
					optInNoted = true;
					return;
				}
				STARTED.add(caseName);
				int repeat = repeatCount();
				int passed = 0;
				for (int i = 1; i <= repeat; i++) {
					String tag = repeat > 1 ? caseName + "#" + i + "/" + repeat : caseName;
					System.out.println("[case] " + tag);
					CaseTimer timer = new CaseTimer();
					try {
						if (fresh && i > 1) discardWorld();
						if (unclosed != null && !(continues && i == 1)) {
							closeUnclosed();
							timer.lap(CaseTimer.Part.CLOSE);
						}
						if (k == null) {
							if (poolKind != null) {
								k = WorldPool.acquire(ctx, poolKind);
								sp = k.sp;
							} else {
								suspendWorldPool();
								sp = world.create(ctx);
								k = new TestKit(ctx, sp);
							}
							timer.lap(CaseTimer.Part.WORLD);
							c = setup.open(k);
							state = CaseState.take(k);
							timer.lap(CaseTimer.Part.SETUP);
						}
						timer.startBody(k);
						NavBaseline.beginCase(caseName, k);
						body.run(k, c);
						NavBaseline.endCase(caseName, k, true, null);
						timer.endBody(k);
						if (after != null) after.run(k, c);
						unclosed = tag;
						passed++;
						System.out.println("[pass] " + tag);
						timer.lap(CaseTimer.Part.AFTER);
					} catch (AssertionError | Exception e) {
						NavBaseline.endCase(caseName, k, false, e.toString());
						timer.stop(k);
						fail(tag, e);
						discardWorld();
						timer.lap(CaseTimer.Part.AFTER);
					}
					System.out.println(timer.report(tag));
				}
				if (repeat > 1) {
					System.out.println("[repeat-summary] " + caseName + " 通過=" + passed + "/" + repeat);
				}
			}

			/**
			 * 恢復上一個通過的情境留下的狀態；恢復不了就記成那個情境失敗，淘汰世界。
			 * 任務或反射停不下來時不判失敗(還不知道多常發生)，印出警告並淘汰世界。
			 */
			private void closeUnclosed() {
				String tag = unclosed;
				unclosed = null;
				try {
					String stillRunning = state.restore(k, tag, settleTicks);
					if (stillRunning != null) {
						lastSettleTimeout = stillRunning;
						System.out.println("[settle-timeout] " + stillRunning + (simulated ? " simulated=true" : ""));
						discardWorld();
					}
				} catch (AssertionError | Exception e) {
					fail(tag, new AssertionError("恢復情境留下的狀態失敗：" + e, e));
					discardWorld();
				}
			}

			private void discardWorld() {
				unclosed = null;
				if (poolKind != null) {
					WorldPool.evict(poolKind);
					sp = null;
					k = null;
					return;
				}
				closeDedicated();
			}

			private void closeDedicated() {
				if (sp == null) return;
				try {
					if (k != null) k.removeSpawnedFriends(0);
					sp.close();
				} catch (Exception e) {
					System.out.println("[warn] 關閉世界失敗：" + e);
				}
				sp = null;
				k = null;
			}

			@Override
			public void close() {
				if (unclosed != null && k != null) closeUnclosed();
				if (k == null) return;
				if (poolKind != null) {
					if (k != null && k.agent().session.state() == Session.State.ENDED) {
						WorldPool.evict(poolKind);
					}
					sp = null;
					k = null;
					return;
				}
				closeDedicated();
			}
		}
	}

	/** 反射造成的 BUSY 最多重試幾次(設計取捨：龍息、摔落等反射幾秒內就結束，連續碰上這麼多次照失敗回報)。 */
	private static final int REFLEX_RETRIES = 5;

	/**
	 * 呼叫工具；回 {@code BUSY reflex=…}(反射正在跑)時照工具的提示等反射結束再呼叫，跟 AI 會做的一樣。
	 * 等反射結束最多 10 秒，之後照樣重試，重試完還是 BUSY 就把那個回覆交給呼叫端判斷。
	 */
	public static McpTestClient.Result callAfterReflex(TestKit k, String tool, com.google.gson.JsonObject args) {
		McpTestClient.Result r = k.ai.call(k.ctx, tool, args);
		for (int i = 0; i < REFLEX_RETRIES && r.text().startsWith("ERR BUSY reflex="); i++) {
			k.waitUntil(ticks(10), mc -> k.agent().reflexes.active() == null);
			r = k.ai.call(k.ctx, tool, args);
		}
		return r;
	}

	private static final java.util.regex.Pattern TASK_ID = java.util.regex.Pattern.compile("\\btask_id=(\\d+)(?!\\d)");

	/**
	 * 結案行：事件 {@code [PROMPT] task_done: … task_id=N …}，或等待補查到的 {@code OK task_done … task_id=N …}
	 * (task_id 由 TaskRunner.recordResult 接在同一行；補查格式見 TaskResults.Result.line)。
	 */
	private static final java.util.regex.Pattern CONCLUSION =
		java.util.regex.Pattern.compile("\\btask_(?:done|failed|cancelled):? [^\\n]*?\\btask_id=(\\d+)(?!\\d)");

	/** 任務一定要開得起來(開不起來就判失敗)，再照 {@link #untilEnds} 等它結案。 */
	public static String untilDone(TestKit k, McpTestClient.Result r, int maxSec) {
		check(r.ok(), "任務啟動失敗：" + r.text());
		return untilEnds(k, r.text(), maxSec);
	}

	/**
	 * 讀事件直到開工回覆第一行 task_id 的那個任務結案(task_done、task_failed 或 task_cancelled)，回傳回覆加上讀到的事件。
	 * 其他任務的結案行會拿掉：同一批事件可能夾著前一個任務的結案，呼叫端比對 {@code task_done: task=…} 才不會認錯任務。
	 * 回覆不是 {@code OK started}(當場做完、開工就被拒、不是任務工具)時不讀事件。
	 * 開工後中途另外讀過事件的話，結案可能已被讀走，這裡就會等到逾時。
	 */
	public static String untilEnds(TestKit k, String reply, int maxSec) {
		String first = reply.lines().findFirst().orElse("");
		var id = TASK_ID.matcher(first);
		if (!id.find()) return reply;
		String taskId = id.group(1);
		StringBuilder all = new StringBuilder(reply);
		long deadline = System.currentTimeMillis() + maxSec * 1000L;
		while (first.startsWith("OK started") && !concludes(all, taskId) && System.currentTimeMillis() < deadline) {
			all.append('\n').append(k.ai.call(k.ctx, "wait_events", McpTestClient.args("max_wait_sec", 2)).text());
		}
		return all.toString().lines().filter(line -> !concludesOther(line, taskId)).collect(java.util.stream.Collectors.joining("\n"));
	}

	private static boolean concludes(CharSequence text, String taskId) {
		var m = CONCLUSION.matcher(text);
		while (m.find()) {
			if (m.group(1).equals(taskId)) return true;
		}
		return false;
	}

	private static boolean concludesOther(String line, String taskId) {
		var m = CONCLUSION.matcher(line);
		return m.find() && !m.group(1).equals(taskId);
	}

	public static com.google.gson.JsonObject gotoArgs(BlockPos pos, int waitSeconds) {
		return McpTestClient.args("x", pos.getX(), "y", pos.getY(), "z", pos.getZ(), "range", 0, "wait_sec", waitSeconds);
	}

	/** 床尾在 foot、床頭朝東。 */
	public static void placeRedBed(net.minecraft.world.level.Level level, BlockPos foot) {
		var bed = net.minecraft.world.level.block.Blocks.BED.red().defaultBlockState()
			.setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.HORIZONTAL_FACING, net.minecraft.core.Direction.EAST);
		int flags = net.minecraft.world.level.block.Block.UPDATE_CLIENTS | net.minecraft.world.level.block.Block.UPDATE_KNOWN_SHAPE;
		level.setBlock(foot, bed.setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.BED_PART,
			net.minecraft.world.level.block.state.properties.BedPart.FOOT), flags);
		level.setBlock(foot.east(), bed.setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.BED_PART,
			net.minecraft.world.level.block.state.properties.BedPart.HEAD), flags);
	}

	public static int sumFightMetric(String log, String prefix) {
		int sum = 0;
		for (String line : fightSummaries(log)) {
			int idx = line.indexOf(prefix);
			if (idx < 0) continue;
			int start = idx + prefix.length();
			int end = start;
			while (end < line.length() && Character.isDigit(line.charAt(end))) end++;
			if (end > start) sum += Integer.parseInt(line.substring(start, end));
		}
		return sum;
	}

	public static List<String> fightSummaries(String log) {
		var out = new java.util.ArrayList<String>();
		for (String line : log.split("\n")) {
			if (!line.contains("fight_summary")) continue;
			int i = line.indexOf("\"result\":\"");
			if (i >= 0) out.add(line.substring(i + 10, line.lastIndexOf('"')));
		}
		return out;
	}

	public static final int TICKS_PER_SEC = 20;

	public static int ticks(int seconds) {
		return seconds * TICKS_PER_SEC;
	}

	/** 設飢餓度 17、飽和度 0：低於原版自然回血門檻(18)且高於進食反射門檻(14)，方便用血量差直接確認是否受傷。 */
	static void disableNaturalRegen(TestKit k) {
		k.onServer(s -> {
			k.me(s).getFoodData().setFoodLevel(17);
			k.me(s).getFoodData().setSaturation(0);
		});
	}

	public static void check(boolean cond, String msg) {
		if (!cond) throw new AssertionError(msg);
	}

	public Agent agent() {
		return Agent.get();
	}

	public void cmd(String command) {
		server.runCommand(command);
	}

	public void difficulty(String fallback) {
		String name = System.getProperty("blockagent.test.difficulty", fallback);
		Difficulty expected = Difficulty.byName(name);
		check(expected != null, "未知的測試難度 " + name);
		cmd("difficulty " + expected.getSerializedName());
		check(difficulty() == expected, "伺服器未套用難度 " + name);
		check(waitUntil(40, mc -> mc.level.getLevelData().getDifficulty() == expected), "客戶端未同步難度 " + name);
		System.out.println("[test-difficulty] " + expected.getSerializedName());
	}

	public Difficulty difficulty() {
		return server.computeOnServer(s -> s.getWorldData().getDifficulty());
	}

	public void onServer(Consumer<net.minecraft.server.MinecraftServer> fn) {
		server.runOnServer(fn::accept);
	}

	public ServerPlayer me(net.minecraft.server.MinecraftServer s) {
		return s.getPlayerList().getPlayers().stream().filter(p -> !(p instanceof FakePlayer)).findFirst().orElseThrow();
	}

	public BlockPos myPos() {
		return ctx.computeOnClient(mc -> mc.player.blockPosition());
	}

	public void setBlock(BlockPos p, BlockState st) {
		onServer(s -> s.overworld().setBlock(p, st, Block.UPDATE_ALL, Block.UPDATE_LIMIT));
	}

	public void give(String item, int count) {
		cmd("give @p " + item + " " + count);
		ctx.waitTicks(2);
	}

	public void clearInventory() {
		cmd("clear @p");
		ctx.waitTicks(2);
	}

	/** 讓 AI 開始玩(按暫停鍵 READY → RUNNING)。 */
	public void start() {
		if (!agent().session.isRunning()) ctx.getInput().pressKey(agent().control.toggleKey);
		ctx.waitTicks(2);
		check(agent().session.isRunning(), "應該是 RUNNING，實際是 " + agent().session.state());
		agent().events.drainAll(); // 清掉開始時的事件，不必空等 wait_events
	}

	/** 一直讀事件，直到出現 needle 或逾時；回傳讀到的所有事件文字。等任務結案用 {@link #untilEnds}，它只認那個任務的結案。 */
	public String eventsUntil(String needle, int maxSec) {
		if (needle.startsWith("task_")) throw new IllegalArgumentException("等任務結案用 untilEnds：" + needle);
		StringBuilder all = new StringBuilder();
		long deadline = System.currentTimeMillis() + maxSec * 1000L;
		while (System.currentTimeMillis() < deadline) {
			var r = ai.call(ctx, "wait_events", McpTestClient.args("max_wait_sec", 2));
			all.append(r.text()).append('\n');
			if (all.indexOf(needle) >= 0) break;
		}
		return all.toString();
	}

	/** 推進 tick 直到條件成立；回傳是否成立。 */
	public boolean waitUntil(int maxTicks, java.util.function.Predicate<net.minecraft.client.Minecraft> cond) {
		for (int i = 0; i < maxTicks; i++) {
			if (ctx.computeOnClient(cond::test)) return true;
			ctx.waitTick();
		}
		return ctx.computeOnClient(cond::test);
	}

	public void expectError(McpTestClient.Result r, String code, String what) {
		check(!r.ok(), what + "：應該失敗，實際成功：" + r.text());
		check(code.equals(r.code()), what + "：錯誤碼應該是 " + code + "，實際是 " + r.code() + "(" + r.text() + ")");
		check(r.reason() != null && !r.reason().isBlank(), what + "：失敗時一定要有原因");
		System.out.println("[ok] " + what + " → " + r.code() + "：" + r.reason());
	}

	public static String pos(BlockPos p) {
		return p.getX() + " " + p.getY() + " " + p.getZ();
	}

	public void pressToggle() {
		ctx.getInput().pressKey(agent().control.toggleKey);
		ctx.waitTicks(1);
	}

	/** 情境結束的收拾：停掉任務、清掉玩家以外的實體、清背包、重鋪場地、回到白天。 */
	public void cleanUp(BlockPos center, int r) {
		ai.call(ctx, "stop");
		cmd("kill @e[type=!minecraft:player]");
		clearInventory();
		cmd("time set 1000");
		flatArena(center, r);
		agent().events.drainAll();
	}

	/** 一個平坦的測試場地：清空周圍、鋪石頭地面。 */
	public void flatArena(BlockPos center, int r) {
		cmd("fill " + (center.getX() - r) + " " + (center.getY()) + " " + (center.getZ() - r) + " "
			+ (center.getX() + r) + " " + (center.getY() + 6) + " " + (center.getZ() + r) + " minecraft:air");
		cmd("fill " + (center.getX() - r) + " " + (center.getY() - 1) + " " + (center.getZ() - r) + " "
			+ (center.getX() + r) + " " + (center.getY() - 1) + " " + (center.getZ() + r) + " minecraft:stone");
		cmd("tp @p " + center.getX() + " " + center.getY() + " " + center.getZ());
		ctx.waitTicks(5);
	}

	// ---- 模擬朋友(FakeFriend) ----

	public final class Friend {
		public final String name;
		FakePlayer player;

		Friend(String name) {
			this.name = name;
		}

		public int id() {
			return server.computeOnServer(s -> player.getId());
		}

		/** 朋友公開說話。 */
		public void say(String text) {
			onServer(s -> s.getPlayerList().broadcastChatMessage(PlayerChatMessage.unsigned(player.getUUID(), text), player,
				ChatType.bind(ChatType.CHAT, player)));
			ctx.waitTicks(2);
		}

		/** 朋友用 /msg 傳私訊給 AI。 */
		public void whisper(String text) {
			onServer(s -> me(s).sendChatMessage(OutgoingChatMessage.create(PlayerChatMessage.unsigned(player.getUUID(), text)), false,
				ChatType.bind(ChatType.MSG_COMMAND_INCOMING, player)));
			ctx.waitTicks(2);
		}

		/** 朋友傳隊伍私訊。 */
		public void teamWhisper(String text) {
			onServer(s -> me(s).sendChatMessage(OutgoingChatMessage.create(PlayerChatMessage.unsigned(player.getUUID(), text)), false,
				ChatType.bind(ChatType.TEAM_MSG_COMMAND_INCOMING, player)));
			ctx.waitTicks(2);
		}

		/** 伺服器外掛常見的私訊格式(系統訊息)。 */
		public void pluginWhisper(String text) {
			onServer(s -> me(s).sendSystemMessage(Component.literal("[" + name + " -> me] " + text)));
			ctx.waitTicks(2);
		}

		/** 朋友放方塊(伺服器端放，不是 AI 放的)。 */
		public void place(BlockPos p, BlockState st) {
			setBlock(p, st);
		}

		public void moveTo(double x, double y, double z) {
			onServer(s -> player.snapTo(x, y, z));
			ctx.waitTicks(2);
		}

		public float health() {
			return server.computeOnServer(s -> player.getHealth());
		}

		/** 移除這個假玩家(用完就清，不留給後續情境)。 */
		public void remove() {
			FakePlayer fp = this.player;
			if (fp == null) return;
			spawnedFriends.remove(fp);
			onServer(s -> {
				if (fp.level() instanceof ServerLevel lvl) {
					lvl.removePlayerImmediately(fp, Entity.RemovalReason.DISCARDED);
				}
				s.getPlayerList().broadcastAll(new ClientboundPlayerInfoRemovePacket(List.of(fp.getUUID())));
				s.getPlayerList().broadcastAll(new ClientboundRemoveEntitiesPacket(fp.getId()));
			});
			ctx.waitTicks(2);
		}
	}

	/** 在伺服器端加入一個假玩家，客戶端會看到它是一般玩家。 */
	public Friend spawnFriend(String name, BlockPos at) {
		Friend f = new Friend(name);
		onServer(s -> {
			ServerLevel lvl = s.overworld();
			GameProfile gp = new GameProfile(UUID.randomUUID(), name);
			FakePlayer fp = new FakePlayer(lvl, gp) {
			};
			fp.snapTo(at.getX() + 0.5, at.getY(), at.getZ() + 0.5);
			s.getPlayerList().broadcastAll(ClientboundPlayerInfoUpdatePacket.createPlayerInitializing(List.of(fp)));
			lvl.addNewPlayer(fp);
			f.player = fp;
			spawnedFriends.add(fp);
		});
		ctx.waitTicks(10);
		boolean seen = ctx.computeOnClient(mc -> mc.level.players().stream().anyMatch(p -> p.getName().getString().equals(name)));
		check(seen, "客戶端看不到假玩家 " + name);
		return f;
	}

	// ---- 戰鬥情境共用 ----

	/**
	 * 戰鬥場地：30 格石頭平地、晚上、怪不破壞方塊(苦力怕炸了也不破壞場地)。
	 * 戰鬥情境共同的簡化：時間固定在 18000 不會天亮；怪用指令或程式生在固定位置，一生出來就在附近；
	 * 裝備直接給；每個情境結束時用 {@link #fightCleanUp} 收拾怪物、反射、血量、背包與位置。
	 */
	public static BlockPos fightArena(TestKit k) {
		BlockPos c = k.myPos();
		k.flatArena(c, 30);
		k.cmd("gamerule mob_griefing false");
		k.cmd("time set 18000");
		k.ctx.waitTicks(10);
		k.start();
		k.ctx.waitTicks(2);
		k.agent().events.drainAll();
		markReset(k);
		return c;
	}

	/** 上次 {@link #fightCleanUp} 或 {@link #markReset} 時 ActionLog 的行數，{@link #alive} 從這裡找有沒有死過。 */
	private static int resetMark;

	/** 戰鬥情境結束後收拾現場：停任務、清怪物、等反射結束、清效果與避怪記憶、補滿血與飢餓、清背包、回場地中央。 */
	static void fightCleanUp(TestKit k, BlockPos c) {
		k.ai.call(k.ctx, "stop");
		k.cmd("kill @e[type=!minecraft:player]");
		k.waitUntil(20 * 10, mc -> k.agent().reflexes.active() != Reflexes.Kind.RETREAT
			&& k.agent().reflexes.active() != Reflexes.Kind.SELF_DEFENSE);
		k.cmd("effect clear @p");
		k.ctx.runOnClient(mc -> k.agent().danger.clear());
		k.onServer(s -> {
			var p = k.me(s);
			p.setHealth(p.getMaxHealth());
			p.setAbsorptionAmount(0);
			p.getFoodData().setFoodLevel(20);
			p.getFoodData().setSaturation(5);
			p.clearFire();
		});
		k.clearInventory();
		k.difficulty("easy");
		k.cmd("time set 18000");
		k.cmd("tp @p " + TestKit.pos(c));
		k.ctx.waitTicks(10);
		k.agent().events.drainAll();
		markReset(k);
	}

	/** 記下現在 ActionLog 的行數，{@link #alive} 從這裡開始找有沒有死過。 */
	static void markReset(TestKit k) {
		resetMark = mark(k);
	}

	/** 在測試執行緒上每 10 tick 檢查一次(條件可以查伺服器)。 */
	static boolean waitFor(TestKit k, int maxTicks, java.util.function.BooleanSupplier cond) {
		for (int i = 0; i < maxTicks; i += 10) {
			if (cond.getAsBoolean()) return true;
			k.ctx.waitTicks(10);
		}
		return cond.getAsBoolean();
	}

	static String summaries(String log) {
		return String.join(" ; ", TestKit.fightSummaries(log));
	}

	/** 取 ActionLog 最後 n 行的 result 欄位摘要，方便失敗時印出。 */
	static String logTail(String log, int n) {
		String[] lines = log.split("\n");
		StringBuilder b = new StringBuilder();
		for (int i = Math.max(0, lines.length - n); i < lines.length; i++) {
			String l = lines[i];
			int at = l.indexOf("\"result\":");
			b.append(at >= 0 ? l.substring(at + 9, Math.min(l.length(), at + 90)) : l).append(" / ");
		}
		return b.toString();
	}

	/** 盯著自己身上有沒有著火，直到條件成立或逾時；回傳 {是否成立, 是否著過火}。 */
	static boolean[] watchFire(TestKit k, int maxTicks, java.util.function.BooleanSupplier done) {
		boolean[] burned = {false};
		boolean ok = waitFor(k, maxTicks, () -> {
			if (k.ctx.computeOnClient(mc -> mc.player.isOnFire())) burned[0] = true;
			return done.getAsBoolean();
		});
		return new boolean[]{ok, burned[0]};
	}

	/** 打這種怪的 fight_summary(沒有回傳空字串)。 */
	static String summaryOf(String log, String target) {
		for (String part : summaries(log).split(" ; ")) if (part.contains("targets=" + target) || part.contains("," + target)) return part;
		return "";
	}

	/** 從上次 reset 到現在都沒死過：只看當下血量會漏掉「死了又自動重生」(重生後是滿血)。 */
	static boolean alive(TestKit k) {
		return k.ctx.computeOnClient(mc -> mc.player.isAlive() && mc.player.getHealth() > 0) && !since(k, resetMark).contains("死在 ");
	}

	static String fmtD(double d) {
		return String.format(java.util.Locale.ROOT, "%.2f", d);
	}

	/**
	 * 在玩家東邊 {@code east} 格、高 {@code up} 格生一隻已經鎖定玩家的地獄幽靈。原版只在高度差 4 格內、看得到時才鎖定玩家
	 * (javap 26.3 {@code Ghast.registerGoals} 的 {@code NearestAttackableTargetGoal})，牠又會上下亂飄最多 16 格
	 * ({@code RandomFloatAroundGoal})：等牠自己鎖定，40 次有 2 次在鎖定前就飄高、30 秒都不攻擊。
	 * 直接設好目標，情境測的是代理人怎麼應付來攻擊的地獄幽靈，不靠牠飄到哪裡。
	 */
	static void summonGhastTargetingMe(TestKit k, int east, int up) {
		k.onServer(s -> {
			var player = k.me(s);
			var ghast = net.minecraft.world.entity.EntityTypes.GHAST.create(s.overworld(), net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			ghast.setPos(player.getX() + east, player.getY() + up, player.getZ());
			ghast.setPersistenceRequired();
			s.overworld().addFreshEntity(ghast);
			ghast.setTarget(player);
		});
	}

	static int mobCount(TestKit k, EntityType<?> type) {
		return k.server.computeOnServer(s -> s.overworld().getEntities(type, e -> e.isAlive()).size());
	}

	/** ActionLog 現在有幾行(檔案還沒建立時是 0)，給 {@link #since} 當起點。 */
	static int mark(TestKit k) {
		try {
			var f = k.agent().log.file();
			return f != null && Files.exists(f) ? Files.readAllLines(f).size() : 0;
		} catch (java.io.IOException e) {
			throw new java.io.UncheckedIOException(e);
		}
	}

	static String since(TestKit k, int mark) {
		try {
			var f = k.agent().log.file();
			if (f == null || !Files.exists(f)) return "";
			List<String> lines = Files.readAllLines(f);
			// ActionLog 是 Gson 寫的 JSON：= < > & ' 會被跳脫
			return String.join("\n", lines.subList(Math.min(mark, lines.size()), lines.size()))
				.replace("\\u003d", "=").replace("\\u003c", "<").replace("\\u003e", ">").replace("\\u0026", "&").replace("\\u0027", "'");
		} catch (Exception e) {
			return "(log unreadable: " + e + ")";
		}
	}

	static boolean waitLog(TestKit k, int mark, String needle, int maxTicks) {
		for (int i = 0; i < maxTicks; i += 10) {
			if (since(k, mark).contains(needle)) return true;
			k.ctx.waitTicks(10);
		}
		return since(k, mark).contains(needle);
	}

	static void giveIronArmor(TestKit k) {
		giveArmor(k, "iron");
	}

	static void giveArmor(TestKit k, String material) {
		for (String part : List.of("helmet", "chestplate", "leggings", "boots")) {
			k.give("minecraft:" + material + "_" + part, 1);
		}
	}

	static boolean anyReflex(TestKit k) {
		return k.agent().reflexes.active() != null;
	}

	/** 離自己最近的骷髏或殭屍有幾格(沒有了回傳很大的數)。 */
	static double nearestGroupMob(TestKit k) {
		var me = k.ctx.computeOnClient(mc -> mc.player.position());
		return k.server.computeOnServer(s -> {
			double best = 1e9;
			for (var e : s.overworld().getEntities(EntityTypes.SKELETON, x -> x.isAlive())) best = Math.min(best, e.position().distanceTo(me));
			for (var e : s.overworld().getEntities(EntityTypes.ZOMBIE, x -> x.isAlive())) best = Math.min(best, e.position().distanceTo(me));
			return best;
		});
	}

	/** 舉劍盾、穿鑽石套打附近的怪；回傳開戰前的紀錄位置。 */
	static int gearUp(TestKit k, boolean shield) {
		k.difficulty("normal");
		giveArmor(k, "diamond");
		k.give("minecraft:diamond_sword", 1);
		if (shield) k.give("minecraft:shield", 1);
		return mark(k);
	}

	static void spawnStationaryArcher(ServerPlayer player, BlockPos pos) {
		var level = player.level();
		Skeleton archer = EntityTypes.SKELETON.create(level, EntitySpawnReason.COMMAND);
		check(archer != null, "應能生成骷髏射手");
		archer.setPos(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5);
		archer.setNoAi(true);
		archer.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.BOW));
		archer.setAggressive(true);
		level.addFreshEntity(archer);
	}
}
