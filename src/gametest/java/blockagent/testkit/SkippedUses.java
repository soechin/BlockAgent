package blockagent.testkit;

import java.util.Locale;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.AABB;

/**
 * 伺服器收到「右鍵方塊」卻沒交給遊戲執行時(mixin.SkippedUseItemOn 呼叫)，寫一行 {@code [server-skip]} 進測試 log。
 * 原版 26.3 {@code ServerGamePacketListenerImpl.handleUseItemOn} 跳過時多半不寫 log、只把原狀態回送，客戶端只看得到「被拒絕」；
 * 這一行列出伺服器當下的狀態，看是哪個條件擋下的(眼睛到方塊外框超過 {@code blockInteractionRange() + 1}、
 * 等客戶端確認傳送、出生點保護、{@code mayInteract} 不准、客戶端未載入、物品未啟用、超出建築高度、點擊位置離方塊太遠)。
 * 交給遊戲執行後沒有效果的(例如鋤好的乾耕地立刻變回泥土)不在這裡，看動作紀錄。log 裡的 {@code [case]} 行分開各情境。
 */
public final class SkippedUses {
	private SkippedUses() {
	}

	/** 伺服器執行緒：寫下這一下沒被處理的右鍵方塊與伺服器當下的狀態。 */
	public static void record(ServerPlayer player, ServerboundUseItemOnPacket packet, boolean awaitingTeleport, boolean clientLoaded) {
		ServerLevel level = player.level();
		BlockPos pos = packet.hitResult().getBlockPos();
		double eye = Math.sqrt(new AABB(pos).distanceToSqr(player.getEyePosition()));
		var held = player.getItemInHand(packet.hand());
		var hit = packet.hitResult().getLocation();
		System.out.println(String.format(Locale.ROOT,
			"[server-skip] tick=%d pos=%d,%d,%d face=%s hit=%.2f,%.2f,%.2f player=%.2f,%.2f,%.2f eye_to_box=%.2f range=%.2f awaiting_teleport=%b client_loaded=%b spawn_protected=%b may_interact=%b held=%s slot=%d",
			level.getServer().getTickCount(), pos.getX(), pos.getY(), pos.getZ(), packet.hitResult().getDirection().getSerializedName(),
			hit.x, hit.y, hit.z, player.getX(), player.getY(), player.getZ(), eye, player.blockInteractionRange() + 1.0, awaitingTeleport, clientLoaded,
			level.getServer().isUnderSpawnProtection(level, pos, player), level.mayInteract(player, pos),
			held.isEmpty() ? "empty" : held.getItem().toString(), player.getInventory().getSelectedSlot()));
	}
}
