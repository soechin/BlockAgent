package blockagent.fake;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemUtils;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.BlockHitResult;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static blockagent.fake.Blank.blank;

/** {@link FakeClient} 的方塊：客戶端與伺服器各一份世界、右鍵點方塊與挖方塊的預測、伺服器的處理與回送、ack 結算。時序的依據見 {@link FakeClient}。 */
final class FakeBlocks {
	private final FakeClient c;

	final Map<BlockPos, BlockState> client = new HashMap<>();
	private final Map<BlockPos, BlockState> server = new HashMap<>();
	/** 有預測、還沒被 ack 結算的格子。 */
	private final Map<BlockPos, Prediction> predicted = new HashMap<>();
	private final Set<BlockPos> refused = new HashSet<>();
	/** 伺服器不接受拿著這種東西對方塊按右鍵(桶子另有開關)。 */
	private java.util.function.Predicate<ItemStack> refusedHeld = _ -> false;
	private final Set<BlockPos> ignored = new HashSet<>();
	/** 伺服器落後時挖的格子與晚幾個 tick 才挖掉(見 {@link #delaysDestroy})。 */
	private final Map<BlockPos, Integer> lagging = new HashMap<>();
	/** 停手那一下已經 ack、伺服器還沒挖掉的格子：哪一格、挖的時候手上拿什麼、哪個 tick 挖掉。 */
	private record Delayed(BlockPos pos, ItemStack held, long due) {}
	private final List<Delayed> delayed = new ArrayList<>();
	private final Map<BlockPos, Long> plateHoldUntil = new HashMap<>();
	private final List<Use> inFlight = new ArrayList<>();
	private final List<long[]> acks = new ArrayList<>();
	private int sequence;
	/** 上一次裝水被伺服器拒絕：伺服器上的桶子還是空的，客戶端手上那桶水只是預測。 */
	private boolean unfilled;
	/** 正在挖的那一格、累積的進度、挖掉一格後還要停幾個 tick。 */
	private BlockPos digging;
	private float digProgress;
	private int digDelay;
	private final Map<Block, ItemStack> loot = new HashMap<>();
	final FakeWorld serverLevel;

	/** 送出去、伺服器還沒處理的一下：手上的東西照送出當下的樣子；{@code bucket} 是對著視線用桶子({@code useItem})，點到的格子是客戶端算的。 */
	/** {@code shaped}：客戶端點下去時照視角算好的放置狀態(只有樓梯，見 {@link #shaped})，伺服器照同一個狀態放；其餘為 null。 */
	private record Use(long arrives, int sequence, BlockPos clicked, Direction face, ItemStack held, boolean breaking, boolean bucket, BlockState shaped, Direction facing) {}

	/** 一格的預測：最後一次預測的序號，以及結算時要套用的狀態(最後收到的伺服器狀態，沒收到就是預測前的樣子)。 */
	private static final class Prediction {
		int sequence;
		BlockState settle;
	}

	FakeBlocks(FakeClient c) {
		this.c = c;
		serverLevel = blank(FakeWorld.class);
		serverLevel.blocks = server;
		serverLevel.entities = new ArrayList<>();
		serverLevel.dice = net.minecraft.util.RandomSource.create(0);
		serverLevel.blockEntities = new HashMap<>();
		serverLevel.changed = this::receive;
	}

	/** 開場的地形：客戶端與伺服器都有。 */
	public void block(BlockPos pos, Block block) {
		block(pos, block.defaultBlockState());
	}

	public void block(BlockPos pos, BlockState state) {
		client.put(pos.immutable(), state);
		server.put(pos.immutable(), state);
	}

	/** 伺服器拒絕之後點在這一格上的操作：自己的世界不改，照樣回送那兩格與 ack。 */
	public void refuse(BlockPos clicked) {
		refused.add(clicked.immutable());
	}

	/** 撤銷 {@link #refuse}：伺服器之後處理到的、點在這一格上的操作照常接受。 */
	public void allow(BlockPos clicked) {
		refused.remove(clicked.immutable());
	}

	/** 伺服器對點在這一格上的操作什麼都不回，也沒有 ack(伺服器卡住)。 */
	public void ignore(BlockPos clicked) {
		ignored.add(clicked.immutable());
	}

	/** 挖這一格時伺服器落後：停手那一下照樣 ack、方塊先留著，{@code ticks} 個 tick 後才挖掉並回送。 */
	public void delaysDestroy(BlockPos clicked, int ticks) {
		lagging.put(clicked.immutable(), ticks);
	}

