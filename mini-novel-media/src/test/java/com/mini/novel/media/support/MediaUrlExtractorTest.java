package com.mini.novel.media.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mini.novel.media.support.MediaUrlExtractor.Candidate;
import com.mini.novel.media.support.MediaUrlExtractor.PageMeta;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** {@link MediaUrlExtractor} 的离线单测：不访问网络，全部基于内联 HTML。 */
class MediaUrlExtractorTest {

    private static final String PAGE_URL = "https://example.com/news/2024/post.html";

    private static String baseHtml() {
        return """
                <html><head>
                <title>页面标题</title>
                <meta property="og:title" content="明星 &amp; 活动">
                <meta property="og:image" content="https://cdn.example.com/cover/og.jpg">
                <meta property="og:video" content="https://cdn.example.com/v/player?id=9">
                </head><body>
                <img src="images/local.png" alt="本地图">
                <img data-src="images/lazy.jpg" alt="懒加载">
                <img srcset="small.jpg 320w, big.jpg 1280w, mid.jpg 640w" alt="响应式">
                <video src="v/clip.mp4" poster="v/poster.jpg" title="片头"></video>
                <source src="v/stream.m3u8">
                <a href="/download/pic.gif">动图</a>
                <a href="//cdn.example.com/pr/relative.jpg"></a>
                <img src="/photo/dup.jpg">
                <img src="/photo/dup.jpg">
                <img src="data:image/gif;base64,R0lGODlhAQABAAAAACw=">
                </body></html>
                """;
    }

    @Test
    void collectsCandidatesInPriorityOrder() {
        List<Candidate> all = MediaUrlExtractor.extract(baseHtml(), PAGE_URL, 0);

        assertEquals(11, all.size(), urls(all));
        // 1) og:video 优先（无扩展名也按视频），封面退回页面 og:image
        assertEquals("https://cdn.example.com/v/player?id=9", all.get(0).url());
        assertEquals(MediaUrlExtractor.KIND_VIDEO, all.get(0).kind());
        assertEquals("", all.get(0).title());
        assertEquals("https://cdn.example.com/cover/og.jpg", all.get(0).coverUrl());
        // 2) og:image
        assertEquals("https://cdn.example.com/cover/og.jpg", all.get(1).url());
        assertEquals(MediaUrlExtractor.KIND_IMAGE, all.get(1).kind());
        assertEquals("", all.get(1).title());
        assertEquals("https://cdn.example.com/cover/og.jpg", all.get(1).coverUrl());
        // 3) video[src] / video[poster] / source[src]
        assertEquals("https://example.com/news/2024/v/clip.mp4", all.get(2).url());
        assertEquals(MediaUrlExtractor.KIND_VIDEO, all.get(2).kind());
        assertEquals("片头", all.get(2).title());
        assertEquals("https://example.com/news/2024/v/poster.jpg", all.get(2).coverUrl());
        assertEquals("https://example.com/news/2024/v/poster.jpg", all.get(3).url());
        assertEquals(MediaUrlExtractor.KIND_IMAGE, all.get(3).kind());
        assertEquals("片头", all.get(3).title());
        assertEquals("https://example.com/news/2024/v/stream.m3u8", all.get(4).url());
        assertTrue(MediaUrlExtractor.isHls(all.get(4).url()));
        // 4) img[src] 相对路径补全 + alt 作为 title
        assertEquals("https://example.com/news/2024/images/local.png", all.get(5).url());
        assertEquals("本地图", all.get(5).title());
        assertEquals("https://example.com/news/2024/images/local.png", all.get(5).coverUrl());
        // 重复地址只保留第一次出现
        assertEquals("https://example.com/photo/dup.jpg", all.get(6).url());
        assertEquals("", all.get(6).title());
        assertEquals(1, all.stream().filter(c -> c.url().endsWith("/photo/dup.jpg")).count());
        // 懒加载属性、srcset 最大候选
        assertEquals("https://example.com/news/2024/images/lazy.jpg", all.get(7).url());
        assertEquals("https://example.com/news/2024/big.jpg", all.get(8).url());
        assertEquals("响应式", all.get(8).title());
        // 5) 媒体直链 a[href]
        assertEquals("https://example.com/download/pic.gif", all.get(9).url());
        assertEquals("动图", all.get(9).title());
        // 协议相对地址
        assertEquals("https://cdn.example.com/pr/relative.jpg", all.get(10).url());
        assertEquals("", all.get(10).title());
        // title 不能是 URL 文本
        assertTrue(all.stream().noneMatch(c -> c.title().startsWith("http")));
        // data: 被跳过
        assertTrue(all.stream().noneMatch(c -> c.url().startsWith("data:")));
    }

