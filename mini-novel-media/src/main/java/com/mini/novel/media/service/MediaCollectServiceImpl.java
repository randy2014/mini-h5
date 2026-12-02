package com.mini.novel.media.service;

import com.mini.novel.common.exception.BusinessException;
import com.mini.novel.common.exception.ErrorCode;
import com.mini.novel.media.support.CrdjSiteParser;
import com.mini.novel.media.support.MediaParseResult;
import com.mini.novel.media.support.MediaUrlExtractor;
import com.mini.novel.media.support.RemoteMediaFetcher;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 多媒体资源采集（无数据库）：
 * 解析网址 → 前端展示视频列表 → 人工多选 → {@link #startConvert} 异步下载并生成一条多媒体池草稿。
 *
 * <p>解析不落库；转化任务只存在内存注册表（{@link MediaCollectJobRegistry}），页面刷新可按 jobId 继续查看。
 */
@Service
public class MediaCollectServiceImpl implements MediaCollectService {

    private static final int MAX_URL_CHARS = 2000;
    private static final int MAX_CONVERT_ITEMS = 100;
    private static final int MAX_TITLE_CHARS = 120;
    private static final Set<String> DIRECT_EXT = Set.of(
            "m3u8", "mp4", "webm", "mov", "m4v", "mkv", "avi", "flv");

    private final CrdjSiteParser crdjParser;
    private final RemoteMediaFetcher fetcher;
    private final MediaCollectJobRegistry registry;
    private final MediaCollectJobRunner runner;

    public MediaCollectServiceImpl(CrdjSiteParser crdjParser,
                                   RemoteMediaFetcher fetcher,
                                   MediaCollectJobRegistry registry,
                                   MediaCollectJobRunner runner) {
        this.crdjParser = crdjParser;
        this.fetcher = fetcher;
        this.registry = registry;
        this.runner = runner;
    }

    @Override
    public MediaParseResult parse(String url) {
        String value = normalizeUrl(url);
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.BUSINESS_ERROR, "网址格式不正确");
        }
        try {
            if (crdjParser.supports(uri)) {
                return crdjParser.parse(value);
            }
            return parseGeneric(uri, value);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.BUSINESS_ERROR, "解析失败：" + messageOf(e));
        }
    }

    /** 通用页面 / 直链解析（非 91crdjai）。 */
    private MediaParseResult parseGeneric(URI uri, String url) throws Exception {
        String origin = origin(uri);
        String site = siteName(uri);

        if (isDirectMedia(uri)) {
            fetcher.validate(url);
            String title = titleFromUrl(url);
            MediaParseResult.Item item = MediaParseResult.Item.video(
                    title, "", url, url, null, null, origin + "/", Map.of());
            return new MediaParseResult(title, "视频直链", MediaParseResult.KIND_VIDEOS, null, "", List.of(item));
        }

        RemoteMediaFetcher.Page page = fetcher.fetchPage(url);
        String contentType = lower(page.contentType());
        if (contentType.startsWith("video/")) {
            String title = titleFromUrl(page.finalUrl());
            MediaParseResult.Item item = MediaParseResult.Item.video(
                    title, "", page.finalUrl(), page.finalUrl(), null, null, origin + "/", Map.of());
            return new MediaParseResult(title, site, MediaParseResult.KIND_VIDEOS, null, "", List.of(item));
        }
        if (contentType.startsWith("image/")) {
            return new MediaParseResult(site, site, MediaParseResult.KIND_VIDEOS, null,
                    "这个地址是图片，不是视频页。", List.of());
        }

        MediaUrlExtractor.PageMeta meta = MediaUrlExtractor.extractMeta(page.html(), page.finalUrl());
        List<MediaUrlExtractor.Candidate> candidates =
                MediaUrlExtractor.extract(page.html(), page.finalUrl(), MediaUrlExtractor.KIND_VIDEO);
        List<MediaUrlExtractor.Candidate> picked = pick(candidates);
        List<MediaParseResult.Item> items = new ArrayList<>();
        boolean single = picked.size() == 1;
        for (MediaUrlExtractor.Candidate candidate : picked) {
            String title = candidate.title();
            if (!StringUtils.hasText(title) || isGenericTitle(title)) {
                title = single && StringUtils.hasText(meta.title()) ? meta.title() : titleFromUrl(candidate.url());
            }
            if (!StringUtils.hasText(title)) {
                title = titleFromUrl(candidate.url());
            }
            String cover = StringUtils.hasText(candidate.coverUrl()) ? candidate.coverUrl()
                    : (StringUtils.hasText(meta.coverUrl()) ? meta.coverUrl() : "");
            items.add(MediaParseResult.Item.video(truncate(clean(title), MAX_TITLE_CHARS), cover,
                    page.finalUrl(), candidate.url(), null, null, origin + "/", Map.of()));
        }
        String pageTitle = StringUtils.hasText(meta.title()) ? truncate(clean(meta.title()), 255) : site;
        String note = items.isEmpty()
                ? "页面中没有找到可下载的视频（可能是纯 JS 渲染、需要登录，或链接本身不是视频页）。"
                : "";
        return new MediaParseResult(pageTitle, site, MediaParseResult.KIND_VIDEOS, null, note, items);
    }

    @Override
    public MediaCollectJob startConvert(String title, List<ConvertItem> items, Long operatorId) {
        if (items == null || items.isEmpty()) {
            throw new BusinessException(ErrorCode.BUSINESS_ERROR, "请先选择要转化的视频");
        }
        if (items.size() > MAX_CONVERT_ITEMS) {
            throw new BusinessException(ErrorCode.BUSINESS_ERROR, "单次最多转化 " + MAX_CONVERT_ITEMS + " 个视频");
        }
        List<MediaCollectJob.Item> jobItems = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (ConvertItem item : items) {
            String videoUrl = item == null || item.videoUrl() == null ? "" : item.videoUrl().trim();
            if (!RemoteMediaFetcher.isHttpUrl(videoUrl)) {
                throw new BusinessException(ErrorCode.BUSINESS_ERROR, "存在不合法的视频地址");
            }
            if (!seen.add(videoUrl)) {
                continue;
            }
            String itemTitle = clean(item.title());
            if (!StringUtils.hasText(itemTitle)) {
                itemTitle = titleFromUrl(videoUrl);
            }
            jobItems.add(new MediaCollectJob.Item(
                    truncate(itemTitle, MAX_TITLE_CHARS),
                    videoUrl,
                    item.referer(),
                    item.episode(),
                    item.headers()));
        }
        if (jobItems.isEmpty()) {
            throw new BusinessException(ErrorCode.BUSINESS_ERROR, "请先选择要转化的视频");
        }
        String jobTitle = clean(title);
        if (!StringUtils.hasText(jobTitle)) {
            jobTitle = jobItems.get(0).getTitle();
        }
        MediaCollectJob job = registry.create(truncate(jobTitle, MAX_TITLE_CHARS), operatorId, jobItems);
        try {
            runner.run(job.getId());
        } catch (RuntimeException e) {
            job.finish(MediaCollectJob.STATUS_FAILED, null, "转化队列已满或提交失败，请稍后重试");
        }
        return job;
    }

    @Override
    public MediaCollectJob job(String jobId) {
        MediaCollectJob job = registry.get(jobId);
        if (job == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "转化任务不存在或已过期");
        }
        return job;
    }

    @Override
    public List<MediaCollectJob> recentJobs(int limit) {
        return registry.recent(Math.max(1, Math.min(30, limit)));
    }

    @Override
    public void dismissJob(String jobId) {
        registry.remove(jobId);
    }

    // ---------- 工具 ----------

    private static String normalizeUrl(String url) {
        String value = StringUtils.hasText(url) ? url.trim() : "";
        if (value.isEmpty()) {
            throw new BusinessException(ErrorCode.BUSINESS_ERROR, "请填写要解析的网址");
        }
        if (value.length() > MAX_URL_CHARS) {
            throw new BusinessException(ErrorCode.BUSINESS_ERROR, "网址过长（最多 " + MAX_URL_CHARS + " 字符）");
        }
        if (!RemoteMediaFetcher.isHttpUrl(value)) {
            throw new BusinessException(ErrorCode.BUSINESS_ERROR, "仅支持 http/https 链接");
        }
        return value;
    }

    private static boolean isDirectMedia(URI uri) {
        String path = uri.getPath();
        if (!StringUtils.hasText(path)) {
            return false;
        }
        int slash = path.lastIndexOf('/');
        int dot = path.lastIndexOf('.');
        if (dot <= slash || dot == path.length() - 1) {
            return false;
        }
        return DIRECT_EXT.contains(path.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    private static List<MediaUrlExtractor.Candidate> pick(List<MediaUrlExtractor.Candidate> candidates) {
        List<MediaUrlExtractor.Candidate> picked = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (MediaUrlExtractor.Candidate candidate : candidates) {
            if (candidate == null || !StringUtils.hasText(candidate.url())) {
                continue;
            }
            if (!seen.add(candidate.url())) {
                continue;
            }
            picked.add(candidate);
            if (picked.size() >= 100) {
                break;
            }
        }
        return picked;
    }

    private static String origin(URI uri) {
        String scheme = uri.getScheme() == null ? "https" : uri.getScheme();
        return scheme + "://" + uri.getRawAuthority();
    }

    private static String siteName(URI uri) {
        String host = uri.getHost();
        if (!StringUtils.hasText(host)) {
            return "网页";
        }
        return host.replaceFirst("^www\\.", "");
    }

    private static final Set<String> GENERIC_TITLES = Set.of(
            "result", "results", "demo", "example", "sample", "video", "player", "preview", "play", "test",
            "示例", "演示", "结果", "播放", "播放器", "视频", "预览", "测试", "在线播放");

    private static boolean isGenericTitle(String title) {
        String value = clean(title).toLowerCase(Locale.ROOT);
        return value.length() <= 1 || GENERIC_TITLES.contains(value);
    }

    static String titleFromUrl(String url) {
        if (!StringUtils.hasText(url)) {
            return "视频";
        }
        try {
            URI uri = URI.create(url.trim());
            String path = uri.getPath();
            if (!StringUtils.hasText(path)) {
                return "视频";
            }
            String name = path.substring(path.lastIndexOf('/') + 1);
            name = URLDecoder.decode(name.replace("+", "%2B"), StandardCharsets.UTF_8);
            int dot = name.lastIndexOf('.');
            if (dot > 0) {
                name = name.substring(0, dot);
            }
            name = clean(name);
            return name.isEmpty() ? "视频" : truncate(name, MAX_TITLE_CHARS);
        } catch (Exception e) {
            return "视频";
        }
    }

    private static String clean(String text) {
        if (text == null) {
            return "";
        }
        return text.replace('\u0000', ' ')
                .replaceAll("[\\r\\n\\t]+", " ")
                .replaceAll("\\s{2,}", " ")
                .trim();
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max);
    }

    private static String lower(String text) {
        return text == null ? "" : text.toLowerCase(Locale.ROOT);
    }

    private static String messageOf(Throwable e) {
        if (e == null) {
            return "未知错误";
        }
        return StringUtils.hasText(e.getMessage()) ? e.getMessage() : e.getClass().getSimpleName();
    }
}
