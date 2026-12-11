package blockagent.core.body;

/** 任務在自己那一輪要用反射拿著的通道：這一 tick 到此為止，任務暫停到反射結束。只用來中斷這一輪，不帶堆疊。 */
public final class Preempted extends RuntimeException {
	private static final long serialVersionUID = 1L;

	Preempted(Channel channel) {
		super("channel taken by a reflex: " + channel, null, false, false);
	}
}
