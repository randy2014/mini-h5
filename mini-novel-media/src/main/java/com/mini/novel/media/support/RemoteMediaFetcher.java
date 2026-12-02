package com.mini.novel.media.support;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.CookieManager;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 远程页面/媒体抓取（「多媒体资源采集」的网络出口）。
 *
 * <p>安全约束（SSRF 防护）：
 * <ul>
 *   <li>只允许 http/https，必须有 host，禁止 URL 携带 user-info；</li>
 *   <li>拒绝 localhost / *.local / *.internal / *.lan / metadata.google.internal 等内部主机名；</li>
 *   <li>DNS 解析后逐地址校验：本机、回环、链路本地、私有网段、组播、CGNAT(100.64.0.0/10)、
 *       IPv6 ULA(fc00::/7) 与 fe80::/10 一律拒绝（IPv4-mapped IPv6 按后 4 字节判断）；</li>
 *   <li>手动跟随重定向（最多 3 跳），每一跳重新做上述校验，避免开放重定向绕过。</li>
 * </ul>
 *
 * <p>读取限额：页面默认 5MB（可配），媒体流按调用方上限做有界包装，超限即抛 IOException。
 * 所有网络异常都转成中文可读的 IOException，不把底层堆栈直接抛给业务层。
 */
@Component
public class RemoteMediaFetcher {

    /** 浏览器 UA（部分站点会按 UA 拒绝默认 Java 客户端）+ 采集标识。 */
    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36 MiniNovelMediaCollect/1.0";
    private static final String ACCEPT_LANGUAGE = "zh-CN,zh;q=0.9,en;q=0.8";
    private static final String ACCEPT_PAGE = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8";
    private static final String ACCEPT_MEDIA = "image/*,video/*,*/*;q=0.8";
    private static final int MAX_REDIRECTS = 3;
    private static final int MAX_FILE_NAME = 200;
    private static final String UNAVAILABLE = "地址不可用：仅支持公网 http(s) 链接";
    private static final long DEFAULT_MAX_PAGE_BYTES = 5L * 1024 * 1024;
    /** HttpClient 不允许/不应由业务覆盖的请求头。 */
    private static final Set<String> RESTRICTED_HEADERS =
            Set.of("connection", "content-length", "expect", "host", "upgrade");
    private static final Pattern CHARSET_PATTERN =
            Pattern.compile("(?i)\\bcharset\\s*=\\s*\"?([^\\s\";]+)");
    private static final Pattern FILENAME_STAR_PATTERN =
            Pattern.compile("(?i)filename\\*\\s*=\\s*([^']*)'[^']*'([^;]*)");
    private static final Pattern FILENAME_QUOTED_PATTERN =
            Pattern.compile("(?i)filename\\s*=\\s*\"([^\"]*)\"");
    private static final Pattern FILENAME_BARE_PATTERN =
            Pattern.compile("(?i)filename\\s*=\\s*([^;]+)");

    private final long maxPageBytes;
    private final int connectTimeoutSeconds;
    private final int requestTimeoutSeconds;
    private final HttpClient httpClient;

