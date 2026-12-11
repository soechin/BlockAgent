package blockagent.game.step;

import net.minecraft.client.Minecraft;

/** 任務排程要問反射仲裁的事；由反射那一邊實作。 */
public interface ReflexLink {
	/** 任務被換掉或取消時，放掉正在替它脫困的反射。 */
	void dropUnstuck(Minecraft mc, String how);

	/** 正拿著身體、工具不能搶的反射的名稱；沒有，或只是脫困，就是 null。 */
	String holdingReflex();

	/** 任務這一 tick 要用反射拿著的通道：暫停任務到反射結束。 */
	void pauseTask();
}
