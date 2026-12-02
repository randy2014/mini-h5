package com.mini.novel.media.service;

import com.mini.novel.media.entity.MediaAsset;
import com.mini.novel.media.entity.MediaPost;
import com.mini.novel.media.support.MediaCollectDownloader;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 转化任务执行器：逐个下载选中视频 → 走既有视频管线入库 → 全部完成后创建**一条**多媒体池草稿。
 *
 * <p>任务状态保存在 {@link MediaCollectJobRegistry}（内存），不落库。
 * 单条失败不影响其余；部分成功会创建包含成功视频的草稿并标记 PARTIAL。
 */
@Service
public class MediaCollectJobRunner {
    private static final Logger log = LoggerFactory.getLogger(MediaCollectJobRunner.class);

    private final MediaCollectJobRegistry registry;
    private final MediaCollectDownloader downloader;
    private final MediaAssetProcessService processService;
    private final MediaPostService postService;

    public MediaCollectJobRunner(MediaCollectJobRegistry registry,
                                 MediaCollectDownloader downloader,
                                 MediaAssetProcessService processService,
                                 MediaPostService postService) {
        this.registry = registry;
        this.downloader = downloader;
        this.processService = processService;
        this.postService = postService;
    }

    @Async("mediaCollectExecutor")
    public void run(String jobId) {
        MediaCollectJob job = registry.get(jobId);
        if (job == null) {
            return;
        }
        job.start();
        try {
            for (MediaCollectJob.Item item : job.getItems()) {
                if (!registry.exists(jobId)) {
                    return; // 任务被前端关闭：停止后续下载（已入库素材由清理任务兜底）
                }
                job.itemRunning(item);
                try {
                    downloadAndRegister(job, item);
                } catch (Exception e) {
                    String message = messageOf(e);
                    log.warn("media collect item failed jobId={} title={}: {}", jobId, item.getTitle(), message);
                    job.itemFailed(item, abbreviate(message));
                }
            }
            finishDraft(job);
        } catch (Exception e) {
            log.error("media collect job failed jobId={}", jobId, e);
            job.finish(MediaCollectJob.STATUS_FAILED, null, abbreviate(messageOf(e)));
        }
    }

    private void downloadAndRegister(MediaCollectJob job, MediaCollectJob.Item item) throws Exception {
        MediaCollectDownloader.Downloaded downloaded =
                downloader.download(item.getVideoUrl(), item.getTitle(), item.getReferer(), item.getHeaders());
        try {
            MediaAsset asset;
            try (InputStream in = Files.newInputStream(downloaded.file())) {
                asset = processService.registerVideo(in, downloaded.fileName(), job.getOperatorId());
            }
            job.itemReady(item, asset.getId());
        } finally {
            downloaded.delete();
        }
    }

    private void finishDraft(MediaCollectJob job) {
        Set<Long> assetIds = new LinkedHashSet<>();
        for (MediaCollectJob.Item item : job.getItems()) {
            if (MediaCollectJob.ITEM_READY.equals(item.getStatus()) && item.getAssetId() != null) {
                assetIds.add(item.getAssetId());
            }
        }
        if (assetIds.isEmpty()) {
            job.finish(MediaCollectJob.STATUS_FAILED, null, "没有成功下载的视频");
            return;
        }
        try {
            MediaPost post = postService.createDraft(job.getTitle(), new ArrayList<>(assetIds), job.getOperatorId());
            String status = job.getFailed() == 0 ? MediaCollectJob.STATUS_SUCCESS : MediaCollectJob.STATUS_PARTIAL;
            job.finish(status, post.getId(), null);
            log.info("media collect job done jobId={} postId={} assets={} failed={}",
                    job.getId(), post.getId(), assetIds.size(), job.getFailed());
        } catch (Exception e) {
            log.error("media collect draft create failed jobId={}", job.getId(), e);
            job.finish(MediaCollectJob.STATUS_FAILED, null,
                    "素材已入库，但草稿创建失败：" + abbreviate(messageOf(e)));
        }
    }

    private static String messageOf(Throwable e) {
        if (e == null) {
            return "未知错误";
        }
        return StringUtils.hasText(e.getMessage()) ? e.getMessage() : e.getClass().getSimpleName();
    }

    private static String abbreviate(String text) {
        String value = text == null ? "" : text;
        return value.length() > 460 ? value.substring(0, 460) : value;
    }
}
