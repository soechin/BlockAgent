package blockagent.game.world;

import blockagent.core.AtomicFiles;
import blockagent.core.OwnershipLedger;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** 所有權帳本的存檔：進世界時讀、有變動時定期寫、離開時寫完放手。 */
public final class LedgerFile {
	private static final Logger LOG = LoggerFactory.getLogger("blockagent");

	private final OwnershipLedger ledger;
	private Path file;

	public LedgerFile(OwnershipLedger ledger) {
		this.ledger = ledger;
	}

	/** 進世界：之後存到這個檔；檔案不在或壞了就從空帳本開始。 */
	public void open(Path file) {
		this.file = file;
		try {
			ledger.loadJson(Files.exists(file) ? JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject() : null);
		} catch (IOException | RuntimeException e) {
			LOG.warn("讀取所有權帳本失敗：{}", e.toString());
			ledger.loadJson(null);
		}
	}

	public void save() {
		if (file == null) return;
		try {
			AtomicFiles.writeString(file, new GsonBuilder().create().toJson(ledger.toJson()));
		} catch (IOException e) {
			LOG.warn("寫入所有權帳本失敗：{}", e.toString());
		}
	}

	/** 帳本從上次問過之後有變動才寫。 */
	public void saveIfDirty() {
		if (ledger.takeDirty()) save();
	}

	/** 離開世界：寫完，之後不再存到這個檔。 */
	public void close() {
		save();
		file = null;
	}
}
