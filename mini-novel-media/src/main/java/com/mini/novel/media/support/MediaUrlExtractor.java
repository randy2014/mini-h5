package com.mini.novel.media.support;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

/**
 * 网页媒体链接提取：从 HTML 中按优先级抽取图片/视频候选（「多媒体资源采集」的页面解析）。
 *
 * <p>抽取顺序（同一地址只保留第一次出现的位置）：
 * <ol>
 *   <li>og:video / og:video:url / og:video:secure_url / twitter:player:stream（视频）</li>
 *   <li>og:image / og:image:url / og:image:secure_url / twitter:image（图片）</li>
 *   <li>video[src]（视频）、video[poster]（图片）、source[src]（视频）</li>
 *   <li>img[src]/data-src/data-original/data-lazy-src/data-url 与 img[srcset] 最大候选（图片）</li>
 *   <li>直接指向媒体文件的 a[href]</li>
 *   <li>原始 HTML 正则兜底：覆盖 JS 里的 \u002F、\/、&#x2F;、&amp; 等转义写法</li>
 * </ol>
 *
 * <p>约定：
 * <ul>
 *   <li>相对地址与协议相对地址（//host/x.jpg）按 pageUrl 补全；pageUrl 缺失时丢弃相对地址。</li>
 *   <li>跳过 data:/blob:/javascript:/about: 与空地址；去掉 fragment，保留 query 后去重。</li>
 *   <li>按路径扩展名归类；webp 等当前管线无法解码的格式直接丢弃（即使 og:image 指向它）。</li>
 *   <li>og:video / og:image / video poster 的显式类型可以覆盖扩展名（og:video 没有扩展名仍是视频）。</li>
 *   <li>{@code title} 只取候选自身的显式文本（video title、img alt、锚文本、最近前置标题），
 *       不用页面标题兜底；{@code coverUrl} 视频优先自身 poster 再退回 og:image，图片即自身地址。</li>
 *   <li>脏页面不抛异常：内部吞掉解析异常，只返回能识别的部分。</li>
 * </ul>
 */
public final class MediaUrlExtractor {

    public static final int KIND_UNKNOWN = 0;
    public static final int KIND_IMAGE = 1;
    public static final int KIND_VIDEO = 2;

    /** 单页返回候选上限（防止恶意页面把内存打满）。 */
    private static final int MAX_CANDIDATES = 300;
    /** 收集阶段的软上限：命中后不再追加，但顺序与最终裁剪保持一致。 */
    private static final int MAX_COLLECT = MAX_CANDIDATES * 10;
    private static final int MAX_TITLE = 120;
    private static final int MAX_DESCRIPTION = 300;

    /** og:video 系列（按优先级）。 */
    private static final String[] VIDEO_META_KEYS = {
            "og:video", "og:video:url", "og:video:secure_url", "twitter:player:stream"
    };
    /** og:image 系列（按优先级）。 */
    private static final String[] IMAGE_META_KEYS = {
            "og:image", "og:image:url", "og:image:secure_url", "twitter:image"
    };
    /** 页面封面候选（按优先级）。 */
    private static final String[] COVER_META_KEYS = {"og:image", "og:image:url", "og:image:secure_url"};
    /** 懒加载图片地址属性（按优先级）。 */
    private static final String[] IMG_ATTRS = {"src", "data-src", "data-original", "data-lazy-src", "data-url"};

    /** 处理管线无法解码的格式：不能只看「元素声明了类型」就收进来。 */
    private static final Set<String> UNSUPPORTED_EXT = Set.of(
            "webp", "avif", "svg", "svgz", "heic", "heif", "tif", "tiff", "ico", "apng",
            "mp3", "m4a", "aac", "wav", "flac", "ogg", "opus", "wma");

    private static final Pattern MEDIA_URL_PATTERN = Pattern.compile(
            "(?:https?:)?//[^\\s\"'<>\\\\()]+\\.(?:jpg|jpeg|png|gif|bmp|mp4|webm|mov|m4v|m3u8)"
                    + "(?:\\?[^\\s\"'<>\\\\()]*)?",
            Pattern.CASE_INSENSITIVE);

    private static final String SAFE_URI_CHARS =
            "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-._~:/?#[]@!$&'()*+,;=%";

    private MediaUrlExtractor() {
    }

