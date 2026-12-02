package com.mini.novel.media.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 91crdjai（91成人短剧）及镜像站解析适配。
 *
 * <p>站点结构（2026-11 实测，详见 video-downloader/README.md）：
 * <ul>
 *   <li>列表/首页卡片：{@code <a class="card" href="/duanju/{id}-{slug}/" data-track-item-name="剧名">}；</li>
 *   <li>播放页：{@code /duanju|manju|zhenrenju|shipin/{id}-{slug}/{集号}/}，HTML 里没有 m3u8；</li>
 *   <li>播放页内嵌 {@code <script id="playInitialData" type="application/json">}：
 *       剧名、全集 {@code eps[]}、取流接口模板、CDN 鉴权头；</li>
 *   <li>真实地址由 {@code POST /api/videos/{id}/episodes/{集号}/playback}（带 Referer）返回
 *       {@code data.streams.main}（HLS m3u8，auth_key 约 2 小时过期）。</li>
 * </ul>
 *
 * <p>本类只做「解析」，不下载、不入库；解析结果由前端勾选后交给转化任务下载。
 */
@Component
public class CrdjSiteParser {

    private static final Pattern SERIES_PATH = Pattern.compile(
            "^/(duanju|manju|zhenrenju|shipin)/(\\d+)(?:-([^/]+))?(?:/(\\d+))?/?$");
    private static final Pattern CRDJ_HOST = Pattern.compile("(^|\\.)91crdjai\\.com$", Pattern.CASE_INSENSITIVE);

    private static final int MAX_LIST_CARDS = 120;
    private static final int MAX_EPISODES = 200;
    private static final int PARSE_CONCURRENCY = 4;
    private static final String SITE_NAME = "91成人短剧";

    private final RemoteMediaFetcher fetcher;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public CrdjSiteParser(RemoteMediaFetcher fetcher) {
        this.fetcher = fetcher;
    }

    /** 是否本适配器能处理的地址（91 域名下任意页面按列表页尝试；详情/播放页按路径识别，兼容镜像站）。 */
    public boolean supports(URI uri) {
        if (uri == null) {
            return false;
        }
        String path = uri.getPath();
        if (!StringUtils.hasText(path)) {
            path = "/";
        }
        if (SERIES_PATH.matcher(path).matches()) {
            return true;
        }
        return isCrdjHost(uri.getHost());
    }

    /** 解析入口：列表/排行榜/标签/搜索页返回短剧卡片；详情/播放页返回整部剧的视频列表。 */
    public MediaParseResult parse(String url) throws IOException {
        URI uri = URI.create(url.trim());
        String path = uri.getPath();
        if (!StringUtils.hasText(path)) {
            path = "/";
        }
        Matcher series = SERIES_PATH.matcher(path);
        if (series.matches()) {
            PathInfo info = new PathInfo(
                    series.group(1),
                    series.group(2),
                    series.group(3) == null ? "" : series.group(3),
                    series.group(4) == null ? null : Integer.valueOf(series.group(4)));
            return parseSeries(uri, info);
        }
        if (isCrdjHost(uri.getHost())) {
            return parseList(uri);
        }
        throw new IOException("不是可识别的 91crdjai 地址");
    }

    // ---------- 列表页 ----------

