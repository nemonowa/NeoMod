package neo.music;

import com.mojang.blaze3d.Blaze3D;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;

/**
 * 音楽の再生を、OS の既定のブラウザに任せるための橋渡し。Java 標準の ServerSocket だけで書く。
 *
 * <p>最初に再生するか「ブラウザを開く」を押したときに、127.0.0.1 の空いているポートで待ち受けを始め、
 * 合言葉 (起動ごとの乱数) 付きのページをブラウザで開く。ページは YouTube の埋め込みプレーヤーで曲を流し、
 * {@code /sync} で「いま何を流すべきか」を受け取り (変わるまで待つ長い問い合わせ)、プレーヤーの状態を返す。
 *
 * <p>安全: 待ち受けは 127.0.0.1 だけ。合言葉の無い要求と、Host が 127.0.0.1:ポート でない要求 (DNS の付け替え) は拒む。
 * 受け付けるのは GET の {@code /} と {@code /sync} だけで、ファイルは読み書きしない。
 */
public final class MusicBridge {
    /** 応答が無くなってから「切れた」と見なすまでの時間 (長い問い合わせの待ち時間より長くする)。 */
    private static final long CONNECTED_MS = 25_000;
    /** 長い問い合わせで、変化を待つ最長の時間。 */
    static final long WAIT_MS = 15_000;
    private static final int MAX_REQUEST = 8192;
    private static final int READ_TIMEOUT_MS = 10_000;

    private static volatile ServerSocket server;
    private static String token;
    private static volatile long lastSeen;

    private MusicBridge() {}

    /** ページから最近問い合わせがあったか (ブラウザのページが開いているか)。 */
    public static boolean connected() {
        return server != null && System.currentTimeMillis() - lastSeen < CONNECTED_MS;
    }

    /** 待ち受けを (まだなら) 始めて、ページを既定のブラウザで開く。始められなかったら false。ゲームのスレッドから呼ぶ。 */
    public static synchronized boolean open() {
        if (!start()) {
            return false;
        }
        Blaze3D.openUri(URI.create(pageUrl()));
        return true;
    }

    static synchronized String pageUrl() {
        return "http://127.0.0.1:" + server.getLocalPort() + "/?t=" + token;
    }

    /** 待ち受けをやめる (音楽を OFF にした時。OFF の間はソケットもスレッドも残さない。P-42)。次に開く時は、新しいポート・合言葉で始め直す。 */
    static synchronized void close() {
        ServerSocket socket = server;
        server = null;
        lastSeen = 0;
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // 閉じられなくても、受け付けのスレッドは止まる
            }
        }
    }

    /** 待ち受けを始める (始めてあれば何もしない)。 */
    static synchronized boolean start() {
        if (server != null) {
            return true;
        }
        ServerSocket socket = null;
        try {
            socket = new ServerSocket();
            // URL と Host の確かめは 127.0.0.1 で書くので、IPv6 優先の設定でも ::1 にならないよう IPv4 の 127.0.0.1 を直に指す
            socket.bind(new InetSocketAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), 0), 16);
            byte[] bytes = new byte[16];
            new SecureRandom().nextBytes(bytes);
            token = HexFormat.of().formatHex(bytes);
            server = socket;
        } catch (IOException e) {
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // 待ち受けを始められなかったので、閉じられなくても困らない
                }
            }
            return false;
        }
        ServerSocket started = server;
        Thread accept = new Thread(() -> acceptLoop(started), "neo-music-bridge");
        accept.setDaemon(true);
        accept.start();
        return true;
    }

    private static void acceptLoop(ServerSocket socket) {
        while (!socket.isClosed()) {
            try {
                Socket client = socket.accept();
                Thread.ofVirtual().name("neo-music-conn").start(() -> handle(client));
            } catch (IOException e) {
                return;
            }
        }
    }

    private static void handle(Socket client) {
        try (client) {
            client.setSoTimeout(READ_TIMEOUT_MS);
            String head = readHead(client.getInputStream());
            if (head == null) {
                return;
            }
            String[] lines = head.split("\r\n");
            String[] request = lines[0].split(" ");
            OutputStream out = client.getOutputStream();
            if (request.length != 3 || !request[0].equals("GET")) {
                respond(out, 405, "text/plain", "method not allowed");
                return;
            }
            String host = "";
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon > 0 && lines[i].substring(0, colon).trim().equalsIgnoreCase("host")) {
                    host = lines[i].substring(colon + 1).trim();
                }
            }
            if (!host.equals("127.0.0.1:" + client.getLocalPort())) {
                respond(out, 403, "text/plain", "forbidden");
                return;
            }
            String target = request[1];
            int q = target.indexOf('?');
            String path = q < 0 ? target : target.substring(0, q);
            Map<String, String> params = query(q < 0 ? "" : target.substring(q + 1));
            if (!MessageDigest.isEqual(token.getBytes(StandardCharsets.US_ASCII),
                    params.getOrDefault("t", "").getBytes(StandardCharsets.US_ASCII))) {
                respond(out, 403, "text/plain", "forbidden");
                return;
            }
            lastSeen = System.currentTimeMillis();
            switch (path) {
                case "/" -> respond(out, 200, "text/html; charset=utf-8", MusicPage.html(token));
                case "/sync" -> {
                    String body = MusicPlayer.sync(params);
                    lastSeen = System.currentTimeMillis();
                    respond(out, 200, "application/json; charset=utf-8", body);
                }
                default -> respond(out, 404, "text/plain", "not found");
            }
        } catch (SocketTimeoutException ignored) {
            // 送ってこない接続は捨てる
        } catch (IOException | InterruptedException ignored) {
            // ページが閉じられた・ゲームの終了
        }
    }

    /** 要求の頭 (空行まで) を読む。大きすぎる・途中で切れたものは null。 */
    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int state = 0;
        while (buf.size() < MAX_REQUEST) {
            int b = in.read();
            if (b < 0) {
                return null;
            }
            buf.write(b);
            state = (b == '\r' && (state == 0 || state == 2)) ? state + 1 : (b == '\n' && (state == 1 || state == 3)) ? state + 1 : 0;
            if (state == 4) {
                return buf.toString(StandardCharsets.ISO_8859_1);
            }
        }
        return null;
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> map = new HashMap<>();
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                try {
                    map.put(pair.substring(0, eq), URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
                } catch (IllegalArgumentException ignored) {
                    // 壊れた値は無視する
                }
            }
        }
        return map;
    }

    private static void respond(OutputStream out, int code, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String reason = switch (code) {
            case 200 -> "OK";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            default -> "Method Not Allowed";
        };
        String head = String.format(Locale.ROOT, "HTTP/1.1 %d %s\r\nContent-Type: %s\r\nContent-Length: %d\r\n"
                + "Cache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nReferrer-Policy: strict-origin-when-cross-origin\r\n"
                + "Connection: close\r\n\r\n", code, reason, type, bytes.length);
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(bytes);
        out.flush();
    }
}