    /**
     * 单条媒体候选。
     *
     * @param url      绝对地址（已去 fragment）
     * @param kind     {@link #KIND_IMAGE} / {@link #KIND_VIDEO}
     * @param title    候选自身的说明文字（video title、img alt、锚文本、最近前置标题），缺失为空串
     * @param coverUrl 视频取 poster→og:image，图片取自身地址；均绝对，缺失为空串
     */
    public record Candidate(String url, int kind, String title, String coverUrl) {
    }

    /**
     * 页面级信息（用于采集页展示与草稿默认值）。
     *
     * @param title       og:title → h1 → title，≤120
     * @param description meta[name=description] → og:description，≤300
     * @param coverUrl    og:image 解析后的绝对地址
     */
    public record PageMeta(String title, String description, String coverUrl) {
    }

    /** 解析页面标题/简介/封面；缺失字段一律空串，解析失败返回全空。 */
    public static PageMeta extractMeta(String html, String pageUrl) {
        if (html == null || html.isBlank()) {
            return new PageMeta("", "", "");
        }
        try {
            Document doc = Jsoup.parse(html, pageUrl == null ? "" : pageUrl);
            URI base = safeBase(pageUrl);
            return new PageMeta(pageTitle(doc), pageDescription(doc), pageCover(doc, base));
        } catch (RuntimeException e) {
            return new PageMeta("", "", "");
        }
    }

    /**
     * 抽取媒体候选。
     *
     * @param html    页面 HTML，空白返回空列表
     * @param pageUrl 页面地址（用于补全相对地址），可为 null
     * @param scope   0=全部，1=仅图片，2=仅视频（其它值按 0 处理）
     */
    public static List<Candidate> extract(String html, String pageUrl, int scope) {
        List<Candidate> result = new ArrayList<>();
        if (html == null || html.isBlank()) {
            return result;
        }
        int safeScope = (scope == KIND_IMAGE || scope == KIND_VIDEO) ? scope : 0;
        URI base = safeBase(pageUrl);
        String cover = "";
        Set<String> seen = new HashSet<>();
        try {
            Document doc = Jsoup.parse(html, pageUrl == null ? "" : pageUrl);
            Context context = new Context(doc, base);
            cover = context.pageCover;
            collectMeta(doc, context, safeScope, result, seen);
            collectElements(doc, context, safeScope, result, seen);
            collectAnchors(doc, context, safeScope, result, seen);
        } catch (RuntimeException ignored) {
            // 页面结构异常（含 jsoup 内部异常）：保留已收集部分，采集任务不应因此失败
        }
        try {
            collectEscaped(html, base, cover, safeScope, result, seen);
        } catch (RuntimeException ignored) {
            // 正则兜底失败同样不影响已收集结果
        }
        return result.size() > MAX_CANDIDATES
                ? new ArrayList<>(result.subList(0, MAX_CANDIDATES))
                : result;
    }

    /** 兼容保留：等价于 {@code extractMeta(html, null).title()}。 */
    public static String extractTitle(String html) {
        return extractMeta(html, null).title();
    }

    /** 按扩展名判断类型（仅 http(s) 绝对地址；webp 及无扩展名返回 UNKNOWN）。 */
    public static int detectKind(String url) {
        String s = url == null ? "" : url.trim();
        if (s.isEmpty()) {
            return KIND_UNKNOWN;
        }
        URI uri = toUri(s);
        if (uri == null || !uri.isAbsolute()) {
            return KIND_UNKNOWN;
        }
        String scheme = uri.getScheme();
        if (scheme == null
                || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            return KIND_UNKNOWN;
        }
        if (isBlank(uri.getRawAuthority())) {
            return KIND_UNKNOWN;
        }
        return kindOfExtension(extensionOf(s));
    }

    /** 是否 http(s) 且扩展名可直接识别为图片/视频。 */
    public static boolean isDirectMediaUrl(String url) {
        return isHttpUrl(url) && detectKind(url) != KIND_UNKNOWN;
    }

    /** 是否 HLS 播放列表（路径以 .m3u8 结尾，忽略 query）。 */
    public static boolean isHls(String url) {
        return "m3u8".equals(extensionOf(url));
    }

    // ---------------- 页面级信息 ----------------

    private static String pageTitle(Document doc) {
        String raw = metaContent(doc, "og:title");
        if (raw.isEmpty()) {
            Element h1 = doc.selectFirst("h1");
            if (h1 != null) {
                raw = h1.text();
            }
        }
        if (raw.isEmpty()) {
            raw = doc.title();
        }
        return truncate(collapseWhitespace(raw), MAX_TITLE);
    }

