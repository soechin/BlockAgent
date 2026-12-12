package blockagent.game.tasks;

import blockagent.core.body.Channel;
import blockagent.game.Fmt;
import blockagent.game.step.Kit;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

import java.util.Set;

/**
 * 任務排程向遊戲問的事與交還身體的出口。正式版本({@link #game})讀 {@link Minecraft}；
 * 不進遊戲的測試換成受控的版本，排程本身(開始、暫停、恢復、逾時、取消、結案)照常跑。
 */
public interface TaskWorld {
	/** 交給任務、步驟與反射的客戶端；不進遊戲的測試是 null。 */
	Minecraft client();

	/** 玩家坐著的載具 id；沒坐著或不在世界裡是 null。 */
	String riding();

	/** 玩家所在的維度；不在世界裡是 null。 */
	ResourceKey<Level> dimension();

	/** 換人接手：收掉這些通道上還按著的東西。 */
	void handOver(Set<Channel> channels);

	static TaskWorld game(Kit kit) {
		return new TaskWorld() {
			@Override
			public Minecraft client() {
				return Minecraft.getInstance();
			}

			@Override
			public String riding() {
				Minecraft mc = Minecraft.getInstance();
				return mc.player == null || mc.player.getVehicle() == null ? null : Fmt.entityId(mc.player.getVehicle());
			}

			@Override
			public ResourceKey<Level> dimension() {
				Minecraft mc = Minecraft.getInstance();
				return mc.level == null ? null : mc.level.dimension();
			}

			@Override
			public void handOver(Set<Channel> channels) {
				kit.handOver(Minecraft.getInstance(), channels);
			}
		};
	}
}
