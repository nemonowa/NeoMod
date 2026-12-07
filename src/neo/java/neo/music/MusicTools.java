package neo.music;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 曲の検索とリンクの読み取り。Java 標準の HTTP と Gson だけで、YouTube の Web 版が使う検索の窓口
 * (youtubei/v1/search) と、動画の題名を返す oEmbed を呼ぶ。外部コマンドは使わない。
 * 呼ぶのは、使う人が画面で「検索」を押したときだけ。
 */
public final class MusicTools {
    /** 受け付けるリンクのホスト (YouTube だけ)。 */
    private static final Set<String> HOSTS = Set.of("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com", "youtu.be");
    /** 動画 ID の形。ID から URL を組み立てるので、これ以外は捨てる。 */
    static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{11}");
    private static final Pattern PATH_ID = Pattern.compile("^/(?:shorts|embed|live|v)/([A-Za-z0-9_-]{11})");
    private static final Pattern QUERY_ID = Pattern.compile("(?:^|&)v=([A-Za-z0-9_-]{11})(?:&|$)");

    private static final String SEARCH_URL = "https://www.youtube.com/youtubei/v1/search?prettyPrint=false";
    /** Web 版の検索の窓口が求める、呼び出し元の名前と版。窓口の仕様が変わったら、ここを直す。 */
    private static final String CLIENT_NAME = "WEB";
    private static final String CLIENT_VERSION = "2.20250101.00.00";
    /** 「動画だけ」に絞る検索の指定 (Web 版の絞り込みと同じ値)。 */
    private static final String VIDEOS_ONLY = "EgIQAQ==";
    private static final int SEARCH_COUNT = 12;
    private static final int TIMEOUT_MS = 15000;
    private static final int MAX_BYTES = 4 << 20;

    private MusicTools() {}

    /** 候補 1 件。 */
    public record Track(String id, String title, String channel, String duration) {
        public String url() {
            return "https://www.youtube.com/watch?v=" + id;
        }
    }

    /** 入力が http(s) で始まるか (リンクとして扱うか、検索語として扱うかの判定)。 */
    public static boolean looksLikeUrl(String input) {
        String s = input.trim().toLowerCase(Locale.ROOT);
        return s.startsWith("https://") || s.startsWith("http://");
    }

    /** YouTube の https リンクならそのまま返す。それ以外 (他のサイト・http・壊れた URL・動画 ID の無いリンク) は null。 */
    public static String youtubeUrl(String input) {
        return videoId(input) == null ? null : input.trim();
    }

    /** YouTube のリンクから動画 ID を取り出す (watch?v=・youtu.be/・shorts/・embed/・live/)。取れなければ null。 */
    static String videoId(String input) {
        try {
            URI uri = new URI(input.trim());
            String host = uri.getHost();
            if (!"https".equalsIgnoreCase(uri.getScheme()) || host == null || !HOSTS.contains(host.toLowerCase(Locale.ROOT))) {
                return null;
            }
            String path = uri.getRawPath() == null ? "" : uri.getRawPath();
            if (host.equalsIgnoreCase("youtu.be")) {
                String id = path.startsWith("/") ? path.substring(1) : path;
                return ID.matcher(id).matches() ? id : null;
            }
            Matcher m = PATH_ID.matcher(path);
            if (m.find()) {
                return m.group(1);
            }
            String query = uri.getRawQuery();
            if (query != null) {
                Matcher q = QUERY_ID.matcher(query);
                if (q.find()) {
                    return q.group(1);
                }
            }
            return null;
        } catch (URISyntaxException e) {
            return null;
        }
    }

    /** 検索語で YouTube を検索し、上位の動画の候補を返す (動画本体は取得しない)。 */
    public static List<Track> search(String query) throws IOException, InterruptedException {
        JsonObject client = new JsonObject();
        client.addProperty("clientName", CLIENT_NAME);
        client.addProperty("clientVersion", CLIENT_VERSION);
        client.addProperty("hl", Locale.getDefault().getLanguage().equals("ja") ? "ja" : "en");
        JsonObject context = new JsonObject();
        context.add("client", client);
        JsonObject body = new JsonObject();
        body.add("context", context);
        body.addProperty("query", query);
        body.addProperty("params", VIDEOS_ONLY);

        JsonElement root = JsonParser.parseString(request(SEARCH_URL, body.toString()));
        List<Track> tracks = new ArrayList<>();
        collectVideos(root, tracks);
        if (tracks.isEmpty()) {
            throw new IOException("no results");
        }
        return tracks;
    }

