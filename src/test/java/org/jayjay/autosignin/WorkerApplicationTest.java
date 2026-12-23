package org.jayjay.autosignin;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.jayjay.autosignin.entity.SiteResult;
import org.jayjay.autosignin.task.TiDbCheckInTask;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.Assert.*;

public class WorkerApplicationTest {
    private static final String COOKIE = """
            {"protocol":"signin/v1","runId":"run-1","siteId":"tidb","actions":["verify"],
             "config":{"loginMode":"cookie"},"credentials":{"cookie":"csrftoken=private-csrf; ssid=private-cookie"}}
            """;
    private static final String PASSWORD = """
            {"protocol":"signin/v1","runId":"run-2","siteId":"tidb","actions":["verify"],
             "config":{"loginMode":"password"},"credentials":{"username":"demo-user","password":"private-password"}}
            """;
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private final List<String> cookies = new CopyOnWriteArrayList<>();
    private HttpServer site;
    private volatile String userResponse = "{\"data\":{\"username\":\"demo-user\"}}";
    private volatile int submitStatus = 200;
    private volatile String submitResponse = "{\"detail\":\"签到成功\"}";

    @Before
    public void start() throws IOException {
        site = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        site.createContext("/", this::respond);
        site.start();
    }

    @After
    public void stop() {
        site.stop(0);
    }

    private void respond(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        calls.add(path);
        cookies.add(exchange.getRequestHeaders().getFirst("Cookie"));
        String body = switch (path) {
            case "/login" -> {
                exchange.getResponseHeaders().add("Set-Cookie", "csrftoken=login-csrf; Path=/");
                exchange.getResponseHeaders().add("Set-Cookie", "ssid=login-cookie; Path=/");
                yield "{\"detail\":\"private-password\"}";
            }
            case "/me" -> userResponse;
            case "/submit" -> submitResponse;
            default -> "{}";
        };
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(path.equals("/submit") ? submitStatus : 200, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private TiDbCheckInTask task(Map<String, String> values) {
        String base = "http://127.0.0.1:" + site.getAddress().getPort();
        var task = new TiDbCheckInTask(values);
        task.setLoginUrl(base + "/login");
        task.setUserUrl(base + "/me");
        task.setPointsUrl(base + "/points");
        task.setCheckInUrl(base + "/submit");
        return task;
    }

    private WorkerApplication.Response run(String json) {
        return WorkerApplication.execute(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)), this::task);
    }

    @Test
    public void verifyDoesNotCheckInOrReuseCredentials() throws Exception {
        var cookie = run(COOKIE);
        var password = run(PASSWORD);
        assertEquals("VERIFIED", cookie.steps().get(0).code());
        assertEquals("VERIFIED", password.steps().get(0).code());
        assertEquals("run-1", cookie.runId());
        assertEquals("run-2", password.runId());
        assertEquals(List.of("/me", "/login", "/me"), calls);
        assertTrue(cookies.get(0).contains("ssid=private-cookie"));
        // Hutool 的 disableCookie 在部分 JDK 上会留下空的 Cookie 头。
        assertTrue(cookies.get(1) == null || cookies.get(1).isEmpty());
        assertFalse(cookies.get(2).contains("private-cookie"));
        assertTrue(cookies.get(2).contains("ssid=login-cookie"));
        String result = new JsonMapper().writeValueAsString(List.of(cookie, password));
        assertFalse(result.contains("private-"));
        assertFalse(result.contains("demo-user"));
        assertFalse(result.contains("login-cookie"));
    }

    @Test
    public void identityIsRequiredBeforeCheckin() {
        userResponse = "{\"data\":{}}";
        var result = run(COOKIE.replace("verify", "checkin"));
        assertEquals(SiteResult.FAILED, result.status());
        assertEquals("IDENTITY_UNAVAILABLE", result.steps().get(0).code());
        assertEquals(List.of("/me"), calls);
    }

    @Test
    public void explicitCheckinReportsSuccessAndAlreadyDoneSeparately() {
        String request = PASSWORD.replace("verify", "checkin");
        var result = run(request);
        assertEquals(SiteResult.OK, result.status());
        assertEquals("CHECKED_IN", result.steps().get(0).code());
        assertEquals(List.of("/login", "/me", "/points", "/submit"), calls);
        submitStatus = 409;
        submitResponse = "{\"detail\":\"今日已签到\"}";
        assertEquals("ALREADY_CHECKED_IN", run(request).steps().get(0).code());
    }

    @Test
    public void ambiguousWriteIsNotRetried() {
        for (int status : new int[]{200, 408, 503}) {
            calls.clear();
            submitStatus = status;
            submitResponse = status == 503 ? "unavailable" : "{}";
            var response = run(COOKIE.replace("verify", "checkin"));
            assertEquals(SiteResult.FAILED, response.status());
            assertEquals("UNCONFIRMED", response.steps().get(0).code());
            assertEquals(List.of("/me", "/points", "/submit"), calls);
        }
    }

    @Test
    public void invalidFramesNeverCreateAnExecutableTask() {
        for (String bad : List.of("", "null", "{}", COOKIE + COOKIE, COOKIE + " ".repeat(65537),
                COOKIE.replace("run-1", "bad id"), COOKIE.replace("tidb", "watcha"),
                COOKIE.replace("signin/v1", "signin/v2"), COOKIE.replace("verify", "unapproved"),
                COOKIE.replace("\"verify\"", "\"verify\",\"checkin\""),
                COOKIE.replace("\"actions\"", "\"actions\":[],\"actions\""),
                COOKIE.replace("\"credentials\"", "\"url\":\"elsewhere\",\"credentials\""),
                COOKIE.replace("\"cookie\":", "\"password\":\"unexpected\",\"cookie\":"),
                PASSWORD.replace("private-password", "line\\nbreak"))) {
            var result = WorkerApplication.execute(new ByteArrayInputStream(bad.getBytes(StandardCharsets.UTF_8)),
                    values -> { throw new AssertionError("invalid input reached the factory"); });
            assertNull(result.runId());
            assertEquals("INVALID_REQUEST", result.steps().get(0).code());
        }
        assertTrue(calls.isEmpty());
    }

    @Test
    public void missingSessionCookieFailsBeforeAnyRequest() {
        var result = run(COOKIE.replace("; ssid=private-cookie", ""));
        assertEquals("INVALID_CONFIG", result.steps().get(0).code());
        assertTrue(calls.isEmpty());
    }
}