    @Test
    void pageMetaComesFromOpenGraph() {
        String html = """
                <html><head>
                <meta property="og:title" content=" 明星 &amp; 活动 ">
                <meta name="description" content="  页面 简介 &amp; 说明 ">
                <meta property="og:image" content="/cover.jpg">
                </head><body><h1>页内标题</h1></body></html>
                """;
        PageMeta meta = MediaUrlExtractor.extractMeta(html, PAGE_URL);
        assertEquals("明星 & 活动", meta.title());
        assertEquals("页面 简介 & 说明", meta.description());
        assertEquals("https://example.com/cover.jpg", meta.coverUrl());
    }

    @Test
    void pageMetaFallsBackAndToleratesMissingParts() {
        PageMeta onlyH1 = MediaUrlExtractor.extractMeta(
                "<html><body><h1> 只有 H1 </h1></body></html>", PAGE_URL);
        assertEquals("只有 H1", onlyH1.title());
        assertEquals("", onlyH1.description());
        assertEquals("", onlyH1.coverUrl());

        PageMeta ogDescription = MediaUrlExtractor.extractMeta(
                "<meta property=\"og:description\" content=\"OG 简介\">&nbsp;", PAGE_URL);
        assertEquals("OG 简介", ogDescription.description());

        PageMeta empty = MediaUrlExtractor.extractMeta(null, null);
        assertEquals("", empty.title());
        assertEquals("", empty.description());
        assertEquals("", empty.coverUrl());

        PageMeta broken = MediaUrlExtractor.extractMeta("<<<>>>", PAGE_URL);
        assertEquals("", broken.title());
        assertEquals("", broken.coverUrl());
    }

    @Test
    void candidateTitleFallsBackToNearestHeading() {
        String html = """
                <html><body>
                <h2>第一章 封面</h2>
                <p>正文</p>
                <img src="/p/a.jpg">
                <a href="/p/b.mp4">下载片段</a>
                </body></html>
                """;
        List<Candidate> all = MediaUrlExtractor.extract(html, PAGE_URL, 0);
        assertEquals(2, all.size(), urls(all));
        assertEquals("第一章 封面", all.get(0).title());
        assertEquals("下载片段", all.get(1).title());
    }

    @Test
    void candidateTitleUsesWrappingAnchorWhenImageHasNoText() {
        String html = "<a href=\"/p/x.jpg\" title=\"封面链接\"><img src=\"/p/x-thumb.jpg\"></a>";
        List<Candidate> all = MediaUrlExtractor.extract(html, PAGE_URL, 0);
        assertEquals(2, all.size(), urls(all));
        assertEquals("https://example.com/p/x-thumb.jpg", all.get(0).url());
        assertEquals("封面链接", all.get(0).title());
        assertEquals("https://example.com/p/x.jpg", all.get(1).url());
        assertEquals("封面链接", all.get(1).title());
    }

    @Test
    void videoCoverPrefersPosterThenPageImage() {
        String html = """
                <meta property="og:image" content="https://cdn.example.com/cover.jpg">
                <video src="/v/clip.mp4" poster="/v/poster.jpg" title="片头"></video>
                <video src="/v/plain.mp4" aria-label="无封面视频"></video>
                """;
        List<Candidate> videos = MediaUrlExtractor.extract(html, PAGE_URL, MediaUrlExtractor.KIND_VIDEO);
        assertEquals(2, videos.size(), urls(videos));
        assertEquals("片头", videos.get(0).title());
        assertEquals("https://example.com/v/poster.jpg", videos.get(0).coverUrl());
        assertEquals("无封面视频", videos.get(1).title());
        assertEquals("https://cdn.example.com/cover.jpg", videos.get(1).coverUrl());

        // 没有 og:image 时视频封面为空串，而不是页面地址
        List<Candidate> bare = MediaUrlExtractor.extract("<video src=\"/v/a.mp4\"></video>", PAGE_URL, 0);
        assertEquals("", bare.get(0).coverUrl());
    }

    @Test
    void scopeFiltersImagesAndVideos() {
        List<Candidate> images = MediaUrlExtractor.extract(baseHtml(), PAGE_URL, MediaUrlExtractor.KIND_IMAGE);
        List<Candidate> videos = MediaUrlExtractor.extract(baseHtml(), PAGE_URL, MediaUrlExtractor.KIND_VIDEO);

        assertEquals(8, images.size(), urls(images));
        assertTrue(images.stream().allMatch(c -> c.kind() == MediaUrlExtractor.KIND_IMAGE));
        assertEquals(3, videos.size(), urls(videos));
        assertTrue(videos.stream().allMatch(c -> c.kind() == MediaUrlExtractor.KIND_VIDEO));
    }

