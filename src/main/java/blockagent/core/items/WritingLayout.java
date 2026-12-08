package blockagent.core.items;


import blockagent.core.ChatPolicy;
import java.util.ArrayList;
import java.util.List;
import java.util.function.ToIntFunction;

/**
 * 寫告示牌與書的純文字排版：清理文字、告示牌斷行、書本分頁、判斷站在告示牌哪一面。
 * 字寬與行數由呼叫端用遊戲字型量(客戶端 {@code Font})，這裡只做不依賴 Minecraft 的決策。
 */
public final class WritingLayout {
	/** 告示牌一面的行數(javap 26.3 {@code SignText.LINES}、{@code AbstractSignEditScreen.LINE_COUNT})。 */
	public static final int SIGN_LINES = 4;
	/** 書本一頁的字數上限(javap 26.3 {@code WritableBookContent.PAGE_EDIT_LENGTH}，編輯畫面 {@code setCharacterLimit} 同值)。 */
	public static final int BOOK_PAGE_CHARS = 1024;
	/** 書本頁數上限(javap 26.3 {@code WritableBookContent.MAX_PAGES}，{@code ServerboundEditBookPacket} 也只收 100 頁)。 */
	public static final int BOOK_MAX_PAGES = 100;
	/** 書名字數上限(javap 26.3 {@code BookSignScreen.init}：書名輸入框 {@code setMaxLength(15)})。 */
	public static final int BOOK_TITLE_CHARS = 15;
	/** 文字裡單獨一行寫這個就換到下一頁(只認整行，前後空白不算)。 */
	public static final String PAGE_BREAK = "---";

	/** 告示牌排好的 4 行(不足補空字串)；{@code wrapped} 表示有一行太寬被自動折到下一行。 */
	public record SignLines(List<String> lines, boolean wrapped) {
		/** 有字的行數。 */
		public int used() {
			int n = 0;
			for (String l : lines) {
				if (!l.isEmpty()) n++;
			}
			return n;
		}
	}

	private WritingLayout() {
	}

	/**
	 * 把 AI 給的文字拆成行並清理：統一換行(字面上的 {@code \n} 兩個字元也當換行)、每行去掉頭尾空白、控制字元、
	 * 零寬字元與 {@code §} 格式碼(伺服器收到告示牌與書的文字也會去掉格式碼)。保留空行。
	 */
	public static List<String> cleanLines(String text) {
		List<String> out = new ArrayList<>();
		if (text == null) return out;
		String norm = text.replace("\r\n", "\n").replace('\r', '\n').replace("\\n", "\n");
		for (String line : norm.split("\n", -1)) {
			out.add(ChatPolicy.sanitize(line));
		}
		return out;
	}

	/**
	 * 告示牌排版：每行太寬就照字詞折到下一行(單字本身太寬就照字元切)，最後去掉尾端空行。
	 * 原版編輯畫面每行只收得下 {@code maxWidth} 像素寬的字({@code AbstractSignEditScreen} 的 {@code font.width <= getMaxTextLineWidth()})。
	 *
	 * @throws IllegalArgumentException 排完超過 {@link #SIGN_LINES} 行時
	 */
	public static SignLines layoutSign(String text, ToIntFunction<String> width, int maxWidth) {
		List<String> lines = new ArrayList<>();
		boolean wrapped = false;
		for (String line : cleanLines(text)) {
			List<String> parts = wrapLine(line, width, maxWidth);
			wrapped |= parts.size() > 1;
			lines.addAll(parts);
		}
		while (!lines.isEmpty() && lines.getLast().isEmpty()) lines.removeLast();
		if (lines.size() > SIGN_LINES) {
			throw new IllegalArgumentException("text needs " + lines.size() + " lines but a sign holds " + SIGN_LINES);
		}
		while (lines.size() < SIGN_LINES) lines.add("");
		return new SignLines(List.copyOf(lines), wrapped);
	}

