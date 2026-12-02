package com.mini.novel.media.support;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 采集转化用的视频下载器：HLS(m3u8) 交给 ffmpeg 转封装，直链 mp4/webm 走有界 HTTP 流。
 *
 * <p>统一落一个临时文件再交给既有的 {@code registerVideo} 管线（ffprobe + 转码），
 * 临时文件由任务结束时删除。Referer / User-Agent / CDN 鉴权头会同时传给 HTTP 与 ffmpeg。
 */
@Component
public class MediaCollectDownloader {

    private static final long MAX_VIDEO_BYTES = 300L * 1024 * 1024;
    private static final long MAX_HLS_OUTPUT_BYTES = 1024L * 1024 * 1024;
    private static final String DEFAULT_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36";

    private final RemoteMediaFetcher fetcher;
    private final VideoProcessor videoProcessor;
    private final MediaFileStorage storage;

    public MediaCollectDownloader(RemoteMediaFetcher fetcher, VideoProcessor videoProcessor,
                                  MediaFileStorage storage) {
        this.fetcher = fetcher;
        this.videoProcessor = videoProcessor;
        this.storage = storage;
    }

    /** 下载结果；file 为临时文件，调用方负责删除。 */
    public record Downloaded(Path file, String fileName, long sizeBytes) {
        public void delete() {
            try {
                Files.deleteIfExists(file);
            } catch (IOException ignored) {
                // 兜底交给 MediaCleanupJob 的 tmp 清理
            }
        }
    }

    public Downloaded download(String videoUrl, String title, String referer,
                               Map<String, String> headers) throws IOException {
        if (!StringUtils.hasText(videoUrl)) {
            throw new IOException("视频地址为空");
        }
        fetcher.validate(videoUrl);
        Map<String, String> effective = effectiveHeaders(referer, headers);
        Path temp;
        if (isHls(videoUrl)) {
            temp = storage.tmpFile().resolveSibling(storage.newId() + ".hls.mp4");
            try {
                videoProcessor.downloadHls(videoUrl, effective, temp);
                long size = Files.size(temp);
                if (size <= 0) {
                    throw new IOException("下载 HLS 失败：文件为空");
                }
                if (size > MAX_HLS_OUTPUT_BYTES) {
                    throw new IOException("HLS 文件超过 " + (MAX_HLS_OUTPUT_BYTES / 1024 / 1024) + "MB 上限");
                }
            } catch (IOException e) {
                Files.deleteIfExists(temp);
                throw e;
            }
        } else {
            temp = storage.tmpFile();
            try (RemoteMediaFetcher.Media media = fetcher.openMedia(videoUrl, MAX_VIDEO_BYTES, effective)) {
                String contentType = media.contentType() == null ? "" : media.contentType().toLowerCase(Locale.ROOT);
                if (contentType.startsWith("text/") || contentType.contains("html")) {
                    throw new IOException("链接返回的是网页而不是视频文件");
                }
                try (InputStream in = media.stream()) {
                    Files.copy(in, temp, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException e) {
                Files.deleteIfExists(temp);
                throw e;
            }
            if (Files.size(temp) <= 0) {
                Files.deleteIfExists(temp);
                throw new IOException("下载视频失败：文件为空");
            }
        }
        return new Downloaded(temp, fileName(title, videoUrl), Files.size(temp));
    }

    private Map<String, String> effectiveHeaders(String referer, Map<String, String> headers) {
        Map<String, String> effective = new LinkedHashMap<>();
        if (headers != null) {
            headers.forEach((k, v) -> {
                if (StringUtils.hasText(k) && StringUtils.hasText(v)) {
                    effective.put(k, v);
                }
            });
        }
        if (StringUtils.hasText(referer) && effective.keySet().stream()
                .noneMatch(k -> "referer".equalsIgnoreCase(k))) {
            effective.put("Referer", referer);
        }
        if (effective.keySet().stream().noneMatch(k -> "user-agent".equalsIgnoreCase(k))) {
            effective.put("User-Agent", DEFAULT_UA);
        }
        return effective;
    }

    private static boolean isHls(String url) {
        try {
            String path = URI.create(url).getPath();
            return path != null && path.toLowerCase(Locale.ROOT).endsWith(".m3u8");
        } catch (IllegalArgumentException e) {
            return url.toLowerCase(Locale.ROOT).contains(".m3u8");
        }
    }

    private static String fileName(String title, String videoUrl) {
        String base = StringUtils.hasText(title) ? title : "视频";
        base = base.replaceAll("[\\\\/:*?\"<>|\\r\\n\\t]+", " ").replaceAll("\\s{2,}", " ").trim();
        if (base.isEmpty()) {
            base = "视频";
        }
        if (base.length() > 160) {
            base = base.substring(0, 160);
        }
        String ext = ".mp4";
        if (!isHls(videoUrl)) {
            try {
                String path = URI.create(videoUrl).getPath();
                if (path != null) {
                    int dot = path.lastIndexOf('.');
                    if (dot > 0 && dot >= path.lastIndexOf('/')) {
                        String candidate = path.substring(dot + 1).toLowerCase(Locale.ROOT);
                        if (candidate.matches("mp4|webm|mov|m4v|mkv|avi|flv")) {
                            ext = "." + candidate;
                        }
                    }
                }
            } catch (IllegalArgumentException ignored) {
                // 保持默认扩展名
            }
        }
        return base + ext;
    }
}