    private static String pageDescription(Document doc) {
        String raw = attrContent(doc.selectFirst("meta[name=description]"));
        if (raw.isEmpty()) {
            raw = metaContent(doc, "og:description");
        }
        return truncate(collapseWhitespace(raw), MAX_DESCRIPTION);
    }

    /** 页面封面：og:image 解析为绝对地址，解析不了就空串。 */
    private static String pageCover(Document doc, URI base) {
        for (String key : COVER_META_KEYS) {
            for (Element meta : doc.select("meta")) {
                if (!metaMatches(meta, key)) {
                    continue;
                }
                String resolved = absolutize(meta.attr("content"), base);
                if (resolved != null) {
                    return resolved;
                }
            }
        }
        return "";
    }

    private static String metaContent(Document doc, String key) {
        for (Element meta : doc.select("meta")) {
            if (metaMatches(meta, key)) {
                String content = meta.attr("content");
                if (!content.isBlank()) {
                    return content;
                }
            }
        }
        return "";
    }

    private static String attrContent(Element element) {
        if (element == null) {
            return "";
        }
        String content = element.attr("content");
        return content.isBlank() ? "" : content;
    }

    private static boolean metaMatches(Element meta, String key) {
        return key.equalsIgnoreCase(meta.attr("property")) || key.equalsIgnoreCase(meta.attr("name"));
    }

    // ---------------- 抽取阶段 ----------------

    private static void collectMeta(Document doc, Context context, int scope,
                                    List<Candidate> out, Set<String> seen) {
        Elements metas = doc.select("meta");
        for (String key : VIDEO_META_KEYS) {
            addMeta(metas, key, KIND_VIDEO, context, scope, out, seen);
        }
        for (String key : IMAGE_META_KEYS) {
            addMeta(metas, key, KIND_IMAGE, context, scope, out, seen);
        }
    }

    private static void addMeta(Elements metas, String key, int kind, Context context, int scope,
                                List<Candidate> out, Set<String> seen) {
        for (Element meta : metas) {
            if (metaMatches(meta, key)) {
                add(out, seen, meta.attr("content"), kind, "", null, context.base, context.pageCover, scope);
            }
        }
    }

    private static void collectElements(Document doc, Context context, int scope,
                                        List<Candidate> out, Set<String> seen) {
        for (Element video : doc.select("video[src]")) {
            add(out, seen, video.attr("src"), KIND_VIDEO, videoTitle(video, context),
                    video.attr("poster"), context.base, context.pageCover, scope);
        }
        for (Element video : doc.select("video[poster]")) {
            add(out, seen, video.attr("poster"), KIND_IMAGE, videoTitle(video, context),
                    null, context.base, context.pageCover, scope);
        }
        for (Element source : doc.select("source[src]")) {
            add(out, seen, source.attr("src"), KIND_VIDEO, sourceTitle(source, context),
                    owningVideoPoster(source), context.base, context.pageCover, scope);
        }
        for (String attr : IMG_ATTRS) {
            for (Element img : doc.select("img[" + attr + "]")) {
                add(out, seen, img.attr(attr), KIND_IMAGE, imageTitle(img, context), null, context.base, context.pageCover, scope);
            }
        }
        for (Element img : doc.select("img[srcset]")) {
            String best = largestSrcset(img.attr("srcset"));
            if (best != null) {
                add(out, seen, best, KIND_IMAGE, imageTitle(img, context), null, context.base, context.pageCover, scope);
            }
        }
    }

    private static void collectAnchors(Document doc, Context context, int scope,
                                       List<Candidate> out, Set<String> seen) {
        for (Element anchor : doc.select("a[href]")) {
            String href = anchor.attr("href");
            if (href.isBlank()) {
                continue;
            }
            add(out, seen, href, KIND_UNKNOWN, anchorTitle(anchor, context), null, context.base, context.pageCover, scope);
        }
    }

    /** 正则兜底：先把常见转义还原成裸 URL，再整页扫描。 */
    private static void collectEscaped(String html, URI base, String pageCover, int scope,
                                       List<Candidate> out, Set<String> seen) {
        String text = unescapeMedia(html);
        Matcher matcher = MEDIA_URL_PATTERN.matcher(text);
        while (matcher.find()) {
            if (out.size() >= MAX_COLLECT) {
                return;
            }
            if (isEmbeddedInForeignScheme(text, matcher.start())) {
                // blob:https://… 这类内嵌地址不是可直接抓取的媒体，跳过
                continue;
            }
            String raw = trimUrlTail(matcher.group());
            if (!raw.isEmpty()) {
                add(out, seen, raw, KIND_UNKNOWN, "", null, base, pageCover, scope);
            }
        }
    }

