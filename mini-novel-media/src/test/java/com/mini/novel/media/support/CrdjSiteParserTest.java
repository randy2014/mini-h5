package com.mini.novel.media.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/** 91crdjai 解析适配（用固定 HTML/JSON，不联网）。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CrdjSiteParserTest {

    @Mock
    private RemoteMediaFetcher fetcher;

    private CrdjSiteParser parser;

    @BeforeEach
    void setUp() {
        parser = new CrdjSiteParser(fetcher);
    }

    @Test
    void supportsHomeListAndSeriesPaths() {
        assertTrue(parser.supports(URI.create("https://91crdjai.com/")));
        assertTrue(parser.supports(URI.create("https://91crdjai.com")));
        assertTrue(parser.supports(URI.create("https://91crdjai.com/duanju/")));
        assertTrue(parser.supports(URI.create("https://91crdjai.com/duanju/page/2/")));
        assertTrue(parser.supports(URI.create("https://91crdjai.com/page/2/")));
        assertTrue(parser.supports(URI.create("https://91crdjai.com/manju/page/3/")));
        assertTrue(parser.supports(URI.create("https://91crdjai.com/paihang/")));
        assertTrue(parser.supports(URI.create("https://91crdjai.com/biaoqian/")));
        assertTrue(parser.supports(URI.create("https://91crdjai.com/duanju/8378-mamademimi1/1/")));
        assertTrue(parser.supports(URI.create("https://mirror.example.com/manju/99-test/")));
        assertFalse(parser.supports(URI.create("https://example.com/about")));
    }

    @Test
    void parsesListCards() throws Exception {
        String html = """
                <html><head><title>首页 - 91短剧</title></head><body>
                  <a class="card" href="/duanju/8378-mamademimi1/" data-track-item-name="妈妈得秘密">
                    <img data-src="/covers/8378.jpg" alt="妈妈得秘密">
                  </a>
                  <a class="card" href="/manju/99-test/" data-track-item-name="测试短剧">
                    <img src="/covers/99.jpg" alt="测试短剧">
                  </a>
                  <a class="card" href="/shipin/77-single/" data-track-item-name="单视频">
                    <img src="/covers/77.jpg" alt="单视频">
                  </a>
                </body></html>
                """;
        when(fetcher.fetchPage(eq("https://91crdjai.com/"), anyMap()))
                .thenReturn(new RemoteMediaFetcher.Page("https://91crdjai.com/", html, "text/html"));

        MediaParseResult result = parser.parse("https://91crdjai.com/");

        assertEquals(MediaParseResult.KIND_SERIES, result.kind());
        assertEquals(2, result.items().size());
        assertTrue(result.note().contains("单视频"));
        MediaParseResult.Item first = result.items().get(0);
        assertEquals(MediaParseResult.Item.TYPE_SERIES, first.type());
        assertEquals("妈妈得秘密", first.title());
        assertEquals("https://91crdjai.com/covers/8378.jpg", first.cover());
        assertEquals("https://91crdjai.com/duanju/8378-mamademimi1/", first.pageUrl());
        assertNull(first.videoUrl());

        MediaParseResult.Item second = result.items().get(1);
        assertEquals("测试短剧", second.title());
        assertEquals("https://91crdjai.com/manju/99-test/", second.pageUrl());
    }

    @Test
    void parsesPaginatedListPage() throws Exception {
        String html = """
                <html><head><title>短剧列表 第2页</title></head><body>
                  <a class="card" href="/duanju/2222-page-two/" data-track-item-name="第二页短剧">
                    <img data-src="/covers/2222.jpg" alt="第二页短剧">
                  </a>
                </body></html>
                """;
        when(fetcher.fetchPage(eq("https://91crdjai.com/duanju/page/2/"), anyMap()))
                .thenReturn(new RemoteMediaFetcher.Page(
                        "https://91crdjai.com/duanju/page/2/", html, "text/html"));

        MediaParseResult result = parser.parse("https://91crdjai.com/duanju/page/2/");

        assertEquals(MediaParseResult.KIND_SERIES, result.kind());
        assertEquals(1, result.items().size());
        assertEquals("第二页短剧", result.items().get(0).title());
        assertEquals("https://91crdjai.com/duanju/2222-page-two/", result.items().get(0).pageUrl());
    }

    @Test
    void parsesRankingPageWithoutCardClass() throws Exception {
        String html = """
                <html><head><title>热播榜</title></head><body>
                  <a class="sh-btn" href="/duanju/111-rank-a/1/">▶ 立即</a>
                  <div class="rank-row">
                    <a href="/duanju/111-rank-a/" title="榜单剧A"><img data-src="/covers/111.jpg"></a>
                  </div>
                  <div class="rank-row">
                    <a href="/manju/222-rank-b/"><img src="/covers/222.jpg"><h3>榜单剧B</h3></a>
                  </div>
                </body></html>
                """;
        when(fetcher.fetchPage(eq("https://91crdjai.com/paihang/"), anyMap()))
                .thenReturn(new RemoteMediaFetcher.Page(
                        "https://91crdjai.com/paihang/", html, "text/html"));

        MediaParseResult result = parser.parse("https://91crdjai.com/paihang/");

        assertEquals(MediaParseResult.KIND_SERIES, result.kind());
        assertEquals(2, result.items().size());
        assertEquals("榜单剧A", result.items().get(0).title());
        assertEquals("https://91crdjai.com/covers/111.jpg", result.items().get(0).cover());
        assertEquals("https://91crdjai.com/duanju/111-rank-a/", result.items().get(0).pageUrl());
        assertEquals("榜单剧B", result.items().get(1).title());
    }

    @Test
    void parsesSeriesEpisodesViaPlaybackApi() throws Exception {
        String html = """
                <html><head><title>妈妈得秘密第1集</title>
                  <meta property="og:image" content="/cover.jpg"></head><body>
                  <script id="playInitialData" type="application/json">
                  {"title":"妈妈得秘密","eps":[{"n":1,"durationSeconds":125},{"n":2,"durationSeconds":130}],
                   "playbackEndpoint":"/api/videos/8378/episodes/__EP__/playback",
                   "cdnM3u8Enabled":false,"cdnOtherEnabled":false}
                  </script>
                </body></html>
                """;
        when(fetcher.fetchPage(eq("https://91crdjai.com/duanju/8378-mamademimi1/1/"), anyMap()))
                .thenReturn(new RemoteMediaFetcher.Page(
                        "https://91crdjai.com/duanju/8378-mamademimi1/1/", html, "text/html"));
        when(fetcher.postJson(contains("/episodes/1/playback"), eq("{}"), anyMap()))
                .thenReturn("{\"status\":1,\"data\":{\"streams\":{\"main\":"
                        + "\"https://cdn.example.com/1.m3u8?auth_key=a\"},\"durationSeconds\":120}}");
        when(fetcher.postJson(contains("/episodes/2/playback"), eq("{}"), anyMap()))
                .thenReturn("{\"status\":1,\"data\":{\"streams\":{\"main\":"
                        + "\"https://cdn.example.com/2.m3u8?auth_key=b\"}}}");

        MediaParseResult result = parser.parse("https://91crdjai.com/duanju/8378-mamademimi1/1/");

        assertEquals(MediaParseResult.KIND_VIDEOS, result.kind());
        assertEquals("妈妈得秘密", result.pageTitle());
        assertEquals("https://91crdjai.com/duanju/8378-mamademimi1/", result.seriesUrl());
        assertEquals(2, result.items().size());
        MediaParseResult.Item first = result.items().get(0);
        assertEquals(MediaParseResult.Item.TYPE_VIDEO, first.type());
        assertEquals("妈妈得秘密第1集", first.title());
        assertEquals("https://cdn.example.com/1.m3u8?auth_key=a", first.videoUrl());
        assertEquals("https://91crdjai.com/duanju/8378-mamademimi1/1/", first.referer());
        assertEquals(1, first.episode());
        assertEquals(120L, first.durationSeconds());
        assertEquals("https://91crdjai.com/cover.jpg", first.cover());
        assertNull(first.error());
    }

    @Test
    void marksMissingEpisodeAsFailedAndKeepsOthers() throws Exception {
        String html = """
                <html><head><title>测试剧</title></head><body>
                  <script id="playInitialData" type="application/json">
                  {"title":"测试剧","eps":[{"n":1},{"n":2}],
                   "playbackEndpoint":"/api/videos/1/episodes/__EP__/playback"}
                  </script></body></html>
                """;
        when(fetcher.fetchPage(contains("/duanju/1-test/1/"), anyMap()))
                .thenReturn(new RemoteMediaFetcher.Page(
                        "https://91crdjai.com/duanju/1-test/1/", html, "text/html"));
        when(fetcher.postJson(contains("/episodes/1/playback"), eq("{}"), anyMap()))
                .thenReturn("{\"status\":1,\"data\":{\"streams\":{\"main\":\"https://cdn/1.m3u8\"}}}");
        when(fetcher.postJson(contains("/episodes/2/playback"), eq("{}"), anyMap()))
                .thenReturn("{\"status\":0,\"msg\":\"视频不存在或不可播放\"}");

        MediaParseResult result = parser.parse("https://91crdjai.com/duanju/1-test/1/");

        assertEquals(2, result.items().size());
        assertNotNull(result.items().get(0).videoUrl());
        MediaParseResult.Item failed = result.items().get(1);
        assertNull(failed.videoUrl());
        assertEquals("该集不存在或不可播放", failed.error());
        assertTrue(result.note().contains("1 集取流失败"));
    }

    @Test
    void passesCdnAuthHeaderWhenEnabled() throws Exception {
        String html = """
                <html><head><title>CDN剧</title></head><body>
                  <script id="playInitialData" type="application/json">
                  {"title":"CDN剧","eps":[{"n":1}],
                   "playbackEndpoint":"/api/videos/2/episodes/__EP__/playback",
                   "cdnM3u8Enabled":true,"cdnAuthKey":"x-cdn-auth","cdnAuthValue":"token-1"}
                  </script></body></html>
                """;
        when(fetcher.fetchPage(contains("/duanju/2-cdn/1/"), anyMap()))
                .thenReturn(new RemoteMediaFetcher.Page(
                        "https://91crdjai.com/duanju/2-cdn/1/", html, "text/html"));
        when(fetcher.postJson(contains("/episodes/1/playback"), eq("{}"), anyMap()))
                .thenReturn("{\"status\":1,\"data\":{\"streams\":{\"main\":\"https://cdn/1.m3u8\"}}}");

        MediaParseResult result = parser.parse("https://91crdjai.com/duanju/2-cdn/1/");

        assertEquals("token-1", result.items().get(0).headers().get("x-cdn-auth"));
    }

    @Test
    void fallsBackToHtmlVideoWhenPlayInitialDataMissing() throws Exception {
        String html = """
                <html><head><title>兜底页</title></head><body>
                  <video src="/v/fallback.m3u8"></video>
                </body></html>
                """;
        when(fetcher.fetchPage(contains("/duanju/3-fallback/1/"), anyMap()))
                .thenReturn(new RemoteMediaFetcher.Page(
                        "https://91crdjai.com/duanju/3-fallback/1/", html, "text/html"));

        MediaParseResult result = parser.parse("https://91crdjai.com/duanju/3-fallback/1/");

        assertEquals(1, result.items().size());
        assertEquals("https://91crdjai.com/v/fallback.m3u8", result.items().get(0).videoUrl());
        assertTrue(result.note().contains("兜底"));
    }

    @Test
    void rejectsUnsupportedPath() {
        org.junit.jupiter.api.Assertions.assertThrows(Exception.class,
                () -> parser.parse("https://91crdjai.com/about"));
    }
}
