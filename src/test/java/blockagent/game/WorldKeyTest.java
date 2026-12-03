package blockagent.game;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class WorldKeyTest {
	@Test
	void lanServersWithSameMotdAreSeparatedByHostAndPort() {
		String first = WorldKey.lanKey("192.168.1.10:50732", "Survival");
		assertNotEquals(first, WorldKey.lanKey("192.168.1.11:50732", "Survival"));
		assertNotEquals(first, WorldKey.lanKey("192.168.1.10:50733", "Survival"));
		assertNotEquals(first, "lan-" + WorldKey.hash("Survival"));
	}

	@Test
	void lanEndpointNormalizationAndMotd() {
		String first = WorldKey.lanKey("HOST.local.:25565", "Survival");
		assertEquals(first, WorldKey.lanKey("host.local", "Survival"));
		assertNotEquals(first, WorldKey.lanKey("host.local", "Other world"));
	}
}