    private MediaParseResult parseList(URI uri) throws IOException {
        String origin = origin(uri);
        String url = uri.toString();
        MediaUrlExtractor.PageMeta meta = null;
        String finalUrl = url;
        Document doc;
        try {
            RemoteMediaFetcher.Page page = fetcher.fetchPage(url, refererHeaders(origin));
            finalUrl = page.finalUrl();
            doc = Jsoup.parse(page.html(), finalUrl);
            meta = MediaUrlExtractor.extractMeta(page.html(), finalUrl);
        } catch (IOException e) {
            throw new IOException("打开站点首页失败：" + messageOf(e));
        }

        Map<String, Card> cards = new LinkedHashMap<>();
        int skippedSingleVideo = 0;
        // 排行榜/标签/日历等页面结构各异，统一扫描所有剧集链接，再按 id 合并标题与封面；
        // 推荐位/悬浮按钮的「立即播放」等泛化标题会被 cardTitle 丢弃，不会覆盖真正的卡片标题。
        for (Element anchor : doc.select("a[href]")) {
            String href = anchor.absUrl("href");
            if (!StringUtils.hasText(href)) {
                continue;
            }
            PathInfo info;
            try {
                info = parsePath(URI.create(href));
            } catch (IllegalArgumentException e) {
                continue;
            }
            if (info == null) {
                continue;
            }
            if ("shipin".equals(info.section)) {
                // /shipin/ 是单视频页（没有 playInitialData / 集列表），当前取流方式暂不支持
                skippedSingleVideo++;
                continue;
            }
            String key = info.section + ":" + info.id;
            Card card = cards.computeIfAbsent(key, ignored -> new Card(info));
            String title = cardTitle(anchor);
            if (StringUtils.hasText(title)
                    && (!StringUtils.hasText(card.title)
                    || isGenericCardTitle(card.title)
                    || title.length() > card.title.length())) {
                card.title = title;
            }
            String cover = cardCover(anchor);
            if (!StringUtils.hasText(card.cover) && StringUtils.hasText(cover)) {
                card.cover = cover;
            }
        }

        List<MediaParseResult.Item> items = new ArrayList<>();
        for (Card card : cards.values()) {
            if (!StringUtils.hasText(card.title)) {
                continue;
            }
            items.add(MediaParseResult.Item.series(card.title, card.cover, origin + card.info.detailPath()));
            if (items.size() >= MAX_LIST_CARDS) {
                break;
            }
        }

        String pageTitle = meta == null || !StringUtils.hasText(meta.title()) ? SITE_NAME : meta.title();
        String note = items.isEmpty()
                ? "页面没有识别到短剧卡片（可能是排行榜/标签/搜索页结构不同，或被 Cloudflare 拦截）。"
                : "识别到 " + items.size() + " 部短剧。点击「查看剧集」选择具体视频后转化。";
        if (skippedSingleVideo > 0) {
            note += "已忽略 " + skippedSingleVideo + " 个单视频(/shipin)条目（暂不支持）。";
        }
        return new MediaParseResult(pageTitle, SITE_NAME, MediaParseResult.KIND_SERIES, null, note, items);
    }

    private PathInfo parsePath(URI uri) {
        String path = uri.getPath() == null ? "" : uri.getPath();
        Matcher m = SERIES_PATH.matcher(path);
        if (!m.matches()) {
            return null;
        }
        return new PathInfo(m.group(1), m.group(2), m.group(3) == null ? "" : m.group(3),
                m.group(4) == null ? null : Integer.valueOf(m.group(4)));
    }

    private String cardTitle(Element anchor) {
        String title = firstNonBlank(
                anchor.attr("data-track-item-name"),
                anchor.attr("data-title"),
                anchor.attr("aria-label"),
                anchor.attr("title"),
                textOf(anchor.selectFirst("h1,h2,h3,h4")),
                attrOf(anchor.selectFirst("img"), "alt"),
                anchor.text());
        title = cleanupTitle(title);
        if (!StringUtils.hasText(title) || title.length() > 60 || isGenericCardTitle(title)) {
            return "";
        }
        return title;
    }

    private static boolean isGenericCardTitle(String title) {
        String value = title.replaceAll("[\\s▶►▷»>·\\-|]+", "").trim();
        return value.isEmpty() || value.matches("(立即|立即播放|播放|查看|查看详情|详情|更多|预告)");
    }

    private String cardCover(Element anchor) {
        Element img = anchor.selectFirst("img");
        if (img == null && anchor.parent() != null) {
            img = anchor.parent().selectFirst("img");
        }
        if (img != null) {
            String cover = firstNonBlank(
                    img.absUrl("data-src"),
                    img.absUrl("data-original"),
                    img.absUrl("data-lazy-src"),
                    img.absUrl("src"));
            if (StringUtils.hasText(cover)) {
                return cover;
            }
            String srcset = img.attr("srcset");
            if (StringUtils.hasText(srcset)) {
                String first = srcset.split(",")[0].trim().split("\\s+")[0];
                if (StringUtils.hasText(first)) {
                    return resolve(anchor.baseUri(), first);
                }
            }
        }
        String dataCover = firstNonBlank(anchor.attr("data-cover"), anchor.attr("data-poster"));
        return StringUtils.hasText(dataCover) ? resolve(anchor.baseUri(), dataCover) : "";
    }

