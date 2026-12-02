package com.mini.novel.admin.controller;

import com.mini.novel.common.result.Result;
import com.mini.novel.media.service.MediaCollectJob;
import com.mini.novel.media.service.MediaCollectService;
import com.mini.novel.media.support.MediaParseResult;
import java.util.List;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 后台：多媒体资源采集（视频解释器）。
 *
 * <p>无数据库：解析网址 → 返回视频列表 → 前端人工多选 → 创建内存转化任务，下载完成后在多媒体池生成一条草稿。
 * 任务状态只保存在进程内存，重启即清空；素材/草稿仍走既有媒体管线持久化。
 */
@RestController
@RequestMapping("/admin/media/collect")
public class AdminMediaCollectController {

    private final MediaCollectService collectService;

    public AdminMediaCollectController(MediaCollectService collectService) {
        this.collectService = collectService;
    }

    /** 解析网址：列表页返回短剧卡片；详情/播放页返回整部剧的视频列表；直链返回单条视频。 */
    @PostMapping("/parse")
    public Result<MediaParseResult> parse(@RequestBody ParseRequest request) {
        return Result.ok(collectService.parse(request.url()));
    }

    /** 多选视频 → 一条草稿（异步下载/转码；返回内存任务供轮询）。 */
    @PostMapping("/convert")
    public Result<MediaCollectJob> convert(@RequestBody ConvertRequest request) {
        return Result.ok(collectService.startConvert(request.title(), request.items(), request.operatorId()));
    }

    @GetMapping("/jobs/{id}")
    public Result<MediaCollectJob> job(@PathVariable String id) {
        return Result.ok(collectService.job(id));
    }

    /** 最近转化任务（内存，最多 30 条），用于刷新页面后恢复进度。 */
    @GetMapping("/jobs")
    public Result<List<MediaCollectJob>> jobs(@RequestParam(defaultValue = "10") int limit) {
        return Result.ok(collectService.recentJobs(limit));
    }

    /** 关闭/移除任务记录（不影响已生成的素材/草稿）。 */
    @DeleteMapping("/jobs/{id}")
    public Result<Boolean> dismiss(@PathVariable String id) {
        collectService.dismissJob(id);
        return Result.ok(true);
    }

    public record ParseRequest(String url) {
    }

    public record ConvertRequest(String title, Long operatorId,
                                 List<MediaCollectService.ConvertItem> items) {
    }
}
