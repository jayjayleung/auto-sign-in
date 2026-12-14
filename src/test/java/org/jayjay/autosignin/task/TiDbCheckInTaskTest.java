package org.jayjay.autosignin.task;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import cn.hutool.core.util.ArrayUtil;
import cn.hutool.http.HttpRequest;
import org.jayjay.autosignin.entity.MessageBlock;
import org.jayjay.autosignin.entity.SiteResult;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.jayjay.autosignin.entity.SiteResult;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class TiDbCheckInTaskTest {

    private HttpServer server;
    private String baseUrl;
    private final AtomicInteger loginRequests = new AtomicInteger();
    private final AtomicReference<String> checkInCookie = new AtomicReference<>();
    private final AtomicReference<String> checkInCsrf = new AtomicReference<>();
    private volatile boolean sessionExpired;
    private volatile boolean wafBlocked;

    @Before
    public void setUp() throws IOException {
        loginRequests.set(0);
        checkInCookie.set(null);
        checkInCsrf.set(null);
        sessionExpired = false;
        wafBlocked = false;
        // hutool 的 Cookie 仓库按主机共享且忽略端口，不清空会让相邻测试的 Cookie 串进来
        HttpRequest.getCookieManager().getCookieStore().removeAll();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/login", this::handleLogin);
        server.createContext("/me", exchange -> json(exchange, 200,
                "{\"data\":{\"username\":\"tester\"}}"));
        server.createContext("/points", exchange -> json(exchange, 200,
                "{\"data\":{\"current_points\":\"12\"}}"));
        server.createContext("/checkin", this::handleCheckIn);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @After
    public void tearDown() {
        server.stop(0);
    }

    @Test
    public void usesPasswordLoginByDefault() {
        Map<String, String> environment = new HashMap<>();
        environment.put("TIDB_USERNAME", "user@example.com");
        environment.put("TIDB_PASSWORD", "secret-password");
        environment.put("TIDB_COOKIE", "csrftoken=cookie-csrf; ssid=cookie-ssid");

        TiDbCheckInTask task = task(environment);
        task.run();

        assertEquals(1, loginRequests.get());
        assertCookieContains(checkInCookie.get(), "csrftoken=login-csrf");
        assertCookieContains(checkInCookie.get(), "ssid=login-ssid");
        assertEquals("login-csrf", checkInCsrf.get());
        assertEquals("用户名：tester", task.getMessageBlocks().get(0).toString());
        assertEquals("签到结果：签到成功", task.getMessageBlocks().get(2).toString());
        assertFalse(task.buildNotificationSection().toString().contains("secret-password"));
        assertFalse(task.buildNotificationSection().toString().contains("cookie-ssid"));
    }

    @Test
    public void usesConfiguredCookieWithoutLogin() {
        Map<String, String> environment = new HashMap<>();
        environment.put("TIDB_LOGIN_MODE", "cookie");
        environment.put("TIDB_USERNAME", "user@example.com");
        environment.put("TIDB_PASSWORD", "secret-password");
        environment.put("TIDB_COOKIE", "csrftoken=cookie-csrf; ssid=cookie-ssid");

        TiDbCheckInTask task = task(environment);
        task.run();

        assertEquals(0, loginRequests.get());
        assertCookieContains(checkInCookie.get(), "csrftoken=cookie-csrf");
        assertCookieContains(checkInCookie.get(), "ssid=cookie-ssid");
        assertEquals("cookie-csrf", checkInCsrf.get());
        assertEquals("当前积分：12", task.getMessageBlocks().get(1).toString());
        assertEquals("本次获得 1 积分，明日签到可获得 2 积分", task.getMessageBlocks().get(3).toString());
        assertFalse(task.buildNotificationSection().toString().contains("secret-password"));
    }

    @Test
    public void skipsPasswordModeWhenCredentialsAreMissing() {
        TiDbCheckInTask task = task(new HashMap<String, String>());
        task.run();

        assertFalse(task.isEnabled());
        assertTrue(task.getMessageBlocks().isEmpty());
        assertEquals(0, loginRequests.get());
        assertNull(checkInCookie.get());
    }

    @Test
    public void skipsCookieModeWhenCookieIsMissing() {
        Map<String, String> environment = new HashMap<>();
        environment.put("TIDB_LOGIN_MODE", "COOKIE");
        TiDbCheckInTask task = task(environment);
        task.run();

        assertFalse(task.isEnabled());
        assertTrue(task.getMessageBlocks().isEmpty());
        assertEquals(0, loginRequests.get());
    }

    @Test
    public void reportsInvalidLoginMode() {
        Map<String, String> environment = new HashMap<>();
        environment.put("TIDB_LOGIN_MODE", "sms");
        environment.put("TIDB_COOKIE", "csrftoken=cookie-csrf; ssid=cookie-ssid");

        TiDbCheckInTask task = task(environment);
        task.run();

        assertEquals("TiDB 签到失败，请查看日志", task.getMessageBlocks().get(0).toString());
        assertEquals(0, loginRequests.get());
        assertNull(checkInCookie.get());
    }

    @Test
    public void reportsExpiredCookieWithActionableMessage() {
        sessionExpired = true;
        Map<String, String> environment = new HashMap<>();
        environment.put("TIDB_LOGIN_MODE", "cookie");
        environment.put("TIDB_COOKIE", "csrftoken=cookie-csrf; ssid=cookie-ssid; uid=cookie-uid");

        TiDbCheckInTask task = task(environment);
        task.run();

        List<MessageBlock> blocks = task.getMessageBlocks();
        String message = blocks.get(blocks.size() - 1).toString();
        assertEquals("签到失败：Cookie 已失效\n"
                + "原因：服务端返回未提供登录凭证，说明 cookie 里的会话已被清除。\n"
                + "处理：浏览器重新登录 pingkai.cn 抓取 Cookie，覆盖 TIDB_COOKIE\n"
                + "要求：必须包含 csrftoken、ssid、uid 三项，之后重启容器", message);
        assertFalse("会话失效提示不应直接暴露服务端英文错误",
                task.buildNotificationSection().toString().contains(TiDbCheckInTask.AUTH_FAILED_DETAIL));
        // 2026-12-11 那次 Cookie 失效连续两天，看板仍显示「正常」：会话失效分支当时只
        // addMessage 就 return，result 还是 OK。这条断言钉住「必须标失败」。
        assertEquals("会话失效是失败，不能记成正常", SiteResult.FAILED,
                task.getNotificationSection().getResult());
    }

    @Test
    public void reportsPasswordModeAuthFailureSeparately() {
        sessionExpired = true;
        Map<String, String> environment = new HashMap<>();
        environment.put("TIDB_USERNAME", "user@example.com");
        environment.put("TIDB_PASSWORD", "secret-password");

        TiDbCheckInTask task = task(environment);
        task.run();

        List<MessageBlock> blocks = task.getMessageBlocks();
        assertTrue(blocks.get(blocks.size() - 1).toString().startsWith("签到失败：登录凭证无效"));
    }

    @Test
    public void reportsWafBlockedCookieAsSessionExpired() {
        wafBlocked = true;
        Map<String, String> environment = new HashMap<>();
        environment.put("TIDB_LOGIN_MODE", "cookie");
        environment.put("TIDB_COOKIE", "csrftoken=cookie-csrf; ssid=cookie-ssid; uid=cookie-uid");

        TiDbCheckInTask task = task(environment);
        task.run();

        List<MessageBlock> blocks = task.getMessageBlocks();
        assertTrue(blocks.get(blocks.size() - 1).toString().startsWith("签到失败：Cookie 已失效"));
    }

    @Test
    public void reportsCookieWithoutCsrfToken() {
        Map<String, String> environment = new HashMap<>();
        environment.put("TIDB_LOGIN_MODE", "cookie");
        environment.put("TIDB_COOKIE", "ssid=cookie-ssid");

        TiDbCheckInTask task = task(environment);
        task.run();

        assertEquals("TiDB 签到失败，请查看日志", task.getMessageBlocks().get(0).toString());
        assertNull(checkInCookie.get());
        assertFalse(task.buildNotificationSection().toString().contains("cookie-ssid"));
    }

    private TiDbCheckInTask task(Map<String, String> environment) {
        TiDbCheckInTask task = new TiDbCheckInTask(environment);
        task.setLoginUrl(baseUrl + "/login");
        task.setUserUrl(baseUrl + "/me");
        task.setPointsUrl(baseUrl + "/points");
        task.setCheckInUrl(baseUrl + "/checkin");
        return task;
    }

    /** HTTP 不保证多个 Set-Cookie 的先后顺序，只校验 Cookie 是否齐全。 */
    private static void assertCookieContains(String cookieHeader, String expected) {
        assertTrue("Cookie 头缺少 " + expected + "，实际为 " + cookieHeader,
                cookieHeader != null && ArrayUtil.contains(cookieHeader.split(";\\s*"), expected));
    }

    private void handleLogin(HttpExchange exchange) throws IOException {
        loginRequests.incrementAndGet();
        exchange.getResponseHeaders().add("Set-Cookie", "csrftoken=login-csrf; Path=/");
        exchange.getResponseHeaders().add("Set-Cookie", "ssid=login-ssid; Path=/");
        json(exchange, 200, "{\"detail\":\"成功\"}");
    }

    private void handleCheckIn(HttpExchange exchange) throws IOException {
        checkInCookie.set(exchange.getRequestHeaders().getFirst("Cookie"));
        checkInCsrf.set(exchange.getRequestHeaders().getFirst("x-csrftoken"));
        if (sessionExpired) {
            json(exchange, 403, "{\"detail\":\"" + TiDbCheckInTask.AUTH_FAILED_DETAIL + "\"}");
            return;
        }
        if (wafBlocked) {
            json(exchange, 403, "<!DOCTYPE html><html><body>Web应用防火墙</body></html>");
            return;
        }
        json(exchange, 200, "{\"detail\":\"签到成功\",\"data\":{\"points\":\"1\",\"tomorrow_points\":\"2\"}}");
    }

    private static void json(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    @Test
    public void rejectsHttpAndBusinessErrorsButAcceptsAlreadyCheckedIn() {
        for (int status : new int[]{429, 503, 200}) {
            assertEquals(SiteResult.FAILED, checkInResponse(status, "{\"detail\":\"服务异常\"}"));
        }
        assertEquals(SiteResult.FAILED, checkInResponse(200, "{\"detail\":\"签到失败\",\"data\":{\"points\":2}}"));
        assertEquals(SiteResult.FAILED, checkInResponse(503, "{\"detail\":\"今日已签到\"}"));
        assertEquals(SiteResult.OK, checkInResponse(400, "{\"detail\":\"您今天已经签到了\"}"));
        assertEquals(SiteResult.OK, checkInResponse(200, "{\"detail\":\"今日已签到\"}"));
    }

    private SiteResult checkInResponse(int status, String body) {
        server.removeContext("/checkin");
        server.createContext("/checkin", exchange -> json(exchange, status, body));
        TiDbCheckInTask task = task(Map.of("TIDB_LOGIN_MODE", "cookie",
                "TIDB_COOKIE", "csrftoken=csrf; ssid=ssid; uid=uid"));
        task.run();
        return task.getNotificationSection().getResult();
    }
}
