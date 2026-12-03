package blockagent.game;

import blockagent.core.AdvancementBook;
import net.minecraft.advancements.AdvancementNode;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.client.Minecraft;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 讀客戶端收到的遊戲進度({@code ClientPacketListener.getAdvancements()})，轉成 {@link AdvancementBook.Entry}。
 * 看得到哪些進度由伺服器決定(見 {@link AdvancementBook})。只在 client thread 呼叫。
 */
final class Advancements {
	private Advancements() {
	}

	/** 依分頁根節點往下走，保持原版樹狀順序；沒有 {@code DisplayInfo} 的(配方進度)不列。 */
	static List<AdvancementBook.Entry> read(Minecraft mc) {
		var connection = mc.getConnection();
		if (connection == null) return List.of();
		var client = connection.getAdvancements();
		List<AdvancementBook.Entry> out = new ArrayList<>();
		for (AdvancementNode root : client.tree().roots()) {
			walk(root, AdvancementBook.tabOf(root.holder().id().toString()), client.progress(), out);
		}
		return out;
	}

	private static void walk(AdvancementNode node, String tab, Map<AdvancementHolder, AdvancementProgress> progress,
							 List<AdvancementBook.Entry> out) {
		var adv = node.advancement();
		adv.display().ifPresent(d -> {
			AdvancementProgress p = progress.get(node.holder());
			Set<String> doneCriteria = new HashSet<>();
			if (p != null) p.getCompletedCriteria().forEach(doneCriteria::add);
			out.add(new AdvancementBook.Entry(AdvancementBook.shortId(node.holder().id().toString()), tab,
				d.type().getSerializedName(), d.description().getString(), adv.requirements().requirements(),
				doneCriteria, p != null && p.isDone()));
		});
		for (AdvancementNode child : node.children()) walk(child, tab, progress, out);
	}
}
