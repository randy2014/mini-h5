package com.mini.novel.media.support;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import org.junit.jupiter.api.Test;

/** {@link RemoteMediaFetcher} 的离线单测：只覆盖纯静态判定，不发起任何网络请求。 */
class RemoteMediaFetcherTest {

    @Test
    void httpUrlAcceptsOnlyAbsoluteHttpSchemes() {
        assertTrue(RemoteMediaFetcher.isHttpUrl("https://example.com/a.jpg"));
        assertTrue(RemoteMediaFetcher.isHttpUrl("http://example.com"));
        assertTrue(RemoteMediaFetcher.isHttpUrl("HTTPS://Example.COM/x?a=1"));
        assertTrue(RemoteMediaFetcher.isHttpUrl("  https://example.com/a.jpg  "));

        assertFalse(RemoteMediaFetcher.isHttpUrl("ftp://example.com/a.jpg"));
        assertFalse(RemoteMediaFetcher.isHttpUrl("mailto:someone@example.com"));
        assertFalse(RemoteMediaFetcher.isHttpUrl("/relative/a.jpg"));
        assertFalse(RemoteMediaFetcher.isHttpUrl("example.com/a.jpg"));
        assertFalse(RemoteMediaFetcher.isHttpUrl("javascript:alert(1)"));
        assertFalse(RemoteMediaFetcher.isHttpUrl("https://"));
        assertFalse(RemoteMediaFetcher.isHttpUrl(""));
        assertFalse(RemoteMediaFetcher.isHttpUrl(null));
    }

    @Test
    void forbiddenHostsAreRejected() {
        assertTrue(RemoteMediaFetcher.isForbiddenHost("localhost"));
        assertTrue(RemoteMediaFetcher.isForbiddenHost("LOCALHOST"));
        assertTrue(RemoteMediaFetcher.isForbiddenHost("a.local"));
        assertTrue(RemoteMediaFetcher.isForbiddenHost("db.internal"));
        assertTrue(RemoteMediaFetcher.isForbiddenHost("nas.lan"));
        assertTrue(RemoteMediaFetcher.isForbiddenHost("metadata.google.internal"));
        assertTrue(RemoteMediaFetcher.isForbiddenHost("0.0.0.0"));
        assertTrue(RemoteMediaFetcher.isForbiddenHost(" "));
        assertTrue(RemoteMediaFetcher.isForbiddenHost(null));

        assertFalse(RemoteMediaFetcher.isForbiddenHost("example.com"));
        assertFalse(RemoteMediaFetcher.isForbiddenHost("localhost.example.com"));
        assertFalse(RemoteMediaFetcher.isForbiddenHost("notlocalhost"));
    }

    @Test
    void privateAndLocalAddressesAreBlocked() throws Exception {
        assertTrue(blocked("127.0.0.1"));
        assertTrue(blocked("192.168.1.10"));
        assertTrue(blocked("10.0.0.1"));
        assertTrue(blocked("172.16.5.5"));
        assertTrue(blocked("169.254.1.1"));
        assertTrue(blocked("100.64.1.1"));
        assertTrue(blocked("100.127.255.254"));
        assertTrue(blocked("0.0.0.0"));
        assertTrue(blocked("224.0.0.1"));
        assertTrue(blocked("::1"));
        assertTrue(blocked("fc00::1"));
        assertTrue(blocked("fd12:3456:789a::1"));
        assertTrue(blocked("fe80::1"));
        assertTrue(RemoteMediaFetcher.isBlockedAddress(null));
    }

    @Test
    void publicAddressesAreAllowed() throws Exception {
        assertFalse(blocked("8.8.8.8"));
        assertFalse(blocked("1.1.1.1"));
        assertFalse(blocked("100.63.255.255"));
        assertFalse(blocked("2001:4860:4860::8888"));
    }

    @Test
    void validateRejectsUnsafeTargetsWithoutNetwork() {
        RemoteMediaFetcher fetcher = new RemoteMediaFetcher(5L * 1024 * 1024, 5, 10);
        assertThrows(IOException.class, () -> fetcher.validate("http://127.0.0.1/x.jpg"));
        assertThrows(IOException.class, () -> fetcher.validate("http://localhost/x.jpg"));
        assertThrows(IOException.class, () -> fetcher.validate("http://192.168.1.10/x.jpg"));
        assertThrows(IOException.class, () -> fetcher.validate("http://10.0.0.1/x.jpg"));
        assertThrows(IOException.class, () -> fetcher.validate("http://169.254.1.1/x.jpg"));
        assertThrows(IOException.class, () -> fetcher.validate("http://[::1]/x.jpg"));
        assertThrows(IOException.class, () -> fetcher.validate("ftp://example.com/x.jpg"));
        // user-info 在 DNS 之前就被拒绝，不会联网
        assertThrows(IOException.class, () -> fetcher.validate("http://user:pass@example.com/x.jpg"));
        assertThrows(IOException.class, () -> fetcher.validate("not a url"));
        assertThrows(IOException.class, () -> fetcher.validate(""));
    }

    @Test
    void constructorClampsInvalidConfig() {
        assertNotNull(new RemoteMediaFetcher(0, 0, 0));
        assertNotNull(new RemoteMediaFetcher(5L * 1024 * 1024, 10, 60));
    }

    private static boolean blocked(String literal) throws Exception {
        // 只使用字面量 IP，不触发 DNS 查询
        return RemoteMediaFetcher.isBlockedAddress(InetAddress.getByName(literal));
    }
}
