package blockagent.core.combat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DangerTest {
	@Test
	void dangerLevels() {
		assertEquals(Danger.Level.MEDIUM, Danger.of(true, true, 0, false, Readiness.Gear.WEAK).level());
		assertEquals(Danger.Level.MEDIUM, Danger.of(true, true, 0, false, Readiness.Gear.STRONG).level());
		assertEquals(Danger.Level.MEDIUM, Danger.of(true, false, 0, false, Readiness.Gear.WEAK).level());
		assertEquals(Danger.Level.LOW, Danger.of(false, true, 0, false, Readiness.Gear.WEAK).level());
		assertEquals(Danger.Level.HIGH, Danger.of(false, true, 1, true, Readiness.Gear.STRONG).level());
		assertEquals(Danger.Level.HIGH, Danger.of(false, false, 3, false, Readiness.Gear.STRONG).level());
		assertEquals(java.util.List.of("dark", "outdoors", "gear_weak"), Danger.of(true, true, 0, false, Readiness.Gear.WEAK).reasons());
	}
}
