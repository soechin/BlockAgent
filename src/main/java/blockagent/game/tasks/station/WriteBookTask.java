package blockagent.game.tasks.station;


import blockagent.game.tasks.TaskRunner;
import blockagent.game.step.Kit;
import blockagent.core.result.Outcome;
import blockagent.game.act.Action;
import blockagent.game.act.Confirm;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.tasks.Task;
import blockagent.core.items.WritingLayout;
import blockagent.game.Inv;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.core.result.ToolResult;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.BookEditScreen;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Style;
import net.minecraft.network.protocol.game.ServerboundEditBookPacket;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.WritableBookContent;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 把背包裡的書與羽毛筆寫成指定內容，可選擇署名成成書。
 * 原版(javap 26.3)：書本編輯畫面按完成或署名時送 {@code ServerboundEditBookPacket(槽位, 頁面, 書名)}，
 * 槽位只能是快捷列 0–8 或副手 40；有書名時伺服器把那本書換成成書、作者是自己({@code ServerGamePacketListenerImpl.signBook})，
 * 沒有書名就只換頁面({@code updateBookContents})。伺服器不要求畫面開著，所以直接送封包，跟畫面送的一樣。
 */
public final class WriteBookTask extends Task {
	private final List<String> pages;
	private final String title;
	private final int addedChars;
	/** 要寫的那本書在背包的索引(含副手 40)。 */
	private final int bookIdx;
	/** 送出時書所在的格子(快捷列索引或副手 40)；還沒送出是 -1。 */
	private int slot = -1;

	private WriteBookTask(Kit kit, int bookIdx, List<String> pages, String title, int addedChars) {
		super(kit, "write_book");
		this.bookIdx = bookIdx;
		this.pages = pages;
		this.title = title;
		this.addedChars = addedChars;
		this.timeoutTicks = 20L * 30;
	}

