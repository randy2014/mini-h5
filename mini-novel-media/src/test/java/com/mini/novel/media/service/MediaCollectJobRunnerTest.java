package com.mini.novel.media.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.mini.novel.media.entity.MediaAsset;
import com.mini.novel.media.entity.MediaPost;
import com.mini.novel.media.support.MediaCollectDownloader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/** 多选视频 → 一条草稿的转化任务（不联网、不依赖 ffmpeg/数据库）。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class MediaCollectJobRunnerTest {

    @Mock
    private MediaCollectJobRegistry registry;
    @Mock
    private MediaCollectDownloader downloader;
    @Mock
    private MediaAssetProcessService processService;
    @Mock
    private MediaPostService postService;

    private MediaCollectJobRunner runner;

    @BeforeEach
    void setUp() {
        runner = new MediaCollectJobRunner(registry, downloader, processService, postService);
        when(registry.exists(anyString())).thenReturn(true);
    }

    @Test
    void downloadsAllSelectedVideosAndCreatesOneDraft(@TempDir Path tempDir) throws Exception {
        MediaCollectJob job = job("剧名", List.of(
                item("第1集", "https://cdn/1.m3u8"),
                item("第2集", "https://cdn/2.m3u8")));
        when(registry.get(job.getId())).thenReturn(job);
        when(downloader.download(anyString(), anyString(), any(), any()))
                .thenAnswer(inv -> downloaded(tempDir, inv.getArgument(0)));
        when(processService.registerVideo(any(), anyString(), any()))
                .thenReturn(asset(11L), asset(12L));
        when(postService.createDraft(anyString(), anyList(), any()))
                .thenReturn(post(77L));

        runner.run(job.getId());

        assertEquals(MediaCollectJob.STATUS_SUCCESS, job.getStatus());
        assertEquals(77L, job.getPostId().longValue());
        assertEquals(0, job.getFailed());
        assertEquals(MediaCollectJob.ITEM_READY, job.getItems().get(0).getStatus());
        assertEquals(11L, job.getItems().get(0).getAssetId().longValue());
        assertEquals(MediaCollectJob.ITEM_READY, job.getItems().get(1).getStatus());
        assertEquals(12L, job.getItems().get(1).getAssetId().longValue());
        verify(postService).createDraft(eq("剧名"), anyList(), any());
    }

    @Test
    void partialFailureStillCreatesDraftWithSuccessfulVideos(@TempDir Path tempDir) throws Exception {
        MediaCollectJob job = job("剧名", List.of(
                item("第1集", "https://cdn/1.m3u8"),
                item("第2集", "https://cdn/2.m3u8")));
        when(registry.get(job.getId())).thenReturn(job);
        when(downloader.download(eq("https://cdn/2.m3u8"), anyString(), any(), any()))
                .thenAnswer(inv -> downloaded(tempDir, inv.getArgument(0)));
        when(downloader.download(eq("https://cdn/1.m3u8"), anyString(), any(), any()))
                .thenThrow(new IOException("分片 403"));
        when(processService.registerVideo(any(), anyString(), any())).thenReturn(asset(21L));
        when(postService.createDraft(anyString(), anyList(), any())).thenReturn(post(88L));

        runner.run(job.getId());

        assertEquals(MediaCollectJob.STATUS_PARTIAL, job.getStatus());
        assertEquals(88L, job.getPostId().longValue());
        assertEquals(1, job.getFailed());
        assertEquals(MediaCollectJob.ITEM_FAILED, job.getItems().get(0).getStatus());
        assertEquals("分片 403", job.getItems().get(0).getError());
        assertEquals(MediaCollectJob.ITEM_READY, job.getItems().get(1).getStatus());
    }

    @Test
    void allFailedDoesNotCreateDraft() throws Exception {
        MediaCollectJob job = job("剧名", List.of(item("第1集", "https://cdn/1.m3u8")));
        when(registry.get(job.getId())).thenReturn(job);
        when(downloader.download(anyString(), anyString(), any(), any()))
                .thenThrow(new IOException("网络错误"));
        when(postService.createDraft(anyString(), anyList(), any())).thenReturn(post(99L));

        runner.run(job.getId());

        assertEquals(MediaCollectJob.STATUS_FAILED, job.getStatus());
        assertNull(job.getPostId());
        assertEquals("没有成功下载的视频", job.getError());
        verify(postService, never()).createDraft(anyString(), anyList(), any());
    }

    @Test
    void returnsWhenJobMissing() throws Exception {
        when(registry.get("none")).thenReturn(null);
        runner.run("none");
        verify(downloader, never()).download(anyString(), anyString(), any(), any());
    }

    private static MediaCollectJob job(String title, List<MediaCollectJob.Item> items) {
        return new MediaCollectJob("job-1", title, 1L, items);
    }

    private static MediaCollectJob.Item item(String title, String url) {
        return new MediaCollectJob.Item(title, url, "https://site/1/", 1, Map.of());
    }

    private static MediaCollectDownloader.Downloaded downloaded(Path dir, String name) {
        try {
            Path file = Files.createTempFile(dir, "video-", ".mp4");
            Files.writeString(file, "data");
            return new MediaCollectDownloader.Downloaded(file, name + ".mp4", 4);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static MediaAsset asset(long id) {
        MediaAsset asset = new MediaAsset();
        asset.setId(id);
        asset.setFileType(MediaAsset.TYPE_VIDEO);
        asset.setStatus(MediaAsset.STATUS_PROCESSING);
        return asset;
    }

    private static MediaPost post(long id) {
        MediaPost post = new MediaPost();
        post.setId(id);
        post.setTitle("剧名");
        return post;
    }
}