	/** 伺服器拒絕之後拿著這種東西對方塊按的右鍵：自己的世界不改，照樣回送那兩格與 ack。 */
	public void refuseUsing(java.util.function.Predicate<ItemStack> held) {
		refusedHeld = held;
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

	/** 伺服器處理到達的那幾下、回送方塊更新，然後結算到達的 ack。 */
	void tick() {
		for (Use use : List.copyOf(inFlight)) {
			if (use.arrives() > c.harness.tick) continue;
			inFlight.remove(use);
			if (ignored.contains(use.clicked())) continue;
			if (use.breaking()) {
				Integer lag = lagging.get(use.clicked());
				if (!refused.contains(use.clicked()) && lag != null) delayed.add(new Delayed(use.clicked(), use.held(), c.harness.tick + lag));
				else if (!refused.contains(use.clicked())) serverBreaks(use.clicked(), use.held());
				receive(use.clicked());
				acks.add(new long[]{c.harness.tick + c.ackDelay, use.sequence()});
				continue;
			}
			if (c.writing.hasSign(use.clicked())) {
				if (!refused.contains(use.clicked())) c.writing.openSign(use.clicked());
				acks.add(new long[]{c.harness.tick + c.ackDelay, use.sequence()});
				continue;
			}
			if (c.chests.has(use.clicked())) {
				if (!refused.contains(use.clicked())) c.chests.open(use.clicked());
				acks.add(new long[]{c.harness.tick + c.ackDelay, use.sequence()});
				continue;
			}
			// 點柵欄：伺服器把牽著的動物綁上去(javap 26.3 FenceBlock.useWithoutItem；拿拴繩或空手，客戶端都回 PASS、不預測)
			Map<BlockPos, BlockState> changed = Map.of();
			if (use.bucket() || !refused.contains(use.clicked()) && !refusedHeld.test(use.held())) {
				if (use.bucket()) {
					// 桶子的落點在點擊面旁邊：拒絕點擊格或落點都算拒絕
					boolean pour = !use.held().is(Items.BUCKET);
					// 裝水被拒絕時伺服器上的桶子還是空的(原版 ServerPlayerGameMode.useItem 物品沒變就不重送背包，客戶端留著預測出的水桶)：
					// 拿那一桶倒水，伺服器上是對著洞用空桶，什麼都不會發生
					boolean no = c.refuseBuckets || pour && (c.refusePours || unfilled) || refused.contains(use.clicked())
						|| refused.contains(use.clicked().relative(use.face()));
					if (!pour) unfilled = no;
					if (!no) {
						changed = bucketEffect(serverLevel, use.held(), use.clicked(), use.face());
						server.putAll(changed);
					}
				}
				else if (serverBlock(use.clicked()).is(BlockTags.FENCES)) c.entities.bind(use.clicked());
				else {
					changed = effect(serverLevel, use.held(), use.clicked(), use.face(), use.shaped(), use.facing());
					server.putAll(changed);
				}
			}
			receive(use.clicked());
			receive(use.clicked().relative(use.face()));
			for (BlockPos pos : changed.keySet()) {
				if (!pos.equals(use.clicked()) && !pos.equals(use.clicked().relative(use.face()))) receive(pos);
			}
			acks.add(new long[]{c.harness.tick + c.ackDelay, use.sequence()});
		}
		for (long[] ack : List.copyOf(acks)) {
			if (ack[0] > c.harness.tick) continue;
			acks.remove(ack);
			settle((int) ack[1]);
		}
		for (Delayed d : List.copyOf(delayed)) {
			if (d.due() > c.harness.tick) continue;
			delayed.remove(d);
			serverBreaks(d.pos(), d.held());
			receive(d.pos());
		}
		tickPressurePlates();
	}

	/** 簡化壓力板紅石模擬：玩家站在壓力板格內即供電開啟相鄰鐵門，離開後比照原版維持 20 tick 再關閉。 */
	private void tickPressurePlates() {
		if (c.player == null) return;
		BlockPos feet = c.player.blockPosition();
		long now = c.harness.tick;
		for (Map.Entry<BlockPos, BlockState> entry : List.copyOf(server.entrySet())) {
			BlockPos pos = entry.getKey();
			BlockState st = entry.getValue();
			if (!(st.getBlock() instanceof net.minecraft.world.level.block.BasePressurePlateBlock)) continue;
			boolean onPlate = pos.equals(feet);
			Long until = plateHoldUntil.get(pos);
			boolean wasActive = until != null;
			if (onPlate) {
				plateHoldUntil.put(pos, now + 20);
				if (!wasActive) {
					Map<BlockPos, BlockState> doors = powerAdjacentIronDoors(serverLevel, pos, pos.below(), true);
					if (!doors.isEmpty()) {
						server.putAll(doors);
						doors.keySet().forEach(this::receive);
					}
				}
			} else if (wasActive && now >= until) {
				plateHoldUntil.remove(pos);
				Map<BlockPos, BlockState> doors = powerAdjacentIronDoors(serverLevel, pos, pos.below(), false);
				if (!doors.isEmpty()) {
					server.putAll(doors);
					doors.keySet().forEach(this::receive);
				}
			}
		}
	}

	private static Map<BlockPos, BlockState> powerAdjacentIronDoors(FakeWorld world, BlockPos source, BlockPos support, boolean open) {
		Map<BlockPos, BlockState> out = new HashMap<>();
		List<BlockPos> origins = new ArrayList<>(2);
		origins.add(source);
		if (support != null && world.getBlockState(support).isRedstoneConductor(world, support)) {
			origins.add(support);
		}
		for (BlockPos origin : origins) {
			for (Direction d : Direction.values()) {
				BlockPos nb = origin.relative(d);
				BlockState st = world.getBlockState(nb);
				if (!st.is(Blocks.IRON_DOOR)) continue;
				var half = net.minecraft.world.level.block.DoorBlock.HALF;
				BlockPos lower = st.getValue(half) == net.minecraft.world.level.block.state.properties.DoubleBlockHalf.UPPER ? nb.below() : nb;
				BlockPos upper = lower.above();
				BlockState ls = world.getBlockState(lower);
				BlockState us = world.getBlockState(upper);
				if (ls.is(Blocks.IRON_DOOR)) {
					out.put(lower, ls.setValue(net.minecraft.world.level.block.DoorBlock.OPEN, open)
						.setValue(net.minecraft.world.level.block.DoorBlock.POWERED, open));
				}
				if (us.is(Blocks.IRON_DOOR)) {
					out.put(upper, us.setValue(net.minecraft.world.level.block.DoorBlock.OPEN, open)
						.setValue(net.minecraft.world.level.block.DoorBlock.POWERED, open));
				}
			}
		}
		return out;
	}

	/** 伺服器挖掉這種方塊時掉什麼；沒設定的掉方塊自己的物品。 */
	public void drops(Block block, Item item, int count) {
		loot.put(block, new ItemStack(item, count));
	}

	/** 照 {@code MultiPlayerGameModeMixin}：規矩不准挖就回報並擋下。 */
	boolean denyBreak(BlockPos pos) {
		var guard = c.harness.kit.guard;
		if (!guard.active()) return false;
		if (!c.harness.runner.policy().mayBreak().test(pos)) return true;
		var verdict = guard.canBreak(c.level, pos);
		if (verdict.allowed()) return false;
		guard.reportBlocked("break_block", verdict);
		return true;
	}

	/** 左鍵正在挖的那一格({@code MultiPlayerGameMode.destroyBlockPos}，沒在挖時是 null)。 */
	BlockPos digging() {
		return digging;
	}

	boolean startBreak(BlockPos pos) {
		if (denyBreak(pos)) return false;
		if (digging != null && !digging.equals(pos)) c.sent.add("t" + c.harness.tick + " abort_break " + digging.toShortString());
		BlockState at = clientBlock(pos);
		c.sent.add("t" + c.harness.tick + " start_break " + pos.toShortString());
		if (!at.isAir() && at.getDestroyProgress(c.player, c.level, pos) >= 1) {
			digging = null;
			breakNow(pos, false);
		} else {
			digging = pos.immutable();
			digProgress = 0;
		}
		return true;
	}

	boolean continueBreak(BlockPos pos) {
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
		digProgress += at.getDestroyProgress(c.player, c.level, pos);
		if (digProgress >= 1) {
			digging = null;
			digProgress = 0;
			digDelay = 5;
			breakNow(pos, true);
		}
		return true;
	}

	void stopBreak() {
		if (digging == null) return;
		c.sent.add("t" + c.harness.tick + " abort_break " + digging.toShortString());
		digging = null;
		digProgress = 0;
	}

	/** 客戶端預測這一格被挖掉，並把那一下送給伺服器({@code destroyBlock} 加上 Mixin 在它返回時通知所有權追蹤)。 */
	void breakNow(BlockPos pos, boolean stop) {
		BlockPos at = pos.immutable();
		BlockState before = clientBlock(at);
		int seq = ++sequence;
		if (stop) c.sent.add("t" + c.harness.tick + " stop_break " + at.toShortString());
		inFlight.add(new Use(c.harness.tick + c.serverDelay, seq, at, Direction.UP, c.inventory.getSelectedItem().copy(), true, false, null, null));
		Prediction pending = predicted.computeIfAbsent(at, _ -> new Prediction());
		if (pending.settle == null) pending.settle = before;
		pending.sequence = seq;
		client.put(at, before.getFluidState().createLegacyBlock());
		c.harness.kit.tracker.onSelfBroke(at, before);
	}

	void serverBreaks(BlockPos pos, ItemStack held) {
		BlockState before = serverBlock(pos);
		if (before.isAir()) return;
		server.put(pos, before.getFluidState().createLegacyBlock());
		if (before.requiresCorrectToolForDrops() && !held.isCorrectToolForDrops(before)) return;
		ItemStack stack = loot.containsKey(before.getBlock()) ? loot.get(before.getBlock()).copy() : new ItemStack(before.getBlock().asItem());
		if (stack.isEmpty()) return;
		c.entities.dropAt(stack, pos);
	}

	/** 客戶端收到伺服器送來這一格現在的狀態。 */
	void receive(BlockPos pos) {
		BlockState state = serverBlock(pos);
		Prediction pending = predicted.get(pos);
		if (pending != null) {
			pending.settle = state;
			return;
		}
		apply(pos, state);
	}

	/** ack 到了：序號不超過它的預測結算成最後收到的伺服器狀態。 */
	void settle(int upTo) {
		for (BlockPos pos : List.copyOf(predicted.keySet())) {
			Prediction p = predicted.get(pos);
			if (p.sequence > upTo) continue;
			predicted.remove(pos);
			apply(pos, p.settle);
		}
		c.harness.kit.tracker.onBlockChangedAck(c.level, upTo);
	}

	/** 套用伺服器的狀態，照 {@code ClientLevelMixin} 先通知所有權追蹤、再通知執行中任務的世界事件。 */
	void apply(BlockPos pos, BlockState state) {
		client.put(pos, state);
		c.harness.kit.tracker.onServerBlockState(c.level, pos, state);
		c.harness.runner.events().serverBlock(c.level, pos, state);
	}

	/**
	 * 樓梯照原版 {@code StairBlock.getStateForPlacement}(javap 26.3)：朝向是玩家水平面向，點底面或點側面上半格放成倒的(TOP)，
	 * 其餘正放；含水與 {@code SHAPE} 的轉角沒有做。其他方塊回 null，照舊放預設狀態。
	 */
	private BlockState shaped(ItemStack held, BlockHitResult hit) {
		if (!(held.getItem() instanceof BlockItem item) || !(item.getBlock() instanceof net.minecraft.world.level.block.StairBlock)) return null;
		Direction face = hit.getDirection();
		BlockPos target = hit.getBlockPos().relative(face);
		boolean top = face == Direction.DOWN || face != Direction.UP && hit.getLocation().y - target.getY() > 0.5;
		return item.getBlock().defaultBlockState()
			.setValue(net.minecraft.world.level.block.StairBlock.FACING, c.player.getDirection())
			.setValue(net.minecraft.world.level.block.StairBlock.HALF,
				top ? net.minecraft.world.level.block.state.properties.Half.TOP : net.minecraft.world.level.block.state.properties.Half.BOTTOM);
	}

	/** 預測與伺服器各讀自己的世界，{@code shaped} 不是 null 時放這個狀態而不是預設狀態。 */
	private static Map<BlockPos, BlockState> effect(FakeWorld world, ItemStack held, BlockPos pos, Direction face, BlockState shaped, Direction facing) {
		BlockState at = world.getBlockState(pos);
		if (at.getBlock() instanceof FenceGateBlock) {
			// 26.3 FenceGateBlock.useWithoutItem：從背面打開才轉向，取出手時的朝向。
			if (!at.getValue(FenceGateBlock.OPEN) && at.getValue(FenceGateBlock.FACING) == facing.getOpposite()) {
				at = at.setValue(FenceGateBlock.FACING, facing);
			}
			return Map.of(pos, at.cycle(FenceGateBlock.OPEN));
		}
		// 門(javap 26.3 DoorBlock.useWithoutItem)：手開得了的切換 OPEN，另一半跟著換(updateShape)；鐵門回 PASS，照手上的東西往下處理
		if (at.getBlock() instanceof net.minecraft.world.level.block.DoorBlock door && door.type().canOpenByHand()) {
			var half = net.minecraft.world.level.block.DoorBlock.HALF;
			var open = net.minecraft.world.level.block.DoorBlock.OPEN;
			BlockState flipped = at.cycle(open);
			BlockPos other = at.getValue(half) == net.minecraft.world.level.block.state.properties.DoubleBlockHalf.LOWER ? pos.above() : pos.below();
			BlockState pair = world.getBlockState(other);
			return pair.is(at.getBlock()) ? Map.of(pos, flipped, other, pair.setValue(open, flipped.getValue(open))) : Map.of(pos, flipped);
		}
		// 按鈕與拉桿：切換 POWERED 並開關相鄰或透過背牆導體供電的鐵門(不消耗手上方塊)
		if (at.getBlock() instanceof net.minecraft.world.level.block.ButtonBlock
			|| at.getBlock() instanceof net.minecraft.world.level.block.LeverBlock) {
			boolean isButton = at.getBlock() instanceof net.minecraft.world.level.block.ButtonBlock;
			boolean nowPowered = isButton || !at.getValue(net.minecraft.world.level.block.LeverBlock.POWERED);
			BlockState updated = isButton
				? at.setValue(net.minecraft.world.level.block.ButtonBlock.POWERED, true)
				: at.setValue(net.minecraft.world.level.block.LeverBlock.POWERED, nowPowered);
			Direction outward = switch (at.getValue(net.minecraft.world.level.block.FaceAttachedHorizontalDirectionalBlock.FACE)) {
				case CEILING -> Direction.DOWN;
				case FLOOR -> Direction.UP;
				case WALL -> at.getValue(net.minecraft.world.level.block.HorizontalDirectionalBlock.FACING);
			};
			Map<BlockPos, BlockState> out = new HashMap<>(powerAdjacentIronDoors(world, pos, pos.relative(outward.getOpposite()), nowPowered));
			out.put(pos, updated);
			return out;
		}
		if (held.is(ItemTags.HOES)) {
			boolean tills = face != Direction.DOWN && at.is(BlockTags.TURNS_INTO_FARMLAND) && world.getBlockState(pos.above()).isAir();
			return tills ? Map.of(pos, Blocks.FARMLAND.defaultBlockState()) : Map.of();
		}
		if (held.getItem() instanceof BlockItem item) {
			BlockPos target = pos.relative(face);
			BlockState placed = shaped != null ? shaped : item.getBlock().defaultBlockState();
			return world.getBlockState(target).canBeReplaced() && placed.canSurvive(world, target) ? Map.of(target, placed) : Map.of();
		}
		return Map.of();
	}

	InteractionResult useItemOn(BlockHitResult hit) {
		ItemStack held = c.inventory.getSelectedItem();
		BlockPos pos = hit.getBlockPos().immutable();
		Direction face = hit.getDirection();
		BlockState at = clientBlock(pos);
		int seq = ++sequence;
		c.sent.add("t" + c.harness.tick + " use " + blockagent.game.Inv.id(held) + " on " + pos.toShortString() + " " + face);
		BlockState shaped = shaped(held, hit);
		inFlight.add(new Use(c.harness.tick + c.serverDelay, seq, pos, face, held.copy(), false, false, shaped, c.player.getDirection()));
		// 箱子在客戶端只回報這一下有效，畫面由伺服器開(javap 26.3 ChestBlock.useWithoutItem：c.level 不是 ServerLevel 就回 SUCCESS)
		if (c.chests.has(pos)) return InteractionResult.SUCCESS;
		// 告示牌：手上不是塗告示牌的東西時客戶端回 CONSUME，編輯畫面由伺服器開(javap 26.3 SignBlock.useItemOn：c.level 不是 ServerLevel)
		if (c.writing.clientHasSign(pos)) return InteractionResult.CONSUME;
		Map<BlockPos, BlockState> change = effect(c.world, held, pos, face, shaped, c.player.getDirection());
		if (change.isEmpty()) return InteractionResult.PASS;
		// 工具把方塊變成別的：原本是天然或自己的，變完才算自己的；放出來的方塊都算
		boolean placing = held.getItem() instanceof BlockItem && !change.containsKey(pos);
		boolean owned = placing || c.harness.kit.guard.isNatural(at) || c.harness.kit.guard.isOwned(c.level, pos, at);
		if (placing) held.shrink(1);
		change.forEach((p, state) -> {
			Prediction pending = predicted.computeIfAbsent(p, _ -> new Prediction());
			if (pending.settle == null) pending.settle = clientBlock(p);
			pending.sequence = seq;
			client.put(p, state);
			// 照 MultiPlayerGameModeMixin：導航順手墊的記成尋路墊腳
			boolean isNavPlacing = placing && c.harness.kit.guard.active() && c.harness.kit.tracker.isPlacingPathScaffold();
			if (owned) c.harness.kit.tracker.onPlaceAttempt(p, state, isNavPlacing);
		});
		return InteractionResult.SUCCESS;
	}

	/**
	 * 對著視線用手上的桶子({@code MultiPlayerGameMode.useItem} 在預測裡呼叫 {@code BucketItem.use})：照原版的
	 * {@code Item.getPlayerPOVHitResult} 找點到的格子(空桶只看流體源頭，滿桶略過流體)，客戶端預測撈起或倒出、手上的桶子換掉
	 * ({@code ItemUtils.createFilledResult}、{@code BucketItem.getEmptySuccessItem})，並把這一下送給伺服器。沒點到方塊就什麼都不做。
	 */
	InteractionResult useBucket(InteractionHand hand) {
		var player = c.player;
		ItemStack held = player.getItemInHand(hand);
		boolean empty = ((BucketItem) held.getItem()).getContent() == Fluids.EMPTY;
		c.sent.add("t" + c.harness.tick + " use_item " + blockagent.game.Inv.id(held) + " " + hand);
		var fluid = empty ? net.minecraft.world.level.ClipContext.Fluid.SOURCE_ONLY : net.minecraft.world.level.ClipContext.Fluid.NONE;
		BlockHitResult hit = (BlockHitResult) Blank.call(Item.class, null, "getPlayerPOVHitResult",
			new Class<?>[]{net.minecraft.world.level.Level.class, net.minecraft.world.entity.player.Player.class, net.minecraft.world.level.ClipContext.Fluid.class}, c.level, player, fluid);
		if (hit.getType() != net.minecraft.world.phys.HitResult.Type.BLOCK) return InteractionResult.PASS;
		BlockPos pos = hit.getBlockPos().immutable();
		Direction face = hit.getDirection();
		int seq = ++sequence;
		inFlight.add(new Use(c.harness.tick + c.serverDelay, seq, pos, face, held.copy(), false, true, null, null));
		Map<BlockPos, BlockState> change = bucketEffect(c.world, held, pos, face);
		if (change.isEmpty()) return InteractionResult.FAIL;
		ItemStack result = empty ? new ItemStack(clientBlock(pos).getFluidState().getType().getBucket()) : new ItemStack(Items.BUCKET);
		change.forEach((p, state) -> {
			Prediction pending = predicted.computeIfAbsent(p, _ -> new Prediction());
			if (pending.settle == null) pending.settle = clientBlock(p);
			pending.sequence = seq;
			client.put(p, state);
		});
		player.setItemInHand(hand, empty ? ItemUtils.createFilledResult(held, player, result) : result);
		return InteractionResult.SUCCESS;
	}

	/**
	 * 桶子在 {@code world} 裡會改變哪些格子：空桶撈起點到的水源({@code LiquidBlock.pickupBlock}，變成空氣)；
	 * 滿桶倒在點擊面旁邊那格，那格要是空氣或能被這種液體取代({@code BucketItem.emptyContents})。倒進可含水的方塊沒有做。
	 */
	static Map<BlockPos, BlockState> bucketEffect(FakeWorld world, ItemStack held, BlockPos pos, Direction face) {
		var content = ((BucketItem) held.getItem()).getContent();
		BlockState at = world.getBlockState(pos);
		if (content == Fluids.EMPTY) {
			return at.getBlock() instanceof LiquidBlock && at.getFluidState().isSource() ? Map.of(pos, Blocks.AIR.defaultBlockState()) : Map.of();
		}
		BlockPos target = pos.relative(face);
		BlockState there = world.getBlockState(target);
		if (!there.isAir() && !there.canBeReplaced(content)) return Map.of();
		return Map.of(target, content.defaultFluidState().createLegacyBlock());
	}
}
