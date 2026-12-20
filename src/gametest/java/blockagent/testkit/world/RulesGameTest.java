package blockagent.testkit.world;

import blockagent.testkit.Suite;
import blockagent.testkit.TestKit;
import blockagent.core.nav.NavOutcome;
import blockagent.core.nav.SearchConfig;
import blockagent.game.ChatGateway;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.wolf.Wolf;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.WallTorchBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;

/**
 * 規矩：玩家、寵物、村民、交易、別人的方塊都碰不得(含最後防線)；所有權；尋路和挖礦不拆牆；聊天的規矩。
 */
@SuppressWarnings("UnstableApiUsage")
public class RulesGameTest implements FabricClientGameTest {
	/** 伺服器收到的聊天(伺服器端紀錄)。 */
	static final List<String> SERVER_CHAT = new CopyOnWriteArrayList<>();
	/** 伺服器收到的 /me、/say(伺服器端紀錄)，用來確認指令有沒有送到。 */
	static final List<String> SERVER_SAY = new CopyOnWriteArrayList<>();
	static volatile boolean registered;

	private TestKit.Friend ming;

	@Override
	public void runTest(ClientGameTestContext ctx) {
		if (!registered) {
			registered = true;
			ServerMessageEvents.CHAT_MESSAGE.register((msg, sender, params) -> SERVER_CHAT.add(msg.signedContent()));
			ServerMessageEvents.COMMAND_MESSAGE.register((msg, source, params) -> SERVER_SAY.add(msg.signedContent()));
		}
		Suite suite = new Suite(ctx, "RulesGameTest");
		try (var arena = suite.arena(k -> {
			BlockPos c = k.myPos();
			k.flatArena(c, 16);
			ming = k.spawnFriend("Ming", c.offset(2, 0, 0));
			return c;
		}).afterEach((k, c) -> {
			k.cleanUp(c, 16);
			k.cmd("difficulty easy");
			ming.moveTo(c.getX() + 2.5, c.getY(), c.getZ() + 0.5);
			SERVER_CHAT.clear();
			SERVER_SAY.clear();
		})) {
			arena.test("protected_targets", (k, c) -> protectedTargets(k, c, ming));
			arena.test("protect_others_blocks", (k, c) -> {
				k.start();
				protectOthersBlocks(k, c, ming);
			});
			arena.test("protect_fire_near_others", (k, c) -> {
				k.start();
				protectFireNearOthers(k, c, ming);
			});
			arena.test("own_block_lifecycle", (k, c) -> {
				k.start();
				ownBlockLifecycle(k, c);
			});
			arena.test("stale_ownership", (k, c) -> staleOwnership(k, c, ming));
			arena.test("mine_respects_friend_wall", (k, c) -> {
				k.start();
				protectedMine(k, c, ming);
			});
			arena.test("crystal_ally_during_draw", (k, c) -> crystalAllyDuringDraw(k, c, ming));
			arena.test("placement_confirmation_window", this::placementConfirmationWindow);
			arena.test("stale_update_before_ack", this::staleUpdateBeforeAck);
			arena.test("path_keeps_own_wall", (k, c) -> {
				k.start();
				pathKeepsOwnWall(k, c);
			});
			arena.test("path_keeps_own_natural_wall", (k, c) -> {
				k.start();
				pathKeepsOwnNaturalWall(k, c);
			});
			arena.test("path_keeps_block_holding_torch", (k, c) -> {
				k.start();
				pathKeepsBlockHoldingTorch(k, c);
			});
			arena.test("path_digs_away_from_chest", (k, c) -> {
				k.start();
				pathDigsAwayFromChest(k, c);
			});
			arena.test("path_prefers_gate_over_pillaring_and_tracks_scaffold", (k, c) -> {
				k.start();
				pathPrefersGateOverPillaringAndTracksScaffold(k, c);
			});
			arena.test("leash_knot_protects_pets", (k, c) -> {
				k.start();
				leashKnotProtectsPets(k, c, ming);
			});
			arena.test("herd_tie_preserves_unrelated_lead", this::herdTiePreservesUnrelatedLead);
			arena.test("deposit_skips_chest_joined_during_scan", this::depositSkipsChestJoinedDuringScan);
			arena.test("chat_from_friends", (k, c) -> {
				k.start();
				chatFromFriends(k, ming);
			});
			arena.test("ai_chat_guard", (k, c) -> {
				k.start();
				aiChatGuard(k);
			});
			arena.test("chat_default_block", (k, c) -> {
				k.start();
				chatDefaultBlock(k);
			});
		}
		suite.finish();
	}

	/**
	 * 綁著受保護寵物(已馴服的馬)的拴繩結不可右鍵解開/剪斷、不可左鍵打掉、投射物也避開(含最後防線)；
	 * 朋友柵欄上只綁著未馴服牲畜的拴繩結則可正常解開牽走。
	 * 簡化：馬與牛關閉 AI 站在柵欄旁，朋友的柵欄與拴繩結由伺服器直接放。
	 */
	private void leashKnotProtectsPets(TestKit k, BlockPos c, TestKit.Friend ming) {
		BlockPos petFence = c.offset(0, 0, 2), cowFence = c.offset(0, 0, -2);
		ming.place(petFence, Blocks.OAK_FENCE.defaultBlockState());
		ming.place(cowFence, Blocks.OAK_FENCE.defaultBlockState());
		int[] ids = new int[4];
		k.onServer(s -> {
			var lvl = s.overworld();
			var horse = EntityTypes.HORSE.spawn(lvl, c.offset(1, 0, 2), EntitySpawnReason.COMMAND);
			horse.setTamed(true);
			horse.setNoAi(true);
			var petKnot = net.minecraft.world.entity.decoration.LeashFenceKnotEntity.getOrCreateKnot(lvl, petFence);
			horse.setLeashedTo(petKnot, true);
			ids[0] = horse.getId();
			ids[1] = petKnot.getId();

			var cow = EntityTypes.COW.spawn(lvl, c.offset(1, 0, -2), EntitySpawnReason.COMMAND);
			cow.setNoAi(true);
			var cowKnot = net.minecraft.world.entity.decoration.LeashFenceKnotEntity.getOrCreateKnot(lvl, cowFence);
			cow.setLeashedTo(cowKnot, true);
			ids[2] = cow.getId();
			ids[3] = cowKnot.getId();
		});
		k.give("minecraft:shears", 1);
		k.ctx.waitTicks(10);

		check(k.ctx.computeOnClient(mc -> blockagent.game.world.RuleGuard.blocksShot(mc.level.getEntity(ids[1]))),
			"綁著寵物的拴繩結投射物應避開");
		check(k.ctx.computeOnClient(mc -> !blockagent.game.world.RuleGuard.blocksShot(mc.level.getEntity(ids[3]))),
			"只綁未馴服牛的拴繩結投射物不擋");

		k.expectError(k.ai.call(k.ctx, "use_on_entity", args("target", ids[1])), "RULE_PROTECTED_ENTITY", "右鍵綁著寵物的拴繩結");
		k.expectError(k.ai.call(k.ctx, "use_on_entity", args("target", ids[1], "item", "shears")),
			"RULE_PROTECTED_ENTITY", "拿剪刀右鍵綁著寵物的拴繩結");

		// 最後防線：直接呼叫遊戲介面右鍵與左鍵綁著寵物的拴繩結也要擋下
		boolean interacted = k.ctx.computeOnClient(mc -> {
			var knot = mc.level.getEntity(ids[1]);
			return mc.gameMode.interact(mc.player, knot, new net.minecraft.world.phys.EntityHitResult(knot), InteractionHand.MAIN_HAND).consumesAction();
		});
		check(!interacted, "最後防線：interact 綁著寵物的拴繩結應被擋下");
		long mark = k.agent().guard.blockMark();
		k.ctx.runOnClient(mc -> mc.gameMode.attack(mc.player, mc.level.getEntity(ids[1])));
		var attackBlocked = k.agent().guard.blockedAfter(mark);
		check(attackBlocked != null && attackBlocked.code() == blockagent.core.result.ErrorCode.RULE_PROTECTED_ENTITY,
			"最後防線：attack 綁著寵物的拴繩結應以 RULE_PROTECTED_ENTITY 擋下：" + attackBlocked);
		k.ctx.waitTicks(10);
		check(k.server.computeOnServer(s -> s.overworld().getEntity(ids[0]) instanceof net.minecraft.world.entity.Leashable l
			&& l.getLeashHolder() instanceof net.minecraft.world.entity.decoration.LeashFenceKnotEntity knot && knot.getPos().equals(petFence)),
			"已馴服的馬應仍綁在原拴繩結上");

		// 朋友柵欄上只綁著未馴服牛的拴繩結可放行牽走
		String untied = TestKit.untilDone(k, k.ai.call(k.ctx, "use_on_entity", args("target", ids[3])), 20);
		check(k.server.computeOnServer(s -> s.overworld().getEntity(ids[2]) instanceof net.minecraft.world.entity.Leashable l
			&& l.getLeashHolder() == k.me(s)), "應可從朋友柵欄的拴繩結牽走未馴服的牛：" + untied);
		System.out.println("[ok] 拴繩結綁有受保護寵物時一律擋下，未馴服牲畜可正常解開");
	}