    // ---------- 详情/播放页 ----------

    private MediaParseResult parseSeries(URI uri, PathInfo info) throws IOException {
        if ("shipin".equals(info.section)) {
            throw new IOException("该站的单视频(/shipin)页面暂不支持解析，请使用 /duanju/ 剧集页");
        }
        String origin = origin(uri);
        int firstEpisode = info.episode == null ? 1 : info.episode;
        String playUrl = origin + info.playPath(firstEpisode);
        RemoteMediaFetcher.Page page;
        try {
            page = fetcher.fetchPage(playUrl, refererHeaders(origin));
        } catch (IOException first) {
            // 粘贴的集号不存在/已下架时，回退到第 1 集拿整部剧的配置
            if (firstEpisode == 1) {
                throw new IOException("打开播放页失败：" + messageOf(first));
            }
            try {
                playUrl = origin + info.playPath(1);
                page = fetcher.fetchPage(playUrl, refererHeaders(origin));
            } catch (IOException second) {
                second.addSuppressed(first);
                throw new IOException("打开播放页失败：" + messageOf(second));
            }
        }
        String finalUrl = page.finalUrl();
        Document doc = Jsoup.parse(page.html(), finalUrl);
        MediaUrlExtractor.PageMeta meta = MediaUrlExtractor.extractMeta(page.html(), finalUrl);

        Element script = doc.selectFirst("script#playInitialData");
        if (script == null) {
            return fallbackFromHtml(page.html(), finalUrl, meta, info, origin);
        }
        JsonNode init;
        try {
            String json = script.data()
                    .replace("&quot;", "\"")
                    .replace("&amp;", "&");
            init = objectMapper.readTree(json);
        } catch (Exception e) {
            return fallbackFromHtml(page.html(), finalUrl, meta, info, origin);
        }

        String dramaTitle = firstNonBlank(init.path("title").asText(""), meta.title(), SITE_NAME);
        dramaTitle = cleanupTitle(dramaTitle);
        Map<String, String> cdnHeaders = cdnHeaders(init);
        String endpoint = init.path("playbackEndpoint").asText("");
        if (!StringUtils.hasText(endpoint)) {
            endpoint = "/api/videos/" + info.id + "/episodes/__EP__/playback";
        }
        endpoint = endpoint.replace("__ID__", info.id).replace("__VIDEO_ID__", info.id);

        List<Episode> episodes = readEpisodes(init, info.episode);
        List<MediaParseResult.Item> items = resolveEpisodes(
                origin, info, endpoint, cdnHeaders, episodes, dramaTitle, meta.coverUrl());

        long failed = items.stream().filter(i -> StringUtils.hasText(i.error())).count();
        String note = failed == 0 ? "" : "共 " + items.size() + " 集，" + failed + " 集取流失败（可稍后重试解析）";
        return new MediaParseResult(dramaTitle, SITE_NAME, MediaParseResult.KIND_VIDEOS,
                origin + info.detailPath(), note, items);
    }

    /** 站点改版/没有 playInitialData 时的兜底：从页面里直接扫 m3u8/mp4。 */
    private MediaParseResult fallbackFromHtml(String html, String finalUrl, MediaUrlExtractor.PageMeta meta,
                                              PathInfo info, String origin) throws IOException {
        List<MediaUrlExtractor.Candidate> candidates =
                MediaUrlExtractor.extract(html, finalUrl, MediaUrlExtractor.KIND_VIDEO);
        if (candidates.isEmpty()) {
            throw new IOException("播放页结构未识别（未找到 playInitialData，也没有视频直链），站点可能已改版");
        }
        String dramaTitle = cleanupTitle(firstNonBlank(meta.title(), SITE_NAME));
        List<MediaParseResult.Item> items = new ArrayList<>();
        int index = 0;
        for (MediaUrlExtractor.Candidate candidate : candidates) {
            index++;
            String title = candidates.size() == 1 ? dramaTitle : dramaTitle + " (" + index + ")";
            items.add(MediaParseResult.Item.video(title, meta.coverUrl(), finalUrl, candidate.url(),
                    info.episode, null, origin + "/", Map.of()));
        }
        String note = "站点结构未命中 playInitialData，已按页面里的视频直链兜底解析。";
        return new MediaParseResult(dramaTitle, SITE_NAME, MediaParseResult.KIND_VIDEOS,
                origin + info.detailPath(), note, items);
    }

