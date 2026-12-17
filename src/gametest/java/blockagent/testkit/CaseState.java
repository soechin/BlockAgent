package blockagent.testkit;

import blockagent.core.Session;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.gamerules.GameRules;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 場地設定完的狀態。通過的情境留下的狀態在下一個情境開始前恢復到這裡(接著做的情境除外，見 {@code Arena.continues})：情境借用的代理人、玩家、實體與遊戲規則都還回去，
 * 下一個情境不會收到上一個情境的任務結案、怪物或改過的規則。地形不還原，由各場地自己準備要用的地方。
 * 位置與維度也不還原，每個情境自己傳送到要開始的地方。
 * 停止指令不打斷安全反射：反射在跑時先移除情境期間生出來的實體(反射多半在對付其中的怪)，讓它自己結束
 * (12-17 完整回歸看過情境結束時人重生在骷髏旁，自衛打了 5.5 秒，等滿期限淘汰世界)。
 * 任務或反射還是停不下來時不收拾其他部分：還在動的代理人會再改到世界，這個世界由場地淘汰。
 */
final class CaseState {
	/** 收拾時等任務與反射停下的上限(設計取捨：停止是下一個 tick 的事，5 秒夠任何任務收尾、反射做完手上的動作；逾時淘汰世界)。 */
	static final int SETTLE_TICKS = TestKit.ticks(5);

	private final Session.State session;
	private final GameRules rules;
	private final Difficulty difficulty;
	private final long time;
	private final String weather;
	private final ItemStack[] inventory;
	private final List<MobEffectInstance> effects;
	private final float health;
	private final int food;
	private final float saturation;
	private final GameType mode;
	private final Map<ResourceKey<Level>, Set<UUID>> entities;
	private final int friends;

	private CaseState(TestKit k, MinecraftServer s) {
		session = k.agent().session.state();
		rules = s.getGameRules().copy(s.getWorldData().enabledFeatures());
		difficulty = s.getWorldData().getDifficulty();
		time = s.overworld().getOverworldClockTime();
		weather = weatherOf(s.overworld());
		ServerPlayer p = k.me(s);
		var inv = p.getInventory();
		inventory = new ItemStack[inv.getContainerSize()];
		for (int i = 0; i < inventory.length; i++) inventory[i] = inv.getItem(i).copy();
		effects = new ArrayList<>();
		for (MobEffectInstance e : p.getActiveEffects()) effects.add(new MobEffectInstance(e));
		health = p.getHealth();
		food = p.getFoodData().getFoodLevel();
		saturation = p.getFoodData().getSaturationLevel();
		mode = p.gameMode();
		entities = new HashMap<>();
		for (ServerLevel level : s.getAllLevels()) {
			Set<UUID> ids = new HashSet<>();
			for (Entity e : level.getAllEntities()) if (!(e instanceof Player)) ids.add(e.getUUID());
			entities.put(level.dimension(), ids);
		}
		friends = k.spawnedFriendCount();
	}

	static CaseState take(TestKit k) {
		return k.server.computeOnServer(s -> new CaseState(k, s));
	}

	/**
	 * 恢復到場地設定完的樣子；有收拾到東西時印一行 {@code [close]}，看得出是哪個情境留下了什麼。
	 * 任務或反射在 settleTicks 內停不下來時只移除過情境期間生出來的實體(反射在跑時)，其他都不收拾，
	 * 回傳停不下來的是什麼(要淘汰這個世界)；收拾完回傳 null。
	 */
	String restore(TestKit k, String tag, int settleTicks) {
		List<String> left = new ArrayList<>();
		if (k.agent().tasks.hasActiveTask() || k.agent().reflexes.active() != null) {
			left.add("task_or_reflex");
			k.ai.call(k.ctx, "stop");
			if (k.agent().reflexes.active() != null) {
				int removed = k.server.computeOnServer(this::removeNewEntities);
				if (removed > 0) left.add("entities=" + removed);
			}
			if (!k.waitUntil(settleTicks, mc -> !k.agent().tasks.hasActiveTask() && k.agent().reflexes.active() == null)) {
				return stillRunning(k, tag, settleTicks);
			}
		}
		k.ctx.runOnClient(mc -> k.agent().danger.clear());
		if (k.spawnedFriendCount() > friends) {
			left.add("friends=" + (k.spawnedFriendCount() - friends));
			k.removeSpawnedFriends(friends);
		}
		left.addAll(k.server.computeOnServer(s -> restoreServer(k, s)));
		if (session == Session.State.RUNNING && k.agent().session.state() != Session.State.RUNNING
			&& k.agent().session.state() != Session.State.ENDED) {
			left.add("session=" + k.agent().session.state());
			k.start();
		}
		// 恢復本身也會產生事件(背包、血量)：等客戶端收到同步再清掉，下一個情境從空的佇列開始
		k.ctx.waitTicks(2);
		int events = k.agent().events.drainAll().size();
		if (events > 0) left.add("events=" + events);
		if (!left.isEmpty()) System.out.println("[close] " + tag + " " + String.join(" ", left));
		return null;
	}