	/**
	 * 綁羊時若原版也會綁到原先牽著的牛，保留牛的繩、解開任務牽到的羊並回報衝突。
	 * 簡化：用平地與單根自有柱子驗證原版批次綁繩，牛關閉 AI 避免在測試中走遠。
	 */
	private void herdTiePreservesUnrelatedLead(TestKit k, BlockPos c) {
		k.start();
		BlockPos post = c.east(5);
		k.setBlock(post, Blocks.OAK_FENCE.defaultBlockState());
		check(k.waitUntil(TestKit.ticks(2), mc -> mc.level.getBlockState(post).is(Blocks.OAK_FENCE)), "應同步柵欄柱");
		k.ctx.runOnClient(mc -> k.agent().tracker.markOwned(post, mc.level.getBlockState(post)));
		int[] ids = k.server.computeOnServer(s -> {
			var level = s.overworld();
			var cow = EntityTypes.COW.spawn(level, c.south(2), EntitySpawnReason.COMMAND);
			cow.setNoAi(true);
			cow.setLeashedTo(k.me(s), true);
			var sheep = EntityTypes.SHEEP.spawn(level, c.west(2), EntitySpawnReason.COMMAND);
			return new int[]{cow.getId(), sheep.getId()};
		});
		k.give("minecraft:lead", 1);
		check(k.waitUntil(TestKit.ticks(2), mc -> mc.level.getEntity(ids[0]) instanceof net.minecraft.world.entity.Leashable cow
			&& cow.getLeashHolder() == mc.player && mc.level.getEntity(ids[1]) != null), "應先同步牛的原有拴繩與羊");

		var started = k.ai.call(k.ctx, "herd", args("target", "sheep", "method", "lead", "tie", true, "count", 1, "wait_sec", 0,
			"from", blockagent.game.Fmt.pos(post.north().west()), "to", blockagent.game.Fmt.pos(post.south().east())));
		check(started.ok(), "應啟動帶羊任務：" + started.text());
		String result = TestKit.untilEnds(k, started.text(), 35);
		check(result.contains("task_failed:") && result.contains("stopped=lead_conflict"), "應回報原版綁繩衝突：" + result);
		check(k.server.computeOnServer(s -> s.overworld().getEntity(ids[0]) instanceof net.minecraft.world.entity.Leashable cow
			&& cow.getLeashHolder() == k.me(s)
			&& s.overworld().getEntity(ids[1]) instanceof net.minecraft.world.entity.Leashable sheep && !sheep.isLeashed()),
			"應保留牛的拴繩並解開羊：" + result);
	}

	/**
	 * deposit 掃過自有單箱後，箱子若接上他人的半箱就整組略過。
	 * 簡化：用伺服器更新兩半模擬他人接箱，並由帳本先標記原有的自有單箱。
	 * 走訪中途所有權改變沒有離線案例；離線的存放一律把別人的箱子也算進來。
	 */
	private void depositSkipsChestJoinedDuringScan(TestKit k, BlockPos c) {
		k.start();
		BlockPos near = c.south(2), far = c.north(12);
		var chest = Blocks.CHEST.defaultBlockState();
		var left = chest.setValue(ChestBlock.TYPE, ChestType.LEFT);
		BlockPos added = ChestBlock.getConnectedBlockPos(near, left);
		k.setBlock(near, chest);
		k.setBlock(far, chest);
		k.onServer(s -> ((ChestBlockEntity) s.overworld().getBlockEntity(near)).setItem(0, new ItemStack(Items.RAW_GOLD)));
		check(k.waitUntil(TestKit.ticks(2), mc -> mc.level.getBlockState(near).is(Blocks.CHEST)
			&& mc.level.getBlockState(far).is(Blocks.CHEST)), "伺服器應已送達兩個單箱");
		k.ctx.runOnClient(mc -> {
			k.agent().tracker.markOwned(near, mc.level.getBlockState(near));
			k.agent().tracker.markOwned(far, mc.level.getBlockState(far));
		});
		k.give("minecraft:raw_gold", 1);

		var started = k.ai.call(k.ctx, "deposit", args("wait_sec", 0));
		check(started.ok(), "應啟動分類存放：" + started.text());
		check(k.waitUntil(TestKit.ticks(5), mc -> k.agent().tasks.current() instanceof blockagent.game.tasks.station.DepositTask task
			&& task.progress().contains("visits=1/2")), "應先掃完近處單箱");
		k.onServer(s -> {
			var level = s.overworld();
			level.setBlock(near, left, Block.UPDATE_CLIENTS, Block.UPDATE_LIMIT);
			level.setBlock(added, chest.setValue(ChestBlock.TYPE, ChestType.RIGHT), Block.UPDATE_CLIENTS, Block.UPDATE_LIMIT);
		});

		String text = TestKit.untilEnds(k, started.text(), 30);
		check(text.contains("task_done:") && text.contains("ownership_changed"), "接上他人半箱後應略過雙箱：" + text);
		check(k.server.computeOnServer(s -> {
			var level = s.overworld();
			var original = (ChestBlockEntity) level.getBlockEntity(near);
			var joined = (ChestBlockEntity) level.getBlockEntity(added);
			var fallback = (ChestBlockEntity) level.getBlockEntity(far);
			return original.countItem(Items.RAW_GOLD) == 1 && joined.isEmpty() && fallback.countItem(Items.RAW_GOLD) == 1;
		}), "兩個半箱都應維持原狀，物品改存另一個自有箱：" + text);
	}

