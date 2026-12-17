package blockagent.game.tasks;

import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundEditBookPacket;
import net.minecraft.network.protocol.game.ServerboundSignUpdatePacket;
import net.minecraft.server.network.Filterable;
import net.minecraft.server.network.FilteredText;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.WritableBookContent;
import net.minecraft.world.item.component.WrittenBookContent;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.HangingSignBlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignTextSlot;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * {@link FakeClient} 的寫字：伺服器收到書本編輯封包後改書，{@link FakeClient#serverDelay} tick 後背包同步到客戶端；
 * 告示牌由伺服器開編輯畫面、收到文字後改字，同一刻把內容送回客戶端。伺服器的文字過濾沒有做(原文照收)。
 */
final class FakeWriting {
	private final FakeClient c;
	private final List<Edit> edits = new ArrayList<>();

	/** 一個到了伺服器才生效的編輯。 */
	private record Edit(long arrives, Runnable apply) {}

	FakeWriting(FakeClient c) {
		this.c = c;
	}

	void send(ServerboundEditBookPacket packet) {
		c.sent.add("t" + c.harness.tick + " edit_book slot " + packet.slot() + " pages " + packet.pages().size() + packet.title().map(t -> " sign " + t).orElse(""));
		edits.add(new Edit(c.harness.tick + c.serverDelay, () -> edit(packet)));
	}

	void send(ServerboundSignUpdatePacket packet) {
		c.sent.add("t" + c.harness.tick + " sign_update " + packet.pos().toShortString() + " " + packet.slot().name().toLowerCase(java.util.Locale.ROOT) + " " + packet.lines());
		edits.add(new Edit(c.harness.tick + c.serverDelay, () -> update(packet)));
	}

	void tick() {
		for (Edit edit : List.copyOf(edits)) {
			if (edit.arrives() > c.harness.tick) continue;
			edits.remove(edit);
			edit.apply().run();
		}
	}

	/** 在這一格放一塊告示牌：伺服器與客戶端的世界各一份方塊實體(原版 {@code SignBlock.newBlockEntity})，回傳伺服器的那一份。 */
	SignBlockEntity sign(BlockPos pos, BlockState state) {
		c.block(pos, state);
		SignBlockEntity server = (SignBlockEntity) ((EntityBlock) state.getBlock()).newBlockEntity(pos, state);
		server.setLevel(c.blocks.serverLevel);
		c.blocks.serverLevel.blockEntities.put(pos.immutable(), server);
		SignBlockEntity client = (SignBlockEntity) ((EntityBlock) state.getBlock()).newBlockEntity(pos, state);
		client.setLevel(c.world);
		c.world.blockEntities.put(pos.immutable(), client);
		return server;
	}

	/** 伺服器那一格現在的告示牌方塊實體(方塊換掉了就沒有，原版查的也是那一格現在的方塊實體)；沒有回 null。 */
	private SignBlockEntity serverSign(BlockPos pos) {
		return c.blocks.serverLevel.getBlockEntity(pos) instanceof SignBlockEntity sign ? sign : null;
	}

	/** 伺服器那一格現在是告示牌。 */
	boolean hasSign(BlockPos pos) {
		return serverSign(pos) != null;
	}

	/** 客戶端那一格現在是告示牌。 */
	boolean clientHasSign(BlockPos pos) {
		return c.world.getBlockEntity(pos) instanceof SignBlockEntity;
	}

	/**
	 * 伺服器收到對告示牌的右鍵(手上不是塗告示牌的東西)：照原版 {@code SignBlock.useWithoutItem}，開哪一面看玩家站在哪一面
	 * ({@code getSlotPlayerIsFacing})；上了蠟、別人正在編輯、不能蓋方塊或那一面有點擊指令時不開。
	 * 開的話記下准許編輯的玩家({@code openTextEdit})，編輯畫面同一刻在客戶端打開(原版 {@code LocalPlayer.openTextEdit})。
	 * 告示牌上的點擊指令沒有做。
	 */
	void openSign(BlockPos pos) {
		SignBlockEntity sign = serverSign(pos);
		if (sign == null) return;
		SignTextSlot slot = sign.getSlotPlayerIsFacing(c.player);
		UUID editor = sign.getPlayerWhoMayEdit();
		boolean otherEditing = editor != null && !editor.equals(c.player.getUUID());
		if (sign.isWaxed() || otherEditing || !c.player.mayBuild() || !sign.getText(slot).hasEditableText(c.player.isTextFilteringEnabled())) return;
		sign.setAllowedPlayerEditor(c.player.getUUID());
		SignBlockEntity mine = (SignBlockEntity) c.world.getBlockEntity(pos);
		c.mc.gui.setScreen(mine instanceof HangingSignBlockEntity
			? new net.minecraft.client.gui.screens.inventory.HangingSignEditScreen(mine, slot, false)
			: new net.minecraft.client.gui.screens.inventory.SignEditScreen(mine, slot, false));
	}

	/**
	 * 伺服器收到告示牌的文字：照原版 {@code ServerGamePacketListenerImpl.handleSignUpdate} 去掉格式碼，交給原版的
	 * {@code SignBlockEntity.updateSignText}(只收准許編輯的玩家送的、沒上蠟的)；再把方塊實體的內容送回客戶端
	 * ({@code ClientboundBlockEntityDataPacket}，客戶端照原版 {@code handleBlockEntityData} 讀進自己那一份)。
	 * 那一格已經不是告示牌(文字到之前被拆掉)時原版什麼都不做，客戶端也收不到內容。
	 */
	private void update(ServerboundSignUpdatePacket packet) {
		SignBlockEntity sign = serverSign(packet.pos());
		if (sign == null) return;
		List<FilteredText> lines = packet.lines().stream().map(ChatFormatting::stripFormatting).map(FilteredText::passThrough).toList();
		sign.updateSignText(c.player, packet.slot(), lines);
		var registries = c.level.registryAccess();
		var tag = sign.getUpdateTag(registries);
		if (c.world.getBlockEntity(packet.pos()) instanceof SignBlockEntity mine) {
			mine.loadWithComponents(net.minecraft.world.level.storage.TagValueInput.create(net.minecraft.util.ProblemReporter.DISCARDING, registries, tag));
		}
	}

	/**
	 * 伺服器照原版 {@code ServerGamePacketListenerImpl.handleEditBook} 改書：格子只收快捷列與副手；
	 * 有書名就把書與羽毛筆換成成書、作者是自己({@code signBook})，沒有就只換頁面({@code updateBookContents})。
	 */
	private void edit(ServerboundEditBookPacket packet) {
		int slot = packet.slot();
		if (!Inventory.isHotbarSlot(slot) && slot != Inventory.SLOT_OFFHAND) return;
		ItemStack book = c.inventory.getItem(slot);
		if (!book.has(DataComponents.WRITABLE_BOOK_CONTENT)) return;
		if (packet.title().isPresent()) {
			ItemStack signed = book.transmuteCopy(Items.WRITTEN_BOOK);
			signed.remove(DataComponents.WRITABLE_BOOK_CONTENT);
			List<Filterable<Component>> pages = packet.pages().stream().map(p -> Filterable.<Component>passThrough(Component.literal(p))).toList();
			signed.set(DataComponents.WRITTEN_BOOK_CONTENT, new WrittenBookContent(Filterable.passThrough(packet.title().get()),
				c.player.getPlainTextName(), 0, pages, true));
			c.inventory.setItem(slot, signed);
		} else {
			book.set(DataComponents.WRITABLE_BOOK_CONTENT, new WritableBookContent(packet.pages().stream().map(Filterable::passThrough).toList()));
		}
	}
}