    /** 匹配结果是否只是 blob:/data: 这类非 http(s) 地址里的一段。 */
    private static boolean isEmbeddedInForeignScheme(String text, int start) {
        String before = text.substring(Math.max(0, start - 5), start).toLowerCase(Locale.ROOT);
        return before.endsWith("blob:") || before.endsWith("data:");
    }

    // ---------------- 候选标题与封面 ----------------

    private static String videoTitle(Element video, Context context) {
        String title = firstNonBlank(video.attr("title"), video.attr("aria-label"));
        return sanitizeTitle(title.isEmpty() ? context.headingOf(video) : title, "");
    }

    private static String sourceTitle(Element source, Context context) {
        Element video = owningVideo(source);
        String title = video == null ? "" : firstNonBlank(video.attr("title"), video.attr("aria-label"));
        if (title.isEmpty()) {
            title = source.attr("title");
        }
        return sanitizeTitle(title.isEmpty() ? context.headingOf(source) : title, "");
    }

    private static String imageTitle(Element img, Context context) {
        String title = firstNonBlank(img.attr("alt"), img.attr("title"));
        if (title.isEmpty()) {
            Element anchor = wrappingAnchor(img);
            if (anchor != null) {
                title = firstNonBlank(anchor.attr("title"), anchor.text());
            }
        }
        return sanitizeTitle(title.isEmpty() ? context.headingOf(img) : title, "");
    }

    private static String anchorTitle(Element anchor, Context context) {
        String title = firstNonBlank(anchor.attr("title"), anchor.text());
        return sanitizeTitle(title.isEmpty() ? context.headingOf(anchor) : title, "");
    }

    private static Element wrappingAnchor(Element element) {
        for (Element parent : element.parents()) {
            if ("a".equals(parent.normalName())) {
                return parent;
            }
        }
        return null;
    }

    private static Element owningVideo(Element source) {
        for (Element parent : source.parents()) {
            if ("video".equals(parent.normalName())) {
                return parent;
            }
        }
        return null;
    }

    private static String owningVideoPoster(Element source) {
        Element video = owningVideo(source);
        return video == null ? null : video.attr("poster");
    }

    // ---------------- 地址处理 ----------------

    private static void add(List<Candidate> out, Set<String> seen, String raw, int explicitKind,
                            String title, String posterRaw, URI base, String pageCover, int scope) {
        if (out.size() >= MAX_COLLECT) {
            return;
        }
        String url = absolutize(raw, base);
        if (url == null) {
            return;
        }
        String ext = extensionOf(url);
        if (UNSUPPORTED_EXT.contains(ext)) {
            return;
        }
        int kind = kindOfExtension(ext);
        if (kind == KIND_UNKNOWN) {
            kind = explicitKind;
        }
        if (kind == KIND_UNKNOWN) {
            return;
        }
        if (scope == KIND_IMAGE && kind != KIND_IMAGE) {
            return;
        }
        if (scope == KIND_VIDEO && kind != KIND_VIDEO) {
            return;
        }
        if (!seen.add(url)) {
            return;
        }
        out.add(new Candidate(url, kind, sanitizeTitle(title, url),
                coverFor(kind, url, posterRaw, base, pageCover)));
    }

    /** 视频封面：自身 poster → 页面 og:image → 空串；图片封面就是自身地址。 */
    private static String coverFor(int kind, String url, String posterRaw, URI base, String pageCover) {
        if (kind != KIND_VIDEO) {
            return url;
        }
        String poster = absolutize(posterRaw, base);
        if (poster != null) {
            return poster;
        }
        return pageCover == null ? "" : pageCover;
    }