	/**
	 * write_book 的事前檢查：要有書與羽毛筆(append 時挑已經寫過的，否則挑空白的)，分頁後不超過 100 頁，書名 1–15 字。
	 * {@code title} 為 null 表示不署名。
	 */
	public static ToolResult start(Kit a, TaskRunner tasks, Minecraft mc, String text, String title, boolean append, boolean replace) {
		var p = mc.player;
		int idx = pickBook(mc, append);
		if (idx < 0) {
			return ToolResult.error(ErrorCode.MISSING_MATERIALS, Kv.of().put("need", "writable_book"), "no writable_book in inventory",
				"craft writable_book (book + ink_sac + feather)");
		}
		String cleanTitle = null;
		if (title != null) {
			cleanTitle = blockagent.core.ChatPolicy.sanitize(title);
			int len = cleanTitle.codePointCount(0, cleanTitle.length());
			if (cleanTitle.isEmpty() || len > WritingLayout.BOOK_TITLE_CHARS) {
				return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("title_chars", len).put("max", WritingLayout.BOOK_TITLE_CHARS),
					"title must be 1–" + WritingLayout.BOOK_TITLE_CHARS + " characters");
			}
		}
		int maxLines = BookEditScreen.TEXT_HEIGHT / mc.font.lineHeight;
		List<String> added = WritingLayout.paginate(text, s -> lineCount(mc, s), maxLines);
		List<String> all = new ArrayList<>();
		if (append) {
			var old = Inv.stackAt(p, idx).get(DataComponents.WRITABLE_BOOK_CONTENT);
			if (old != null) old.getPages(false).forEach(all::add);
		}
		all.addAll(added);
		if (all.size() > WritingLayout.BOOK_MAX_PAGES) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("pages", all.size()).put("max", WritingLayout.BOOK_MAX_PAGES),
				"text does not fit in one book", "shorten the text or split it across books");
		}
		if (all.isEmpty() && cleanTitle == null) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, "text is empty", "give text, or a title to sign the book as is");
		}
		int chars = added.stream().mapToInt(String::length).sum();
		return tasks.start(new WriteBookTask(a, idx, List.copyOf(all), cleanTitle, chars), replace, null);
	}

	/** 書頁上一段文字會排成幾行：用原版書本編輯框同一個斷行器(javap 26.3 {@code MultilineTextField} 用 {@code StringSplitter.splitLines})。 */
	private static int lineCount(Minecraft mc, String s) {
		int n = mc.font.getSplitter().splitLines(s, BookEditScreen.TEXT_WIDTH, Style.EMPTY).size();
		return s.endsWith("\n") ? n + 1 : Math.max(n, 1);
	}

	/** 挑一本書與羽毛筆：append 時優先已經寫過的，否則優先空白的；回傳背包索引(含副手 40)，沒有回 -1。 */
	private static int pickBook(Minecraft mc, boolean append) {
		var p = mc.player;
		int any = -1;
		for (int i = 0; i <= Inv.OFFHAND_SLOT; i++) {
			if (i >= Inv.MAIN_SIZE && i != Inv.OFFHAND_SLOT) continue;
			ItemStack s = Inv.stackAt(p, i);
			if (!s.is(Items.WRITABLE_BOOK)) continue;
			var content = s.getOrDefault(DataComponents.WRITABLE_BOOK_CONTENT, WritableBookContent.EMPTY);
			if (content.pages().isEmpty() != append) return i;
			if (any < 0) any = i;
		}
		return any;
	}

	@Override
	public String describe() {
		return title == null ? "寫書" : "寫書並署名";
	}

	@Override
	public String progress() {
		return Kv.of().put("pages", pages.size()).putIf(title != null, "sign", true).toString();
	}

	@Override
	protected Step flow(Minecraft mc) {
		return Steps.perform(new Edit());
	}

	@Override
	protected String result(Minecraft mc) {
		ItemStack s = Inv.stackAt(mc.player, slot);
		return Kv.of().put("item", Inv.id(s)).put("pages", pages.size()).put("chars", addedChars).putIf(title != null, "signed", true)
			.putIf(title != null, "author", mc.player.getPlainTextName()).toString();
	}

	/** 把書拿到手上、送出跟原版書本畫面按完成或署名一樣的封包，等伺服器把書同步回來。 */
	private final class Edit extends Action {
		@Override
		protected Confirm confirmation() {
			return Confirm.TEXT_SAVED;
		}

		@Override
		protected boolean alreadyDone(Minecraft mc) {
			return slot >= 0 && confirmed(Inv.stackAt(mc.player, slot));
		}

		@Override
		protected Outcome check(Minecraft mc) {
			var p = mc.player;
			if (!Inv.stackAt(p, bookIdx).is(Items.WRITABLE_BOOK)) {
				return Outcome.lost(ErrorCode.MISSING_MATERIALS, "the writable_book is no longer in that slot").hint("retry");
			}
			if (p.containerMenu != p.inventoryMenu) p.closeContainer();
			if (bookIdx == Inv.OFFHAND_SLOT) {
				slot = Inv.OFFHAND_SLOT;
			} else if (kit.hands.holdSlot(mc, bookIdx) && p.getMainHandItem().is(Items.WRITABLE_BOOK)) {
				slot = p.getInventory().getSelectedSlot();
			} else {
				return Outcome.unmet(ErrorCode.MISSING_MATERIALS, "could not take the writable_book into the hotbar");
			}
			return Outcome.OK;
		}

		@Override
		protected Outcome send(Minecraft mc) {
			mc.getConnection().send(new ServerboundEditBookPacket(slot, pages, Optional.ofNullable(title)));
			markProgress();
			return Outcome.OK;
		}

		@Override
		protected Outcome confirm(Minecraft mc) {
			return alreadyDone(mc) ? Outcome.OK : Outcome.PENDING;
		}

		@Override
		protected Outcome expired(Minecraft mc) {
			return Outcome.timeout(ErrorCode.TIMEOUT, "the server did not confirm the book").hint("check the book with use_item");
		}
	}

	/** 伺服器同步回來的書：署名的要變成成書，沒署名的頁面要跟送出的一樣。 */
	private boolean confirmed(ItemStack s) {
		if (title != null) return s.is(Items.WRITTEN_BOOK);
		var content = s.get(DataComponents.WRITABLE_BOOK_CONTENT);
		return s.is(Items.WRITABLE_BOOK) && content != null && content.getPages(false).toList().equals(pages);
	}
}
