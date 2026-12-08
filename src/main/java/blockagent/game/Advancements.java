package blockagent.game;

import blockagent.core.AdvancementBook;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.client.Minecraft;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 讀客戶端收到的遊戲進度({@code ClientPacketListener.getAdvancements()})，轉成 {@link AdvancementBook.Entry}。
 * 看得到哪些進度由伺服器決定(見 {@link AdvancementBook})。只在 client thread 呼叫。
 */
public final class Advancements {
	private Advancements() {
	}

	/** 從客戶端目前的進度索引讀取，依 ID 排序；沒有 {@code DisplayInfo} 的配方進度不列。 */
	public static List<AdvancementBook.Entry> read(Minecraft mc) {
		var connection = mc.getConnection();
		if (connection == null) return List.of();
		var client = connection.getAdvancements();
		List<AdvancementBook.Entry> out = new ArrayList<>();
		var progress = client.progress();
		var nodes = client.tree().nodes().stream()
			.sorted(Comparator.comparing(node -> node.holder().id())).toList();
		for (var node : nodes) {
			var adv = node.advancement();
			adv.display().ifPresent(display -> {
				AdvancementProgress p = progress.get(node.holder());
				Set<String> doneCriteria = new HashSet<>();
				if (p != null) p.getCompletedCriteria().forEach(doneCriteria::add);
				String tab = AdvancementBook.tabOf(node.root().holder().id().toString());
				out.add(new AdvancementBook.Entry(AdvancementBook.shortId(node.holder().id().toString()), tab,
					display.type().getSerializedName(), display.description().getString(), adv.requirements().requirements(),
					doneCriteria, p != null && p.isDone()));
			});
		}
		return out;
	}
}
