package com.mini.novel.media.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.mini.novel.common.exception.BusinessException;
import com.mini.novel.media.support.CrdjSiteParser;
import com.mini.novel.media.support.MediaParseResult;
import com.mini.novel.media.support.RemoteMediaFetcher;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/** 解析调度与转化任务创建（不联网、不落库）。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class MediaCollectServiceTest {

    @Mock
    private CrdjSiteParser crdjParser;
    @Mock
    private RemoteMediaFetcher fetcher;
    @Mock
    private MediaCollectJobRegistry registry;
    @Mock
    private MediaCollectJobRunner runner;

    private MediaCollectServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new MediaCollectServiceImpl(crdjParser, fetcher, registry, runner);
    }

    @Test
    void parsesGenericPageVideoList() throws Exception {
        String html = """
                <html><head><title>测试视频页</title></head><body>
                  <video src="/v/a.m3u8"></video>
                </body></html>
                """;
        when(crdjParser.supports(any(URI.class))).thenReturn(false);
        when(fetcher.fetchPage("https://example.com/watch"))
                .thenReturn(new RemoteMediaFetcher.Page("https://example.com/watch", html, "text/html"));

        MediaParseResult result = service.parse("https://example.com/watch");

        assertEquals(MediaParseResult.KIND_VIDEOS, result.kind());
        assertEquals(1, result.items().size());
        assertEquals("测试视频页", result.pageTitle());
        assertEquals("https://example.com/v/a.m3u8", result.items().get(0).videoUrl());
        assertEquals("https://example.com/", result.items().get(0).referer());
        assertTrue(result.note().isEmpty());
    }

    @Test
    void parsesDirectMediaUrlWithoutFetchingPage() throws Exception {
        doNothing().when(fetcher).validate("https://cdn.example.com/a.mp4");
        when(crdjParser.supports(any(URI.class))).thenReturn(false);

        MediaParseResult result = service.parse("https://cdn.example.com/a.mp4");

        assertEquals(1, result.items().size());
        assertEquals("https://cdn.example.com/a.mp4", result.items().get(0).videoUrl());
        assertEquals("视频直链", result.site());
        assertEquals("a", result.items().get(0).title());
        verify(fetcher).validate("https://cdn.example.com/a.mp4");
    }

    @Test
    void delegatesCrdjUrlsToSiteParser() throws Exception {
        MediaParseResult expected = new MediaParseResult("剧名", "91成人短剧",
                MediaParseResult.KIND_SERIES, null, "", List.of());
        when(crdjParser.supports(any(URI.class))).thenReturn(true);
        when(crdjParser.parse("https://91crdjai.com/")).thenReturn(expected);

        MediaParseResult result = service.parse("https://91crdjai.com/");

        assertEquals(expected, result);
    }

    @Test
    void rejectsInvalidUrl() {
        assertThrows(BusinessException.class, () -> service.parse(""));
        assertThrows(BusinessException.class, () -> service.parse("ftp://example.com/a.mp4"));
        assertThrows(BusinessException.class, () -> service.parse("example.com/a.mp4"));
    }

    @Test
    void startConvertDeduplicatesAndFallsBackToFirstTitle() {
        MediaCollectService.ConvertItem first = new MediaCollectService.ConvertItem(
                "第1集", "https://cdn/1.m3u8", "https://site/1/", 1, Map.of("x-cdn-auth", "a"));
        MediaCollectService.ConvertItem duplicate = new MediaCollectService.ConvertItem(
                "第1集重复", "https://cdn/1.m3u8", "https://site/1/", 1, null);
        MediaCollectService.ConvertItem second = new MediaCollectService.ConvertItem(
                "", "https://cdn/2.m3u8", "https://site/2/", 2, null);
        when(registry.create(anyString(), any(), anyList())).thenAnswer(invocation -> {
            List<MediaCollectJob.Item> items = invocation.getArgument(2);
            return new MediaCollectJob("job-1", invocation.getArgument(0), invocation.getArgument(1), items);
        });

        MediaCollectJob job = service.startConvert("  ", List.of(first, duplicate, second), 9L);

        assertEquals("job-1", job.getId());
        assertEquals("第1集", job.getTitle());
        assertEquals(2, job.getTotal());
        assertEquals("第1集", job.getItems().get(0).getTitle());
        assertEquals("2", job.getItems().get(1).getTitle());
        verify(runner).run("job-1");
    }

    @Test
    void startConvertRejectsEmptySelectionAndBadUrls() {
        assertThrows(BusinessException.class, () -> service.startConvert("剧名", List.of(), 1L));
        assertThrows(BusinessException.class, () -> service.startConvert("剧名", List.of(
                new MediaCollectService.ConvertItem("x", "ftp://a.com/x.mp4", null, 1, null)), 1L));
    }

    @Test
    void jobLookupThrowsWhenMissing() {
        when(registry.get("missing")).thenReturn(null);
        assertThrows(BusinessException.class, () -> service.job("missing"));
    }

    @Test
    void jobLookupReturnsJob() {
        MediaCollectJob job = new MediaCollectJob("job-1", "剧名", 1L,
                List.of(new MediaCollectJob.Item("第1集", "https://cdn/1.m3u8", null, 1, null)));
        when(registry.get("job-1")).thenReturn(job);
        assertNotNull(service.job("job-1"));
        assertFalse(service.job("job-1").getStatus().isEmpty());
    }
}