    /** リンク 1 本の題名とチャンネルを oEmbed で調べる (長さは分からないので空)。 */
    public static List<Track> resolve(String url) throws IOException, InterruptedException {
        String id = videoId(url);
        if (id == null) {
            throw new IOException("invalid link");
        }
        String watch = "https://www.youtube.com/watch?v=" + id;
        String title = id;
        String channel = "";
        try {
            JsonObject o = JsonParser.parseString(request("https://www.youtube.com/oembed?format=json&url="
                    + URLEncoder.encode(watch, StandardCharsets.UTF_8), null)).getAsJsonObject();
            title = text(o, "title", id);
            channel = text(o, "author_name", "");
        } catch (IOException | RuntimeException ignored) {
            // 題名が取れなくても (非公開・埋め込み不可など)、ID だけで再生は試せる
        }
        return List.of(new Track(id, title, channel, ""));
    }

    /** 検索結果の JSON から videoRenderer を深さ優先で拾う (入れ子の形は窓口の変更で変わりうるので、場所を決め打ちしない)。 */
    private static void collectVideos(JsonElement element, List<Track> out) {
        if (out.size() >= SEARCH_COUNT || element == null) {
            return;
        }
        if (element.isJsonArray()) {
            for (JsonElement e : element.getAsJsonArray()) {
                collectVideos(e, out);
            }
        } else if (element.isJsonObject()) {
            JsonObject o = element.getAsJsonObject();
            JsonElement video = o.get("videoRenderer");
            if (video != null && video.isJsonObject()) {
                Track track = toTrack(video.getAsJsonObject());
                if (track != null) {
                    out.add(track);
                }
                return;
            }
            for (String key : o.keySet()) {
                collectVideos(o.get(key), out);
            }
        }
    }

    private static Track toTrack(JsonObject v) {
        String id = text(v, "videoId", "");
        if (!ID.matcher(id).matches()) {
            return null;
        }
        String title = runs(v.get("title"));
        String channel = runs(v.get("ownerText"));
        if (channel.isEmpty()) {
            channel = runs(v.get("longBylineText"));
        }
        String duration = runs(v.get("lengthText"));
        return new Track(id, title.isEmpty() ? id : title, channel, duration);
    }

    /** {"simpleText": …} か {"runs": [{"text": …}, …]} の文字を取り出す。 */
    private static String runs(JsonElement element) {
        if (element == null || !element.isJsonObject()) {
            return "";
        }
        JsonObject o = element.getAsJsonObject();
        if (o.has("simpleText")) {
            return text(o, "simpleText", "");
        }
        JsonElement runs = o.get("runs");
        if (runs == null || !runs.isJsonArray()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (JsonElement run : (JsonArray) runs) {
            if (run.isJsonObject()) {
                sb.append(text(run.getAsJsonObject(), "text", ""));
            }
        }
        return sb.toString().trim();
    }

    private static String text(JsonObject o, String key, String fallback) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsString().trim() : fallback;
    }

    /** https で GET (body が null) か JSON の POST をして、本文を返す。時間と大きさに上限を付ける。 */
    private static String request(String url, String body) throws IOException, InterruptedException {
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
        HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
        try {
            c.setConnectTimeout(TIMEOUT_MS);
            c.setReadTimeout(TIMEOUT_MS);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("Accept-Language", "ja,en;q=0.8");
            if (body != null) {
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = c.getOutputStream()) {
                    out.write(body.getBytes(StandardCharsets.UTF_8));
                }
            }
            int code = c.getResponseCode();
            if (code != 200) {
                throw new IOException("HTTP " + code);
            }
            try (InputStream in = c.getInputStream()) {
                byte[] bytes = in.readNBytes(MAX_BYTES + 1);
                if (bytes.length > MAX_BYTES) {
                    throw new IOException("response too large");
                }
                return new String(bytes, StandardCharsets.UTF_8);
            }
        } finally {
            c.disconnect();
        }
    }
}
