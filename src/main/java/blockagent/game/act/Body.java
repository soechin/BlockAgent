package blockagent.game.act;

import blockagent.core.body.Channel;
import blockagent.core.body.Claims;
import blockagent.mixin.ToggleKeyMappingInvoker;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.ToggleKeyMapping;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.phys.Vec3;

import java.util.EnumSet;
import java.util.Set;

/**
 * 移動鍵的唯一出口：反射、任務、戰鬥每個 tick 說這一 tick 要按哪些鍵({@link #press})，tick 結尾由 {@link #commit} 一次按下，
 * 上一 tick 按著而這一 tick 沒人要的鍵自動放開。所以沒有人需要記自己按過什麼，也不必在結束、被打斷時收拾按鍵。
 * 使用鍵不在這裡：它一按就開始使用物品，要按到用完，由 {@code Hands} 管。
 * <p>
 * Baritone 走路時自己接管輸入，不看這些鍵；這裡的鍵只在它沒在走時有作用。
 */
public final class Body {
	public enum Key {FORWARD, BACK, LEFT, RIGHT, JUMP, SNEAK, SPRINT}

	/**
	 * 把水平方向拆成前後、左右鍵的門檻：方向在視角座標的分量超過這個值才按那個鍵。
	 * cos 67.5° ≈ 0.38，等於把一圈分成八個 45° 的方向(正前、右前、正右…)。
	 */
	private static final double AXIS_THRESHOLD = 0.38;

	/** 實際的按鍵；單元測試換成假的。 */
	interface Keys {
		void press(Key key);

		void release(Key key);

		/** 這個鍵是切換式的而且現在開著(使用者把潛行或衝刺設成切換，按過一次就一直開著)。 */
		boolean toggledOn(Key key);
	}

	private final Set<Key> wanted = EnumSet.noneOf(Key.class);
	private final Set<Key> held = EnumSet.noneOf(Key.class);
	private final Claims claims;

	/** @param claims 通道現在讓給誰；任務在反射拿著腳的時候按鍵會被擋下 */
	public Body(Claims claims) {
		this.claims = claims;
	}

	/** 這一 tick 要按住這個鍵；下一 tick 還要就再說一次。 */
	public void press(Key key) {
		claims.need(Channel.MOVE);
		wanted.add(key);
	}

	public void press(Key key, boolean on) {
		if (on) press(key);
	}

	/**
	 * 這一 tick 往 {@code dir}(水平)走：依目前的視角拆成前後、左右鍵。回傳有沒有按前進(只有往前才能衝刺)。
	 */
	public boolean walk(LocalPlayer p, Vec3 dir) {
		double yaw = Math.toRadians(p.getYRot());
		double forward = dir.x * -Math.sin(yaw) + dir.z * Math.cos(yaw);
		double left = dir.x * Math.cos(yaw) + dir.z * Math.sin(yaw);
		press(Key.FORWARD, forward > AXIS_THRESHOLD);
		press(Key.BACK, forward < -AXIS_THRESHOLD);
		press(Key.LEFT, left > AXIS_THRESHOLD);
		press(Key.RIGHT, left < -AXIS_THRESHOLD);
		return forward > AXIS_THRESHOLD;
	}

	/** tick 結尾：按下這一 tick 要的鍵，放開沒人要的。 */
	public void commit(Minecraft mc) {
		if (mc.options == null) {
			wanted.clear();
			return;
		}
		commit(new GameKeys(mc));
	}

	void commit(Keys keys) {
		for (Key key : Key.values()) {
			if (wanted.contains(key)) {
				keys.press(key);
				held.add(key);
			} else if (held.remove(key) || keys.toggledOn(key)) {
				// 切換式的潛行、衝刺：使用者交出控制前開著的也關掉，不然角色會一路蹲著走
				keys.release(key);
			}
		}
		wanted.clear();
	}

	/** AI 開始或恢復控制角色：使用者交出控制前按著的移動鍵全部放開，之後只有這裡會按。 */
	public void takeOver(Minecraft mc) {
		wanted.clear();
		held.clear();
		if (mc.options == null) return;
		Keys keys = new GameKeys(mc);
		for (Key key : Key.values()) keys.release(key);
	}

	/** 不在控制角色的期間(暫停、死掉等重生)：只放開自己按著的鍵，使用者按的不碰。 */
	public void letGo(Minecraft mc) {
		wanted.clear();
		if (held.isEmpty() || mc.options == null) return;
		Keys keys = new GameKeys(mc);
		for (Key key : held) keys.release(key);
		held.clear();
	}

	/** 這一 tick 先前說要按的不算了(同一 tick 裡改變主意，例如決定站定舉盾)。 */
	public void cancel(Key... keys) {
		for (Key key : keys) wanted.remove(key);
	}

	/** 這一 tick 到目前為止說要按的全部不算。 */
	public void cancelAll() {
		wanted.clear();
	}

	/**
	 * 換人接手(任務被反射暫停、任務結束、反射結束)：前一個人說要按的不算，按著的鍵立刻放開，不等 tick 結尾。
	 * 任務可能在 tick 之外結束(AI 呼叫 stop)，等到下一個 tick 結尾才放開的話角色會多走一 tick。
	 */
	public void handOver(Minecraft mc) {
		wanted.clear();
		commit(mc);
	}

	/** 這一 tick 不走動：前後左右四個鍵都不按。 */
	public void standStill() {
		cancel(Key.FORWARD, Key.BACK, Key.LEFT, Key.RIGHT);
	}

	/** 把控制交還給使用者(暫停、接手、結束)：放開所有按鍵，包含動作鍵。 */
	public void surrender() {
		wanted.clear();
		held.clear();
		KeyMapping.releaseAll();
	}

	private static KeyMapping mapping(Minecraft mc, Key key) {
		var o = mc.options;
		return switch (key) {
			case FORWARD -> o.keyUp;
			case BACK -> o.keyDown;
			case LEFT -> o.keyLeft;
			case RIGHT -> o.keyRight;
			case JUMP -> o.keyJump;
			case SNEAK -> o.keyShift;
			case SPRINT -> o.keySprint;
		};
	}

	/**
	 * 原版的按鍵。切換式的鍵(26.3 javap {@code ToggleKeyMapping.setDown})：{@code setDown(true)} 是「切換一次」、
	 * {@code setDown(false)} 沒有作用，所以只在還沒開時按，放開用原版的 {@code reset}。
	 */
	private record GameKeys(Minecraft mc) implements Keys {
		@Override
		public void press(Key key) {
			KeyMapping m = mapping(mc, key);
			if (!(m instanceof ToggleKeyMapping) || !m.isDown()) m.setDown(true);
		}

		@Override
		public void release(Key key) {
			KeyMapping m = mapping(mc, key);
			if (m instanceof ToggleKeyMapping toggle) ((ToggleKeyMappingInvoker) toggle).blockagent$reset();
			else m.setDown(false);
		}

		@Override
		public boolean toggledOn(Key key) {
			// 只有設成切換模式時，按鍵才會在沒人按著的情況下留著；按住模式下不是自己按的就不碰
			boolean toggleMode = switch (key) {
				case SNEAK -> mc.options.toggleCrouch().get();
				case SPRINT -> mc.options.toggleSprint().get();
				default -> false;
			};
			return toggleMode && mapping(mc, key).isDown();
		}
	}
}
