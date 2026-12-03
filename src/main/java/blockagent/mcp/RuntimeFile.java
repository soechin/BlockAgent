package blockagent.mcp;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;

/**
 * 把 port 和 token 寫進 ~/.blockagent/runtime.json(權限 0600)，給啟動腳本讀(docs/SPEC.md S11.1)。
 */
public final class RuntimeFile {
	private RuntimeFile() {
	}

	public static Path defaultHome() {
		String override = System.getProperty("blockagent.home");
		if (override != null && !override.isBlank()) return Path.of(override);
		return Path.of(System.getProperty("user.home"), ".blockagent");
	}

	public static Path write(Path home, int port, String token) throws IOException {
		return write(home, port, token, null);
	}

	/** planToken 是規劃服務專用的 token(S11.7)，只能用在 /plan/* 端點；null 表示不開放。 */
	public static synchronized Path write(Path home, int port, String token, String planToken) throws IOException {
		Files.createDirectories(home);
		JsonObject o = new JsonObject();
		o.addProperty("port", port);
		o.addProperty("token", token);
		if (planToken != null) o.addProperty("plan_token", planToken);
		o.addProperty("url", "http://127.0.0.1:" + port + "/mcp");
		o.addProperty("pid", ProcessHandle.current().pid());
		byte[] bytes = new GsonBuilder().setPrettyPrinting().create().toJson(o).getBytes(StandardCharsets.UTF_8);

		Path target = home.resolve("runtime.json");
		try (var channel = lockChannel(home); var lock = channel.lock()) {
			if (!lock.isValid()) throw new IOException("could not lock runtime.json");
			boolean posix = home.getFileSystem().supportedFileAttributeViews().contains("posix");
			Path tmp = posix ? Files.createTempFile(home, "runtime-", ".tmp",
				PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
				: Files.createTempFile(home, "runtime-", ".tmp");
			try {
				Files.write(tmp, bytes);
				try {
					Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
				} catch (AtomicMoveNotSupportedException e) {
					Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
				}
			} finally {
				Files.deleteIfExists(tmp);
			}
		}
		return target;
	}

	private static FileChannel lockChannel(Path home) throws IOException {
		// 鎖檔需留在同一路徑，避免兩個程序同時鎖到不同的檔案。
		return FileChannel.open(home.resolve("runtime.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
	}

	public static synchronized void delete(Path home, String token) {
		if (token == null || !Files.isDirectory(home)) return;
		Path target = home.resolve("runtime.json");
		try (var channel = lockChannel(home); var lock = channel.lock()) {
			if (!lock.isValid() || !Files.isRegularFile(target)) return;
			var parsed = JsonParser.parseString(Files.readString(target, StandardCharsets.UTF_8));
			if (!parsed.isJsonObject()) return;
			var info = parsed.getAsJsonObject();
			if (new JsonPrimitive(ProcessHandle.current().pid()).equals(info.get("pid"))
				&& new JsonPrimitive(token).equals(info.get("token"))) {
				Files.deleteIfExists(target);
			}
		} catch (IOException | JsonParseException ignored) {
			// 結束時清理失敗沒關係，下次啟動會寫入自己的連線資訊。
		}
	}
}