    /** 相对/协议相对地址补全；非 http(s) 或无法解析返回 null。 */
    private static String absolutize(String raw, URI base) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.isEmpty() || s.startsWith("#")) {
            return null;
        }
        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.startsWith("data:") || lower.startsWith("blob:")
                || lower.startsWith("javascript:") || lower.startsWith("about:")) {
            return null;
        }
        if (s.startsWith("//")) {
            String scheme = base != null && base.getScheme() != null ? base.getScheme() : "https";
            s = scheme + ":" + s;
        }
        URI uri = toUri(s);
        if (uri == null) {
            return null;
        }
        if (!uri.isAbsolute()) {
            if (base == null) {
                return null;
            }
            uri = base.resolve(uri);
            if (uri == null || !uri.isAbsolute()) {
                return null;
            }
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return null;
        }
        String authority = uri.getRawAuthority();
        if (isBlank(authority)) {
            return null;
        }
        int at = authority.lastIndexOf('@');
        String host = at >= 0 ? authority.substring(at + 1) : authority;
        if (isBlank(host)) {
            return null;
        }
        // 去掉 fragment，保留 query
        String text = uri.toString();
        int hash = text.indexOf('#');
        if (hash >= 0) {
            text = text.substring(0, hash);
        }
        int colon = text.indexOf(':');
        if (colon > 0) {
            text = scheme + text.substring(colon);
        }
        return text;
    }

    private static int kindOfExtension(String ext) {
        if (ext == null || ext.isEmpty()) {
            return KIND_UNKNOWN;
        }
        switch (ext) {
            case "jpg":
            case "jpeg":
            case "png":
            case "gif":
            case "bmp":
                return KIND_IMAGE;
            case "mp4":
            case "webm":
            case "mov":
            case "m4v":
            case "avi":
            case "mkv":
            case "flv":
            case "m3u8":
                return KIND_VIDEO;
            default:
                return KIND_UNKNOWN;
        }
    }

    /** 小写扩展名（忽略 query/fragment，去掉 ;jsessionid 之类尾巴）。 */
    private static String extensionOf(String url) {
        if (url == null) {
            return "";
        }
        String s = url;
        int hash = s.indexOf('#');
        if (hash >= 0) {
            s = s.substring(0, hash);
        }
        int query = s.indexOf('?');
        if (query >= 0) {
            s = s.substring(0, query);
        }
        int slash = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        String last = s.substring(slash + 1);
        int dot = last.lastIndexOf('.');
        if (dot < 0 || dot == last.length() - 1) {
            return "";
        }
        String ext = last.substring(dot + 1).toLowerCase(Locale.ROOT);
        int end = 0;
        while (end < ext.length() && Character.isLetterOrDigit(ext.charAt(end))) {
            end++;
        }
        return ext.substring(0, end);
    }

    private static boolean isHttpUrl(String url) {
        String s = url == null ? "" : url.trim();
        if (s.isEmpty()) {
            return false;
        }
        URI uri = toUri(s);
        if (uri == null || !uri.isAbsolute()) {
            return false;
        }
        String scheme = uri.getScheme();
        if (scheme == null
                || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            return false;
        }
        String authority = uri.getRawAuthority();
        if (isBlank(authority)) {
            return false;
        }
        int at = authority.lastIndexOf('@');
        return !isBlank(at >= 0 ? authority.substring(at + 1) : authority);
    }

    private static URI safeBase(String pageUrl) {
        if (pageUrl == null || pageUrl.isBlank()) {
            return null;
        }
        URI uri = toUri(pageUrl.trim());
        return uri != null && uri.isAbsolute() ? uri : null;
    }

    /** 严格解析失败时，按 UTF-8 逐字节百分号编码非法字符后重试（页面里中文/空格路径很常见）。 */
    private static URI toUri(String raw) {
        try {
            return new URI(raw);
        } catch (URISyntaxException ignored) {
            // 下面走宽松编码重试
        }
        try {
            return new URI(percentEncodeIllegal(raw));
        } catch (URISyntaxException e) {
            return null;
        }
    }

    private static String percentEncodeIllegal(String raw) {
        byte[] bytes = raw.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(bytes.length + 16);
        for (byte b : bytes) {
            int c = b & 0xFF;
            if (c > 0x20 && c < 0x7F && SAFE_URI_CHARS.indexOf((char) c) >= 0) {
                sb.append((char) c);
            } else {
                sb.append('%')
                        .append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                        .append(Character.toUpperCase(Character.forDigit(c & 0xF, 16)));
            }
        }
        return sb.toString();
    }

    // ---------------- 文本处理 ----------------

    /** 页面内元素上下文：基准地址、页面封面、以及每个媒体元素前面最近的 h1/h2/h3。 */
    private static final class Context {

        private final URI base;
        private final String pageCover;
        private final Map<Element, String> headingBefore;

        Context(Document doc, URI base) {
            this.base = base;
            this.pageCover = pageCover(doc, base);
            this.headingBefore = new IdentityHashMap<>();
            String current = "";
            for (Element element : doc.getAllElements()) {
                String tag = element.normalName();
                if ("h1".equals(tag) || "h2".equals(tag) || "h3".equals(tag)) {
                    String text = collapseWhitespace(element.text());
                    if (!text.isEmpty()) {
                        current = text;
                    }
                } else if ("img".equals(tag) || "video".equals(tag)
                        || "source".equals(tag) || "a".equals(tag)) {
                    headingBefore.put(element, current);
                }
            }
        }

        String headingOf(Element element) {
            String heading = headingBefore.get(element);
            return heading == null ? "" : heading;
        }
    }

    /** srcset 里最大的候选：先看 w 描述符，再看 x，都没有则取最后一个。 */
    private static String largestSrcset(String srcset) {
        if (srcset == null || srcset.isBlank()) {
            return null;
        }
        String bestW = null;
        double bestWv = -1;
        String bestX = null;
        double bestXv = -1;
        String last = null;
        for (String part : srcset.split(",")) {
            String p = part.trim();
            if (p.isEmpty()) {
                continue;
            }
            int space = -1;
            for (int i = 0; i < p.length(); i++) {
                if (Character.isWhitespace(p.charAt(i))) {
                    space = i;
                    break;
                }
            }
            String url = (space < 0 ? p : p.substring(0, space)).trim();
            String desc = (space < 0 ? "" : p.substring(space).trim()).toLowerCase(Locale.ROOT);
            if (url.isEmpty()) {
                continue;
            }
            last = url;
            if (desc.endsWith("w")) {
                double v = parseNumber(desc.substring(0, desc.length() - 1));
                if (v > bestWv) {
                    bestWv = v;
                    bestW = url;
                }
            } else if (desc.endsWith("x")) {
                double v = parseNumber(desc.substring(0, desc.length() - 1));
                if (v > bestXv) {
                    bestXv = v;
                    bestX = url;
                }
            }
        }
        if (bestW != null) {
            return bestW;
        }
        return bestX != null ? bestX : last;
    }

    private static double parseNumber(String value) {
        try {
            return Double.parseDouble(value.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** 标题清洗：压缩空白、截 120 字；明显是 URL 的文本一律丢弃（空串）。 */
    private static String sanitizeTitle(String title, String url) {
        String t = collapseWhitespace(title);
        if (t.isEmpty()) {
            return "";
        }
        String lower = t.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("//")) {
            return "";
        }
        if (url != null && !url.isEmpty()) {
            if (lower.equals(url.toLowerCase(Locale.ROOT))) {
                return "";
            }
            String tail = lastSegment(url);
            if (!tail.isEmpty() && lower.endsWith(tail.toLowerCase(Locale.ROOT))) {
                return "";
            }
        }
        return truncate(t, MAX_TITLE);
    }

    private static String firstNonBlank(String first, String second) {
        return first != null && !first.isBlank() ? first : (second == null ? "" : second);
    }

    private static String lastSegment(String url) {
        String s = url == null ? "" : url;
        int hash = s.indexOf('#');
        if (hash >= 0) {
            s = s.substring(0, hash);
        }
        int query = s.indexOf('?');
        if (query >= 0) {
            s = s.substring(0, query);
        }
        int slash = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        return s.substring(slash + 1);
    }

    private static String collapseWhitespace(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(text.length());
        boolean pendingSpace = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c) || c == '\u00A0') {
                pendingSpace = sb.length() > 0;
                continue;
            }
            if (pendingSpace) {
                sb.append(' ');
                pendingSpace = false;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static String truncate(String text, int max) {
        if (text == null || text.length() <= max) {
            return text == null ? "" : text;
        }
        int end = max;
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end).trim();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    // ---------------- 转义与兜底 ----------------

    /** 还原页面里常见的转义写法，供正则兜底扫描。 */
    private static String unescapeMedia(String html) {
        String s = html;
        s = s.replace("\\u002F", "/").replace("\\u002f", "/");
        s = s.replace("\\/", "/");
        s = s.replace("&#x2F;", "/").replace("&#X2F;", "/")
                .replace("&#x2f;", "/").replace("&#47;", "/");
        s = s.replace("&amp;", "&").replace("&AMP;", "&");
        return s;
    }

    /** 去掉匹配尾部常见的标点（正则会把句末 ) ] . , 一起吃进来）。 */
    private static String trimUrlTail(String url) {
        String s = url;
        int end = s.length();
        while (end > 0 && ".,;:!?)]}'\"".indexOf(s.charAt(end - 1)) >= 0) {
            end--;
        }
        return s.substring(0, end);
    }
}
