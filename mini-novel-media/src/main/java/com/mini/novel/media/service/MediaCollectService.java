package com.mini.novel.media.service;

import com.mini.novel.media.support.MediaParseResult;
import java.util.List;
import java.util.Map;

/**
 * 多媒体资源采集（无数据库）：解析网址 → 返回视频列表 → 人工多选 → 后台下载并生成一条多媒体池草稿。
 *
 * <p>解析结果不落库；转化任务保存在内存注册表，页面刷新后可按 jobId 继续查看。
 */
public interface MediaCollectService {

    /** 解析一个网址：列表页返回短剧卡片，详情/播放页返回视频列表，直链返回单条视频。 */
    MediaParseResult parse(String url);

    /** 提交一次「多选视频 → 一条草稿」的转化任务，立即返回内存任务（异步下载/转码）。 */
    MediaCollectJob startConvert(String title, List<ConvertItem> items, Long operatorId);

    MediaCollectJob job(String jobId);

    List<MediaCollectJob> recentJobs(int limit);

    void dismissJob(String jobId);

    /** 前端回传的选中视频。 */
    record ConvertItem(
            String title,
            String videoUrl,
            String referer,
            Integer episode,
            Map<String, String> headers) {
    }
}
