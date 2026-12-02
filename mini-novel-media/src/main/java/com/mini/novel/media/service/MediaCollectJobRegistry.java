package com.mini.novel.media.service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * 采集转化任务的内存注册表（不落库）。
 *
 * <p>只保留最近完成的任务，进程重启即清空；页面通过 jobId 轮询状态，
 * jobId 由前端 localStorage 记住，刷新后可继续查看。
 */
@Component
public class MediaCollectJobRegistry {

    private static final int MAX_JOBS = 30;
    private static final long RETENTION_HOURS = 6;

    private final Map<String, MediaCollectJob> jobs = new ConcurrentHashMap<>();

    public MediaCollectJob create(String title, Long operatorId, List<MediaCollectJob.Item> items) {
        prune();
        String id = UUID.randomUUID().toString().replace("-", "");
        MediaCollectJob job = new MediaCollectJob(id, title, operatorId, items);
        jobs.put(id, job);
        return job;
    }

    public MediaCollectJob get(String id) {
        if (id == null) {
            return null;
        }
        return jobs.get(id);
    }

    public void remove(String id) {
        if (id != null) {
            jobs.remove(id);
        }
    }

    public boolean exists(String id) {
        return id != null && jobs.containsKey(id);
    }

    public List<MediaCollectJob> recent(int limit) {
        prune();
        List<MediaCollectJob> list = new ArrayList<>(jobs.values());
        list.sort(Comparator.comparing(MediaCollectJob::getCreatedAt).reversed());
        return list.size() > limit ? new ArrayList<>(list.subList(0, limit)) : list;
    }

    private void prune() {
        LocalDateTime deadline = LocalDateTime.now().minusHours(RETENTION_HOURS);
        jobs.entrySet().removeIf(entry -> {
            MediaCollectJob job = entry.getValue();
            return job.getFinishedAt() != null && job.getFinishedAt().isBefore(deadline);
        });
        if (jobs.size() <= MAX_JOBS) {
            return;
        }
        List<MediaCollectJob> sorted = new ArrayList<>(jobs.values());
        sorted.sort(Comparator.comparing(MediaCollectJob::getCreatedAt));
        int remove = jobs.size() - MAX_JOBS;
        for (int i = 0; i < remove && i < sorted.size(); i++) {
            jobs.remove(sorted.get(i).getId());
        }
    }
}