    private List<Episode> readEpisodes(JsonNode init, Integer currentEpisode) {
        List<Episode> episodes = new ArrayList<>();
        JsonNode eps = init.path("eps");
        if (eps.isArray()) {
            for (JsonNode ep : eps) {
                int n = ep.path("n").asInt(0);
                if (n <= 0) {
                    continue;
                }
                long duration = ep.path("durationSeconds").asLong(0);
                episodes.add(new Episode(n, duration > 0 ? duration : null));
            }
        }
        if (episodes.isEmpty()) {
            episodes.add(new Episode(currentEpisode == null ? 1 : currentEpisode, null));
        }
        episodes.sort(Comparator.comparingInt(Episode::n));
        if (episodes.size() > MAX_EPISODES) {
            episodes = new ArrayList<>(episodes.subList(0, MAX_EPISODES));
        }
        return episodes;
    }

    private List<MediaParseResult.Item> resolveEpisodes(String origin, PathInfo info, String endpoint,
                                                        Map<String, String> cdnHeaders, List<Episode> episodes,
                                                        String dramaTitle, String cover) {
        List<MediaParseResult.Item> items = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(PARSE_CONCURRENCY, episodes.size()));
        try {
            List<Future<MediaParseResult.Item>> futures = new ArrayList<>();
            for (Episode episode : episodes) {
                futures.add(pool.submit(() -> buildEpisode(origin, info, endpoint, cdnHeaders, episode, dramaTitle, cover)));
            }
            for (int i = 0; i < futures.size(); i++) {
                Episode episode = episodes.get(i);
                try {
                    items.add(futures.get(i).get());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    items.add(MediaParseResult.Item.failed(
                            episodeTitle(dramaTitle, episode.n()), origin + info.playPath(episode.n()),
                            episode.n(), "解析被中断"));
                } catch (ExecutionException e) {
                    items.add(MediaParseResult.Item.failed(
                            episodeTitle(dramaTitle, episode.n()), origin + info.playPath(episode.n()),
                            episode.n(), messageOf(e.getCause())));
                }
            }
        } finally {
            pool.shutdownNow();
        }
        items.sort(Comparator.comparingInt(i -> i.episode() == null ? Integer.MAX_VALUE : i.episode()));
        return items;
    }

    private MediaParseResult.Item buildEpisode(String origin, PathInfo info, String endpoint,
                                               Map<String, String> cdnHeaders, Episode episode,
                                               String dramaTitle, String cover) {
        String playUrl = origin + info.playPath(episode.n());
        String title = episodeTitle(dramaTitle, episode.n());
        String referer = playUrl;
        try {
            Playback playback = fetchPlayback(origin, info.id, endpoint, episode.n(), referer, cdnHeaders);
            if (playback == null) {
                return MediaParseResult.Item.failed(title, playUrl, episode.n(), "该集不存在或不可播放");
            }
            long duration = playback.durationSeconds() > 0 ? playback.durationSeconds()
                    : (episode.durationSeconds() == null ? 0 : episode.durationSeconds());
            return MediaParseResult.Item.video(title, cover, playUrl, playback.url(), episode.n(),
                    duration > 0 ? duration : null, referer,
                    cdnHeaders.isEmpty() ? null : cdnHeaders);
        } catch (Exception e) {
            return MediaParseResult.Item.failed(title, playUrl, episode.n(), messageOf(e));
        }
    }

    private Playback fetchPlayback(String origin, String id, String endpoint, int episode, String referer,
                                   Map<String, String> cdnHeaders) throws IOException {
        String apiUrl = endpoint
                .replace("__ID__", id)
                .replace("__EP__", String.valueOf(episode));
        if (apiUrl.startsWith("//")) {
            apiUrl = "https:" + apiUrl;
        } else if (!apiUrl.toLowerCase(Locale.ROOT).startsWith("http")) {
            apiUrl = origin + (apiUrl.startsWith("/") ? "" : "/") + apiUrl;
        }
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Referer", referer);
        headers.put("Accept", "application/json, text/plain, */*");
        headers.put("Content-Type", "application/json");
        headers.putAll(cdnHeaders);
        String body = fetcher.postJson(apiUrl, "{}", headers);
        JsonNode node;
        try {
            node = objectMapper.readTree(body);
        } catch (Exception e) {
            throw new IOException("取流接口返回的不是 JSON：" + abbreviate(body));
        }
        int status = node.path("status").asInt(0);
        JsonNode data = node.path("data");
        String main = data.path("streams").path("main").asText("");
        if (status == 1 && StringUtils.hasText(main)) {
            return new Playback(main, data.path("durationSeconds").asLong(0));
        }
        String hevc = data.path("streams").path("hevc").asText("");
        if (!StringUtils.hasText(main) && StringUtils.hasText(hevc)) {
            throw new IOException("该集只提供 H.265(HEVC) 流，暂不支持");
        }
        String msg = node.path("msg").asText("");
        if (msg.contains("不存在") || msg.contains("不可播放")
                || msg.contains("已下架") || msg.contains("无法播放")) {
            return null;
        }
        throw new IOException(StringUtils.hasText(msg) ? msg : "取流接口返回异常");
    }

    private Map<String, String> cdnHeaders(JsonNode init) {
        boolean enabled = init.path("cdnM3u8Enabled").asBoolean(false)
                || init.path("cdnOtherEnabled").asBoolean(false);
        String key = init.path("cdnAuthKey").asText("");
        String value = init.path("cdnAuthValue").asText("");
        if (!enabled || !StringUtils.hasText(key) || !StringUtils.hasText(value)) {
            return Map.of();
        }
        return Map.of(key, value);
    }

    // ---------- 工具 ----------

    private static Map<String, String> refererHeaders(String origin) {
        return Map.of("Referer", origin + "/", "Accept-Language", "zh-CN,zh;q=0.9");
    }

    private static String origin(URI uri) {
        String scheme = uri.getScheme() == null ? "https" : uri.getScheme();
        String authority = uri.getRawAuthority();
        return scheme + "://" + authority;
    }

    private static String resolve(String base, String raw) {
        try {
            URI b = URI.create(base);
            return b.resolve(raw.trim()).toString();
        } catch (Exception e) {
            return raw;
        }
    }

    private static String episodeTitle(String dramaTitle, int episode) {
        return dramaTitle + "第" + episode + "集";
    }

    private static String cleanupTitle(String raw) {
        if (!StringUtils.hasText(raw)) {
            return "";
        }
        String title = raw.replaceAll("\\s+", " ").trim();
        title = title.replaceAll("^[▶►▷»>·\\-|\\s]+", "");
        title = title.replaceAll("\\s*(详情|查看详情|立即播放|播放|观看)\\s*$", "").trim();
        return title;
    }

    private static String textOf(Element element) {
        return element == null ? "" : element.text();
    }

    private static String attrOf(Element element, String attr) {
        return element == null ? "" : element.attr(attr);
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (StringUtils.hasText(value)) {
                return value;
            }
        }
        return "";
    }

    private static String messageOf(Throwable e) {
        if (e == null) {
            return "未知错误";
        }
        return StringUtils.hasText(e.getMessage()) ? e.getMessage() : e.getClass().getSimpleName();
    }

    private static String abbreviate(String text) {
        String value = text == null ? "" : text;
        return value.length() > 200 ? value.substring(0, 200) : value;
    }

    private static boolean isCrdjHost(String host) {
        return host != null && CRDJ_HOST.matcher(host).find();
    }

    private record PathInfo(String section, String id, String slug, Integer episode) {

        String detailPath() {
            return "/" + section + "/" + id + (slug.isEmpty() ? "" : "-" + slug) + "/";
        }

        String playPath(int ep) {
            return detailPath() + ep + "/";
        }
    }

    /** 列表卡片合并中间态：同一个剧可能被多个入口链接引用，保留最好的标题与封面。 */
    private static final class Card {
        private final PathInfo info;
        private String title = "";
        private String cover = "";

        private Card(PathInfo info) {
            this.info = info;
        }
    }

    private record Episode(int n, Long durationSeconds) {
    }

    private record Playback(String url, long durationSeconds) {
    }
}
