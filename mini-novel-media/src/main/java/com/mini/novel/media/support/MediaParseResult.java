package com.mini.novel.media.support;

import java.util.List;
import java.util.Map;

/**
 * 多媒体资源采集的解析结果（不落库，直接返回后端管理界面）。
 *
 * <p>{@code kind=SERIES} 表示解析到的是短剧/视频卡片列表（每项是 SERIES，需要再解析出具体视频）；
 * {@code kind=VIDEOS} 表示已经拿到可下载的视频列表（VIDEO，每项带 videoUrl）。
 */
public record MediaParseResult(
        String pageTitle,
        String site,
        String kind,
        String seriesUrl,
        String note,
        List<Item> items) {

    public static final String KIND_SERIES = "SERIES";
    public static final String KIND_VIDEOS = "VIDEOS";

    /**
     * 候选项。
     *
     * @param type            SERIES（短剧卡片）或 VIDEO（可下载视频）
     * @param title           标题（视频为「剧名第N集」或页面标题）
     * @param cover           封面绝对 URL，可空
     * @param pageUrl         视频来源页 / 短剧详情页
     * @param videoUrl        视频流地址（m3u8/mp4），SERIES 为空
     * @param episode         集号，可空
     * @param durationSeconds 时长（秒），可空
     * @param referer         下载时需要的 Referer，可空
     * @param headers         下载时需要透传的请求头（CDN 鉴权），可空
     * @param error           该条解析失败原因（存在时前端禁用选择）
     */
    public record Item(
            String type,
            String title,
            String cover,
            String pageUrl,
            String videoUrl,
            Integer episode,
            Long durationSeconds,
            String referer,
            Map<String, String> headers,
            String error) {

        public static final String TYPE_SERIES = "SERIES";
        public static final String TYPE_VIDEO = "VIDEO";

        public static Item series(String title, String cover, String pageUrl) {
            return new Item(TYPE_SERIES, title, cover, pageUrl, null, null, null, null, null, null);
        }

        public static Item video(String title, String cover, String pageUrl, String videoUrl,
                                 Integer episode, Long durationSeconds, String referer,
                                 Map<String, String> headers) {
            return new Item(TYPE_VIDEO, title, cover, pageUrl, videoUrl, episode, durationSeconds,
                    referer, headers, null);
        }

        public static Item failed(String title, String pageUrl, Integer episode, String error) {
            return new Item(TYPE_VIDEO, title, null, pageUrl, null, episode, null, null, null, error);
        }
    }
}
