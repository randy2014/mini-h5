package com.mini.novel.media.service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 一次「多选视频 → 下载 → 生成一条多媒体池草稿」的内存任务。
 *
 * <p>会话级状态：不落库、不跨重启；后台刷新页面可通过 jobId 继续查看（前端把 id 存 localStorage）。
 * 服务重启后任务丢失，已下载的素材/草稿不受影响。
 */
public class MediaCollectJob {

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_SUCCESS = "SUCCESS";
    public static final String STATUS_PARTIAL = "PARTIAL";
    public static final String STATUS_FAILED = "FAILED";

    public static final String ITEM_PENDING = "PENDING";
    public static final String ITEM_RUNNING = "RUNNING";
    public static final String ITEM_READY = "READY";
    public static final String ITEM_FAILED = "FAILED";

    private final String id;
    private final String title;
    private final Long operatorId;
    private final List<Item> items;
    private final LocalDateTime createdAt = LocalDateTime.now();

    private volatile String status = STATUS_PENDING;
    private volatile int done;
    private volatile int failed;
    private volatile String current;
    private volatile Long postId;
    private volatile String error;
    private volatile LocalDateTime finishedAt;

    public MediaCollectJob(String id, String title, Long operatorId, List<Item> items) {
        this.id = id;
        this.title = title;
        this.operatorId = operatorId;
        this.items = new CopyOnWriteArrayList<>(new ArrayList<>(items));
    }

    public String getId() { return id; }
    public String getTitle() { return title; }
    public Long getOperatorId() { return operatorId; }
    public List<Item> getItems() { return items; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public String getStatus() { return status; }
    public int getDone() { return done; }
    public int getFailed() { return failed; }
    public int getTotal() { return items.size(); }
    public String getCurrent() { return current; }
    public Long getPostId() { return postId; }
    public String getError() { return error; }
    public LocalDateTime getFinishedAt() { return finishedAt; }

    public synchronized void start() {
        status = STATUS_RUNNING;
    }

    public synchronized void itemRunning(Item item) {
        item.status = ITEM_RUNNING;
        current = item.title;
    }

    public synchronized void itemReady(Item item, Long assetId) {
        item.status = ITEM_READY;
        item.assetId = assetId;
        item.error = null;
        done++;
        current = null;
    }

    public synchronized void itemFailed(Item item, String message) {
        item.status = ITEM_FAILED;
        item.error = message;
        failed++;
        done++;
        current = null;
    }

    public synchronized void finish(String finalStatus, Long postId, String error) {
        this.status = finalStatus;
        this.postId = postId;
        this.error = error;
        this.current = null;
        this.finishedAt = LocalDateTime.now();
    }

    /** 候选项（下载/入库结果）。 */
    public static class Item {
        private final String title;
        private final String videoUrl;
        private final String referer;
        private final Integer episode;
        private final Map<String, String> headers;
        private volatile String status = ITEM_PENDING;
        private volatile Long assetId;
        private volatile String error;

        public Item(String title, String videoUrl, String referer, Integer episode,
                    Map<String, String> headers) {
            this.title = title;
            this.videoUrl = videoUrl;
            this.referer = referer;
            this.episode = episode;
            this.headers = headers;
        }

        public String getTitle() { return title; }
        public String getVideoUrl() { return videoUrl; }
        public String getReferer() { return referer; }
        public Integer getEpisode() { return episode; }
        public Map<String, String> getHeaders() { return headers; }
        public String getStatus() { return status; }
        public Long getAssetId() { return assetId; }
        public String getError() { return error; }
    }
}
