package blockagent.core.combat;

/** 一隻怪對自己算哪一類威脅：決定怎麼打、要不要躲。 */
public enum ThreatKind {
	/** 苦力怕：打一下就退，膨脹就跑。 */
	EXPLODER("exploder"),
	/** 會從遠處攻擊：衝過去近戰、拉弓時舉盾，走不近就對射或躲起來。 */
	RANGED("ranged"),
	/** 走過來咬人的：走近、冷卻滿才打。 */
	MELEE("melee"),
	/** 不惹牠就不會攻擊：牠沒生氣、也沒打過自己就不動手。 */
	NEUTRAL("neutral"),
	/** 打不過、打不死或不該打：往遠處跑。 */
	AVOID("avoid");

	public final String label;

	ThreatKind(String label) {
		this.label = label;
	}
}