    @Test
    void explicitMetaKindOverridesUnknownExtension() {
        String html = """
                <html><head>
                <meta property="og:image" content="https://cdn.example.com/cover?id=1">
                <meta property="og:video:url" content="https://cdn.example.com/play/123">
                </head><body><img src="/p/no-ext" alt="无扩展名"></body></html>
                """;
        List<Candidate> all = MediaUrlExtractor.extract(html, PAGE_URL, 0);
        assertEquals(3, all.size(), urls(all));
        assertEquals("https://cdn.example.com/play/123", all.get(0).url());
        assertEquals(MediaUrlExtractor.KIND_VIDEO, all.get(0).kind());
        assertEquals("https://cdn.example.com/cover?id=1", all.get(1).url());
        assertEquals(MediaUrlExtractor.KIND_IMAGE, all.get(1).kind());
        assertEquals("https://example.com/p/no-ext", all.get(2).url());
        assertEquals(MediaUrlExtractor.KIND_IMAGE, all.get(2).kind());
        assertEquals("无扩展名", all.get(2).title());
    }

    @Test
    void webpAndOtherUndecodableFormatsAreExcluded() {
        String html = """
                <html><head>
                <meta property="og:image" content="https://cdn.example.com/a.webp">
                </head><body>
                <img src="/p/b.webp" alt="w">
                <img data-src="/p/c.webp">
                <video poster="/p/d.webp"></video>
                <a href="/p/e.webp">w</a>
                <img src="/p/f.svg">
                <source src="/p/g.mp3">
                </body></html>
                """;
        assertTrue(MediaUrlExtractor.extract(html, PAGE_URL, 0).isEmpty());
    }

    @Test
    void srcsetPicksLargestCandidate() {
        List<Candidate> w = MediaUrlExtractor.extract(
                "<img srcset=\"a.jpg 320w, b.jpg 1280w, c.jpg 640w\">", PAGE_URL, 0);
        assertEquals("https://example.com/news/2024/b.jpg", w.get(0).url());

        List<Candidate> x = MediaUrlExtractor.extract(
                "<img srcset=\"a.jpg 1x, b.jpg 3x, c.jpg 2x\">", PAGE_URL, 0);
        assertEquals("https://example.com/news/2024/b.jpg", x.get(0).url());

        List<Candidate> last = MediaUrlExtractor.extract("<img srcset=\"a.jpg, b.jpg\">", PAGE_URL, 0);
        assertEquals("https://example.com/news/2024/b.jpg", last.get(0).url());
    }

    @Test
    void escapedUrlsInScriptsAreRecovered() {
        String html = "<html><body><script>\n"
                + "var a = \"https:\\u002F\\u002Fcdn.example.com\\u002Fp\\u002Fdeep.jpg\";\n"
                + "var b = \"https:\\/\\/cdn.example.com\\/v\\/deep.mp4\";\n"
                + "var c = \"https://cdn.example.com/p/entity.png?a=1&amp;b=2\";\n"
                + "</script></body></html>";

        List<Candidate> all = MediaUrlExtractor.extract(html, PAGE_URL, 0);
        assertEquals(3, all.size(), urls(all));
        assertEquals("https://cdn.example.com/p/deep.jpg", all.get(0).url());
        assertEquals(MediaUrlExtractor.KIND_IMAGE, all.get(0).kind());
        assertEquals("https://cdn.example.com/p/deep.jpg", all.get(0).coverUrl());
        assertEquals("https://cdn.example.com/v/deep.mp4", all.get(1).url());
        assertEquals(MediaUrlExtractor.KIND_VIDEO, all.get(1).kind());
        assertEquals("https://cdn.example.com/p/entity.png?a=1&b=2", all.get(2).url());
    }

    @Test
    void queryIsKeptAndFragmentIsDropped() {
        String html = "<img src='/p/a.jpg?w=100#x'><img src='/p/a.jpg?w=100#y'>";
        List<Candidate> all = MediaUrlExtractor.extract(html, PAGE_URL, 0);
        assertEquals(1, all.size());
        assertEquals("https://example.com/p/a.jpg?w=100", all.get(0).url());
    }

    @Test
    void nonNetworkAndUnresolvableUrlsAreSkipped() {
        String html = "<img src=' #frag'><img src='javascript:void(0)'>"
                + "<img src='blob:https://cdn.example.com/1.jpg'>"
                + "<img src='about:blank'><img src='mailto:a@b.example'>";
        assertTrue(MediaUrlExtractor.extract(html, PAGE_URL, 0).isEmpty());

        // 页面地址不可用时，相对地址无法补全；绝对地址仍然可用
        assertTrue(MediaUrlExtractor.extract("<img src='/x.jpg'>", "not a url", 0).isEmpty());
        List<Candidate> absolute = MediaUrlExtractor.extract(
                "<img src='https://a.example.com/x.jpg'>", "not a url", 0);
        assertEquals(1, absolute.size());
        assertEquals("https://a.example.com/x.jpg", absolute.get(0).url());
    }

