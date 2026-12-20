package blockagent.cli;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 假的 IDE 擴充(VS Code 的 Claude Code 擴充那一端)：在 {@code $CLAUDE_CONFIG_DIR/ide/<port>.lock} 放鎖定檔，
 * 在那個 port 用 WebSocket 提供 MCP 伺服器，工具是 {@code executeCode} 與 {@code getDiagnostics}。
 * Claude Code 2.1.353 互動模式在 {@code CLAUDE_CODE_SSE_PORT}(IDE 整合終端機注入)指向這個 port，
 * 或全域設定 {@code autoConnectIde=true} 而鎖定檔的 workspaceFolders 含工作目錄時連上來，
 * 工具以 {@code mcp__ide__} 開頭出現在送給模型的工具清單；{@code -p} 模式不連。
 * 只實作這個握手需要的部分：未分段、不超過 2^31 bytes 的文字框、ping、close。
 */
final class FakeIde implements AutoCloseable {
	private static final Gson GSON = new Gson();
	private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
	private final ServerSocket server;
	private final AtomicInteger connections = new AtomicInteger();
	/** 回過 tools/list 就倒數(Claude Code 已經拿到 IDE 的工具)。 */
	final CountDownLatch toolsListed = new CountDownLatch(1);

	FakeIde(Path configDir, Path workspace) throws IOException {
		server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
		JsonObject lock = new JsonObject();
		lock.addProperty("pid", ProcessHandle.current().pid());
		JsonArray folders = new JsonArray();
		folders.add(workspace.toString());
		lock.add("workspaceFolders", folders);
		lock.addProperty("ideName", "Visual Studio Code");
		lock.addProperty("transport", "ws");
		lock.addProperty("runningInWindows", false);
		lock.addProperty("authToken", "fake-ide-token");
		Path dir = configDir.resolve("ide");
		Files.createDirectories(dir);
		Files.writeString(dir.resolve(port() + ".lock"), GSON.toJson(lock));
		Thread t = new Thread(this::acceptLoop, "fake-ide");
		t.setDaemon(true);
		t.start();
	}

	int port() {
		return server.getLocalPort();
	}

	/** 完成 WebSocket 握手的連線數。 */
	int connections() {
		return connections.get();
	}

	@Override
	public void close() throws IOException {
		server.close();
	}

	private void acceptLoop() {
		while (!server.isClosed()) {
			try {
				Socket s = server.accept();
				Thread t = new Thread(() -> serve(s), "fake-ide-conn");
				t.setDaemon(true);
				t.start();
			} catch (IOException e) {
				return;
			}
		}
	}

	private void serve(Socket s) {
		try (s) {
			DataInputStream in = new DataInputStream(s.getInputStream());
			OutputStream out = s.getOutputStream();
			String key = null, protocol = null;
			for (String line = readLine(in); !line.isEmpty(); line = readLine(in)) {
				int colon = line.indexOf(':');
				if (colon <= 0) continue;
				String name = line.substring(0, colon).trim(), value = line.substring(colon + 1).trim();
				if (name.equalsIgnoreCase("Sec-WebSocket-Key")) key = value;
				// 客戶端要求子協定(mcp)時要回應同一個，否則它會斷線
				if (name.equalsIgnoreCase("Sec-WebSocket-Protocol")) protocol = value.split(",")[0].trim();
			}
			if (key == null) return;
			String accept = Base64.getEncoder().encodeToString(
				MessageDigest.getInstance("SHA-1").digest((key + WS_GUID).getBytes(StandardCharsets.US_ASCII)));
			out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
				+ accept + "\r\n" + (protocol == null ? "" : "Sec-WebSocket-Protocol: " + protocol + "\r\n") + "\r\n")
				.getBytes(StandardCharsets.US_ASCII));
			out.flush();
			connections.incrementAndGet();
			while (true) {
				int b0 = in.readUnsignedByte(), b1 = in.readUnsignedByte();
				int op = b0 & 0x0f;
				long len = b1 & 0x7f;
				if (len == 126) len = in.readUnsignedShort();
				else if (len == 127) len = in.readLong();
				byte[] mask = new byte[4];
				if ((b1 & 0x80) != 0) in.readFully(mask);
				byte[] data = new byte[(int) len];
				in.readFully(data);
				for (int i = 0; i < data.length; i++) data[i] ^= mask[i % 4];
				if (op == 8) return;
				if (op == 9) send(out, 10, data);
				if (op == 1) reply(out, JsonParser.parseString(new String(data, StandardCharsets.UTF_8)).getAsJsonObject());
			}
		} catch (IOException | java.security.NoSuchAlgorithmException | RuntimeException e) {
			// 連線斷了或收到看不懂的東西：這個假 IDE 只需要記得有沒有人連上來
		}
	}

	private void reply(OutputStream out, JsonObject msg) throws IOException {
		if (!msg.has("id") || !msg.has("method")) return;
		JsonObject res = new JsonObject();
		res.addProperty("jsonrpc", "2.0");
		res.add("id", msg.get("id"));
		switch (msg.get("method").getAsString()) {
			case "initialize" -> {
				JsonObject r = new JsonObject();
				JsonObject params = msg.getAsJsonObject("params");
				r.addProperty("protocolVersion", params != null && params.has("protocolVersion") ? params.get("protocolVersion").getAsString() : "2025-06-18");
				JsonObject caps = new JsonObject();
				caps.add("tools", new JsonObject());
				r.add("capabilities", caps);
				JsonObject info = new JsonObject();
				info.addProperty("name", "fake-ide");
				info.addProperty("version", "1");
				r.add("serverInfo", info);
				res.add("result", r);
			}
			case "tools/list" -> {
				JsonArray tools = new JsonArray();
				for (String name : List.of("executeCode", "getDiagnostics")) {
					JsonObject t = new JsonObject();
					t.addProperty("name", name);
					t.addProperty("description", name);
					JsonObject schema = new JsonObject();
					schema.addProperty("type", "object");
					schema.add("properties", new JsonObject());
					t.add("inputSchema", schema);
					tools.add(t);
				}
				JsonObject r = new JsonObject();
				r.add("tools", tools);
				res.add("result", r);
			}
			case "tools/call" -> {
				JsonObject r = new JsonObject();
				r.add("content", new JsonArray());
				res.add("result", r);
			}
			default -> {
				JsonObject err = new JsonObject();
				err.addProperty("code", -32601);
				err.addProperty("message", "method not found");
				res.add("error", err);
			}
		}
		send(out, 1, GSON.toJson(res).getBytes(StandardCharsets.UTF_8));
		if ("tools/list".equals(msg.get("method").getAsString())) toolsListed.countDown();
	}

	private static synchronized void send(OutputStream out, int op, byte[] data) throws IOException {
		ByteArrayOutputStream frame = new ByteArrayOutputStream();
		frame.write(0x80 | op);
		if (data.length < 126) {
			frame.write(data.length);
		} else if (data.length < 65536) {
			frame.write(126);
			frame.write(data.length >>> 8);
			frame.write(data.length & 0xff);
		} else {
			frame.write(127);
			for (int i = 7; i >= 0; i--) frame.write((int) ((long) data.length >>> (8 * i)) & 0xff);
		}
		frame.write(data);
		out.write(frame.toByteArray());
		out.flush();
	}

	private static String readLine(InputStream in) throws IOException {
		StringBuilder sb = new StringBuilder();
		for (int c = in.read(); c != -1 && c != '\n'; c = in.read()) {
			if (c != '\r') sb.append((char) c);
		}
		return sb.toString();
	}
}
