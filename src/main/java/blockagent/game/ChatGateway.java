package blockagent.game;

import blockagent.core.Session;
import blockagent.core.EventQueue;
import java.util.function.Predicate;
import blockagent.game.world.WorldEvents;
import blockagent.core.PrivateMessageFilter;
import java.util.function.Supplier;
import blockagent.core.ChatPolicy;
import blockagent.core.Event;
import com.mojang.authlib.GameProfile;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.ChatType;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.PlayerChatMessage;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.UUID;

/**
 * 收聊天與發言(S6)。
 * 這裡只把訊息交給事件佇列，**不會**觸發任何動作。
 */
public final class ChatGateway {
	public record Line(String time, String sender, String text, boolean self) {
	}

	private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm:ss");
	private static final ThreadLocal<Boolean> AI_SENDING = ThreadLocal.withInitial(() -> false);
	private static final ThreadLocal<Boolean> USER_SENDING = ThreadLocal.withInitial(() -> false);

	private final Session session;
	private final EventQueue events;
	private final Predicate<Component> fillFeedback;
	private final Supplier<WorldEvents> taskEvents;
	private final PrivateMessageFilter privateFilter;
	private final ChatPolicy chatPolicy;
	private final Deque<Line> recent = new ArrayDeque<>();

	/**
	 * @param fillFeedback 這則系統訊息是自己送的填充指令的回覆(是的話吃掉，不轉交)
	 * @param taskEvents   目前任務訂閱的世界事件
	 */
	ChatGateway(Session session, EventQueue events, Predicate<Component> fillFeedback, Supplier<WorldEvents> taskEvents, PrivateMessageFilter privateFilter,
			ChatPolicy chatPolicy) {
		this.session = session;
		this.events = events;
		this.fillFeedback = fillFeedback;
		this.taskEvents = taskEvents;
		this.privateFilter = privateFilter;
		this.chatPolicy = chatPolicy;
	}

	public static boolean aiSending() {
		return AI_SENDING.get();
	}

	/** 以「AI 發言中」的身分執行(最後防線會檢查這段期間送出的聊天)。 */
	public static void withAiFlag(Runnable r) {
		AI_SENDING.set(true);
		try {
			r.run();
		} finally {
			AI_SENDING.set(false);
		}
	}

	/** 使用者自己從畫面送出(聊天畫面打字、點聊天或書本裡的連結、伺服器對話框)的期間。 */
	public static boolean userSending() {
		return USER_SENDING.get();
	}

	public static void withUserFlag(Runnable r) {
		boolean before = USER_SENDING.get();
		USER_SENDING.set(true);
		try {
			r.run();
		} finally {
			USER_SENDING.set(before);
		}
	}

	/**
	 * 最後防線(docs/SPEC.md §3)要不要檢查這則聊天或指令：AI 送的一律檢查；AI 在控制時(RUNNING)，除了使用者自己從畫面送出的，
	 * 其他來源(沒包 withAiFlag 的程式碼、Baritone、其他模組)也檢查。
	 */
	public static boolean mustCheckOutgoing(boolean aiInControl) {
		return aiSending() || aiInControl && !userSending();
	}

	// ---- 收 ----

	/**
	 * 公開聊天的類型：一般聊天、/say、/me。其他(私訊、隊伍私訊、伺服器自訂的類型)一律不轉交。
	 * 沒有類型的也不轉交。
	 */
	static boolean isPublicChatType(ChatType.Bound params) {
		if (params == null) return false;
		var t = params.chatType();
		return t.is(ChatType.CHAT) || t.is(ChatType.SAY_COMMAND) || t.is(ChatType.EMOTE_COMMAND);
	}

	/** 玩家聊天。 */
	public void onPlayerChat(Component message, PlayerChatMessage signed, GameProfile sender, ChatType.Bound params) {
		if (!session.inWorldSession()) return;
		if (!isPublicChatType(params)) return; // 私訊或不認得的類型：丟棄
		String name = sender != null ? sender.name() : params.name().getString();
		String text;
		if (signed != null) {
			Component unsigned = signed.unsignedContent();
			text = unsigned != null ? unsigned.getString() : signed.signedContent();
		} else {
			text = message.getString();
		}
		boolean self = isSelf(sender != null ? sender.id() : signed != null ? signed.sender() : null);
		add(new Line(LocalTime.now().format(HM), self ? "me" : name, text, self));
		if (!self) {
			events.add(new Event("chat", Event.Level.BATCH, name + "=" + blockagent.core.result.Kv.quote(text), "chat", System.currentTimeMillis()));
		}
	}

	/** 系統訊息。overlay 是動作列，不轉交。 */
	public void onGameMessage(Component message, boolean overlay) {
		if (!session.inWorldSession() || fillFeedback.test(message)) return;
		String text = message.getString();
		if (overlay) {
			// 動作列訊息(例如「現在不能睡覺」)不轉交給 AI 的聊天，但讓任務知道失敗原因
			taskEvents.get().systemMessage(text);
			return;
		}
		if (privateFilter.isPrivate(text)) return;
		add(new Line(LocalTime.now().format(HM), "system", text, false));
		events.add(new Event("chat", Event.Level.BATCH, "system=" + blockagent.core.result.Kv.quote(text), "chat", System.currentTimeMillis()));
		taskEvents.get().systemMessage(text);
	}

	private boolean isSelf(UUID id) {
		var p = Minecraft.getInstance().player;
		return id != null && p != null && id.equals(p.getUUID());
	}

	private synchronized void add(Line l) {
		recent.addLast(l);
		while (recent.size() > 100) recent.removeFirst();
	}

	public synchronized List<Line> recent(int n) {
		List<Line> all = new ArrayList<>(recent);
		return all.subList(Math.max(0, all.size() - n), all.size());
	}

	public synchronized void clear() {
		recent.clear();
	}

	// ---- 發 ----

	/** 在 client thread 呼叫。回傳 null 表示送出成功，否則是被拒絕的結果。 */
	public ChatPolicy.Rejected say(String raw) {
		var r = chatPolicy.prepare(raw);
		if (r instanceof ChatPolicy.Rejected rej) return rej;
		String msg = ((ChatPolicy.Ok) r).message();
		var conn = Minecraft.getInstance().getConnection();
		if (conn == null) return new ChatPolicy.Rejected("SESSION_ENDED", "not in a world");
		withAiFlag(() -> conn.sendChat(msg));
		// 伺服器轉回來的那一則會在 onPlayerChat 記成 me，這裡不重複記
		return null;
	}
}
