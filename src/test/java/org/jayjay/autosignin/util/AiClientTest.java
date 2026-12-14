package org.jayjay.autosignin.util;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class AiClientTest {

    private HttpServer server;
    private Map<String, String> environment;
    private volatile String responseBody;
    private volatile String searchBody;
    private volatile String chatBody;
    private volatile boolean chatRejectsJsonMode;
    private volatile int chatDelayMs;
    /** 前 N 次聊天请求返回 finish_reason=length + 空正文，用来模拟思维链吃光输出。 */
    private final AtomicInteger chatTruncatedTimes = new AtomicInteger();
    /** 每次聊天请求实际带的 max_tokens，用来断言预算与重试放大。 */
    private final java.util.List<Integer> chatBudgets =
            java.util.Collections.synchronizedList(new java.util.ArrayList<Integer>());
    private final AtomicInteger searchRequests = new AtomicInteger();
    private final AtomicInteger chatRequests = new AtomicInteger();
    private final AtomicReference<String> searchAuthorization = new AtomicReference<>();
    private final AtomicReference<JSONObject> requestBody = new AtomicReference<>();
    private final AtomicReference<JSONObject> chatRequestBody = new AtomicReference<>();
    private final AtomicReference<String> authorization = new AtomicReference<>();

    @Before
    public void setUp() throws IOException {
        responseBody = searchResponse(true, true, false).toString();
        chatBody = chatResponse("{\"title\":\"标题\"}").toString();
        chatRejectsJsonMode = false;
        chatTruncatedTimes.set(0);
        chatBudgets.clear();
        chatRequests.set(0);
        searchBody = "<ol><li class='b_algo'><h2><a href='https://example.com/help'>切问帮助</a></h2>"
                + "<div class='b_caption'><p>切问支持深度检索和资料整理。</p></div></li></ol>";
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/responses", exchange -> {
            requestBody.set(JSONUtil.parseObj(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.createContext("/search", exchange -> {
            searchRequests.incrementAndGet();
            searchAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = searchBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.createContext("/v1/chat/completions", exchange -> {
            JSONObject payload = JSONUtil.parseObj(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            chatRequests.incrementAndGet();
            chatRequestBody.set(payload);
            chatBudgets.add(payload.getInt("max_tokens"));
            if (chatDelayMs > 0) {
                try {
                    Thread.sleep(chatDelayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            if (chatRejectsJsonMode && payload.containsKey("response_format")) {
                byte[] rejected = JSONUtil.createObj()
                        .set("error", JSONUtil.createObj().set("message", "response_format is not supported"))
                        .toString().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(400, rejected.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(rejected);
                }
                return;
            }
            if (chatTruncatedTimes.getAndDecrement() > 0) {
                // 真实现象：推理吃光 max_tokens，finish_reason=length 且 content 为空串。
                byte[] truncated = truncationResponse().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, truncated.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(truncated);
                }
                return;
            }
            byte[] body = chatBody.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.start();
        environment = new HashMap<String, String>();
        environment.put("AI_BASE_URL", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
        environment.put("AI_API_KEY", "test-key");
        environment.put("AI_MODEL", "test-model");
    }

    @After
    public void tearDown() {
        server.stop(0);
    }

    @Test
    public void searchesWithNativeToolAndReturnsFactsAndSources() {
        String result = client().search("优先查询产品官网", "查一下切问的主要功能");

        JSONObject body = requestBody.get();
        assertEquals("test-model", body.getStr("model"));
        assertEquals("web_search", body.getJSONArray("tools").getJSONObject(0).getStr("type"));
        assertEquals("required", body.getStr("tool_choice"));
        assertEquals("优先查询产品官网", body.getStr("instructions"));
        assertEquals("查一下切问的主要功能", body.getStr("input"));
        assertEquals("Bearer test-key", authorization.get());
        assertTrue(result.contains("切问提供深度检索"));
        assertTrue(result.contains("https://example.com/help"));
        assertFalse(result.contains("内部推理"));
        assertEquals(0, searchRequests.get());
    }

    @Test
    public void acceptsCitationSourcesWhenToolOmitsSourceList() {
        responseBody = searchResponse(true, false, true).toString();

        assertTrue(client().search("查官网", "切问").contains("https://example.com/help"));
    }

    @Test
    public void rejectsAnswerThatOnlyClaimsToHaveSearched() {
        responseBody = searchResponse(false, false, true).toString();

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> client().search("查官网", "切问"));

        assertTrue(error.getMessage().contains("服务未执行联网搜索"));
    }

    @Test
    public void rejectsSearchWithoutVerifiableSources() {
        responseBody = searchResponse(true, false, false).toString();

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> client().search("查官网", "切问"));

        assertTrue(error.getMessage().contains("没有返回产品资料或来源"));
    }

    @Test
    public void rejectsIncompleteSearchEvenWhenItContainsText() {
        responseBody = searchResponse(true, true, false).set("status", "incomplete").toString();

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> client().search("查官网", "切问"));

        assertTrue(error.getMessage().contains("联网搜索未完成"));
    }

    @Test
    public void supportsConfiguredFullChatEndpointForSearch() {
        environment.put("AI_BASE_URL", environment.get("AI_BASE_URL") + "/chat/completions");

        assertTrue(client().search("查官网", "切问").contains("切问提供深度检索"));
    }

    @Test
    public void executesFunctionSearchBeforeReturningMaterial() {
        responseBody = functionResponse("websearch", "{\"query\":\"切问 官网 功能\"}").toString();

        String result = client().search("查官网", "切问");

        assertEquals(1, searchRequests.get());
        assertNull(searchAuthorization.get());
        assertTrue(result.contains("切问支持深度检索和资料整理"));
        assertTrue(result.contains("检索来源：\nhttps://example.com/help"));
    }

    @Test
    public void rejectsFunctionSearchWhenExecutionHasNoResults() {
        responseBody = functionResponse("web_search", "{\"query\":\"切问 官网\"}").toString();
        searchBody = "<html><body>请稍后再试</body></html>";

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> client().search("查官网", "切问"));

        assertEquals(1, searchRequests.get());
        assertTrue(error.getMessage().contains("公开搜索没有返回可用资料或来源"));
    }

    @Test
    public void neverExecutesUnrelatedOrMalformedFunctions() {
        JSONObject[] invalid = {
                functionResponse("run_command", "{\"query\":\"切问\"}"),
                functionResponse("websearch", "not-json"),
                functionResponse("websearch", "{\"query\":[\"切问\"]}"),
                functionResponse("websearch", "{\"query\":\"切问\"}")
                        .set("status", "incomplete")
        };
        for (JSONObject response : invalid) {
            responseBody = response.toString();
            assertThrows(IllegalStateException.class, () -> client().search("查官网", "切问"));
        }
        assertEquals(0, searchRequests.get());
    }

    @Test
    public void researchSearchesPubliclyWithoutAskingTheCopyService() {
        String result = client().research("查官网", "切问", queries("切问 官网", "切问 效率工具 功能"));

        assertNull(requestBody.get());
        assertEquals(2, searchRequests.get());
        assertTrue(result.contains("切问支持深度检索和资料整理"));
    }

    @Test
    public void researchUsesConfiguredSearchEndpoint() {
        environment.put("AI_SEARCH_URL", "http://127.0.0.1:" + server.getAddress().getPort() + "/search");

        String result = new AiClient(environment, "").research("查官网", "切问", queries("切问 官网"));

        assertEquals(1, searchRequests.get());
        assertTrue(result.contains("https://example.com/help"));
    }

    @Test
    public void researchUsesNativeSearchOnlyWhenEnabled() {
        environment.put("AI_NATIVE_SEARCH", "true");

        String result = client().research("查官网", "切问", queries("切问 官网"));

        assertEquals("test-model", requestBody.get().getStr("model"));
        assertEquals(0, searchRequests.get());
        assertTrue(result.contains("切问提供深度检索"));
    }

    @Test
    public void usesFallbackModelOnlyWhenRequestedAndConfigured() {
        assertEquals("test-model", client().modelName(true));

        environment.put("AI_FALLBACK_MODEL", "lite-model");
        AiClient client = client();

        assertEquals("test-model", client.modelName(false));
        assertEquals("lite-model", client.modelName(true));
    }

    @Test
    public void requestsJsonModeWhenAsked() {
        client().complete("system", "user", false, true);

        assertEquals("json_object", chatRequestBody.get().getJSONObject("response_format").getStr("type"));
        assertEquals(1, chatRequests.get());
    }

    @Test
    public void retriesWithoutJsonModeWhenServiceRejectsTheParameter() {
        chatRejectsJsonMode = true;

        String content = client().complete("system", "user", false, true);

        assertEquals(2, chatRequests.get());
        assertFalse(chatRequestBody.get().containsKey("response_format"));
        assertTrue(content.contains("标题"));
    }

    @Test
    public void recognizesJsonModeRejectionMessages() {
        assertTrue(AiClient.rejectsJsonMode("response_format is not supported"));
        assertTrue(AiClient.rejectsJsonMode("unsupported parameter: json_object"));
        assertFalse(AiClient.rejectsJsonMode("busy"));
        assertFalse(AiClient.rejectsJsonMode(null));
    }

    /**
     * 推理模型的思维链也算进 max_tokens。原来硬编码 3000，写 200 字短评实测要 1300 到 2500
     * reasoning token，正文经常被挤成空串，报「输出被长度限制截断」——观猹 12-14 因此整天没发出猹评。
     */
    @Test
    public void asksForBudgetThatLeavesRoomForReasoningTokens() {
        client().complete("system", "user", false, true);

        assertTrue("默认预算要给思维链留出空间，实际 " + chatBudgets,
                chatBudgets.get(0) >= 8000);
    }

    @Test
    public void raisesBudgetAndRetriesWhenOutputIsTruncated() {
        // 真实现象：reasoning 吃光预算时正文是空串，只重试一次就必须能拿到正文。
        chatTruncatedTimes.set(1);

        String content = client().complete("system", "user", false, true);

        assertEquals(2, chatRequests.get());
        assertTrue("第一次预算应该小于重试预算：" + chatBudgets,
                chatBudgets.get(1) > chatBudgets.get(0));
        assertTrue(content.contains("标题"));
    }

    @Test
    public void givesUpWithClearMessageWhenStillTruncatedAtCeiling() {
        // 一直截断时不能无限翻倍，也不该把空串当成正文返回。
        chatTruncatedTimes.set(20);

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> client().complete("system", "user", false, true));

        assertTrue(error.getMessage().contains("长度限制截断"));
        assertTrue("重试必须有上限，实际请求 " + chatRequests.get() + " 次", chatRequests.get() <= 3);
    }

    @Test
    public void respectsConfiguredMaxTokens() {
        environment.put("AI_MAX_TOKENS", "12000");

        client().complete("system", "user", false, true);

        assertEquals(12000, chatBudgets.get(0).intValue());
    }

    @Test
    public void fallsBackToDefaultWhenMaxTokensIsNotANumber() {
        environment.put("AI_MAX_TOKENS", "八千");

        client().complete("system", "user", false, true);

        assertEquals(8000, chatBudgets.get(0).intValue());
    }

    private static Set<String> queries(String... values) {
        return new LinkedHashSet<String>(Arrays.asList(values));
    }

    private AiClient client() {
        return new AiClient(environment, "",
                new WebSearchClient("http://127.0.0.1:" + server.getAddress().getPort() + "/search"));
    }

    // ==================== 容错入口 ====================

    /**
     * 容错入口是给「失败就降级」的调用方用的：内容库补货与西门子兜底文案。
     * 它们不能因为一次超时就把异常冒到任务主流程。
     */
    @Test
    public void completeOrNull返回正文并带上指定模型与token上限() {
        chatBody = chatResponse("生成的内容").toString();

        String result = client().completeOrNull(null, "写一段文案", "custom-model", 1234, 5000, "测试");

        assertEquals("生成的内容", result);
        JSONObject body = chatRequestBody.get();
        assertEquals("custom-model", body.getStr("model"));
        assertEquals(1234, body.getInt("max_tokens").intValue());
    }

    @Test
    public void completeOrNull带系统提示时发两条消息() {
        client().completeOrNull("你是技术作者", "写一段", "m", 100, 5000, "测试");

        JSONArray messages = chatRequestBody.get().getJSONArray("messages");
        assertEquals(2, messages.size());
        assertEquals("system", messages.getJSONObject(0).getStr("role"));
        assertEquals("你是技术作者", messages.getJSONObject(0).getStr("content"));
        assertEquals("user", messages.getJSONObject(1).getStr("role"));
    }

    @Test
    public void completeOrNull不给系统提示时只发一条消息() {
        client().completeOrNull(null, "写一段", "m", 100, 5000, "测试");

        JSONArray messages = chatRequestBody.get().getJSONArray("messages");
        assertEquals("没有系统提示就不该凭空加一条空消息", 1, messages.size());
        assertEquals("user", messages.getJSONObject(0).getStr("role"));
    }

    @Test
    public void completeOrNull在服务报错时返回null而不是抛异常() {
        chatBody = JSONUtil.createObj()
                .set("error", JSONUtil.createObj().set("message", "额度不足")).toString();

        assertNull("调用方要靠 null 走降级，不能抛", client().completeOrNull(null, "x", "m", 100, 5000, "测试"));
    }

    @Test
    public void completeOrNull在模型没给正文时返回null() {
        chatBody = JSONUtil.createObj().set("choices", JSONUtil.createArray()).toString();

        assertNull(client().completeOrNull(null, "x", "m", 100, 5000, "测试"));
    }

    @Test
    public void completeOrNull在未配置时直接返回null() {
        AiClient empty = new AiClient(new HashMap<String, String>(), "");

        assertNull(empty.completeOrNull(null, "x", "m", 100, 5000, "测试"));
    }

    @Test
    public void completeOrNull在模型名为空时返回null() {
        assertNull(client().completeOrNull(null, "x", "", 100, 5000, "测试"));
    }

    @Test
    public void completeOrNull连不上服务时返回null() {
        environment.put("AI_BASE_URL", "http://127.0.0.1:1/v1");

        assertNull(client().completeOrNull(null, "x", "m", 100, 2000, "测试"));
    }

    /** 布尔重载用于「主模型 / 备用模型」这一层，未配置备用模型时回落主模型。 */
    @Test
    public void completeOrNull布尔重载按fallback切换模型() {
        environment.put("AI_FALLBACK_MODEL", "backup-model");

        client().completeOrNull(null, "x", true, 100, 5000, "测试");
        assertEquals("backup-model", chatRequestBody.get().getStr("model"));

        client().completeOrNull(null, "x", false, 100, 5000, "测试");
        assertEquals("test-model", chatRequestBody.get().getStr("model"));
    }

    /**
     * 预算传 0 表示「用统一配置」，不能回落到曾经写死的 2000。
     * 推理模型的思维链也计入 max_tokens，2000 比实测需要的 1300 到 2500 还紧，
     * 正文会被挤成空串，而这里只会静默返回 null 去降级，日志看不出是被截断。
     */
    @Test
    public void completeOrNull零预算时继承统一配置() {
        chatBody = chatResponse("正文").toString();

        assertEquals("正文", client().completeOrNull(null, "x", "m", 0, 5000, "测试"));
        assertEquals(8000, chatBudgets.get(0).intValue());
    }

    @Test
    public void completeOrNull零预算时也认AI_MAX_TOKENS() {
        environment.put("AI_MAX_TOKENS", "12000");
        chatBody = chatResponse("正文").toString();

        client().completeOrNull(null, "x", "m", 0, 5000, "测试");

        assertEquals(12000, chatBudgets.get(0).intValue());
    }

    @Test
    public void completeOrNull命中截断时翻倍重试() {
        chatTruncatedTimes.set(1);

        String content = client().completeOrNull(null, "x", "m", 0, 5000, "测试");

        assertTrue("应当重试后拿到正文，实际 " + content, content != null && content.contains("标题"));
        assertEquals(2, chatRequests.get());
        assertTrue("第一次预算应小于重试预算：" + chatBudgets,
                chatBudgets.get(1) > chatBudgets.get(0));
    }

    @Test
    public void completeOrNull截断到上限后放弃并返回null() {
        chatTruncatedTimes.set(20);
        AiClient client = client();

        assertNull(client.completeOrNull(null, "x", "m", 0, 5000, "测试"));
        assertTrue("重试必须有上限，实际请求 " + chatRequests.get() + " 次", chatRequests.get() <= 3);
    }

    private static JSONObject functionResponse(String name, String arguments) {
        return JSONUtil.createObj().set("status", "completed").set("output", JSONUtil.createArray()
                .put(JSONUtil.createObj().set("type", "function_call").set("status", "completed")
                        .set("name", name).set("arguments", arguments)));
    }

    /** chat/completions 的成功响应，content 就是模型返回的那段文本。 */
    private static JSONObject chatResponse(String content) {
        return JSONUtil.createObj().set("choices", JSONUtil.createArray().put(JSONUtil.createObj()
                .set("finish_reason", "stop")
                .set("message", JSONUtil.createObj().set("content", content))));
    }

    /** 思维链把 max_tokens 吃光时的响应：正文空串、finish_reason=length。 */
    private static String truncationResponse() {
        return JSONUtil.createObj().set("choices", JSONUtil.createArray().put(JSONUtil.createObj()
                .set("finish_reason", "length")
                .set("message", JSONUtil.createObj().set("content", "")))).toString();
    }

    private static JSONObject searchResponse(boolean withSearch, boolean withSources, boolean withCitation) {
        JSONArray output = JSONUtil.createArray();
        output.add(JSONUtil.createObj().set("type", "reasoning")
                .set("content", JSONUtil.createArray().put(JSONUtil.createObj()
                        .set("type", "reasoning_text").set("text", "内部推理"))));
        if (withSearch) {
            JSONObject action = JSONUtil.createObj().set("type", "search");
            if (withSources) {
                action.set("sources", JSONUtil.createArray().put(JSONUtil.createObj()
                        .set("type", "url").set("url", "https://example.com/help")));
            }
            output.add(JSONUtil.createObj().set("type", "web_search_call")
                    .set("status", "completed").set("action", action));
        }
        JSONObject text = JSONUtil.createObj().set("type", "output_text").set("text", "切问提供深度检索。");
        if (withCitation) {
            text.set("annotations", JSONUtil.createArray().put(JSONUtil.createObj()
                    .set("type", "url_citation").set("url", "https://example.com/help")));
        }
        output.add(JSONUtil.createObj().set("type", "message").set("content", JSONUtil.createArray().put(text)));
        return JSONUtil.createObj().set("status", "completed").set("output", output);
    }

    @Test
    public void smallBudgetGetsOnlyOneExpansionOnBothPaths() {
        environment.put("AI_MAX_TOKENS", "2000");
        chatTruncatedTimes.set(20);
        assertThrows(IllegalStateException.class, () -> client().complete("s", "u", false, true));
        assertNull(client().completeOrNull("s", "u", false, 0, 5000, "test"));
        assertEquals(java.util.List.of(2000, 4000, 2000, 4000), chatBudgets);
    }

    @Test
    public void truncationRetryUsesOnlyRemainingTime() {
        chatTruncatedTimes.set(1);
        chatDelayMs = 700;
        assertNull(client().completeOrNull("s", "u", false, 0, 1100, "test"));
        assertEquals(2, chatRequests.get());
    }
}
