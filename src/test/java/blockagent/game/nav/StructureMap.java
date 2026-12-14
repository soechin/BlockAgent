package blockagent.game.nav;

import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.Vec3i;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 原版結構檔({@code .nbt})的離線讀寫工具：保留裁切範圍內所有方塊的完整 {@link BlockState}，
 * 裁切範圍外(或未記錄的格子)一律視為未知(回傳 null)，不補成空氣。
 */
public final class StructureMap {
	private final BlockPos origin;
	private final Vec3i size;
	private final Map<BlockPos, BlockState> blocks;

	public StructureMap(BlockPos origin, Vec3i size, Map<BlockPos, BlockState> blocks) {
		this.origin = origin.immutable();
		this.size = size;
		this.blocks = Map.copyOf(blocks);
	}

	public BlockPos origin() {
		return origin;
	}

	public Vec3i size() {
		return size;
	}

	/** 範圍內且已記錄的方塊狀態；超出裁切範圍或未載入時回傳 null(不補成空氣)。 */
	public BlockState get(BlockPos pos) {
		return blocks.get(pos);
	}

	public boolean contains(BlockPos pos) {
		return blocks.containsKey(pos);
	}

	public Map<BlockPos, BlockState> blocks() {
		return blocks;
	}

	/**
	 * 從世界擷取 {@code origin} 起 {@code size} 範圍內的已載入方塊成原版結構 NBT。
	 * 未載入區塊的格子不寫入結構檔，還原時保持未知而非空氣。
	 */
	public static CompoundTag capture(Level level, BlockPos origin, Vec3i size) {
		StructureTemplate template = new StructureTemplate();
		template.fillFromWorld(level, origin, size, false, List.of(Blocks.VOID_AIR));
		return template.save(new CompoundTag());
	}

	/** 將原版結構 NBT 寫成壓縮的 {@code .nbt} 檔。 */
	public static void write(CompoundTag tag, Path file) throws IOException {
		if (file.getParent() != null) Files.createDirectories(file.getParent());
		NbtIo.writeCompressed(tag, file);
	}

	/** 從壓縮的 {@code .nbt} 檔讀回完整方塊狀態，並同步驗證 {@link StructureTemplate#load} 可解析。 */
	public static StructureMap read(Path file, BlockPos origin, HolderGetter<Block> blockLookup) throws IOException {
		CompoundTag root = NbtIo.readCompressed(file, NbtAccounter.unlimitedHeap());
		return fromTag(root, origin, blockLookup);
	}

	/** 從原版結構 NBT 解析方塊網格。 */
	public static StructureMap fromTag(CompoundTag root, BlockPos origin, HolderGetter<Block> blockLookup) {
		// 驗證原版 StructureTemplate 本身可完整載入
		StructureTemplate template = new StructureTemplate();
		template.load(blockLookup, root);
		Vec3i size = template.getSize();

		ListTag paletteTag = root.getListOrEmpty(StructureTemplate.PALETTE_TAG);
		List<BlockState> palette = new ArrayList<>(paletteTag.size());
		for (int i = 0; i < paletteTag.size(); i++) {
			palette.add(NbtUtils.readBlockState(blockLookup, paletteTag.getCompoundOrEmpty(i)));
		}

		ListTag blocksTag = root.getListOrEmpty(StructureTemplate.BLOCKS_TAG);
		Map<BlockPos, BlockState> map = new HashMap<>(blocksTag.size());
		for (int i = 0; i < blocksTag.size(); i++) {
			CompoundTag entry = blocksTag.getCompoundOrEmpty(i);
			ListTag posTag = entry.getListOrEmpty(StructureTemplate.BLOCK_TAG_POS);
			int stateIndex = entry.getIntOr(StructureTemplate.BLOCK_TAG_STATE, -1);
			if (posTag.size() != 3 || stateIndex < 0 || stateIndex >= palette.size()) continue;
			BlockPos worldPos = origin.offset(posTag.getIntOr(0, 0), posTag.getIntOr(1, 0), posTag.getIntOr(2, 0));
			map.put(worldPos, palette.get(stateIndex));
		}
		return new StructureMap(origin, size, map);
	}
}