    @Test
    void malformedInputNeverThrows() {
        assertTrue(MediaUrlExtractor.extract(null, null, 0).isEmpty());
        assertTrue(MediaUrlExtractor.extract("", PAGE_URL, 0).isEmpty());
        assertTrue(MediaUrlExtractor.extract("   \n\t ", PAGE_URL, 0).isEmpty());
        List<Candidate> weird = MediaUrlExtractor.extract(
                "<<<>>><img src=>&nbsp;<a href='%%%'>x</a><meta property=og:image>", PAGE_URL, 0);
        assertNotNull(weird);
        assertEquals("", MediaUrlExtractor.extractTitle("<<<>>>"));
    }

    @Test
    void resultIsCappedAtThreeHundredCandidates() {
        StringBuilder html = new StringBuilder("<html><body>");
        for (int i = 0; i < 400; i++) {
            html.append("<img src=\"/p/i").append(i).append(".jpg\">");
        }
        html.append("</body></html>");
        List<Candidate> all = MediaUrlExtractor.extract(html.toString(), PAGE_URL, 0);
        assertEquals(300, all.size());
        assertEquals("https://example.com/p/i0.jpg", all.get(0).url());
        assertEquals("https://example.com/p/i299.jpg", all.get(299).url());
    }

    @Test
    void anchorTitleIsDroppedWhenItIsUrlText() {
        List<Candidate> all = MediaUrlExtractor.extract("<a href=\"/p/x.jpg\">/p/x.jpg</a>", PAGE_URL, 0);
        assertEquals(1, all.size());
        assertEquals("", all.get(0).title());
    }

    @Test
    void kindDetectionFollowsExtensionOnly() {
        assertEquals(MediaUrlExtractor.KIND_IMAGE, MediaUrlExtractor.detectKind("https://x.example.com/a.JPG?x=1"));
        assertEquals(MediaUrlExtractor.KIND_VIDEO, MediaUrlExtractor.detectKind("https://x.example.com/a.m3u8"));
        assertEquals(MediaUrlExtractor.KIND_VIDEO, MediaUrlExtractor.detectKind("http://x.example.com/v/clip.mp4#t=1"));
        assertEquals(MediaUrlExtractor.KIND_UNKNOWN, MediaUrlExtractor.detectKind("https://x.example.com/a.webp"));
        assertEquals(MediaUrlExtractor.KIND_UNKNOWN, MediaUrlExtractor.detectKind("https://x.example.com/page.html"));
        assertEquals(MediaUrlExtractor.KIND_UNKNOWN, MediaUrlExtractor.detectKind("ftp://x.example.com/a.jpg"));
        assertEquals(MediaUrlExtractor.KIND_UNKNOWN, MediaUrlExtractor.detectKind("//x.example.com/a.jpg"));
        assertEquals(MediaUrlExtractor.KIND_UNKNOWN, MediaUrlExtractor.detectKind(""));
        assertEquals(MediaUrlExtractor.KIND_UNKNOWN, MediaUrlExtractor.detectKind(null));

        assertTrue(MediaUrlExtractor.isDirectMediaUrl("https://x.example.com/a.jpg"));
        assertFalse(MediaUrlExtractor.isDirectMediaUrl("https://x.example.com/a.html"));
        assertFalse(MediaUrlExtractor.isDirectMediaUrl("/a.jpg"));
        assertFalse(MediaUrlExtractor.isDirectMediaUrl("ftp://x.example.com/a.jpg"));

        assertTrue(MediaUrlExtractor.isHls("https://x.example.com/live/index.m3u8?token=1"));
        assertFalse(MediaUrlExtractor.isHls("https://x.example.com/live/index.mp4"));
    }

    @Test
    void titleFallsBackFromOgTitleToH1ToTitle() {
        assertEquals("明星 & 活动", MediaUrlExtractor.extractTitle(baseHtml()));
        assertEquals("第一章 标题",
                MediaUrlExtractor.extractTitle("<html><body><h1>  第一章 \n 标题 </h1></body></html>"));
        assertEquals("纯标题",
                MediaUrlExtractor.extractTitle("<html><head><title>  纯标题 </title></head></html>"));
        assertEquals("", MediaUrlExtractor.extractTitle("<html><body><p>无标题</p></body></html>"));
        assertEquals("", MediaUrlExtractor.extractTitle(null));
        assertEquals(120, MediaUrlExtractor.extractTitle("<title>" + "长".repeat(130) + "</title>").length());
    }

    private static String urls(List<Candidate> list) {
        return list.stream().map(Candidate::url).collect(Collectors.joining(" | "));
    }
}
