package org.jayjay.autosignin.task;

import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * HTTP 通道的测试：请求装配、手动重定向、Cookie 收集。
 * <p>
 * 用本地 HttpServer 而不是 mock：这里要验证的正是「真实响应怎么被处理」，
 * 包括 Set-Cookie 头、302 的 Location、以及跨跳的会话延续。
 */
public class SiemensHttpTest {

    private HttpServer server;
    private String baseUrl;
    private SiemensCookieJar cookies;
    private SiemensHttp http;
    private final AtomicReference<String> lastCookieHeader = new AtomicReference<>();
    private final AtomicReference<String> lastUserAgent = new AtomicReference<>();
    private final AtomicInteger redirectHops = new AtomicInteger();

    @Before
    public void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        cookies = new SiemensCookieJar();
        http = new SiemensHttp(cookies, "test-agent/1.0");
    }

    @After
    public void tearDown() {
        server.stop(0);
    }

    private void start(com.sun.net.httpserver.HttpHandler handler) {
        server.createContext("/", handler);
        server.start();
    }

    @Test
    public void 请求会带上自定义UserAgent() throws Exception {
        start(exchange -> {
            lastUserAgent.set(exchange.getRequestHeaders().getFirst("User-Agent"));
            respond(exchange, 200, "ok");
        });

        SiemensHttp.HttpResult result = http.get(baseUrl + "/x");

        assertEquals(200, result.status);
        assertEquals("ok", result.body);
        assertEquals("test-agent/1.0", lastUserAgent.get());
    }

    @Test
    public void 响应的SetCookie被收进会话并在后续请求带上() throws Exception {
        start(exchange -> {
            lastCookieHeader.set(exchange.getRequestHeaders().getFirst("Cookie"));
            if (exchange.getRequestURI().getPath().equals("/login")) {
                exchange.getResponseHeaders().add("Set-Cookie", "Token=abc; Path=/");
                respond(exchange, 200, "logged-in");
                return;
            }
            respond(exchange, 200, "ok");
        });

        http.get(baseUrl + "/login");
        http.get(baseUrl + "/next");

        assertEquals("第二次请求要带上第一次拿到的 cookie", "Token=abc", lastCookieHeader.get());
    }

    @Test
    public void 不自动跟随重定向以便逐跳收cookie() throws Exception {
        start(exchange -> {
            if (exchange.getRequestURI().getPath().equals("/start")) {
                exchange.getResponseHeaders().add("Set-Cookie", "First=1; Path=/");
                exchange.getResponseHeaders().add("Location", "/end");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }
            respond(exchange, 200, "final");
        });

        SiemensHttp.HttpResult result = http.get(baseUrl + "/start");

        assertEquals("原始请求不该自动跟随，否则拿不到中间跳的 Set-Cookie", 302, result.status);
        assertEquals("/end", result.location);
    }

    @Test
    public void follow逐跳跟随并保留每跳的cookie() throws Exception {
        start(exchange -> {
            String path = exchange.getRequestURI().getPath();
            lastCookieHeader.set(exchange.getRequestHeaders().getFirst("Cookie"));
            if (path.equals("/start")) {
                exchange.getResponseHeaders().add("Set-Cookie", "First=1; Path=/");
                exchange.getResponseHeaders().add("Location", "/middle");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }
            if (path.equals("/middle")) {
                assertEquals("跟随时要带上第一跳的 cookie", "First=1",
                        exchange.getRequestHeaders().getFirst("Cookie"));
                redirectHops.incrementAndGet();
                exchange.getResponseHeaders().add("Set-Cookie", "Second=2; Path=/");
                exchange.getResponseHeaders().add("Location", baseUrl + "/end");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }
            respond(exchange, 200, "final-body");
        });

        SiemensHttp.Page page = http.follow(baseUrl + "/start");

        assertNotNull(page);
        assertEquals(baseUrl + "/end", page.url);
        assertEquals("final-body", page.body);
        assertEquals("中间跳应该真的走过", 1, redirectHops.get());
    }

    @Test
    public void 重定向次数超过上限时返回null() throws Exception {
        start(exchange -> {
            // 永远 302 到自身：模拟跳转环。
            exchange.getResponseHeaders().add("Location", "/loop");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });

        assertNull("跳转环不该无限循环", http.follow(baseUrl + "/loop"));
    }

    @Test
    public void POST表单请求带正确的ContentType() throws Exception {
        AtomicReference<String> contentType = new AtomicReference<>();
        start(exchange -> {
            contentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            respond(exchange, 200, "ok");
        });

        http.post(baseUrl + "/submit", "a=1&b=2", Collections.<String, String>emptyMap());

        assertTrue("表单提交要用 urlencoded，实际：" + contentType.get(),
                contentType.get() != null && contentType.get().contains("x-www-form-urlencoded"));
    }

    @Test
    public void 自定义请求头会覆盖默认值() throws Exception {
        AtomicReference<String> referer = new AtomicReference<>();
        start(exchange -> {
            referer.set(exchange.getRequestHeaders().getFirst("Referer"));
            respond(exchange, 200, "ok");
        });
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Referer", "https://www.ad.siemens.com.cn/topic/1");

        http.get(baseUrl + "/topic", headers);

        assertEquals("https://www.ad.siemens.com.cn/topic/1", referer.get());
    }

    // ==================== 地址解析 ====================

    @Test
    public void 相对地址按当前地址解析() {
        assertEquals("https://a.com/b/c",
                SiemensHttp.resolveUrl("https://a.com/b/", "c"));
        assertEquals("https://a.com/c",
                SiemensHttp.resolveUrl("https://a.com/b/", "/c"));
        assertEquals("https://other.com/x",
                SiemensHttp.resolveUrl("https://a.com/b/", "https://other.com/x"));
    }

    @Test
    public void origin保留端口() {
        assertEquals("https://a.com", SiemensHttp.origin("https://a.com/x/y"));
        assertEquals("http://127.0.0.1:8080", SiemensHttp.origin("http://127.0.0.1:8080/x"));
    }

    @Test
    public void 通道暴露同一个Cookie容器() {
        assertNotNull(http.cookies());
        http.cookies().store("https://a.com/", "K=v; Path=/");
        assertTrue("动作类通过通道拿到的应当是同一个会话", cookies.headerFor("https://a.com/").contains("K=v"));
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
            throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }
}
