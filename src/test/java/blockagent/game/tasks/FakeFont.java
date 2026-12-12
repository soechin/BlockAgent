package blockagent.game.tasks;

import com.mojang.blaze3d.font.GlyphInfo;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GlyphSource;
import net.minecraft.client.gui.font.glyphs.BakedGlyph;
import net.minecraft.client.gui.font.glyphs.EffectGlyph;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.util.RandomSource;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.Map;

/**
 * {@link FakeClient} 的字型：原版 {@link Font} 接上原版預設字型的字寬，只量寬度、不畫字。
 * 字寬照 jar 裡的 {@code font/default.json} 的順序取：空白 4(include/space)，ASCII 照 {@code textures/font/ascii.png}
 * 用原版點陣字型的算法量(javap 26.3 {@code BitmapProvider.Definition.getActualGlyphWidth}：每格從右往左找第一欄有不透明的像素，
 * 寬度是那欄 +1，前進量再加 1 的間距)。其他字元(重音字母、unifont)沒有載入，量成缺字的寬度。
 */
final class FakeFont {
	/** ascii.png 的字元排列(16×16 格，jar 內 font/include/default.json 的 ascii 提供者)。 */
	private static final String ASCII_ROWS = "\u0000".repeat(32)
		+ " !\"#$%&'()*+,-./0123456789:;<=>?@ABCDEFGHIJKLMNOPQRSTUVWXYZ[\\]^_`abcdefghijklmnopqrstuvwxyz{|}~\u0000";
	/** 空白的前進量(jar 內 font/include/space.json)。 */
	private static final float SPACE_ADVANCE = 4;
	/** 缺字的前進量(原版 {@code SpecialGlyphs.MISSING} 5 像素寬加 1 的間距)。 */
	private static final float MISSING_ADVANCE = 6;

	private FakeFont() {
	}

	static Font create() {
		Map<Integer, Float> advances = asciiAdvances();
		advances.put((int) ' ', SPACE_ADVANCE);
		GlyphSource source = new GlyphSource() {
			@Override
			public BakedGlyph getGlyph(int codepoint) {
				return measured(advances.getOrDefault(codepoint, MISSING_ADVANCE));
			}

			@Override
			public BakedGlyph getRandomGlyph(RandomSource random, int width) {
				return measured(MISSING_ADVANCE);
			}
		};
		return new Font(new Font.Provider() {
			@Override
			public GlyphSource glyphs(FontDescription description) {
				return source;
			}

			@Override
			public EffectGlyph effect() {
				return null;
			}
		});
	}

	private static BakedGlyph measured(float advance) {
		return new BakedGlyph() {
			@Override
			public GlyphInfo info() {
				return GlyphInfo.simple(advance);
			}

			@Override
			public net.minecraft.client.gui.font.TextRenderable.Styled createGlyph(float x, float y, int color, int shadow,
																					  net.minecraft.network.chat.Style style, float bold, float shadowOffset) {
				return null;
			}
		};
	}

	private static Map<Integer, Float> asciiAdvances() {
		BufferedImage image;
		try (InputStream in = FakeFont.class.getClassLoader().getResourceAsStream("assets/minecraft/textures/font/ascii.png")) {
			// 不用暫存檔當快取：系統暫存目錄不一定寫得進去(例如沙箱裡)，圖只有幾 KB
			javax.imageio.ImageIO.setUseCache(false);
			image = javax.imageio.ImageIO.read(in);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		int cell = image.getWidth() / 16;
		Map<Integer, Float> advances = new HashMap<>();
		for (int i = 0; i < ASCII_ROWS.length(); i++) {
			char ch = ASCII_ROWS.charAt(i);
			if (ch == 0) continue;
			advances.put((int) ch, (float) (glyphWidth(image, cell, i % 16, i / 16) + 1));
		}
		return advances;
	}

	/** 這一格從右往左第一欄有不透明像素的位置 +1(全透明是 0)。 */
	private static int glyphWidth(BufferedImage image, int cell, int col, int row) {
		for (int x = cell - 1; x >= 0; x--) {
			for (int y = 0; y < cell; y++) {
				if ((image.getRGB(col * cell + x, row * cell + y) >>> 24) != 0) return x + 1;
			}
		}
		return 0;
	}
}