	/** 停不下來的任務與反射：{@code <情境> task=<名稱> task_id=<id> reflex=<反射> waited_ticks=<等了幾 tick>}，沒有的寫 none 與 0。 */
	private static String stillRunning(TestKit k, String tag, int waited) {
		return k.ctx.computeOnClient(mc -> {
			var task = k.agent().tasks.current();
			var reflex = k.agent().reflexes.active();
			return tag + " task=" + (task == null ? "none" : task.name()) + " task_id=" + (task == null ? 0 : task.id())
				+ " reflex=" + (reflex == null ? "none" : reflex.id()) + " waited_ticks=" + waited;
		});
	}

	private List<String> restoreServer(TestKit k, MinecraftServer s) {
		List<String> left = new ArrayList<>();
		GameRules now = s.getGameRules();
		long changedRules = now.availableRules().filter(r -> !now.getAsString(r).equals(rules.getAsString(r))).count();
		if (changedRules > 0) {
			left.add("gamerules=" + changedRules);
			now.setAll(rules, s);
		}
		if (s.getWorldData().getDifficulty() != difficulty) {
			left.add("difficulty");
			s.setDifficulty(difficulty, true);
		}
		if (s.overworld().getOverworldClockTime() != time) {
			s.getCommands().performPrefixedCommand(s.createCommandSourceStack().withSuppressedOutput(), "time set " + time);
		}
		if (!weatherOf(s.overworld()).equals(weather)) {
			left.add("weather");
			s.getCommands().performPrefixedCommand(s.createCommandSourceStack().withSuppressedOutput(), "weather " + weather);
		}
		int removed = removeNewEntities(s);
		if (removed > 0) left.add("entities=" + removed);
		restorePlayer(k.me(s), left);
		return left;
	}

	/** 移除場地設定完之後才出現的實體(玩家除外)，回傳移除了幾個。 */
	private int removeNewEntities(MinecraftServer s) {
		int removed = 0;
		for (ServerLevel level : s.getAllLevels()) {
			Set<UUID> kept = entities.getOrDefault(level.dimension(), Set.of());
			List<Entity> extra = new ArrayList<>();
			for (Entity e : level.getAllEntities()) if (!(e instanceof Player) && !kept.contains(e.getUUID())) extra.add(e);
			for (Entity e : extra) e.discard();
			removed += extra.size();
		}
		return removed;
	}

	private void restorePlayer(ServerPlayer p, List<String> left) {
		p.closeContainer();
		var inv = p.getInventory();
		boolean items = false;
		for (int i = 0; i < inventory.length; i++) {
			if (!ItemStack.matches(inv.getItem(i), inventory[i])) {
				items = true;
				inv.setItem(i, inventory[i].copy());
			}
		}
		if (items) left.add("inventory");
		p.removeAllEffects();
		for (MobEffectInstance e : effects) p.addEffect(new MobEffectInstance(e));
		p.setHealth(health);
		p.getFoodData().setFoodLevel(food);
		p.getFoodData().setSaturation(saturation);
		p.clearFire();
		if (p.gameMode() != mode) {
			left.add("gamemode");
			p.setGameMode(mode);
		}
	}

	private static String weatherOf(ServerLevel level) {
		return level.isThundering() ? "thunder" : level.isRaining() ? "rain" : "clear";
	}
}
