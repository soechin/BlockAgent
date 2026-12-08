package blockagent.game.build;

import blockagent.mcp.Args;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** build_wall 設計參數解析與 clear_natural 預設行為測試(R92)。 */
class BuildPreflightTest {
	@BeforeAll
	static void boot() {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
	}

	private static JsonObject wallArgs() {
		JsonObject o = new JsonObject();
		o.addProperty("from", "0,64,0");
		o.addProperty("to", "3,64,0");
		o.addProperty("height", 2);
		o.addProperty("material", "stone_bricks");
		return o;
	}

	@Test
	void wallClearsNaturalBlocksByDefaultAndRespectsFalse() {
		BuildPreflight.Design defaultDesign = BuildPreflight.wall(new Args(wallArgs()));
		assertTrue(defaultDesign.clearNatural(), "build_wall 省略 clear_natural 時應預設為 true");
		assertFalse(defaultDesign.blueprint());
		assertEquals(8, defaultDesign.cells().size());

		JsonObject keepTerrain = wallArgs();
		keepTerrain.addProperty("clear_natural", false);
		BuildPreflight.Design preserveDesign = BuildPreflight.wall(new Args(keepTerrain));
		assertFalse(preserveDesign.clearNatural(), "明確傳 clear_natural=false 時應只填空格");
	}
}