	/** 單行照字寬折行：先照空白斷字，單字比整行還寬就照字元切。空字串回傳一個空行。 */
	static List<String> wrapLine(String line, ToIntFunction<String> width, int maxWidth) {
		List<String> out = new ArrayList<>();
		StringBuilder cur = new StringBuilder();
		for (String word : line.split(" ")) {
			if (word.isEmpty()) continue;
			String joined = cur.isEmpty() ? word : cur + " " + word;
			if (width.applyAsInt(joined) <= maxWidth) {
				cur.setLength(0);
				cur.append(joined);
				continue;
			}
			if (!cur.isEmpty()) {
				out.add(cur.toString());
				cur.setLength(0);
			}
			for (int i = 0; i < word.length(); ) {
				int cp = word.codePointAt(i);
				i += Character.charCount(cp);
				String next = cur.toString() + Character.toString(cp);
				if (!cur.isEmpty() && width.applyAsInt(next) > maxWidth) {
					out.add(cur.toString());
					cur.setLength(0);
				}
				cur.appendCodePoint(cp);
			}
		}
		if (!cur.isEmpty() || out.isEmpty()) out.add(cur.toString());
		return out;
	}

	/**
	 * 書本分頁：照段落與字詞往同一頁塞，塞不下就換頁；單獨一行 {@link #PAGE_BREAK} 強制換頁。
	 * {@code lineCount} 回傳一頁文字在書頁上會排成幾行(遊戲裡用原版編輯框同一個斷行器量)。
	 * 每頁不超過 {@code maxLines} 行、{@link #BOOK_PAGE_CHARS} 字；換頁處的空行不留。
	 */
	public static List<String> paginate(String text, ToIntFunction<String> lineCount, int maxLines) {
		Pager pager = new Pager(lineCount, maxLines);
		for (String para : cleanLines(text)) {
			if (para.equals(PAGE_BREAK)) pager.breakPage();
			else pager.addParagraph(para);
		}
		pager.breakPage();
		return pager.pages;
	}

	/** 分頁的進行狀態。 */
	private static final class Pager {
		private final ToIntFunction<String> lineCount;
		private final int maxLines;
		private final List<String> pages = new ArrayList<>();
		private final StringBuilder cur = new StringBuilder();
		/** 目前這頁還沒放任何東西(包括只放了空行)。 */
		private boolean pageEmpty = true;

		Pager(ToIntFunction<String> lineCount, int maxLines) {
			this.lineCount = lineCount;
			this.maxLines = maxLines;
		}

		boolean fits(String s) {
			return s.length() <= BOOK_PAGE_CHARS && lineCount.applyAsInt(s) <= maxLines;
		}

		void breakPage() {
			String page = cur.toString().stripTrailing();
			if (!page.isEmpty()) pages.add(page);
			cur.setLength(0);
			pageEmpty = true;
		}

		void addParagraph(String para) {
			String sep = pageEmpty ? "" : "\n";
			if (para.isEmpty()) {
				// 空行只在頁中間留，換到新頁時不放在頁首
				if (pageEmpty) return;
				if (fits(cur + sep)) {
					cur.append(sep);
					return;
				}
				breakPage();
				return;
			}
			if (fits(cur + sep + para)) {
				cur.append(sep).append(para);
				pageEmpty = false;
				return;
			}
			for (String word : para.split(" ")) {
				if (word.isEmpty()) continue;
				addWord(word, sep);
				sep = " ";
			}
		}

		/** 把一個字詞接到目前這頁({@code sep} 是前面要接的分隔)；放不下就換頁，單字比整頁還大就照字元切。 */
		void addWord(String word, String sep) {
			String s = pageEmpty ? "" : sep;
			if (fits(cur + s + word)) {
				cur.append(s).append(word);
				pageEmpty = false;
				return;
			}
			if (!pageEmpty) breakPage();
			if (fits(word)) {
				cur.append(word);
				pageEmpty = false;
				return;
			}
			for (int i = 0; i < word.length(); ) {
				int cp = word.codePointAt(i);
				i += Character.charCount(cp);
				String ch = Character.toString(cp);
				if (!pageEmpty && !fits(cur + ch)) breakPage();
				cur.append(ch);
				pageEmpty = false;
			}
		}
	}

	/**
	 * 站在告示牌哪一面：玩家相對告示牌中心的水平位移投影到正面法線上的距離，正的(含 0)是正面。
	 * 原版 26.3 {@code SignBlockEntity.getSlotPlayerIsFacing}：{@code atan2(dz, dx)} 換成角度減 90 度，
	 * 和告示牌的 {@code getYRotationDegrees} 相差不超過 90 度就是正面；等價於位移和朝向
	 * {@code (-sin yRot, cos yRot)} 的內積不小於 0。
	 */
	public static double frontDistance(float yRotDegrees, double dx, double dz) {
		double r = Math.toRadians(yRotDegrees);
		return -Math.sin(r) * dx + Math.cos(r) * dz;
	}
}