    public RemoteMediaFetcher(
            @Value("${app.media.collect.max-page-bytes:5242880}") long maxPageBytes,
            @Value("${app.media.collect.connect-timeout-seconds:10}") int connectTimeoutSeconds,
            @Value("${app.media.collect.request-timeout-seconds:60}") int requestTimeoutSeconds) {
        this.maxPageBytes = maxPageBytes > 0 ? maxPageBytes : DEFAULT_MAX_PAGE_BYTES;
        this.connectTimeoutSeconds = connectTimeoutSeconds > 0 ? connectTimeoutSeconds : 10;
        this.requestTimeoutSeconds = requestTimeoutSeconds > 0 ? requestTimeoutSeconds : 60;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(this.connectTimeoutSeconds))
                .followRedirects(HttpClient.Redirect.NEVER)
                .cookieHandler(new CookieManager())
                .build();
    }

    /** 抓取结果：最终地址（重定向后）、页面 HTML、响应 Content-Type。 */
    public record Page(String finalUrl, String html, String contentType) {
    }

    /**
     * 媒体流：调用方负责 close。
     *
     * @param contentLength Content-Length，未知为 -1
     * @param fileName      已清洗的安全文件名（绝不含路径分隔符）
     */
    public record Media(InputStream stream, String contentType, long contentLength,
                        String fileName, String finalUrl) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            stream.close();
        }
    }

    /**
     * 解析阶段校验目标地址（协议、host、user-info、内网域名与 DNS 解析结果），不发请求。
     *
     * @throws IOException 地址不可用时（中文信息）
     */
    public void validate(String url) throws IOException {
        validateTarget(parseUri(url));
    }

    /**
     * 抓取 HTML 页面（默认上限 5MB）。
     *
     * <p>先看 Content-Type：图片/视频直接返回 {@code html=""}（调用方当作媒体直链处理），
     * 不把大文件读进内存；HTML 系（或缺失类型）才读取、识别 charset，UTF-8 乱码回退 GB18030。
     * 其它类型同样不读 body，返回空 html，保证抓取阶段不因非网页资源失败。
     */
    public Page fetchPage(String url) throws IOException {
        return fetchPage(url, Map.of());
    }

    /**
     * 抓取 HTML 页面（可附带 Referer / Cookie 等站点需要的请求头）。
     */
    public Page fetchPage(String url, Map<String, String> extraHeaders) throws IOException {
        URI target = parseUri(url);
        Response response = request(target, "GET", null, extraHeaders, ACCEPT_PAGE);
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        String finalUrl = response.uri().toString();
        if (!isHtmlContentType(contentType)) {
            // 图片/视频/其它二进制：不读 body，交给调用方按直链处理
            closeQuietly(response.body());
            return new Page(finalUrl, "", contentType);
        }
        try (InputStream in = response.body()) {
            byte[] body = readBounded(in, maxPageBytes, "网页超过 " + mbLabel(maxPageBytes) + "MB 上限");
            return new Page(finalUrl, decode(body, charsetOf(contentType)), contentType);
        }
    }

    /**
     * POST JSON（站点取流接口）：返回原始响应文本（≤2MB），由调用方解析。
     */
    public String postJson(String url, String body, Map<String, String> extraHeaders) throws IOException {
        URI target = parseUri(url);
        Response response = request(target, "POST", body == null ? "{}" : body, extraHeaders,
                "application/json, text/plain, */*");
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        try (InputStream in = response.body()) {
            byte[] raw = readBounded(in, 2L * 1024 * 1024, "接口响应超过 2MB 上限");
            return decode(raw, charsetOf(contentType));
        }
    }

    public Media openMedia(String url, long maxBytes) throws IOException {
        return openMedia(url, maxBytes, Map.of());
    }

    /**
     * 打开媒体流（可附带 Referer / CDN 鉴权头）。
     *
     * @param maxBytes 体积上限，≤0 时退化为页面上限
     */
    public Media openMedia(String url, long maxBytes, Map<String, String> extraHeaders) throws IOException {
        long limit = maxBytes > 0 ? maxBytes : maxPageBytes;
        URI target = parseUri(url);
        Response response = request(target, "GET", null, extraHeaders, ACCEPT_MEDIA);
        boolean handedOff = false;
        try {
            HttpHeaders headers = response.headers();
            long contentLength = headerLong(headers, "Content-Length");
            if (contentLength > limit) {
                throw new IOException("文件超过 " + mbLabel(limit) + "MB 上限");
            }
            String contentType = headers.firstValue("Content-Type").orElse("");
            String disposition = headers.firstValue("Content-Disposition").orElse("");
            String fileName = resolveFileName(disposition, response.uri());
            String message = "文件超过 " + mbLabel(limit) + "MB 上限";
            InputStream stream = new BoundedInputStream(response.body(), limit, message);
            handedOff = true;
            return new Media(stream, contentType, contentLength, fileName, response.uri().toString());
        } finally {
            if (!handedOff) {
                closeQuietly(response.body());
            }
        }
    }

    // ---------------- 静态判定 ----------------

    /** 是否 http(s) 绝对地址（host 非空）。 */
    public static boolean isHttpUrl(String url) {
        String s = url == null ? "" : url.trim();
        if (s.isEmpty()) {
            return false;
        }
        URI uri;
        try {
            uri = new URI(s);
        } catch (URISyntaxException e) {
            return false;
        }
        if (!uri.isAbsolute()) {
            return false;
        }
        String scheme = uri.getScheme();
        if (scheme == null
                || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            return false;
        }
        String host = uri.getHost();
        return host != null && !host.isBlank();
    }

    /** 内部主机名黑名单（localhost / *.local / *.internal / *.lan / metadata 等）。 */
    public static boolean isForbiddenHost(String host) {
        if (host == null) {
            return true;
        }
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]") && h.length() > 2) {
            h = h.substring(1, h.length() - 1);
        }
        while (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        if (h.isEmpty()) {
            return true;
        }
        if ("localhost".equals(h) || "metadata.google.internal".equals(h) || "0.0.0.0".equals(h)) {
            return true;
        }
        return h.endsWith(".localhost") || h.endsWith(".local")
                || h.endsWith(".internal") || h.endsWith(".lan");
    }

    /** 地址是否属于不可访问范围（本机/内网/保留地址）。 */
    public static boolean isBlockedAddress(InetAddress address) {
        if (address == null) {
            return true;
        }
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return true;
        }
        byte[] raw = address.getAddress();
        if (raw.length == 4) {
            return isBlockedIpv4(raw);
        }
        if (raw.length == 16) {
            boolean ipv4Mapped = true;
            for (int i = 0; i < 10; i++) {
                if (raw[i] != 0) {
                    ipv4Mapped = false;
                    break;
                }
            }
            if (ipv4Mapped && (raw[10] & 0xFF) == 0xFF && (raw[11] & 0xFF) == 0xFF) {
                return isBlockedIpv4(new byte[]{raw[12], raw[13], raw[14], raw[15]});
            }
            // fc00::/7 唯一本地地址
            if ((raw[0] & 0xFE) == 0xFC) {
                return true;
            }
            // fe80::/10 链路本地地址
            return (raw[0] & 0xFF) == 0xFE && (raw[1] & 0xC0) == 0x80;
        }
        return false;
    }

    /** CGNAT 100.64.0.0/10。 */
    private static boolean isBlockedIpv4(byte[] ip) {
        int first = ip[0] & 0xFF;
        int second = ip[1] & 0xFF;
        return first == 100 && second >= 64 && second <= 127;
    }

    // ---------------- 请求与重定向 ----------------

    private record Response(URI uri, HttpResponse<InputStream> response) {
        HttpHeaders headers() {
            return response.headers();
        }

        InputStream body() {
            return response.body();
        }
    }

    /** 发起请求，手动跟随重定向（每跳都重新做 SSRF 校验）。 */
    private Response request(URI start, String method, String body,
                             Map<String, String> extraHeaders, String accept) throws IOException {
        URI current = start;
        String currentMethod = method == null ? "GET" : method;
        String currentBody = body;
        validateTarget(current);
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpRequest.Builder builder = HttpRequest.newBuilder(current)
                    .timeout(Duration.ofSeconds(requestTimeoutSeconds))
                    .setHeader("User-Agent", USER_AGENT)
                    .setHeader("Accept", accept)
                    .setHeader("Accept-Language", ACCEPT_LANGUAGE);
            boolean hasContentType = false;
            if (extraHeaders != null) {
                for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
                    String key = entry.getKey();
                    String value = entry.getValue();
                    if (key == null || value == null || key.isBlank() || value.isBlank()) {
                        continue;
                    }
                    if (RESTRICTED_HEADERS.contains(key.toLowerCase(Locale.ROOT))) {
                        continue;
                    }
                    if ("content-type".equalsIgnoreCase(key)) {
                        hasContentType = true;
                    }
                    builder.setHeader(key, value);
                }
            }
            if (currentBody != null) {
                if (!hasContentType) {
                    builder.setHeader("Content-Type", "application/json; charset=utf-8");
                }
                builder.POST(HttpRequest.BodyPublishers.ofString(currentBody, StandardCharsets.UTF_8));
            } else {
                builder.GET();
            }
            HttpResponse<InputStream> response = sendOnce(builder.build(), current);
            int status = response.statusCode();
            if (isRedirect(status)) {
                String location = response.headers().firstValue("Location").orElse("");
                closeQuietly(response.body());
                if (location.isBlank()) {
                    throw new IOException("HTTP " + status);
                }
                if (hop == MAX_REDIRECTS) {
                    throw new IOException("重定向次数超过 " + MAX_REDIRECTS + " 次");
                }
                URI next;
                try {
                    next = current.resolve(new URI(location.trim()));
                } catch (URISyntaxException | IllegalArgumentException e) {
                    throw new IOException(UNAVAILABLE);
                }
                validateTarget(next);
                // 301/302/303 的 POST 按浏览器语义改成 GET（取流接口正常不重定向）
                if ("POST".equalsIgnoreCase(currentMethod) && status != 307 && status != 308) {
                    currentMethod = "GET";
                    currentBody = null;
                }
                current = next;
                continue;
            }
            if (status < 200 || status >= 300) {
                closeQuietly(response.body());
                throw new IOException("HTTP " + status);
            }
            return new Response(current, response);
        }
        throw new IOException("重定向次数超过 " + MAX_REDIRECTS + " 次");
    }

    private HttpResponse<InputStream> sendOnce(HttpRequest request, URI target) throws IOException {
        String host = target.getHost() == null ? "" : target.getHost();
        try {
            return httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("请求被中断：" + host);
        } catch (HttpTimeoutException e) {
            throw new IOException("请求超时（" + requestTimeoutSeconds + "s）：" + host);
        } catch (UnknownHostException e) {
            throw new IOException("域名无法解析：" + host);
        } catch (ConnectException e) {
            throw new IOException("连接失败：" + host);
        } catch (SSLException e) {
            throw new IOException("TLS 握手失败：" + host);
        } catch (IOException e) {
            throw new IOException("网络请求失败：" + host + "（" + e.getClass().getSimpleName() + "）");
        }
    }

    /** SSRF 校验：协议、host、user-info、黑名单域名、DNS 解析结果。 */
    private static void validateTarget(URI uri) throws IOException {
        if (uri == null || !uri.isAbsolute()) {
            throw new IOException(UNAVAILABLE);
        }
        String scheme = uri.getScheme();
        if (scheme == null
                || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new IOException(UNAVAILABLE);
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IOException(UNAVAILABLE);
        }
        if (uri.getRawUserInfo() != null) {
            throw new IOException("地址不可用：不允许携带用户凭据");
        }
        if (isForbiddenHost(host)) {
            throw new IOException("地址不可用：不允许访问内网或本机地址");
        }
        String lookup = host.startsWith("[") && host.endsWith("]")
                ? host.substring(1, host.length() - 1) : host;
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(lookup);
        } catch (UnknownHostException e) {
            throw new IOException("地址不可用：域名无法解析 " + host);
        }
        if (addresses.length == 0) {
            throw new IOException(UNAVAILABLE);
        }
        for (InetAddress address : addresses) {
            if (isBlockedAddress(address)) {
                throw new IOException("地址不可用：不能访问内网或本机地址 " + host);
            }
        }
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static URI parseUri(String url) throws IOException {
        if (url == null || url.isBlank()) {
            throw new IOException(UNAVAILABLE);
        }
        try {
            return new URI(url.trim());
        } catch (URISyntaxException e) {
            throw new IOException(UNAVAILABLE);
        }
    }

    // ---------------- 读取与解码 ----------------

    private static byte[] readBounded(InputStream in, long limit, String message) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[16 * 1024];
        long total = 0;
        int n;
        while ((n = in.read(chunk)) != -1) {
            total += n;
            if (total > limit) {
                throw new IOException(message);
            }
            buffer.write(chunk, 0, n);
        }
        return buffer.toByteArray();
    }

    /** 是否按网页处理：HTML 系，或服务器没给 Content-Type（fetchPage 的语义就是取页面）。 */
    private static boolean isHtmlContentType(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return true;
        }
        String type = contentType.toLowerCase(Locale.ROOT);
        int semicolon = type.indexOf(';');
        if (semicolon >= 0) {
            type = type.substring(0, semicolon);
        }
        type = type.trim();
        return "text/html".equals(type) || "application/xhtml+xml".equals(type);
    }

    private static String charsetOf(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return null;
        }
        Matcher matcher = CHARSET_PATTERN.matcher(contentType);
        return matcher.find() ? matcher.group(1).trim() : null;
    }

    private static String decode(byte[] body, String charsetName) {
        Charset charset = null;
        if (charsetName != null && !charsetName.isBlank()) {
            try {
                charset = Charset.forName(charsetName.trim());
            } catch (RuntimeException ignored) {
                charset = null; // 未知 charset：按 UTF-8 处理
            }
        }
        if (charset != null) {
            return stripBom(new String(body, charset));
        }
        String utf8 = new String(body, StandardCharsets.UTF_8);
        if (utf8.indexOf('\uFFFD') >= 0) {
            // 无显式 charset 且 UTF-8 解出替换符：老站点多为 GB18030
            try {
                return stripBom(new String(body, Charset.forName("GB18030")));
            } catch (RuntimeException ignored) {
                return stripBom(utf8);
            }
        }
        return stripBom(utf8);
    }

    private static String stripBom(String text) {
        return !text.isEmpty() && text.charAt(0) == '\uFEFF' ? text.substring(1) : text;
    }

    // ---------------- 文件名 ----------------

    private static String resolveFileName(String disposition, URI finalUri) {
        String name = fileNameFromDisposition(disposition);
        if (name == null || name.isBlank()) {
            name = fileNameFromPath(finalUri);
        }
        String cleaned = sanitizeFileName(name);
        return cleaned.isEmpty() ? "download" : cleaned;
    }

    /** Content-Disposition：优先 RFC 5987 的 filename*=UTF-8''…，其次 filename="…"，再次裸值。 */
    private static String fileNameFromDisposition(String disposition) {
        if (disposition == null || disposition.isBlank()) {
            return null;
        }
        Matcher star = FILENAME_STAR_PATTERN.matcher(disposition);
        if (star.find()) {
            String charset = star.group(1).trim();
            String value = star.group(2).replace("\"", "").trim();
            String decoded = percentDecode(value, charset);
            if (decoded != null && !decoded.isBlank()) {
                return decoded;
            }
        }
        Matcher quoted = FILENAME_QUOTED_PATTERN.matcher(disposition);
        if (quoted.find() && !quoted.group(1).isBlank()) {
            return percentDecode(quoted.group(1).trim(), "UTF-8");
        }
        Matcher bare = FILENAME_BARE_PATTERN.matcher(disposition);
        if (bare.find() && !bare.group(1).isBlank()) {
            return percentDecode(bare.group(1).trim(), "UTF-8");
        }
        return null;
    }

    private static String fileNameFromPath(URI uri) {
        String path = uri.getPath();
        if (path == null || path.isBlank()) {
            return null;
        }
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return path.substring(slash + 1);
    }

    private static String percentDecode(String value, String charsetName) {
        Charset charset = StandardCharsets.UTF_8;
        if (charsetName != null && !charsetName.isBlank()) {
            try {
                charset = Charset.forName(charsetName.trim());
            } catch (RuntimeException ignored) {
                charset = StandardCharsets.UTF_8;
            }
        }
        try {
            return URLDecoder.decode(value, charset);
        } catch (IllegalArgumentException e) {
            return value;
        }
    }

    /** 去路径、去控制字符与 Windows 非法字符，最长 200 字符（尽量保留扩展名）。 */
    private static String sanitizeFileName(String name) {
        if (name == null) {
            return "";
        }
        String n = name.replace('\\', '/');
        int slash = n.lastIndexOf('/');
        if (slash >= 0) {
            n = n.substring(slash + 1);
        }
        StringBuilder sb = new StringBuilder(n.length());
        for (int i = 0; i < n.length(); i++) {
            char c = n.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                continue;
            }
            if (c == '"' || c == '<' || c == '>' || c == '|' || c == ':' || c == '*' || c == '?') {
                continue;
            }
            sb.append(c);
        }
        String cleaned = sb.toString().trim();
        if (cleaned.isEmpty() || ".".equals(cleaned) || "..".equals(cleaned)) {
            return "";
        }
        return truncateFileName(cleaned, MAX_FILE_NAME);
    }

    private static String truncateFileName(String name, int max) {
        if (name.length() <= max) {
            return name;
        }
        int dot = name.lastIndexOf('.');
        String ext = dot > 0 && name.length() - dot <= 10 ? name.substring(dot) : "";
        String stem = ext.isEmpty() ? name : name.substring(0, dot);
        int keep = Math.max(1, max - ext.length());
        return stem.substring(0, Math.min(stem.length(), keep)) + ext;
    }

    // ---------------- 杂项 ----------------

    private static long headerLong(HttpHeaders headers, String name) {
        String raw = headers.firstValue(name).orElse(null);
        if (raw == null || raw.isBlank()) {
            return -1;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static void closeQuietly(InputStream in) {
        if (in == null) {
            return;
        }
        try {
            in.close();
        } catch (IOException ignored) {
            // 已拿到状态码/已抛错，关闭失败不影响结论
        }
    }

    /** 字节上限的人类可读 MB 值（5MB / 1.5MB）。 */
    private static String mbLabel(long bytes) {
        double mb = bytes / (1024.0 * 1024.0);
        if (Math.abs(mb - Math.rint(mb)) < 1e-9) {
            return String.valueOf((long) Math.rint(mb));
        }
        return String.format(Locale.ROOT, "%.1f", mb);
    }

    /** 有界输入流：累计读取超过上限立即抛错（调用方 close 时释放连接）。 */
    private static final class BoundedInputStream extends FilterInputStream {

        private final long limit;
        private final String message;
        private long count;

        BoundedInputStream(InputStream in, long limit, String message) {
            super(in);
            this.limit = limit;
            this.message = message;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) {
                advance(1);
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) {
                advance(n);
            }
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            long skipped = super.skip(n);
            if (skipped > 0) {
                advance(skipped);
            }
            return skipped;
        }

        @Override
        public boolean markSupported() {
            return false;
        }

        private void advance(long n) throws IOException {
            count += n;
            if (count > limit) {
                throw new IOException(message);
            }
        }
    }
}