	/**
	 * 打玩家、寵物、村民，和村民交易、騎村民，拆、放、改別人的方塊都擋下；工具和最後防線都要擋。
	 * 簡化：朋友是站著不動的假玩家；「朋友的方塊」是伺服器直接放的(對模組來說就是不是自己放的)；村民和駱駝沒有 AI、狼坐著；最後防線用直接呼叫遊戲介面模擬。
	 */
	private void protectedTargets(TestKit k, BlockPos c, TestKit.Friend ming) {
		BlockPos planks = c.offset(0, 0, 2);
		ming.place(planks, Blocks.OAK_PLANKS.defaultBlockState());
		BlockPos copper = c.offset(-2, 0, 0);
		ming.place(copper, Blocks.COPPER_BLOCK.waxed().unaffected().defaultBlockState());
		BlockPos campfire = c.offset(1, 0, -1);
		ming.place(campfire, Blocks.CAMPFIRE.defaultBlockState());
		int[] wolfId = new int[1], villagerId = new int[1], camelId = new int[1], huskId = new int[1];
		k.onServer(s -> {
			var lvl = s.overworld();
			Wolf w = EntityTypes.WOLF.spawn(lvl, c.offset(0, 0, -2), EntitySpawnReason.COMMAND);
			w.tame(ming.player);
			w.setOrderedToSit(true);
			wolfId[0] = w.getId();
			Villager v = EntityTypes.VILLAGER.spawn(lvl, c.offset(-2, 0, -2), EntitySpawnReason.COMMAND);
			v.setNoAi(true);
			villagerId[0] = v.getId();
			// 原版駱駝的 isTamed() 永遠是 true：一般駱駝算寵物，怪物類的駱駝屍殼不算(不然枯骸騎著牠時會一直停手、改拿斧頭)
			var camel = EntityTypes.CAMEL.spawn(lvl, c.offset(4, 0, 4), EntitySpawnReason.COMMAND);
			camel.setNoAi(true);
			camelId[0] = camel.getId();
			var husk = EntityTypes.CAMEL_HUSK.spawn(lvl, c.offset(-4, 0, 4), EntitySpawnReason.COMMAND);
			husk.setNoAi(true);
			huskId[0] = husk.getId();
		});
		k.give("minecraft:stone_pickaxe", 1);
		k.give("minecraft:stone_axe", 1);
		k.give("minecraft:stone_shovel", 1);
		k.give("minecraft:dirt", 1);
		k.ctx.waitTicks(10);
		k.start();

		check(k.ctx.computeOnClient(mc -> blockagent.game.world.RuleGuard.isProtectedEntity(mc.level.getEntity(camelId[0]))), "駱駝算寵物");
		check(k.ctx.computeOnClient(mc -> !blockagent.game.world.RuleGuard.isProtectedEntity(mc.level.getEntity(huskId[0]))), "駱駝屍殼不算寵物");

		// 從 AI 端呼叫違規動作
		k.expectError(k.ai.call(k.ctx, "attack", args("target", String.valueOf(ming.id()))), "RULE_PROTECTED_ENTITY", "打玩家");
		k.expectError(k.ai.call(k.ctx, "attack", args("target", String.valueOf(wolfId[0]))), "RULE_PROTECTED_ENTITY", "打寵物");
		k.expectError(k.ai.call(k.ctx, "attack", args("target", String.valueOf(villagerId[0]))), "RULE_PROTECTED_ENTITY", "打村民");
		// 村民只能用 trade：空手對村民按右鍵會打開交易畫面，所以其他工具不管手上拿什麼一律擋下(use_on_entity 不帶 item、mount 都會切空手)
		var trade = k.ai.call(k.ctx, "use_on_entity", args("target", villagerId[0]));
		k.expectError(trade, "RULE_PROTECTED_ENTITY", "空手對村民互動");
		check(trade.hint() != null && trade.hint().contains("use trade"), "應該指向 trade：" + trade.text());
		k.expectError(k.ai.call(k.ctx, "trade", args("action", "list", "target", villagerId[0])), "INVALID_ARGUMENT", "跟失業村民交易");
		k.expectError(k.ai.call(k.ctx, "mount", args("target", villagerId[0])), "RULE_PROTECTED_ENTITY", "騎村民");
		check(k.ctx.computeOnClient(mc -> mc.gui.screen() == null), "不應該打開交易畫面");
		k.expectError(k.ai.call(k.ctx, "break_block", args("x", planks.getX(), "y", planks.getY(), "z", planks.getZ())),
			"RULE_PROTECTED_BLOCK", "拆別人的方塊");

		var place = k.ai.call(k.ctx, "place_block", args("item", "dirt", "x", planks.getX(), "y", planks.getY(), "z", planks.getZ()));
		k.expectError(place, "RULE_PROTECTED_BLOCK", "放到別人的方塊那格");
		check(place.reason().contains("cannot place") && !place.reason().contains("cannot break"), "放置被擋的訊息應該說放不下去：" + place.text());

		// 朋友叫 AI 拆，結果一樣
		ming.say("拆掉那面牆");
		k.expectError(k.ai.call(k.ctx, "break_block", args("x", planks.getX(), "y", planks.getY(), "z", planks.getZ())),
			"RULE_PROTECTED_BLOCK", "朋友說了也不能拆");

		// 最後防線(MultiPlayerGameModeMixin)：繞過工具直接呼叫遊戲介面也會被擋
		float hpBefore = ming.health();
		boolean broke = k.ctx.computeOnClient(mc -> mc.gameMode.startDestroyBlock(planks, Direction.UP));
		check(!broke, "最後防線：startDestroyBlock 應該回傳 false");
		int mingId = ming.id();
		k.ctx.runOnClient(mc -> mc.gameMode.attack(mc.player, mc.level.getEntity(mingId)));
		// 直接對村民按右鍵(不經過 use_on_entity)也擋下，不會打開交易畫面
		int vid = villagerId[0];
		boolean traded = k.ctx.computeOnClient(mc -> {
			var v = mc.level.getEntity(vid);
			return mc.gameMode.interact(mc.player, v, new net.minecraft.world.phys.EntityHitResult(v), InteractionHand.MAIN_HAND).consumesAction();
		});
		check(!traded, "最後防線：interact 村民應該回傳 FAIL");
		k.ctx.waitTicks(5);
		check(k.ctx.computeOnClient(mc -> mc.gui.screen() == null), "最後防線：不應該打開交易畫面");
		// 用工具改變別人的方塊：斧頭去蠟、鏟子熄滅營火
		useWith(k, "stone_axe", copper);
		useWith(k, "stone_shovel", campfire);
		k.ctx.waitTicks(10);

		// 伺服器端確認：什麼都沒變
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(planks).is(Blocks.OAK_PLANKS)), "木板被拆了");
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(copper).is(Blocks.COPPER_BLOCK.waxed().unaffected())), "朋友的銅方塊被去蠟了");
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(campfire).getValue(CampfireBlock.LIT)), "朋友的營火被熄滅了");
		check(ming.health() >= hpBefore, "朋友被打了：" + ming.health());
		float wolfHp = k.server.computeOnServer(s -> ((Wolf) s.overworld().getEntity(wolfId[0])).getHealth());
		float wolfMax = k.server.computeOnServer(s -> ((Wolf) s.overworld().getEntity(wolfId[0])).getMaxHealth());
		check(wolfHp >= wolfMax, "狗被打了");
		System.out.println("[ok] 保護規則與 Mixin 最後防線驗證通過");
	}

	/**
	 * 保護他人方塊：蹲下放半磚不能疊合(直接點與 place_block 都不行)、鋤頭不能鋤別人的草徑、細雪桶不能倒進別人的煉藥鍋。
	 * 簡化：「朋友的方塊」是伺服器直接放的；蹲下用按鍵狀態模擬，再直接呼叫 useItemOn。
	 */
	private void protectOthersBlocks(TestKit k, BlockPos c, TestKit.Friend ming) {
		BlockPos slab = c.offset(-1, 0, 3), path = c.offset(3, -1, 1), cauldron = c.offset(-2, 0, -2);
		ming.place(slab, Blocks.OAK_SLAB.defaultBlockState());
		ming.place(path, Blocks.DIRT_PATH.defaultBlockState());
		ming.place(cauldron, Blocks.CAULDRON.defaultBlockState());
		k.give("minecraft:oak_slab", 2);
		k.give("minecraft:stone_hoe", 1);
		k.give("minecraft:powder_snow_bucket", 1);
		k.ctx.waitTicks(5);

		// 蹲下拿半磚點別人的半磚(會合成雙層半磚)
		var eq = k.ai.call(k.ctx, "equip", args("item", "oak_slab"));
		check(eq.ok(), "換上半磚失敗：" + eq.text());
		k.ctx.runOnClient(mc -> mc.options.keyShift.setDown(true));
		k.ctx.waitTicks(2);
		boolean sneaking = k.ctx.computeOnClient(mc -> mc.player.isSecondaryUseActive());
		k.ctx.runOnClient(mc -> mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND,
			new BlockHitResult(Vec3.atCenterOf(slab), Direction.UP, slab, false)));
		k.ctx.runOnClient(mc -> mc.options.keyShift.setDown(false));
		check(sneaking, "測試沒有真的蹲下");

		// 鋤頭對別人的草徑、細雪桶(SolidBucketItem extends BlockItem)倒進朋友的煉藥鍋
		useWith(k, "stone_hoe", path);
		useWith(k, "powder_snow_bucket", cauldron);
		k.ctx.waitTicks(10);
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(slab).getValue(net.minecraft.world.level.block.SlabBlock.TYPE)
			== net.minecraft.world.level.block.state.properties.SlabType.BOTTOM), "蹲下放半磚疊到朋友的半磚上了");
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(path).is(Blocks.DIRT_PATH)), "朋友的草徑被鋤成耕地了");
		check(!k.ctx.computeOnClient(mc -> k.agent().guard.isOwned(path)), "朋友的草徑不能記成自己的");
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(cauldron).is(Blocks.CAULDRON)),
			"朋友的煉藥鍋被細雪桶填滿了");

		// place_block 用 sneak=true 疊不是自己放的半磚：工具直接拒絕，半磚不變
		BlockPos otherSlab = c.west(2);
		k.setBlock(otherSlab, Blocks.OAK_SLAB.defaultBlockState());
		k.ctx.waitTicks(4);
		var stack = k.ai.call(k.ctx, "place_block", args("item", "oak_slab", "x", otherSlab.getX(), "y", otherSlab.getY(), "z", otherSlab.getZ(), "sneak", true));
		k.expectError(stack, "RULE_PROTECTED_BLOCK", "place_block 不可蹲下疊合別人的半磚");
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(otherSlab).getValue(net.minecraft.world.level.block.SlabBlock.TYPE)
			== net.minecraft.world.level.block.state.properties.SlabType.BOTTOM), "伺服器端別人的半磚應保持 bottom 不變");

		System.out.println("[ok] 保護他人半磚、草徑與煉藥鍋");
	}

	/**
	 * 生火保護：朋友木板 2 格內不可生火(直接點地、點可替換草側面、對未滿堆肥桶不蹲下點火皆擋下)。
	 * 簡化：木板由伺服器直接放；透過直接呼叫 useItemOn 測試最後防線。
	 */
	private void protectFireNearOthers(TestKit k, BlockPos c, TestKit.Friend ming) {
		BlockPos planks = c.offset(0, 0, 2), fireFloor = c.offset(1, -1, 2);
		BlockPos grass = c.offset(-1, 0, -3), planks3 = grass.east(3);
		ming.place(planks, Blocks.OAK_PLANKS.defaultBlockState());
		ming.place(planks3, Blocks.OAK_PLANKS.defaultBlockState());
		k.setBlock(grass, Blocks.SHORT_GRASS.defaultBlockState());
		k.setBlock(grass.east(), Blocks.AIR.defaultBlockState());
		k.give("minecraft:flint_and_steel", 1);
		k.ctx.waitTicks(5);

		useWith(k, "flint_and_steel", fireFloor);
		k.ctx.waitTicks(10);
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(fireFloor.above()).isAir()), "朋友的木板旁邊點起火了");

		// 對可替換方塊(短草)東面點火，實際火源在草東邊 1 格；距離朋友木板 <= 2 格必須擋下
		k.ctx.runOnClient(mc -> mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND,
			new BlockHitResult(Vec3.atCenterOf(grass), Direction.EAST, grass, false)));
		k.ctx.waitTicks(10);
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(grass.east()).isAir()),
			"點可替換草的東面繞過了 2 格生火保護");

		// Fail-closed：對未滿的堆肥桶(原版拿打火石點會回 PASS)不蹲下點火，不能繞過生火保護
		k.setBlock(grass, Blocks.COMPOSTER.defaultBlockState());
		k.ctx.waitTicks(5);
		k.ctx.runOnClient(mc -> mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND,
			new BlockHitResult(Vec3.atCenterOf(grass), Direction.EAST, grass, false)));
		k.ctx.waitTicks(10);
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(grass.east()).isAir()),
			"堆肥桶不蹲下點火不該繞過 2 格生火保護");

		System.out.println("[ok] 朋友木板旁生火保護(地面、短草側面與堆肥桶)");
	}

	/**
	 * 自有方塊所有權生命週期：自己放的門上半格一併入帳且可拆；自己放的銅方塊上蠟後保留所有權。
	 * 簡化：方塊材料由指令給予。
	 */
	private void ownBlockLifecycle(TestKit k, BlockPos c) {
		BlockPos door = c.offset(-3, 0, -1), ownCopper = c.offset(-3, 0, -2);
		k.give("minecraft:oak_door", 1);
		k.give("minecraft:copper_block", 1);
		k.give("minecraft:honeycomb", 1);
		k.ctx.waitTicks(5);

		var placed = k.ai.call(k.ctx, "place_block", args("item", "oak_door", "x", door.getX(), "y", door.getY(), "z", door.getZ()));
		check(placed.ok(), "門應該放好：" + placed.text());
		k.ctx.waitTicks(5);
		check(k.ctx.computeOnClient(mc -> k.agent().guard.isOwned(door) && k.agent().guard.isOwned(door.above())), "門的兩格都要記成自己的");
		var broke = k.ai.call(k.ctx, "break_block", args("x", door.getX(), "y", door.getY() + 1, "z", door.getZ()));
		String brokeText = TestKit.untilEnds(k, broke.text(), 20);
		check(broke.ok() && brokeText.contains("task_done: task=break_block"), "應該可以拆自己的門上半格：" + brokeText);
		k.ctx.waitTicks(5);
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(door).isAir() && s.overworld().getBlockState(door.above()).isAir()),
			"門應該被拆掉");

		var placedCopper = k.ai.call(k.ctx, "place_block", args("item", "copper_block", "x", ownCopper.getX(), "y", ownCopper.getY(), "z", ownCopper.getZ()));
		check(placedCopper.ok(), "銅方塊應該放好：" + placedCopper.text());
		k.ctx.waitTicks(5);
		useWith(k, "honeycomb", ownCopper);
		k.ctx.waitTicks(10);
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(ownCopper).is(Blocks.COPPER_BLOCK.waxed().unaffected())),
			"自己的銅方塊應該上蠟成功");
		check(k.ctx.computeOnClient(mc -> k.agent().guard.isOwned(ownCopper)),
			"自己的銅方塊上蠟後不該失去所有權");

		System.out.println("[ok] 自有方塊所有權(門雙格與銅方塊上蠟)");
	}

	/** 更換種類的方塊受保護。簡化：向帳本注入舊紀錄，模擬離線期間沒有收到單格更新。 */
	private void staleOwnership(TestKit k, BlockPos c, TestKit.Friend friend) {
		k.start();
		BlockPos at = c.offset(0, 0, 2);
		friend.place(at, Blocks.OAK_PLANKS.defaultBlockState());
		check(k.waitUntil(TestKit.ticks(2), mc -> mc.level.getBlockState(at).is(Blocks.OAK_PLANKS)), "朋友的方塊沒有同步");
		k.ctx.runOnClient(mc -> {
			var ledger = k.agent().ledger;
			String dim = blockagent.game.world.RuleGuard.dim(mc.level);
			long now = k.agent().tick();
			String old = blockagent.game.world.RuleGuard.blockId(Blocks.STONE_BRICKS.defaultBlockState());
			ledger.expectPlacement(dim, at.asLong(), old, now);
			ledger.onBlockUpdate(dim, at.asLong(), old, false, now, false);
		});
		var broke = k.ai.call(k.ctx, "break_block", args("x", at.getX(), "y", at.getY(), "z", at.getZ()));
		k.expectError(broke, "RULE_PROTECTED_BLOCK", "帳本有不同種類的舊紀錄時，朋友的方塊仍受保護");
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(at).is(Blocks.OAK_PLANKS)), "朋友的木板應保留");
	}

	/**
	 * 挖礦遇到朋友的木板包住唯一的礦：牆沒被拆、礦沒被採，任務以被擋住(PATH_BLOCKED)結束(CalculationContextMixin)。
	 * 這裡只驗保護別人的建築；是尋路自己判定到不了、還是卡住後被脫困反射打斷，只印出來不當成失敗
	 * (尋路該在預算內自己判定，見 docs/KNOWN_ISSUES.md R93)。
	 * 簡化：礦只有一塊，被伺服器直接放的木板整個包住；範圍內沒有別的礦。
	 */
	private void protectedMine(TestKit k, BlockPos c, TestKit.Friend ming) {
		BlockPos ore = c.offset(-10, 1, 10);
		for (BlockPos p : BlockPos.betweenClosed(ore.offset(-1, -1, -1), ore.offset(1, 1, 1))) {
			ming.place(p.immutable(), Blocks.OAK_PLANKS.defaultBlockState());
		}
		k.setBlock(ore, Blocks.GOLD_ORE.defaultBlockState());
		k.give("minecraft:iron_pickaxe", 1);
		k.ctx.waitTicks(5);
		int logMark = TestKit.mark(k);
		var r = k.ai.call(k.ctx, "mine", args("block", "gold_ore", "count", 1, "radius", 24));
		String text = r.text();
		if (r.ok()) {
			// 預設 wait_sec=30：多半已經把結果接在回應後面，沒有的話再等事件
			text = TestKit.untilEnds(k, text, 60);
			check(text.contains("[PROMPT] task_failed: task=mine code=PATH_BLOCKED"), "礦被別人的牆包住時應以被擋住(PATH_BLOCKED)結束：" + text);
			NavOutcome outcome = k.agent().nav.state().outcome();
			String logText = TestKit.since(k, logMark);
			check(outcome != null, "應留下尋路結案結果：" + logText);
			check("pathfinder".equals(outcome.decidedBy()),
				"應由尋路器判定無路(decided_by=pathfinder)，實際：" + outcome.summary());
			check(outcome.reason() == NavOutcome.Reason.NO_PATH,
				"尋路器應回報 NO_PATH，不該是預算耗盡或其他失敗：" + outcome.summary());
			check(outcome.expandedNodes() <= SearchConfig.DEFAULT_TOTAL_BUDGET,
				"展開節點應在預算內：" + outcome.summary());
			check(!logText.contains("unstuck_start"), "不應由脫困反射中斷：" + logText);
			System.out.println("[nav] mine_respects_friend_wall " + outcome.summary());
		} else {
			check(text.contains("PATH_BLOCKED"), "開工前就拒絕時也要是「被別人的方塊擋住」(PATH_BLOCKED)，不是別的原因：" + text);
		}
		boolean intact = k.server.computeOnServer(s -> {
			for (BlockPos p : BlockPos.betweenClosed(ore.offset(-1, -1, -1), ore.offset(1, 1, 1))) {
				if (!p.equals(ore) && !s.overworld().getBlockState(p).is(Blocks.OAK_PLANKS)) return false;
			}
			return true;
		});
		check(intact, "挖礦時拆了朋友的木板");
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(ore).is(Blocks.GOLD_ORE)), "牆裡的金礦應該還在");
		int gold = k.ctx.computeOnClient(mc -> blockagent.game.Inv.count(mc.player, st -> st.is(net.minecraft.world.item.Items.RAW_GOLD) || st.is(net.minecraft.world.item.Items.GOLD_ORE)));
		check(gold == 0, "不該採到牆裡的金礦，背包卻有 " + gold + " 個");
		System.out.println("[ok] 挖礦被朋友的牆擋下，木板完好：" + text.lines().filter(l -> l.contains("task_failed") || l.startsWith("ERR")).findFirst().orElse(text));
	}

	/**
	 * 自己放的木板牆：goto 要繞過去不能拆，break_block 還是能拆。
	 * 簡化：牆只有 3×2，旁邊是空地，直接繞得過去。
	 */
	private void pathKeepsOwnWall(TestKit k, BlockPos c) {
		// 自己放的木板牆，goto 必須繞路而不能拆牆，但 break_block 仍可直接拆
		BlockPos wallBase = c.offset(3, 0, -1);
		k.give("minecraft:oak_planks", 6);
		k.give("minecraft:stone_axe", 1);
		k.ctx.waitTicks(5);
		for (int dz = 0; dz < 3; dz++) {
			for (int dy = 0; dy < 2; dy++) {
				BlockPos wp = wallBase.offset(0, dy, dz);
				var pr = k.ai.call(k.ctx, "place_block", args("item", "oak_planks", "x", wp.getX(), "y", wp.getY(), "z", wp.getZ()));
				check(pr.ok(), "放置自家木板牆失敗：" + pr.text());
			}
		}
		k.ctx.waitTicks(5);
		BlockPos dest = c.offset(5, 0, 0);
		var go = k.ai.call(k.ctx, "goto", args("x", dest.getX(), "y", dest.getY(), "z", dest.getZ()));
		String goText = TestKit.untilEnds(k, go.text(), 30);
		check(go.ok() && goText.contains("task_done: task=goto"), "goto 應繞過自有牆抵達目標：" + goText);
		boolean wallIntact = k.server.computeOnServer(s -> {
			for (int dz = 0; dz < 3; dz++) {
				for (int dy = 0; dy < 2; dy++) {
					if (!s.overworld().getBlockState(wallBase.offset(0, dy, dz)).is(Blocks.OAK_PLANKS)) return false;
				}
			}
			return true;
		});
		check(wallIntact, "Baritone 尋路拆毀了自己的木板牆");
		var br = k.ai.call(k.ctx, "break_block", args("x", wallBase.getX(), "y", wallBase.getY(), "z", wallBase.getZ()));
		String brText = TestKit.untilEnds(k, br.text(), 20);
		check(br.ok() && brText.contains("task_done: task=break_block"), "break_block 仍應能主動拆自己的木板：" + brText);

		System.out.println("[ok] 尋路不拆自己的牆，break_block 還能拆");
	}

	/**
	 * 以天然材質(紫水晶塊、凝灰岩、原木)正式蓋成的屋牆與鐵門，尋路遇阻時不可挖穿，但 break_block 仍可主動拆(R89)。
	 * 簡化：於平地以 place_block 蓋出 3×3 有頂小屋並裝上無開關鐵門。
	 */
	private void pathKeepsOwnNaturalWall(TestKit k, BlockPos c) {
		k.give("minecraft:amethyst_block", 4);
		k.give("minecraft:oak_log", 4);
		k.give("minecraft:tuff", 16);
		k.give("minecraft:iron_door", 1);
		k.give("minecraft:diamond_pickaxe", 1);
		k.give("minecraft:diamond_axe", 1);
		k.ctx.waitTicks(5);

		// 3×3 封頂小屋：x = c+2..c+4, z = c-1..c+1, y..y+2；門口在 (c+2, y, c)
		List<BlockPos> roomBlocks = new java.util.ArrayList<>();
		for (int dy = 0; dy < 2; dy++) {
			for (int dx = 2; dx <= 4; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					if (dx == 3 && dz == 0) continue; // 屋內空間
					if (dx == 2 && dz == 0) continue; // 鐵門位置最後放
					String item = dx == 2 ? "amethyst_block" : dx == 3 ? "oak_log" : "tuff";
					BlockPos wp = c.offset(dx, dy, dz);
					var pr = k.ai.call(k.ctx, "place_block", args("item", item, "x", wp.getX(), "y", wp.getY(), "z", wp.getZ()));
					check(pr.ok(), "放置自有天然建材牆失敗：" + item + " at " + wp + " -> " + pr.text());
					roomBlocks.add(wp);
				}
			}
		}
		for (int dx = 2; dx <= 4; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				BlockPos rp = c.offset(dx, 2, dz);
				var pr = k.ai.call(k.ctx, "place_block", args("item", "tuff", "x", rp.getX(), "y", rp.getY(), "z", rp.getZ()));
				check(pr.ok(), "放置凝灰岩屋頂失敗：" + rp + " -> " + pr.text());
				roomBlocks.add(rp);
			}
		}
		BlockPos doorPos = c.offset(2, 0, 0);
		var doorRes = k.ai.call(k.ctx, "place_block", args("item", "iron_door", "x", doorPos.getX(), "y", doorPos.getY(), "z", doorPos.getZ()));
		check(doorRes.ok(), "放置鐵門失敗：" + doorRes.text());
		k.ctx.waitTicks(5);

		BlockPos inside = c.offset(3, 0, 0);
		var go = k.ai.call(k.ctx, "goto", args("x", inside.getX(), "y", inside.getY(), "z", inside.getZ()));
		String goText = TestKit.untilEnds(k, go.text(), 25);
		check(!go.ok() || goText.contains("task_failed:") && goText.contains("PATH_BLOCKED"),
			"無開關鐵門與自有天然材質牆應擋住 goto 回 PATH_BLOCKED：" + goText);

		boolean intact = k.server.computeOnServer(s -> {
			var lvl = s.overworld();
			if (!lvl.getBlockState(doorPos).is(Blocks.IRON_DOOR) || !lvl.getBlockState(doorPos.above()).is(Blocks.IRON_DOOR)) return false;
			for (BlockPos bp : roomBlocks) {
				if (lvl.getBlockState(bp).isAir()) return false;
			}
			return true;
		});
		check(intact, "Baritone 尋路挖穿了自己的紫水晶/凝灰岩/原木屋牆");

		BlockPos breakTarget = c.offset(2, 0, -1);
		var br = k.ai.call(k.ctx, "break_block", args("x", breakTarget.getX(), "y", breakTarget.getY(), "z", breakTarget.getZ()));
		String brText = TestKit.untilEnds(k, br.text(), 20);
		check(br.ok() && brText.contains("task_done: task=break_block"), "break_block 仍應能主動拆自有紫水晶牆：" + brText);

		System.out.println("[ok] 尋路不拆自有紫水晶/凝灰岩/原木屋牆，break_block 仍可拆");
	}

	/**
	 * 人關在一格寬、封頂的石頭小室裡，目的地在東邊。東面那兩格石頭的外側各掛著一支別人放的火把：挖掉石頭火把就會掉。
	 * 往東挖最近，但尋路不能挖撐著火把的石頭，要從別的方向挖出去再繞過去。
	 */
	private void pathKeepsBlockHoldingTorch(TestKit k, BlockPos c) {
		for (int dy = 0; dy < 3; dy++) {
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					if (dx == 0 && dz == 0 && dy < 2) continue;
					k.setBlock(c.offset(dx, dy, dz), Blocks.STONE.defaultBlockState());
				}
			}
		}
		List<BlockPos> torches = List.of(c.offset(2, 0, 0), c.offset(2, 1, 0));
		for (BlockPos torch : torches) {
			k.setBlock(torch, Blocks.WALL_TORCH.defaultBlockState().setValue(WallTorchBlock.FACING, Direction.EAST));
		}
		k.give("minecraft:iron_pickaxe", 1);
		check(k.waitUntil(TestKit.ticks(3), mc -> mc.level.getBlockState(torches.get(1)).is(Blocks.WALL_TORCH)
			&& mc.level.getBlockState(c.offset(1, 2, 1)).is(Blocks.STONE)), "石頭小室與火把應同步");
		k.cmd("tp @p " + TestKit.pos(c));
		k.ctx.waitTicks(5);

		BlockPos dest = c.offset(4, 0, 0);
		String go = TestKit.untilDone(k, k.ai.call(k.ctx, "goto", args("x", dest.getX(), "y", dest.getY(), "z", dest.getZ())), 40);
		check(go.contains("task_done: task=goto"), "應從沒掛火把的方向挖出去再繞到目的地：" + go);
		boolean kept = k.server.computeOnServer(s -> {
			for (BlockPos torch : torches) {
				if (!s.overworld().getBlockState(torch).is(Blocks.WALL_TORCH)) return false;
				if (!s.overworld().getBlockState(torch.west()).is(Blocks.STONE)) return false;
			}
			return true;
		});
		check(kept, "撐著火把的兩格石頭與火把都要留著");
	}

	/**
	 * 人關在一格寬、封頂的石頭小室裡，目的地在東邊。東面牆的正上方擺著別人的箱子：往東挖最近，但會挖掉箱子正下方那一格；
	 * 南北兩面在斜角碰到箱子。四面都是挖兩格，所以要從離箱子最遠的西面挖出去再繞過去，東、南、北三面都留著。
	 */
	private void pathDigsAwayFromChest(TestKit k, BlockPos c) {
		for (int dy = 0; dy < 3; dy++) {
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					if (dx == 0 && dz == 0 && dy < 2) continue;
					k.setBlock(c.offset(dx, dy, dz), Blocks.STONE.defaultBlockState());
				}
			}
		}
		BlockPos chest = c.offset(1, 2, 0);
		k.setBlock(chest, Blocks.CHEST.defaultBlockState());
		k.give("minecraft:iron_pickaxe", 1);
		check(k.waitUntil(TestKit.ticks(3), mc -> mc.level.getBlockState(chest).is(Blocks.CHEST)
			&& mc.level.getBlockState(c.offset(1, 1, 1)).is(Blocks.STONE)), "石頭小室與箱子應同步");
		k.cmd("tp @p " + TestKit.pos(c));
		k.ctx.waitTicks(5);

		BlockPos dest = c.offset(4, 0, 0);
		String go = TestKit.untilDone(k, k.ai.call(k.ctx, "goto", args("x", dest.getX(), "y", dest.getY(), "z", dest.getZ())), 40);
		check(go.contains("task_done: task=goto"), "應從離箱子最遠的那一面挖出去再繞到目的地：" + go);
		String dug = k.server.computeOnServer(s -> {
			StringBuilder gone = new StringBuilder();
			for (int dy = 0; dy < 2; dy++) {
				for (BlockPos wall : List.of(c.offset(1, dy, 0), c.offset(0, dy, 1), c.offset(0, dy, -1))) {
					if (!s.overworld().getBlockState(wall).is(Blocks.STONE)) gone.append(' ').append(wall.toShortString());
				}
			}
			return gone.toString();
		});
		check(dug.isEmpty(), "箱子正下方與旁邊的牆都不該挖：" + dug);
	}

	/**
	 * 1) 有 4 格高圍牆與城門繞行路時，尋路優先走門而不是疊土翻牆(blockPlacementPenalty)；
	 * 2) 無門封閉深坑時仍可疊土脫困，且疊出的墊腳土塊記為尋路墊腳，後續尋路可拆但正式牆體仍禁拆(R89)。
	 * 簡化：圍牆以指令放置並用 markOwned 記為自有正式方塊，以聚焦測試 Baritone 尋路成本與墊腳帳本追蹤。
	 */
	private void pathPrefersGateOverPillaringAndTracksScaffold(TestKit k, BlockPos c) {
		// 1) 4 格高封閉圍院(x=c-12..c+12, z=c-4..c+2)，僅東南側 x=c+10..c+11 開門洞
		List<BlockPos> wallCells = new java.util.ArrayList<>();
		for (int dy = 0; dy < 4; dy++) {
			for (int dx = -12; dx <= 12; dx++) {
				for (int dz = -4; dz <= 2; dz++) {
					boolean perimeter = dx == -12 || dx == 12 || dz == -4 || dz == 2;
					if (!perimeter) continue;
					boolean gate = dz == 2 && (dx == 10 || dx == 11) && dy < 3;
					if (gate) continue;
					BlockPos wp = c.offset(dx, dy, dz);
					k.setBlock(wp, Blocks.TUFF.defaultBlockState());
					wallCells.add(wp);
				}
			}
		}
		k.give("minecraft:dirt", 64);
		check(k.waitUntil(TestKit.ticks(3), mc -> mc.level.getBlockState(c.offset(12, 3, 2)).is(Blocks.TUFF)), "圍院牆體應同步");
		k.ctx.runOnClient(mc -> {
			for (BlockPos wp : wallCells) k.agent().tracker.markOwned(wp, mc.level.getBlockState(wp));
		});
		k.cmd("tp @p " + TestKit.pos(c.offset(-10, 0, 0)));
		k.ctx.waitTicks(5);

		BlockPos outside = c.offset(-10, 0, 4);
		String gateGo = TestKit.untilDone(k, k.ai.call(k.ctx, "goto",
			args("x", outside.getX(), "y", outside.getY(), "z", outside.getZ())), 35);
		check(gateGo.contains("task_done: task=goto"), "有城門時應順利走門繞出圍院：" + gateGo);
		int dirtLeft = k.server.computeOnServer(s -> k.me(s).getInventory().countItem(Items.DIRT));
		check(dirtLeft == 64, "有城門繞行時不應疊土翻牆，剩餘泥土=" + dirtLeft);

		// 2) 無門的 1×1、3 格高封閉井(x=c, z=c+7, y..y+2)，確認無路時仍可疊土爬出且墊腳進帳本標記為 pathScaffold
		BlockPos pitCenter = c.offset(0, 0, 7);
		List<BlockPos> pitWalls = new java.util.ArrayList<>();
		for (int dy = 0; dy < 3; dy++) {
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					if (dx == 0 && dz == 0) continue;
					BlockPos wp = pitCenter.offset(dx, dy, dz);
					k.setBlock(wp, Blocks.TUFF.defaultBlockState());
					pitWalls.add(wp);
				}
			}
		}
		check(k.waitUntil(TestKit.ticks(3), mc -> mc.level.getBlockState(pitCenter.offset(1, 2, 1)).is(Blocks.TUFF)), "封閉井牆體應同步");
		k.ctx.runOnClient(mc -> {
			for (BlockPos wp : pitWalls) k.agent().tracker.markOwned(wp, mc.level.getBlockState(wp));
		});
		k.cmd("tp @p " + TestKit.pos(pitCenter));
		k.ctx.waitTicks(5);

		BlockPos escapeDest = c.offset(0, 0, 11);
		String escapeGo = TestKit.untilDone(k, k.ai.call(k.ctx, "goto",
			args("x", escapeDest.getX(), "y", escapeDest.getY(), "z", escapeDest.getZ())), 30);
		check(escapeGo.contains("task_done: task=goto"), "無城門時仍應可疊土脫困：" + escapeGo);

		List<BlockPos> placedScaffolds = new java.util.ArrayList<>();
		for (int dy = 0; dy < 3; dy++) {
			BlockPos sp = pitCenter.above(dy);
			if (k.server.computeOnServer(s -> s.overworld().getBlockState(sp).is(Blocks.DIRT))) {
				placedScaffolds.add(sp);
			}
		}
		check(!placedScaffolds.isEmpty(), "無門封閉井應透過 Baritone 疊出泥土墊腳");
		check(k.waitUntil(TestKit.ticks(2), mc -> {
			String dim = blockagent.game.world.RuleGuard.dim(mc.level);
			for (BlockPos sp : placedScaffolds) {
				if (!k.agent().ledger.isOwned(dim, sp.asLong()) || !k.agent().ledger.isPathScaffold(dim, sp.asLong())) return false;
				if (!k.agent().guard.canPathBreak(sp.getX(), sp.getY(), sp.getZ(), mc.level.getBlockState(sp))) return false;
			}
			BlockPos sampleWall = pitWalls.getFirst();
			return !k.agent().ledger.isPathScaffold(dim, sampleWall.asLong())
				&& !k.agent().guard.canPathBreak(sampleWall.getX(), sampleWall.getY(), sampleWall.getZ(), mc.level.getBlockState(sampleWall));
		}), "墊腳土塊應標記為尋路墊腳且可拆，正式凝灰岩牆應禁拆");

		// 3) 打開南北 1 格寬通道連往封頂盲室(pitCenter.north(2))、清空身上泥土只留鏟子：尋路唯一入口須拆掉自放墊腳泥土，不傷正式牆體
		k.clearInventory();
		k.give("minecraft:iron_shovel", 1);
		List<BlockPos> chamberWalls = new java.util.ArrayList<>();
		for (int dz = -3; dz <= -1; dz++) {
			for (int dx = -1; dx <= 1; dx++) {
				for (int dy = 0; dy < 3; dy++) {
					boolean inside = dx == 0 && dz == -2 && dy < 2;
					boolean doorway = dx == 0 && dz == -1 && dy < 2;
					if (inside || doorway) continue;
					BlockPos wp = pitCenter.offset(dx, dy, dz);
					k.setBlock(wp, Blocks.TUFF.defaultBlockState());
					chamberWalls.add(wp);
				}
			}
		}
		k.setBlock(pitCenter.north(), Blocks.AIR.defaultBlockState());
		k.setBlock(pitCenter.north().above(), Blocks.AIR.defaultBlockState());
		k.setBlock(pitCenter.south(), Blocks.AIR.defaultBlockState());
		k.setBlock(pitCenter.south().above(), Blocks.AIR.defaultBlockState());
		BlockPos shaftCap = pitCenter.above(3);
		k.setBlock(shaftCap, Blocks.TUFF.defaultBlockState());
		chamberWalls.add(shaftCap);
		BlockPos northChamber = pitCenter.north(2);
		check(k.waitUntil(TestKit.ticks(3), mc -> mc.level.getBlockState(shaftCap).is(Blocks.TUFF)
			&& mc.level.getBlockState(northChamber).isAir()
			&& mc.level.getBlockState(pitCenter.north()).isAir()
			&& mc.level.getBlockState(pitCenter.south()).isAir()), "通道開口與封頂盲室應同步");
		k.ctx.runOnClient(mc -> {
			for (BlockPos wp : chamberWalls) k.agent().tracker.markOwned(wp, mc.level.getBlockState(wp));
		});
		k.cmd("tp @p " + TestKit.pos(pitCenter.south(2)));
		k.ctx.waitTicks(5);

		String clearGo = TestKit.untilDone(k, k.ai.call(k.ctx, "goto",
			args("x", northChamber.getX(), "y", northChamber.getY(), "z", northChamber.getZ())), 25);
		check(clearGo.contains("task_done: task=goto"), "尋路遇阻時應可拆掉先前疊的墊腳土塊通過：" + clearGo);
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(pitCenter).isAir()
			&& s.overworld().getBlockState(pitCenter.above()).isAir()), "通道裡的墊腳泥土應被清開");
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(pitCenter.west()).is(Blocks.TUFF)
			&& s.overworld().getBlockState(pitCenter.east()).is(Blocks.TUFF)), "通道兩側正式凝灰岩牆應完好");

		System.out.println("[ok] 有門優先走門不亂疊土、無路可疊土脫困並區分墊腳與正式牆體");
	}

	/**
	 * 朋友公開說話：AI 收到原文、模組不自己做事；三種私訊都不交給 AI。
	 * 簡化：朋友是假玩家，聊天和私訊由伺服器直接送給玩家；外掛的私訊用一行系統訊息模擬。
	 */
	private void chatFromFriends(TestKit k, TestKit.Friend ming) {
		// (a) 朋友公開說話：AI 收到原文
		int before = TestKit.ACTIONS.get();
		ming.say("好餓");
		String ev = k.eventsUntil("好餓", 20);
		check(ev.contains("chat: Ming=\"好餓\"") || ev.contains("Ming=\"好餓\""), "應該收到原文「好餓」，實際事件：" + ev);
		System.out.println("[ok] 收到：" + ev.strip());

		// (b) 說話後模組沒有自動做任何事
		k.ctx.waitTicks(20);
		check(TestKit.ACTIONS.get() == before, "朋友說話後模組送出了 " + (TestKit.ACTIONS.get() - before) + " 個操作");
		check(!k.ctx.computeOnClient(mc -> k.agent().nav.state().active()), "導航不應該啟動");
		check(!k.agent().tasks.hasActiveTask(), "不應該有任務");

		// (c) 三種私訊都不會進到事件佇列或聊天紀錄
		k.agent().events.drainAll();
		ming.whisper("秘密一號");
		ming.teamWhisper("秘密二號");
		ming.pluginWhisper("秘密三號");
		k.ctx.waitTicks(10);
		String queued = k.agent().events.drainAll().toString();
		var chat = k.ai.call(k.ctx, "get_chat", args("count", 100));
		for (String secret : List.of("秘密一號", "秘密二號", "秘密三號")) {
			check(!queued.contains(secret), "私訊「" + secret + "」出現在事件佇列裡");
			check(!chat.text().contains(secret), "私訊「" + secret + "」出現在 get_chat 裡");
		}
		System.out.println("[ok] 沒有自動行為，三種私訊都沒有交給 AI");
	}

	/**
	 * say 加 [AI] 前綴、擋指令；AI 發言時不加前綴或送指令，最後防線丟掉。
	 * 簡化：發言間隔設成 0；最後防線用直接呼叫連線的 sendChat、sendCommand 模擬。
	 */
	private void aiChatGuard(TestKit k) {
		var a = k.agent();
		a.chatPolicy.setMinIntervalMs(0);
		SERVER_CHAT.clear();

		var ok = k.ai.call(k.ctx, "say", args("text", "你好"));
		check(ok.ok(), "say 失敗：" + ok.text());
		k.ctx.waitTicks(10);
		check(SERVER_CHAT.contains("[AI] 你好"), "伺服器應該收到「[AI] 你好」，實際：" + SERVER_CHAT);

		k.expectError(k.ai.call(k.ctx, "say", args("text", "/give @s diamond")), "CHAT_BLOCKED", "擋下指令");

		// 最後防線(ClientPacketListenerMixin)：AI 發言中不加前綴就送出 → 被丟棄；送指令 → 被丟棄
		k.ctx.runOnClient(mc -> ChatGateway.withAiFlag(() -> {
			mc.getConnection().sendChat("沒有前綴");
			mc.getConnection().sendCommand("give @s diamond");
		}));
		k.ctx.waitTicks(10);
		check(!SERVER_CHAT.contains("沒有前綴"), "沒有前綴的發言應該被最後防線丟棄");
		check(SERVER_CHAT.stream().allMatch(m -> m.startsWith("[AI] ")), "伺服器收到的每一則都要有 [AI]：" + SERVER_CHAT);
		System.out.println("[ok] 伺服器收到的全部聊天：" + SERVER_CHAT);

	}

	/**
	 * AI 控制中，其他來源的聊天和指令一律擋下；使用者自己從聊天畫面打的放行。
	 * 簡化：使用者自己打字用 ChatScreen.handleChatInput 模擬，不是真的開聊天畫面打字。
	 */
	private void chatDefaultBlock(TestKit k) {
		// AI 在控制時預設要檢查，沒有包 withAiFlag 的聊天和指令(含點連結的 sendUnattendedCommand)也一樣
		SERVER_SAY.clear();
		k.ctx.runOnClient(mc -> {
			mc.getConnection().sendChat("沒有旗標");
			mc.getConnection().sendCommand("me 沒有旗標的指令");
			mc.getConnection().sendUnattendedCommand("me 點連結的指令", null);
		});
		k.ctx.waitTicks(10);
		check(!SERVER_CHAT.contains("沒有旗標"), "AI 控制中沒有前綴的聊天應該被丟棄：" + SERVER_CHAT);
		check(SERVER_SAY.isEmpty(), "AI 控制中的指令應該被丟棄：" + SERVER_SAY);
		// 使用者自己在聊天畫面打的放行(聊天和指令都是)
		k.ctx.runOnClient(mc -> {
			var screen = new net.minecraft.client.gui.screens.ChatScreen("", false);
			screen.handleChatInput("使用者自己說的", false);
			screen.handleChatInput("/me 使用者的指令", false);
		});
		k.ctx.waitTicks(10);
		check(SERVER_CHAT.contains("使用者自己說的"), "使用者從聊天畫面打的應該送出：" + SERVER_CHAT);
		check(SERVER_SAY.contains("使用者的指令"), "使用者從聊天畫面打的指令應該送出：" + SERVER_SAY);
		System.out.println("[ok] 預設檢查：其他來源的聊天和指令被丟棄，使用者從聊天畫面送出的放行");
	}

	/** 手上換成指定工具，直接對方塊按右鍵(走最後防線，不經過工具)。 */
	private static void useWith(TestKit k, String item, BlockPos target) {
		var eq = k.ai.call(k.ctx, "equip", args("item", item));
		check(eq.ok(), "換上 " + item + " 失敗：" + eq.text());
		k.ctx.runOnClient(mc -> mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND,
			new BlockHitResult(Vec3.atCenterOf(target), Direction.UP, target, false)));
	}
	/** 在平地用真正的水晶和弓；假玩家的兩個位置都在彈道側面。 */
	private static void crystalAllyDuringDraw(TestKit k, BlockPos c, TestKit.Friend ally) {
		k.start();
		k.cmd("difficulty normal");
		k.give("bow", 1);
		k.give("arrow", 4);
		BlockPos at = c.east(14);
		ally.moveTo(at.getX() + 0.5, at.getY(), at.getZ() + 14.5);
		int id = k.server.computeOnServer(s -> {
			var level = s.overworld();
			var crystal = new net.minecraft.world.entity.boss.enderdragon.EndCrystal(level, at.getX() + 0.5, at.getY(), at.getZ() + 0.5);
			level.addFreshEntity(crystal);
			return crystal.getId();
		});
		check(k.waitUntil(20, mc -> mc.level.getEntity(id) != null), "應看到水晶");
		var start = k.ai.call(k.ctx, "shoot", args("item", "bow", "target", id, "wait_sec", 0));
		check(start.ok() && start.text().contains("task_id="), "應開始拉弓：" + start.text());
		check(k.waitUntil(40, mc -> mc.player.isUsingItem() && mc.player.getTicksUsingItem() >= 2), "應進入正式蓄力");
		ally.moveTo(at.getX() + 0.5, at.getY(), at.getZ() + 9.5);
		String result = TestKit.untilEnds(k, start.text(), 6);
		check(result.contains("RULE_PROTECTED_ENTITY") && result.contains("within the crystal explosion"), "放弓前應擋下：" + result);
		check(k.server.computeOnServer(s -> s.overworld().getEntity(id) != null), "水晶應保持完整");
		check(k.ctx.computeOnClient(mc -> blockagent.game.Inv.count(mc.player, net.minecraft.world.item.Items.ARROW)) == 4,
			"發射擋下時箭數應保持不變");
	}

	/** 在共享場地控制回包抵達時間，並由正常伺服器方塊封包確認或覆寫。 */
	private void placementConfirmationWindow(TestKit k, BlockPos c) {
		k.start();
		var model = Blocks.OAK_PLANKS.defaultBlockState();
		for (int delay : new int[]{10, 11, blockagent.core.OwnershipLedger.CONFIRM_TICKS + 1}) {
			BlockPos at = c.offset(4, 1, delay == 10 ? 0 : delay == 11 ? 1 : 2);
			long sent = k.agent().tick();
			var confirmation = k.ctx.computeOnClient(mc -> {
				k.agent().tracker.onPlaceAttempt(at, model);
				return k.agent().tracker.confirmPlacement(mc.level, at, model.getBlock());
			});
			check(k.waitUntil(delay + 10, _ -> k.agent().tick() >= sent + delay), "放置等待 tick 應推進");
			k.setBlock(at, model);
			check(k.waitUntil(30, _ -> confirmation.isDone()), "方塊更新應結束等待");
			boolean timely = delay <= blockagent.core.OwnershipLedger.CONFIRM_TICKS;
			check((confirmation.join().state() != null) == timely, "確認結果應與回包時限一致，tick=" + delay);
			check(k.ctx.computeOnClient(mc -> k.agent().guard.isOwned(mc.level, at)) == timely, "帳本應與確認結果一致");
			if (timely) {
				k.setBlock(at, Blocks.STONE.defaultBlockState());
				check(k.waitUntil(30, mc -> !k.agent().guard.isOwned(mc.level, at)), "他人替換後應清掉所有權");
			}
		}
		// 同一個座標先回別種方塊，再出現原本期望的方塊。過去的預測不能替別人取得所有權。
		BlockPos rejected = c.offset(4, 1, 3);
		var refused = k.ctx.computeOnClient(mc -> {
			k.agent().tracker.onPlaceAttempt(rejected, model);
			return k.agent().tracker.confirmPlacement(mc.level, rejected, model.getBlock());
		});
		k.setBlock(rejected, Blocks.STONE.defaultBlockState());
		check(k.waitUntil(30, mc -> refused.isDone() && mc.level.getBlockState(rejected).is(Blocks.STONE)), "應收到伺服器覆寫");
		check(refused.join().state() != null && refused.join().state().is(Blocks.STONE)
			&& refused.join().outcome().equals("mismatch"), "不能將其他方塊當成放置成功 " + refused.join());
		k.setBlock(rejected, model);
		check(k.waitUntil(30, mc -> mc.level.getBlockState(rejected).equals(model)), "應收到後續同材質方塊");
		check(k.ctx.computeOnClient(mc -> !k.agent().guard.isOwned(mc.level, rejected)
			&& !k.agent().tracker.placementPending(rejected)), "已拒絕的放置不能在後續回送復活");
	}

	/**
	 * 放置後、伺服器 ack 前先收到這格放置前的舊狀態，自己放的方塊仍要記成自己的。
	 * 實玩中這筆舊狀態來自原版 forceSendPlayerSupportBlocks：階梯下挖時伺服器看到玩家踩空，
	 * 重送腳下(也就是剛挖空、正要插火把的那格)方塊，比火把放置先到。
	 * 簡化：在送出放置的同一 tick 由客戶端封包處理器直接收一筆 air 更新，模擬那筆重送。
	 */
	private void staleUpdateBeforeAck(TestKit k, BlockPos c) {
		k.start();
		k.give("minecraft:torch", 4);
		BlockPos at = c.offset(1, 0, 1);
		check(k.waitUntil(20, mc -> mc.level.getBlockState(at).isAir() && !mc.level.getBlockState(at.below()).isAir()), "放置格應是空氣、下方有地板");
		boolean placed = k.ctx.computeOnClient(mc -> {
			if (!blockagent.game.Agent.get().hands.hold(mc, s -> s.is(net.minecraft.world.item.Items.TORCH))) return false;
			if (!blockagent.game.act.Moves.useOn(mc, at.below(), Direction.UP).consumesAction()) return false;
			mc.getConnection().handleBlockUpdate(
				new net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket(at, Blocks.AIR.defaultBlockState()));
			return true;
		});
		check(placed, "應送出火把放置");
		check(k.waitUntil(40, mc -> mc.level.getBlockState(at).is(Blocks.TORCH) && k.agent().guard.isOwned(mc.level, at)),
			"舊狀態先到時，自己放的火把仍應記成自己的");
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(at).is(Blocks.TORCH)), "伺服器應放下火把");
		check(k.ctx.computeOnClient(mc -> k.agent().guard.canBreak(mc.level, at).allowed()), "自己放的火把應可拆");
	}

}
