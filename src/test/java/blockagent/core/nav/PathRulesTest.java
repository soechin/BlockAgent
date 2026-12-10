package blockagent.core.nav;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PathRulesTest {
	@Test
	void walkOnlyForbidsDiggingAndPlacingButKeepsTheRest() {
		PathRules rules = PathRules.FREE.fallUpTo(5).portals(true).walkOnly();
		assertFalse(rules.breaks());
		assertFalse(rules.places());
		assertTrue(rules.sprints());
		assertTrue(rules.portals());
		assertEquals(5, rules.maxFall());
	}

	@Test
	void fallLimitOnlyWidens() {
		assertEquals(PathRules.DEFAULT_FALL, PathRules.FREE.maxFall());
		assertEquals(64, PathRules.FREE.fallUpTo(64).fallUpTo(5).maxFall());
	}

	@Test
	void freeAllowsEverythingExceptPortals() {
		assertTrue(PathRules.FREE.breaks() && PathRules.FREE.places() && PathRules.FREE.sprints());
		assertFalse(PathRules.FREE.portals());
		assertFalse(PathRules.FREE.cheapScaffold());
	}
}
