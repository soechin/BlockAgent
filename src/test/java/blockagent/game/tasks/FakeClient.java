package blockagent.game.tasks;

import blockagent.mixin.FishingHookAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeMap;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.FishingHook;
import net.minecraft.world.food.FoodData;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 不進遊戲時給任務用的客戶端：任務、步驟、動作、所有權追蹤與規矩都是正式程式，照常讀 {@link Minecraft} 的世界與玩家、
 * 照常經 {@code mc.gameMode} 出手；這裡只提供它們背後的東西，不替任務做判斷。
 *
 * <p><b>支援的範圍</b>：
 * <ul>
 * <li>右鍵點方塊({@code useItemOn})：手上是鋤頭(把 {@code #turns_into_farmland} 且上面是空氣的方塊變成耕地，javap 26.3 {@code BlockTransformers})
 *     或方塊物品(放在點擊面旁邊那格的預設狀態，能不能留在那裡問原版的 {@code BlockState.canSurvive})；
 *     點的是柵欄門就開關它({@code FenceGateBlock.useWithoutItem} 兩端都會切換 {@code OPEN}，手上拿什麼都一樣)。</li>
 * <li>挖方塊({@code startDestroyBlock}、{@code continueDestroyBlock}、{@code stopDestroyBlock})與掉落物。</li>
 * <li>右鍵用手上的釣竿({@code useItem})：拋竿、浮標飛行與落水、咬鉤、收竿、漁獲進背包。</li>
 * <li>生物({@link #spawn}，走原版的建構式)、對牠按右鍵({@code interact})與打牠({@code attack})：伺服器怎麼反應由測試給
 *     ({@link #whenUsed}、{@link #whenAttacked})；生物不會自己動，要動由測試每個 tick 來移({@link #eachTick}、{@link #move})。</li>
 * <li>走路：測試指定幾個 tick 後到哪裡({@link #walkArrives})，或每格幾個 tick、走到離玩家最近的達標格({@link #ticksPerBlock})，不看中間有沒有路；
 *     找不到路({@link #noPath})與一直走卻到不了(都沒設定)也由測試決定。</li>
 * <li>箱子({@link #chest})：按右鍵後伺服器開畫面(原版的 {@code ChestMenu})，點格子照原版在客戶端先套用，
 *     伺服器可以不接受({@link #bounceClicks})；{@code closeContainer} 關畫面。</li>
 * <li>原地跳({@code jumpFromGround})：初速 0.42、重力 0.08、阻力 0.98，約 12 tick 落回原地；其他的移動都沒有物理。</li>
 * <li>區塊掃描({@code BlockScan})讀得到佈置的方塊。</li>
 * </ul>
 * 其他物品、箱子以外的容器與工作站都沒有；沒覆寫到的原版方法讀的是沒初始化的欄位(null、0、false)，結果不能信。
 *
 * <p><b>時序照原版</b>(javap 26.3)：
 * <ul>
 * <li>出手：{@code MultiPlayerGameMode.useItemOn} 不論本機有沒有預測出改變都送出封包，所以每一下都記在 {@link #sent}。
 *     預測出改變的格子記為「有預測」；通知所有權追蹤的條件照 {@code MultiPlayerGameModeMixin} 在 {@code useItemOn} 返回時的做法
 *     (那個 Mixin 出手前的規矩檢查這裡沒有，被規矩擋下的情境要進遊戲驗)。</li>
 * <li>{@link #serverDelay} 個 tick 後伺服器照<b>自己的世界</b>處理那一下，然後依序回送點擊格與 {@code clickedPos.relative(face)} 兩格
 *     ({@code ServerGamePacketListenerImpl.handleUseItemOn})，再送這一下的 ack(同一個 tick 的方塊更新之後)。</li>
 * <li>客戶端收到方塊更新：有預測的格子只記下伺服器的狀態、不套用，等 ack 才結算成最後收到的狀態(沒收到就是預測前的樣子)；
 *     沒有預測的格子立刻套用({@code ClientLevel.setServerVerifiedBlockState}、{@code handleBlockChangedAck})。
 *     兩種都在套用時經 {@code OwnershipTracker.onServerBlockState} 通知，與 {@code ClientLevelMixin} 相同。</li>
 * <li>背包不會自己同步：預測消耗的東西被伺服器拒絕後要不要回來，由測試用 {@link #give} 安排。</li>
 * <li>挖方塊照 {@code MultiPlayerGameMode}：進度每 tick 加 {@code BlockState.getDestroyProgress}(原版算的，含工具與是否站在地上)，
 *     滿 1 那一下客戶端預測方塊消失並送出停手，之後停 5 tick 才累積下一格；開挖當下進度就滿 1 的立刻挖掉。換格子或放開左鍵送出中止。
 *     出手前的規矩檢查與挖掉後通知所有權追蹤照 {@code MultiPlayerGameModeMixin}。停手那一下到伺服器時方塊才真的消失、
 *     生成掉落物(要正確工具才掉的方塊沒拿對就不掉)，再回送那一格與 ack；伺服器不驗挖得夠不夠久。</li>
 * <li>掉落物：出現時通知所有權追蹤({@code onEntityLoad})；出現 10 tick 後({@code ItemEntity.setDefaultPickUpDelay})玩家的包圍盒往外
 *     水平 1 格、上下 0.5 格碰到就進背包({@code Player.aiStep})，並通知 {@code onTakeItem}。掉落物直接落在正下方的地面，不會彈也不會滾。</li>
 * <li>對生物按右鍵：客戶端回傳原版 {@code Player.interactOn} 在客戶端算出的結果(例如拿剪刀點羊一律是 {@code CONSUME})，
 *     那一下 {@link #serverDelay} 個 tick 後到伺服器，執行測試給的反應。</li>
 * <li>釣竿：客戶端不預測，{@code Player.fishing} 只跟著伺服器的浮標出現與消失變({@code FishingRodItem.use} 只在伺服器端生成浮標與
 *     {@code retrieve}；客戶端由 {@code FishingHook.setOwner}、{@code onClientRemoval} 更新)。這一下 {@link #serverDelay} 個 tick 後到伺服器：
 *     沒有浮標就拋出，有就收回。浮標從眼睛的高度、往前 0.3 格出發，初速照 {@code FishingHook(Player, Level, int, int)}
 *     (方向 (−sin yaw, −tan pitch, cos yaw)，長度乘上 0.6/長度 + 0.5)，每 tick 先受重力 0.03 再移動、速度乘 0.92({@code FishingHook.tick})；
 *     進到水的那一格就停在那裡，撞到實心方塊停在前一個位置。原版初速有一點隨機({@code triangle(0.5, 0.0103365)})，這裡沒有。</li>
 * <li>咬鉤：浮標落水 {@link #biteAfter} 個 tick 後咬住 {@link #nibbleTicks} 個 tick，放掉後照同樣的間隔再來(原版的等待是隨機的，
 *     咬住 20–40 tick：{@code FishingHook.catchingFish})。咬住時收竿才有漁獲({@code retrieve} 看 {@code nibble > 0})，
 *     {@link #catchDelay} 個 tick 後進背包；釣竿不會磨損。</li>
 * </ul>
 *
 * <p>伺服器要不要接受由測試決定({@link #refuse}、{@link #ignore})；別的玩家改了世界用 {@link #serverSets}。
 * 原版的 {@code ClientLevel}、{@code LocalPlayer}、{@code MultiPlayerGameMode} 與 {@code Minecraft} 沒有連線建不出來，這裡略過建構式配置出實例。
 * 同一時間只能有一個：新的會取代舊的，測試結束時呼叫 {@link #release} 還原全域的 {@code Minecraft} 實例。
 */
public final class FakeClient {
	private static FakeClient active;
	private static Minecraft before;

	/** 伺服器收到一下操作到客戶端收到回送之間隔幾個 tick。 */
	public int serverDelay = 3;
	/** 方塊更新到了之後，ack 再晚幾個 tick 到(0 是同一個 tick，原版的常態)。 */
	public int ackDelay;
	/** 送往伺服器的操作，照送出的順序：{@code t<tick> use <item> on <x, y, z> <face>}。 */
	public final List<String> sent = new ArrayList<>();
	/** 浮標落水後幾個 tick 咬鉤；負數是一直不咬。 */
	public int biteAfter = -1;
	/** 咬住幾個 tick 後放掉(原版 20–40 隨機，取最短的)。 */
	public int nibbleTicks = 20;
	/** 咬住時收竿，漁獲幾個 tick 後進背包；負數是不會自己進來(被地形擋住)。量測 fish_reachable_shore 20 次：48 尾都是 9 tick。 */
	public int catchDelay = 9;
	/** 釣上來的東西。 */
	public Item catches = Items.COD;
	/** 導航收到目標後每走一格要幾個 tick；負數是走不到(除非用 {@link #walkArrives} 指定)。原版走路每 tick 約 0.216 格。 */
	public int ticksPerBlock = -1;
	/** 導航找不到路：收到目標的下一個 tick 就停下來，玩家不動。沒設這個也沒設走法時，導航一直在走卻到不了(中途卡住)。 */
	public boolean noPath;
	public final Minecraft mc;
	public final ClientLevel level;
	public final LocalPlayer player;
	private final TaskHarness harness;
	private final World serverLevel;
	private final Map<BlockPos, BlockState> client = new HashMap<>();
	private final Map<BlockPos, BlockState> server = new HashMap<>();
	/** 有預測、還沒被 ack 結算的格子。 */
	private final Map<BlockPos, Prediction> predicted = new HashMap<>();
	private final Set<BlockPos> refused = new HashSet<>();
	private final Set<BlockPos> ignored = new HashSet<>();
	private final List<Use> inFlight = new ArrayList<>();
	private final List<long[]> acks = new ArrayList<>();
	private final Inventory inventory;
	private int sequence;
	private int entityIds;
	/** 用釣竿的那幾下各自到伺服器的 tick。 */
	private final List<Long> rodUses = new ArrayList<>();
	/** 還在飛向玩家的漁獲各自進背包的 tick。 */
	private final List<Long> catchesInFlight = new ArrayList<>();
	private Hook hook;
	private Vec3 hookVelocity;
	/** 浮標落水的 tick；還在飛或停在地上是 -1。 */
	private long hookLanded = -1;
	private int navStarted;
	private long navStartedAt;
	private int walkTicks = -1;
	private Vec3 walkTo;
	private Vec3 walkGoal;
	private long walkGoalAt;
	/** 正在挖的那一格、累積的進度、挖掉一格後還要停幾個 tick。 */
	private BlockPos digging;
	private float digProgress;
	private int digDelay;
	private final Map<Block, ItemStack> loot = new HashMap<>();
	private final Map<Integer, java.util.function.Consumer<ItemStack>> usedEffects = new HashMap<>();
	private final List<EntityUse> entityUses = new ArrayList<>();
	private final Map<Integer, java.util.function.Consumer<ItemStack>> attackedEffects = new HashMap<>();
	private final List<Runnable> scripts = new ArrayList<>();
	private final Map<BlockPos, net.minecraft.world.SimpleContainer> chests = new HashMap<>();
	private final List<Bounce> bounces = new ArrayList<>();
	private int menuId;
	/** 伺服器不接受容器裡的點擊：每一下都在 {@link #serverDelay} tick 後被改回去。 */
	public boolean bounceClicks;
	private double jumpFrom;
	private double jumpSpeed;

	/** 對實體按右鍵的那一下：到伺服器的 tick、對象、送出當下手上的東西。 */
	private record EntityUse(long arrives, Entity target, ItemStack held, boolean attack) {}

	/** 送出去、伺服器還沒處理的一下：手上的東西照送出當下的樣子。 */
	private record Bounce(long arrives, Runnable restore) {}

	private record Use(long arrives, int sequence, BlockPos clicked, Direction face, ItemStack held, boolean breaking) {}

	/** 一格的預測：最後一次預測的序號，以及結算時要套用的狀態(最後收到的伺服器狀態，沒收到就是預測前的樣子)。 */
	private static final class Prediction {
		int sequence;
		BlockState settle;
	}

	public FakeClient(TaskHarness harness) {
		this.harness = harness;
		World world = blank(World.class);
		world.blocks = client;
		world.chunks = blank(Chunks.class);
		world.chunks.world = world;
		world.entities = new ArrayList<>();
		world.dice = net.minecraft.util.RandomSource.create(0);
		// 世界資料(難度普通、非極限、非超平坦)：生成怪物與算傷害時原版會問難度
		var data = new ClientLevel.ClientLevelData(net.minecraft.world.Difficulty.NORMAL, false, false);
		set(ClientLevel.class, world, "clientLevelData", data);
		set(Level.class, world, "levelData", data);
		serverLevel = blank(World.class);
		serverLevel.blocks = server;
		serverLevel.entities = new ArrayList<>();
		Body body = blank(Body.class);
		body.world = world;
		// 主手那一格讀的是背包選中的格子(原版玩家用的就是這個類別)
		EntityEquipment equipment = new net.minecraft.world.entity.player.PlayerEquipment(body);
		set(LivingEntity.class, body, "equipment", equipment);
		inventory = new Inventory(body, equipment);
		body.items = inventory;
		body.owner = this;
		set(Player.class, body, "inventory", inventory);
		set(LivingEntity.class, body, "activeEffects", new HashMap<>());
		set(Player.class, body, "abilities", new net.minecraft.world.entity.player.Abilities());
		set(LivingEntity.class, body, "attributes", new AttributeMap(Player.createAttributes().build()));
		set(Entity.class, body, "eyeHeight", 1.62f);
		set(Entity.class, body, "onGround", true);
		number(body);
		// 其餘還空著的欄位(同步資料、亂數、流體狀態、冷卻…)借一個走原版建構式的玩家的：玩家各層類別的欄位定義與 LocalPlayer 相同
		var twin = new net.minecraft.client.player.RemotePlayer(world, new com.mojang.authlib.GameProfile(java.util.UUID.randomUUID(), "test"));
		set(net.minecraft.network.syncher.SynchedEntityData.class, twin.getEntityData(), "entity", body);
		for (Class<?> layer = Player.class; layer != Object.class; layer = layer.getSuperclass()) borrow(layer, twin, body);
		var menu = new net.minecraft.world.inventory.InventoryMenu(inventory, true, body);
		set(Player.class, body, "inventoryMenu", menu);
		body.containerMenu = menu;
		Clicks clicks = blank(Clicks.class);
		clicks.owner = this;
		Net net = blank(Net.class);
		set(LocalPlayer.class, body, "connection", net);
		set(MultiPlayerGameMode.class, clicks, "connection", net);
		mc = blank(Minecraft.class);
		set(MultiPlayerGameMode.class, clicks, "minecraft", mc);
		mc.level = world;
		mc.player = body;
		mc.gameMode = clicks;
		level = world;
		player = body;
		standAt(0.5, 64, 0.5);
		if (active == null) before = (Minecraft) get(Minecraft.class, null, "instance");
		active = this;
		set(Minecraft.class, null, "instance", mc);
		harness.client = mc;
		harness.beforeTick = this::beforeTick;
	}

	/** 還原全域的 {@code Minecraft} 實例；用到 {@link FakeClient} 的測試在每個案例結束後呼叫。 */
	public static void release() {
		if (active == null) return;
		set(Minecraft.class, null, "instance", before);
		active = null;
		before = null;
	}

	// ---- 佈置 ----

	/** 開場的地形：客戶端與伺服器都有。 */
	public void block(BlockPos pos, Block block) {
		client.put(pos.immutable(), block.defaultBlockState());
		server.put(pos.immutable(), block.defaultBlockState());
	}

	/** 一片平地：{@code y} 那一層從 (x1, z1) 到 (x2, z2)。 */
	public void floor(int x1, int z1, int x2, int z2, int y, Block block) {
		for (BlockPos p : BlockPos.betweenClosed(x1, y, z1, x2, y, z2)) block(p, block);
	}

	/** 玩家站的位置(腳底)。 */
	public void standAt(double x, double y, double z) {
		set(Entity.class, player, "position", new Vec3(x, y, z));
		set(Entity.class, player, "blockPosition", BlockPos.containing(x, y, z));
		set(Entity.class, player, "bb", new AABB(x - 0.3, y, z - 0.3, x + 0.3, y + 1.8, z + 0.3));
	}

	/** 背包第 {@code slot} 格(0–8 是快捷列)變成這樣；開場佈置與伺服器同步背包都用它。 */
	public void give(int slot, Item item, int count) {
		inventory.setItem(slot, new ItemStack(item, count));
	}

	/** 伺服器同步背包：多了這些東西(先疊到同種的那一格，疊不下放進第一個空格)。 */
	public void receive(Item item, int count) {
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
			ItemStack at = inventory.getItem(i);
			if (at.is(item) && at.getCount() + count <= at.getMaxStackSize()) {
				at.grow(count);
				return;
			}
		}
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
			if (inventory.getItem(i).isEmpty()) {
				inventory.setItem(i, new ItemStack(item, count));
				return;
			}
		}
	}

	/** 導航每次收到目標，{@code ticks} 個 tick 後玩家就站到這個位置(腳底)、導航停下；沒設定就一直走不到。 */
	public void walkArrives(int ticks, double x, double y, double z) {
		walkTicks = ticks;
		walkTo = new Vec3(x, y, z);
	}

	/** 浮標現在在哪一格；沒有浮標回 null。 */
	public BlockPos bobber() {
		return hook == null ? null : hook.blockPosition();
	}

	public int count(Item item) {
		int n = 0;
		for (int i = 0; i < inventory.getContainerSize(); i++) {
			if (inventory.getItem(i).is(item)) n += inventory.getItem(i).getCount();
		}
		return n;
	}

	// ---- 伺服器 ----

	/** 伺服器拒絕之後點在這一格上的操作：自己的世界不改，照樣回送那兩格與 ack。 */
	public void refuse(BlockPos clicked) {
		refused.add(clicked.immutable());
	}

	/** 伺服器對點在這一格上的操作什麼都不回，也沒有 ack(伺服器卡住)。 */
	public void ignore(BlockPos clicked) {
		ignored.add(clicked.immutable());
	}

	/** 別的玩家或世界自己改了這一格：伺服器的世界立刻改變，更新在這個 tick 到客戶端。 */
	public void serverSets(BlockPos pos, BlockState state) {
		server.put(pos.immutable(), state);
		receive(pos.immutable());
	}

	public BlockState clientBlock(BlockPos pos) {
		return client.getOrDefault(pos, Blocks.AIR.defaultBlockState());
	}

	public BlockState serverBlock(BlockPos pos) {
		return server.getOrDefault(pos, Blocks.AIR.defaultBlockState());
	}

	private void beforeTick() {
		for (Use use : List.copyOf(inFlight)) {
			if (use.arrives() > harness.tick) continue;
			inFlight.remove(use);
			if (ignored.contains(use.clicked())) continue;
			if (use.breaking()) {
				if (!refused.contains(use.clicked())) serverBreaks(use.clicked(), use.held());
				receive(use.clicked());
				acks.add(new long[]{harness.tick + ackDelay, use.sequence()});
				continue;
			}
			if (chests.containsKey(use.clicked())) {
				if (!refused.contains(use.clicked())) open(chests.get(use.clicked()));
				acks.add(new long[]{harness.tick + ackDelay, use.sequence()});
				continue;
			}
			if (!refused.contains(use.clicked())) server.putAll(effect(serverLevel, use.held(), use.clicked(), use.face()));
			receive(use.clicked());
			receive(use.clicked().relative(use.face()));
			acks.add(new long[]{harness.tick + ackDelay, use.sequence()});
		}
		for (long[] ack : List.copyOf(acks)) {
			if (ack[0] > harness.tick) continue;
			acks.remove(ack);
			settle((int) ack[1]);
		}
		// 同一 tick 的幾下各存了一份點之前的樣子：倒著套用，最後留下的是最早那一份(伺服器的樣子)
		for (Bounce bounce : List.copyOf(bounces).reversed()) {
			if (bounce.arrives() > harness.tick) continue;
			bounces.remove(bounce);
			bounce.restore().run();
		}
		walk();
		tickJump();
		fish();
		tickEntityUses();
		scripts.forEach(Runnable::run);
		tickDrops();
		// 攻擊蓄力每 tick 加一(LivingEntity.tick)
		set(LivingEntity.class, player, "attackStrengthTicker", (int) get(LivingEntity.class, player, "attackStrengthTicker") + 1);
		harness.kit.tracker.tick(mc);
	}

	private void walk() {
		if (harness.nav.started != navStarted) {
			navStarted = harness.nav.started;
			navStartedAt = harness.tick;
		}
		if (!harness.nav.busy) return;
		if (noPath) {
			harness.nav.busy = false;
		} else if (walkTo != null) {
			if (harness.tick - navStartedAt < walkTicks) return;
			standAt(walkTo.x, walkTo.y, walkTo.z);
			harness.nav.busy = false;
		} else if (ticksPerBlock >= 0) {
			if (harness.tick == navStartedAt) {
				walkGoal = nearestReached(harness.nav.goal);
				walkGoalAt = walkGoal == null ? Long.MAX_VALUE : harness.tick + (long) Math.ceil(walkGoal.distanceTo(player.position()) * ticksPerBlock);
			}
			if (harness.tick < walkGoalAt) return;
			standAt(walkGoal.x, walkGoal.y, walkGoal.z);
			harness.nav.busy = false;
		}
	}

	/** 離玩家最近、算是到了目標、站得住(腳和頭是空的、腳下不是空的)的那一格的腳底中心；16 格內沒有回 null。不看中間有沒有路。 */
	private Vec3 nearestReached(blockagent.core.nav.Goal goal) {
		BlockPos feet = player.blockPosition();
		BlockPos best = null;
		for (BlockPos at : BlockPos.betweenClosed(feet.offset(-16, -16, -16), feet.offset(16, 16, 16))) {
			if (!goal.reached(at.getX(), at.getY(), at.getZ())) continue;
			if (!clientBlock(at).isAir() || !clientBlock(at.above()).isAir() || clientBlock(at.below()).isAir()) continue;
			if (best == null || at.distSqr(feet) < best.distSqr(feet)) best = at.immutable();
		}
		return best == null ? null : Vec3.atBottomCenterOf(best);
	}

	// ---- 挖方塊 ----

	/** 伺服器挖掉這種方塊時掉什麼；沒設定的掉方塊自己的物品。 */
	public void drops(Block block, Item item, int count) {
		loot.put(block, new ItemStack(item, count));
	}

	/** 地上的掉落物各在哪一格。 */
	public List<BlockPos> dropsOnGround() {
		return ((World) level).entities.stream().filter(e -> e instanceof Drop).map(Entity::blockPosition).toList();
	}

	/** 照 {@code MultiPlayerGameModeMixin}：規矩不准挖就回報並擋下。 */
	private boolean denyBreak(BlockPos pos) {
		var guard = harness.kit.guard;
		if (!guard.active()) return false;
		if (!harness.runner.policy().mayBreak().test(pos)) return true;
		var verdict = guard.canBreak(level, pos);
		if (verdict.allowed()) return false;
		guard.reportBlocked("break_block", verdict);
		return true;
	}

	private boolean startBreak(BlockPos pos) {
		if (denyBreak(pos)) return false;
		if (digging != null && !digging.equals(pos)) sent.add("t" + harness.tick + " abort_break " + digging.toShortString());
		BlockState at = clientBlock(pos);
		sent.add("t" + harness.tick + " start_break " + pos.toShortString());
		if (!at.isAir() && at.getDestroyProgress(player, level, pos) >= 1) {
			digging = null;
			breakNow(pos, false);
		} else {
			digging = pos.immutable();
			digProgress = 0;
		}
		return true;
	}

	private boolean continueBreak(BlockPos pos) {
		if (denyBreak(pos)) {
			stopBreak();
			return false;
		}
		if (digDelay > 0) {
			digDelay--;
			return true;
		}
		if (!pos.equals(digging)) return startBreak(pos);
		BlockState at = clientBlock(pos);
		if (at.isAir()) {
			digging = null;
			return false;
		}
		digProgress += at.getDestroyProgress(player, level, pos);
		if (digProgress >= 1) {
			digging = null;
			digProgress = 0;
			digDelay = 5;
			breakNow(pos, true);
		}
		return true;
	}

	private void stopBreak() {
		if (digging == null) return;
		sent.add("t" + harness.tick + " abort_break " + digging.toShortString());
		digging = null;
		digProgress = 0;
	}

	/** 客戶端預測這一格被挖掉，並把那一下送給伺服器({@code destroyBlock} 加上 Mixin 在它返回時通知所有權追蹤)。 */
	private void breakNow(BlockPos pos, boolean stop) {
		BlockPos at = pos.immutable();
		BlockState before = clientBlock(at);
		int seq = ++sequence;
		if (stop) sent.add("t" + harness.tick + " stop_break " + at.toShortString());
		inFlight.add(new Use(harness.tick + serverDelay, seq, at, Direction.UP, inventory.getSelectedItem().copy(), true));
		Prediction pending = predicted.computeIfAbsent(at, _ -> new Prediction());
		if (pending.settle == null) pending.settle = before;
		pending.sequence = seq;
		client.put(at, before.getFluidState().createLegacyBlock());
		harness.kit.tracker.onSelfBroke(at, before);
	}

	private void serverBreaks(BlockPos pos, ItemStack held) {
		BlockState before = serverBlock(pos);
		if (before.isAir()) return;
		server.put(pos, before.getFluidState().createLegacyBlock());
		if (before.requiresCorrectToolForDrops() && !held.isCorrectToolForDrops(before)) return;
		ItemStack stack = loot.containsKey(before.getBlock()) ? loot.get(before.getBlock()).copy() : new ItemStack(before.getBlock().asItem());
		if (stack.isEmpty()) return;
		dropAt(stack, pos);
	}

	/** 伺服器在這一格生成掉落物：落在正下方第一個不是空氣的方塊上，客戶端同一 tick 看到。 */
	public void dropAt(ItemStack stack, BlockPos pos) {
		Drop drop = blank(Drop.class);
		drop.stack = stack;
		drop.born = harness.tick;
		number(drop);
		set(Entity.class, drop, "onGround", true);
		BlockPos rest = pos;
		while (rest.getY() > level.getMinY() && serverBlock(rest.below()).isAir()) rest = rest.below();
		Vec3 center = Vec3.atBottomCenterOf(rest);
		set(Entity.class, drop, "position", center);
		set(Entity.class, drop, "blockPosition", rest);
		set(Entity.class, drop, "bb", new AABB(center.x - 0.125, center.y, center.z - 0.125, center.x + 0.125, center.y + 0.25, center.z + 0.125));
		appear(drop);
	}

	/** 伺服器生成一隻這種生物(走原版的建構式，狀態之後用原版的方法改)，客戶端同一 tick 看到。 */
	public <T extends Entity> T spawn(EntityType<T> type, double x, double y, double z) {
		T entity = type.create(level, net.minecraft.world.entity.EntitySpawnReason.LOAD);
		number(entity);
		entity.setPos(x, y, z);
		appear(entity);
		return entity;
	}

	/** 對這隻生物按右鍵的那一下到伺服器時要發生什麼(參數是送出當下手上的東西)；沒設定就什麼都不發生。 */
	public void whenUsed(Entity target, java.util.function.Consumer<ItemStack> effect) {
		usedEffects.put(target.getId(), effect);
	}

	/** 在這一格放一個箱子，回傳它的 27 格內容(伺服器與客戶端看同一份)。對它按右鍵，伺服器收到時開畫面；{@link #refuse} 的箱子打不開。 */
	public net.minecraft.world.SimpleContainer chest(BlockPos pos) {
		block(pos, Blocks.CHEST);
		net.minecraft.world.SimpleContainer contents = new net.minecraft.world.SimpleContainer(27);
		chests.put(pos.immutable(), contents);
		return contents;
	}

	/** 打這隻生物的那一下到伺服器時要發生什麼(參數是送出當下手上的東西)；沒設定就什麼都不發生。 */
	public void whenAttacked(Entity target, java.util.function.Consumer<ItemStack> effect) {
		attackedEffects.put(target.getId(), effect);
	}

	/** 每個 tick 伺服器處理完玩家的操作之後要做的事(例如照劇本移動生物)。 */
	public void eachTick(Runnable script) {
		scripts.add(script);
	}

	/** 伺服器把這個實體移到這裡(腳底)，客戶端同一 tick 看到。生物不會自己動，要動由測試每個 tick 來移。 */
	public void move(Entity entity, double x, double y, double z) {
		entity.setPos(x, y, z);
	}

	/** 伺服器移除這個實體。 */
	public void remove(Entity entity) {
		((World) level).entities.remove(entity);
		entity.setRemoved(Entity.RemovalReason.DISCARDED);
	}

	/** 客戶端收到新實體：照 {@code ClientLevelMixin} 通知所有權追蹤。 */
	private void appear(Entity entity) {
		((World) level).entities.add(entity);
		harness.kit.tracker.onEntityLoad(entity);
	}

	private InteractionResult interact(Entity target) {
		ItemStack held = inventory.getSelectedItem().copy();
		sent.add("t" + harness.tick + " interact " + EntityType.getKey(target.getType()).getPath() + " with " + blockagent.game.Inv.id(held));
		entityUses.add(new EntityUse(harness.tick + serverDelay, target, held, false));
		return player.interactOn(target, InteractionHand.MAIN_HAND, target.position());
	}

	/** 照 {@code MultiPlayerGameMode.attack}：送出攻擊，蓄力歸零({@code Player.attack} 結尾的 {@code resetAttackStrengthTicker})。 */
	private void attack(Entity target) {
		ItemStack held = inventory.getSelectedItem().copy();
		sent.add("t" + harness.tick + " attack " + EntityType.getKey(target.getType()).getPath() + " with " + blockagent.game.Inv.id(held));
		entityUses.add(new EntityUse(harness.tick + serverDelay, target, held, true));
		set(LivingEntity.class, player, "attackStrengthTicker", 0);
	}

	/** 伺服器開箱：開畫面與內容同一個 tick 到客戶端。 */
	private void open(net.minecraft.world.SimpleContainer chest) {
		var menu = net.minecraft.world.inventory.ChestMenu.threeRows(++menuId, inventory, chest);
		// 內容封包帶的狀態編號(ClientboundContainerSetContentPacket)：不是 0 才代表內容到了
		List<ItemStack> items = new ArrayList<>();
		for (var each : menu.slots) items.add(each.getItem());
		menu.initializeContents(1, items, ItemStack.EMPTY);
		player.containerMenu = menu;
	}

	/**
	 * 點容器的一格：照原版在客戶端先套用({@code MultiPlayerGameMode.handleContainerInput} 呼叫 {@code menu.clicked})。
	 * 設了 {@link #bounceClicks} 時伺服器不接受，{@link #serverDelay} tick 後把箱子、背包與游標改回點之前的樣子。
	 */
	private void click(int slot, int button, net.minecraft.world.inventory.ContainerInput type) {
		var menu = player.containerMenu;
		sent.add("t" + harness.tick + " click slot " + slot + " button " + button + " " + type);
		if (bounceClicks) {
			List<ItemStack> before = new ArrayList<>();
			for (var each : menu.slots) before.add(each.getItem().copy());
			ItemStack carried = menu.getCarried().copy();
			bounces.add(new Bounce(harness.tick + serverDelay, () -> {
				// 伺服器重送整個畫面的內容，狀態編號跟著換(ClientboundContainerSetContentPacket)
				menu.initializeContents(menu.getStateId() + 1, before.stream().map(ItemStack::copy).toList(), carried.copy());
			}));
		}
		menu.clicked(slot, button, type, player);
	}

	private void closeMenu() {
		sent.add("t" + harness.tick + " close");
		player.containerMenu.removed(player);
		player.containerMenu = player.inventoryMenu;
	}

	private void jump() {
		jumpFrom = player.getY();
		jumpSpeed = 0.42;
		set(Entity.class, player, "onGround", false);
	}

	/** 跳起來之後照 {@code LivingEntity.travel}：每 tick 先移動，再減重力 0.08、乘 0.98；往下掉的距離累積成 {@code fallDistance}，回到起跳的高度就落地。 */
	private void tickJump() {
		if (player.onGround()) return;
		double y = player.getY() + jumpSpeed;
		if (jumpSpeed < 0) player.fallDistance -= jumpSpeed;
		jumpSpeed = (jumpSpeed - 0.08) * 0.98;
		if (y <= jumpFrom) {
			y = jumpFrom;
			player.fallDistance = 0;
			set(Entity.class, player, "onGround", true);
		}
		standAt(player.getX(), y, player.getZ());
	}

	private void tickEntityUses() {
		for (EntityUse use : List.copyOf(entityUses)) {
			if (use.arrives() > harness.tick) continue;
			entityUses.remove(use);
			var effect = (use.attack() ? attackedEffects : usedEffects).get(use.target().getId());
			if (effect != null && use.target().isAlive()) effect.accept(use.held());
		}
	}

	/** 掉落物出現 10 tick 後，玩家的包圍盒往外水平 1 格、上下 0.5 格碰到就撿起來。 */
	private void tickDrops() {
		List<Entity> all = ((World) level).entities;
		AABB touch = player.getBoundingBox().inflate(1, 0.5, 1);
		for (Entity e : List.copyOf(all)) {
			if (!(e instanceof Drop drop)) continue;
			drop.tickCount = (int) (harness.tick - drop.born);
			if (drop.tickCount < 10 || !touch.intersects(drop.getBoundingBox())) continue;
			harness.kit.tracker.onTakeItem(drop.getId(), player.getId(), drop.stack.getCount());
			all.remove(drop);
			set(Entity.class, drop, "removalReason", Entity.RemovalReason.DISCARDED);
			receive(drop.stack.getItem(), drop.stack.getCount());
		}
	}

	/** 伺服器這一 tick 的釣魚：浮標先動，再處理到達的那幾下，最後把飛到的漁獲放進背包。 */
	private void fish() {
		if (hook != null) tickHook();
		for (Long arrives : List.copyOf(rodUses)) {
			if (arrives > harness.tick) continue;
			rodUses.remove(arrives);
			if (hook == null) cast();
			else reel();
		}
		for (Long arrives : List.copyOf(catchesInFlight)) {
			if (arrives > harness.tick) continue;
			catchesInFlight.remove(arrives);
			receive(catches, 1);
		}
	}

	private void cast() {
		double yaw = Math.toRadians(player.getYRot()), pitch = Math.toRadians(player.getXRot());
		Vec3 heading = new Vec3(-Math.sin(yaw), Math.clamp(-Math.tan(pitch), -5, 5), Math.cos(yaw));
		hook = blank(Hook.class);
		number(hook);
		hookVelocity = heading.scale(0.6 / heading.length() + 0.5);
		hookLanded = -1;
		moveHook(new Vec3(player.getX() - Math.sin(yaw) * 0.3, player.getEyeY(), player.getZ() + Math.cos(yaw) * 0.3));
		player.fishing = hook;
	}

	private void reel() {
		if (hook.bitten && catchDelay >= 0) catchesInFlight.add(harness.tick + catchDelay);
		hook = null;
		player.fishing = null;
	}

	private void tickHook() {
		if (hookLanded >= 0) {
			long cycle = (harness.tick - hookLanded) % (biteAfter + nibbleTicks);
			hook.bitten = biteAfter >= 0 && cycle >= biteAfter;
			return;
		}
		if (hookVelocity == null) return;
		hookVelocity = hookVelocity.add(0, -0.03, 0);
		Vec3 next = hook.position().add(hookVelocity);
		BlockState into = serverBlock(BlockPos.containing(next));
		if (!into.getFluidState().isEmpty()) {
			moveHook(next);
			hookLanded = harness.tick;
		} else if (into.isAir()) {
			moveHook(next);
			hookVelocity = hookVelocity.scale(0.92);
		} else {
			hookVelocity = null;
		}
	}

	/** 略過建構式的實體沒有編號，原版讀編號時會丟例外。 */
	private void number(Entity entity) {
		entity.setId(++entityIds);
	}

	private void moveHook(Vec3 to) {
		set(Entity.class, hook, "position", to);
		set(Entity.class, hook, "blockPosition", BlockPos.containing(to));
	}

	private InteractionResult useItem() {
		ItemStack held = inventory.getSelectedItem();
		sent.add("t" + harness.tick + " use " + blockagent.game.Inv.id(held));
		if (!held.is(Items.FISHING_ROD)) return InteractionResult.PASS;
		rodUses.add(harness.tick + serverDelay);
		return InteractionResult.SUCCESS;
	}

	/** 客戶端收到伺服器送來這一格現在的狀態。 */
	private void receive(BlockPos pos) {
		BlockState state = serverBlock(pos);
		Prediction pending = predicted.get(pos);
		if (pending != null) {
			pending.settle = state;
			return;
		}
		apply(pos, state);
	}

	/** ack 到了：序號不超過它的預測結算成最後收到的伺服器狀態。 */
	private void settle(int upTo) {
		for (BlockPos pos : List.copyOf(predicted.keySet())) {
			Prediction p = predicted.get(pos);
			if (p.sequence > upTo) continue;
			predicted.remove(pos);
			apply(pos, p.settle);
		}
		harness.kit.tracker.onBlockChangedAck(level, upTo);
	}

	private void apply(BlockPos pos, BlockState state) {
		client.put(pos, state);
		harness.kit.tracker.onServerBlockState(level, pos, state);
	}

	/** 這一下在 {@code world} 裡會改變哪些格子(客戶端預測與伺服器處理用同一套規則，各看各的世界)。 */
	private static Map<BlockPos, BlockState> effect(World world, ItemStack held, BlockPos pos, Direction face) {
		BlockState at = world.getBlockState(pos);
		if (at.getBlock() instanceof net.minecraft.world.level.block.FenceGateBlock) {
			return Map.of(pos, at.cycle(net.minecraft.world.level.block.FenceGateBlock.OPEN));
		}
		if (held.is(ItemTags.HOES)) {
			boolean tills = face != Direction.DOWN && at.is(BlockTags.TURNS_INTO_FARMLAND) && world.getBlockState(pos.above()).isAir();
			return tills ? Map.of(pos, Blocks.FARMLAND.defaultBlockState()) : Map.of();
		}
		if (held.getItem() instanceof BlockItem item) {
			BlockPos target = pos.relative(face);
			BlockState placed = item.getBlock().defaultBlockState();
			return world.getBlockState(target).canBeReplaced() && placed.canSurvive(world, target) ? Map.of(target, placed) : Map.of();
		}
		return Map.of();
	}

	private InteractionResult useItemOn(BlockHitResult hit) {
		ItemStack held = inventory.getSelectedItem();
		BlockPos pos = hit.getBlockPos().immutable();
		Direction face = hit.getDirection();
		BlockState at = clientBlock(pos);
		int seq = ++sequence;
		sent.add("t" + harness.tick + " use " + blockagent.game.Inv.id(held) + " on " + pos.toShortString() + " " + face);
		inFlight.add(new Use(harness.tick + serverDelay, seq, pos, face, held.copy(), false));
		// 箱子在客戶端只回報這一下有效，畫面由伺服器開(javap 26.3 ChestBlock.useWithoutItem：level 不是 ServerLevel 就回 SUCCESS)
		if (chests.containsKey(pos)) return InteractionResult.SUCCESS;
		Map<BlockPos, BlockState> change = effect((World) level, held, pos, face);
		if (change.isEmpty()) return InteractionResult.PASS;
		// 工具把方塊變成別的：原本是天然或自己的，變完才算自己的；放出來的方塊都算
		boolean placing = held.getItem() instanceof BlockItem && !change.containsKey(pos);
		boolean owned = placing || harness.kit.guard.isNatural(at) || harness.kit.guard.isOwned(level, pos, at);
		if (placing) held.shrink(1);
		change.forEach((p, state) -> {
			Prediction pending = predicted.computeIfAbsent(p, _ -> new Prediction());
			if (pending.settle == null) pending.settle = clientBlock(p);
			pending.sequence = seq;
			client.put(p, state);
			if (owned) harness.kit.tracker.onPlaceAttempt(p, state);
		});
		return InteractionResult.SUCCESS;
	}

	// ---- 略過建構式的原版類別 ----

	@SuppressWarnings("unchecked")
	private static <T> T blank(Class<T> type) {
		try {
			Class<?> unsafe = Class.forName("sun.misc.Unsafe");
			var field = unsafe.getDeclaredField("theUnsafe");
			field.setAccessible(true);
			return (T) unsafe.getMethod("allocateInstance", Class.class).invoke(field.get(null), type);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	/** {@code to} 在這一層類別裡還是 null 的物件欄位，填上 {@code from} 的。 */
	private static void borrow(Class<?> layer, Object from, Object to) {
		try {
			for (var field : layer.getDeclaredFields()) {
				if (java.lang.reflect.Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) continue;
				field.setAccessible(true);
				if (field.get(to) == null && field.get(from) != null) field.set(to, field.get(from));
			}
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	private static Object get(Class<?> owner, Object target, String name) {
		try {
			var field = owner.getDeclaredField(name);
			field.setAccessible(true);
			return field.get(target);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	private static void set(Class<?> owner, Object target, String name, Object value) {
		try {
			var field = owner.getDeclaredField(name);
			field.setAccessible(true);
			field.set(target, value);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	private static class World extends ClientLevel {
		Map<BlockPos, BlockState> blocks;
		Chunks chunks;
		List<Entity> entities;
		/** 固定種子：原版建構式要的亂數(例如生物的初始朝向)每次都一樣。 */
		net.minecraft.util.RandomSource dice;

		@Override
		public Iterable<Entity> entitiesForRendering() {
			return entities;
		}

		@Override
		public net.minecraft.world.flag.FeatureFlagSet enabledFeatures() {
			return net.minecraft.world.flag.FeatureFlags.DEFAULT_FLAGS;
		}

		@Override
		public net.minecraft.util.RandomSource getRandom() {
			return dice;
		}

		@Override
		public Entity getEntity(int id) {
			for (Entity e : entities) if (e.getId() == id) return e;
			return null;
		}

		@Override
		public ClientChunkCache getChunkSource() {
			return chunks;
		}

		World() {
			super(null, null, null, null, 0, 0, null, false, 0, 0);
		}

		@Override
		public BlockState getBlockState(BlockPos pos) {
			return blocks.getOrDefault(pos, Blocks.AIR.defaultBlockState());
		}

		@Override
		public FluidState getFluidState(BlockPos pos) {
			return getBlockState(pos).getFluidState();
		}

		@Override
		public ResourceKey<Level> dimension() {
			return Level.OVERWORLD;
		}

		@Override
		public boolean isClientSide() {
			return true;
		}

		@Override
		public boolean isLoaded(BlockPos pos) {
			return true;
		}

		@Override
		public int getMinY() {
			return -64;
		}

		@Override
		public int getHeight() {
			return 384;
		}

		@Override
		public int getRawBrightness(BlockPos pos, int darkening) {
			return 15;
		}

		@Override
		public long getOverworldClockTime() {
			return 1000;
		}

		@Override
		public List<Entity> getEntities(Entity except, AABB box, Predicate<? super Entity> keep) {
			return entities.stream().filter(e -> e != except && e.getBoundingBox().intersects(box) && keep.test(e)).toList();
		}

		@Override
		public <T extends Entity> List<T> getEntities(EntityTypeTest<Entity, T> type, AABB box, Predicate<? super T> keep) {
			List<T> found = new ArrayList<>();
			for (Entity e : entities) {
				T cast = type.tryCast(e);
				if (cast != null && e.getBoundingBox().intersects(box) && keep.test(cast)) found.add(cast);
			}
			return found;
		}
	}

	/** 每個區塊都算載入了，內容照佈置的方塊。 */
	private static class Chunks extends ClientChunkCache {
		World world;

		Chunks() {
			super(null, 0);
		}

		@Override
		public LevelChunk getChunk(int x, int z, net.minecraft.world.level.chunk.status.ChunkStatus status, boolean create) {
			return getChunkNow(x, z);
		}

		@Override
		public LevelChunk getChunkNow(int x, int z) {
			Column column = blank(Column.class);
			column.world = world;
			column.cornerX = x << 4;
			column.cornerZ = z << 4;
			column.parts = new LevelChunkSection[world.getHeight() >> 4];
			for (int i = 0; i < column.parts.length; i++) {
				Part part = blank(Part.class);
				part.world = world;
				part.corner = new BlockPos(x << 4, world.getMinY() + (i << 4), z << 4);
				column.parts[i] = part;
			}
			return column;
		}
	}

	private static class Column extends LevelChunk {
		LevelChunkSection[] parts;
		World world;
		int cornerX;
		int cornerZ;

		/**
		 * 這一柱最高的非空氣方塊的高度(javap 26.3 {@code ChunkAccess.getHeight} 回 {@code getFirstAvailable - 1}，{@code Level.getHeight} 再加一)；
		 * 各種高度圖在佈置出來的小場地上沒有差別，整柱是空的回最低高度減一。
		 */
		@Override
		public int getHeight(net.minecraft.world.level.levelgen.Heightmap.Types type, int x, int z) {
			int top = world.getMinY() - 1;
			for (BlockPos p : world.blocks.keySet()) {
				if (p.getX() == cornerX + (x & 15) && p.getZ() == cornerZ + (z & 15) && p.getY() > top && !world.blocks.get(p).isAir()) top = p.getY();
			}
			return top;
		}

		Column() {
			super((Level) null, (net.minecraft.world.level.ChunkPos) null);
		}

		@Override
		public LevelChunkSection[] getSections() {
			return parts;
		}

		@Override
		public int getMinSectionY() {
			return -4;
		}
	}

	/** 一個 16 格見方的區段：不建調色盤，每格直接問世界。 */
	private static class Part extends LevelChunkSection {
		World world;
		BlockPos corner;

		Part() {
			super((PalettedContainerFactory) null);
		}

		@Override
		public BlockState getBlockState(int x, int y, int z) {
			return world.getBlockState(corner.offset(x, y, z));
		}

		@Override
		public boolean hasOnlyAir() {
			return false;
		}

		@Override
		public boolean maybeHas(Predicate<BlockState> wanted) {
			return true;
		}
	}

	/** 地上的掉落物：出現時就落在被挖掉那一格正下方第一個不是空氣的方塊上，之後不會動。 */
	private static class Drop extends ItemEntity {
		ItemStack stack;
		long born;

		Drop() {
			super((EntityType<? extends ItemEntity>) null, (Level) null);
		}

		@Override
		public ItemStack getItem() {
			return stack;
		}
	}

	/** 浮標：位置由 {@link FakeClient#tickHook} 決定；咬鉤與否走正式程式讀的那個介面(遊戲裡由 Mixin 接到 {@code biting} 欄位)。 */
	private static class Hook extends FishingHook implements FishingHookAccessor {
		boolean bitten;

		Hook() {
			super((EntityType<? extends FishingHook>) null, (Level) null);
		}

		@Override
		public boolean blockagent$isBiting() {
			return bitten;
		}
	}

	private static class Body extends LocalPlayer {
		World world;
		Inventory items;
		FakeClient owner;

		Body() {
			super(null, null, null, null, null, null, false, null, null);
		}

		@Override
		public Level level() {
			return world;
		}

		@Override
		public Inventory getInventory() {
			return items;
		}

		@Override
		public ItemStack getMainHandItem() {
			return items.getSelectedItem();
		}

		@Override
		public ItemStack getOffhandItem() {
			return ItemStack.EMPTY;
		}

		@Override
		public float getHealth() {
			return 20;
		}

		@Override
		public FoodData getFoodData() {
			return new FoodData();
		}

		@Override
		public boolean swing(InteractionHand hand, SwingAnimation how, boolean send) {
			return true;
		}

		/** 眼睛所在那一格的流體(原版看的是眼睛高度有沒有低於液面，這裡整格都算)。 */
		@Override
		public boolean isEyeInFluid(net.minecraft.tags.TagKey<net.minecraft.world.level.material.Fluid> fluid) {
			return world.getFluidState(BlockPos.containing(getEyePosition())).is(fluid);
		}

		/** 原版在這裡通知新手教學，需要真的 Minecraft。 */
		@Override
		public void updateTutorialInventoryAction(ItemStack carried, ItemStack clicked, net.minecraft.world.inventory.ClickAction action) {
		}

		@Override
		public void closeContainer() {
			owner.closeMenu();
		}

		/** 原地跳：之後每個 tick 的高度由 {@link FakeClient#tickJump} 算。 */
		@Override
		public void jumpFromGround() {
			if (onGround()) owner.jump();
		}

		/** 原版問的是連線的玩家名單；這裡固定是生存模式。 */
		@Override
		public boolean isSpectator() {
			return false;
		}

		@Override
		public boolean isCreative() {
			return false;
		}

		/** 原版讀的是鍵盤輸入；視線檢查({@code CollisionContext.of})會問。 */
		@Override
		public boolean isShiftKeyDown() {
			return false;
		}
	}

	/** 連線：原版自己送的封包(換快捷列格子、轉頭)收下不處理；會改變世界的操作都走 {@link Clicks}。 */
	private static class Net extends net.minecraft.client.multiplayer.ClientPacketListener {
		Net() {
			super(null, null, null);
		}

		@Override
		public void send(net.minecraft.network.protocol.Packet<?> packet) {
		}
	}

	private static class Clicks extends MultiPlayerGameMode {
		FakeClient owner;

		Clicks() {
			super(null, null);
		}

		@Override
		public InteractionResult useItemOn(LocalPlayer p, InteractionHand hand, BlockHitResult hit) {
			return owner.useItemOn(hit);
		}

		@Override
		public InteractionResult useItem(Player p, InteractionHand hand) {
			return owner.useItem();
		}

		@Override
		public InteractionResult interact(Player p, Entity target, net.minecraft.world.phys.EntityHitResult hit, InteractionHand hand) {
			return owner.interact(target);
		}

		@Override
		public void handleContainerInput(int containerId, int slot, int button, net.minecraft.world.inventory.ContainerInput type, Player p) {
			owner.click(slot, button, type);
		}

		@Override
		public void attack(Player p, Entity target) {
			owner.attack(target);
		}

		@Override
		public boolean startDestroyBlock(BlockPos pos, Direction face) {
			return owner.startBreak(pos);
		}

		@Override
		public boolean continueDestroyBlock(BlockPos pos, Direction face) {
			return owner.continueBreak(pos);
		}

		@Override
		public void stopDestroyBlock() {
			owner.stopBreak();
		}
	}
}
