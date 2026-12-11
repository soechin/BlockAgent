package blockagent.game.act;

import blockagent.core.body.Claims;
import blockagent.game.act.Body.Key;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BodyTest {
	private static final class Fake implements Body.Keys {
		final Set<Key> down = EnumSet.noneOf(Key.class);
		final Set<Key> toggled = EnumSet.noneOf(Key.class);
		final List<String> calls = new ArrayList<>();

		@Override
		public void press(Key key) {
			down.add(key);
			calls.add("press " + key);
		}

		@Override
		public void release(Key key) {
			down.remove(key);
			toggled.remove(key);
			calls.add("release " + key);
		}

		@Override
		public boolean toggledOn(Key key) {
			return toggled.contains(key);
		}
	}

	@Test
	void keyStaysDownOnlyWhileSomeoneAsksEveryTick() {
		Body body = new Body(new Claims());
		Fake keys = new Fake();
		body.press(Key.FORWARD);
		body.press(Key.JUMP);
		body.commit(keys);
		assertEquals(EnumSet.of(Key.FORWARD, Key.JUMP), keys.down);

		body.press(Key.FORWARD);
		body.commit(keys);
		assertEquals(EnumSet.of(Key.FORWARD), keys.down, "這一 tick 沒人要的跳躍鍵自動放開");

		body.commit(keys);
		assertEquals(EnumSet.noneOf(Key.class), keys.down);
	}

	@Test
	void keysNobodyPressedAreLeftAlone() {
		Body body = new Body(new Claims());
		Fake keys = new Fake();
		keys.down.add(Key.LEFT);
		body.commit(keys);
		assertEquals(EnumSet.of(Key.LEFT), keys.down, "不是自己按的鍵不去放開(可能是使用者按著的)");
		assertEquals(List.of(), keys.calls);
	}

	@Test
	void pressIsRepeatedEveryTickSoAVanillaReleaseDoesNotStick() {
		Body body = new Body(new Claims());
		Fake keys = new Fake();
		body.press(Key.FORWARD);
		body.commit(keys);
		// 原版開畫面時會放開所有鍵
		keys.down.clear();
		body.press(Key.FORWARD);
		body.commit(keys);
		assertEquals(EnumSet.of(Key.FORWARD), keys.down);
	}

	@Test
	void toggledSneakLeftOnByTheUserIsTurnedOff() {
		Body body = new Body(new Claims());
		Fake keys = new Fake();
		keys.down.add(Key.SNEAK);
		keys.toggled.add(Key.SNEAK);
		body.commit(keys);
		assertEquals(EnumSet.noneOf(Key.class), keys.down);
	}

	@Test
	void cancelTakesBackWhatWasAskedEarlierInTheSameTick() {
		Body body = new Body(new Claims());
		Fake keys = new Fake();
		body.press(Key.FORWARD);
		body.press(Key.LEFT);
		body.press(Key.SNEAK);
		body.standStill();
		body.commit(keys);
		assertEquals(EnumSet.of(Key.SNEAK), keys.down, "站定只取消前後左右");

		body.press(Key.JUMP);
		body.cancelAll();
		body.commit(keys);
		assertEquals(EnumSet.noneOf(Key.class), keys.down);
	}

	@Test
	void conditionalPressOnlyCountsWhenTrue() {
		Body body = new Body(new Claims());
		Fake keys = new Fake();
		body.press(Key.JUMP, false);
		body.press(Key.SNEAK, true);
		body.commit(keys);
		assertEquals(EnumSet.of(Key.SNEAK), keys.down);
	}
}
