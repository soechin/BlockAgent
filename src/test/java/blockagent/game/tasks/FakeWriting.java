package blockagent.game.tasks;

import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundEditBookPacket;
import net.minecraft.server.network.Filterable;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.WritableBookContent;
import net.minecraft.world.item.component.WrittenBookContent;

import java.util.ArrayList;
import java.util.List;

/**
 * {@link FakeClient} 的寫字：伺服器收到書本編輯封包後改書，{@link FakeClient#serverDelay} tick 後背包同步到客戶端。
 * 伺服器的文字過濾沒有做(原文照收)。
 */
final class FakeWriting {
	private final FakeClient c;
	private final List<Edit> edits = new ArrayList<>();

	/** 一個到了伺服器才生效的書本編輯。 */
	private record Edit(long arrives, ServerboundEditBookPacket packet) {}

	FakeWriting(FakeClient c) {
		this.c = c;
	}

	void send(ServerboundEditBookPacket packet) {
		c.sent.add("t" + c.harness.tick + " edit_book slot " + packet.slot() + " pages " + packet.pages().size() + packet.title().map(t -> " sign " + t).orElse(""));
		edits.add(new Edit(c.harness.tick + c.serverDelay, packet));
	}

	void tick() {
		for (Edit edit : List.copyOf(edits)) {
			if (edit.arrives() > c.harness.tick) continue;
			edits.remove(edit);
			edit(edit.packet());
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
