package org.jayjay.autosignin;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.jayjay.autosignin.entity.SiteResult;
import org.jayjay.autosignin.task.TiDbCheckInTask;
import org.jayjay.autosignin.task.TiDbCheckInTask.Action;
import org.jayjay.autosignin.task.TiDbCheckInTask.Outcome;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 2.0 内置插件入口。每个进程只消费一个受信任调度端送来的账号，不读取整套环境配置。
 * 标准输入以 EOF 分帧。只输出协议字段，历史、锁、超时回收、通知由外层执行器负责。
 */
public final class WorkerApplication {
    private static final String PROTOCOL = "signin/v1";
    private static final int INPUT_LIMIT = 64 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private WorkerApplication() {
    }

    public static void main(String[] args) throws IOException {
        Response response = execute(System.in, TiDbCheckInTask::new);
        System.out.println(JSON.writeValueAsString(response));
        if (response.runId() == null) {
            System.exit(2);
        }
    }

    record Step(String action, String code) {
    }

    record Response(String protocol, String runId, SiteResult status, List<Step> steps) {
        static Response invalid() {
            return new Response(PROTOCOL, null, SiteResult.FAILED, List.of(new Step("input", "INVALID_REQUEST")));
        }
    }

    static Response execute(InputStream input, Function<Map<String, String>, TiDbCheckInTask> factory) {
        String runId;
        String actionName;
        Action action;
        Map<String, String> environment;
        try {
            byte[] bytes = input.readNBytes(INPUT_LIMIT + 1);
            if (bytes.length > INPUT_LIMIT) {
                return Response.invalid();
            }
            JsonNode job = JSON.readTree(bytes);
            requireFields(job, "protocol", "runId", "siteId", "actions", "config", "credentials");
            runId = text(job, "runId");
            JsonNode actions = job.path("actions");
            if (!PROTOCOL.equals(text(job, "protocol")) || !"tidb".equals(text(job, "siteId"))
                    || !runId.matches("[a-zA-Z0-9_-]{1,80}") || !actions.isArray() || actions.size() != 1) {
                return Response.invalid();
            }
            actionName = actions.get(0).asText();
            action = switch (actionName) {
                case "verify" -> Action.VERIFY;
                case "checkin" -> Action.CHECKIN;
                default -> throw new IllegalArgumentException();
            };
            environment = credentials(job.get("config"), job.get("credentials"));
        } catch (IOException | IllegalArgumentException e) {
            // 解析异常可能包含输入原文。
            return Response.invalid();
        }

        Outcome outcome = factory.apply(environment).execute(action);
        SiteResult status = switch (outcome) {
            case VERIFIED, ALREADY_CHECKED_IN, CHECKED_IN -> SiteResult.OK;
            case AUTH_FAILED, REQUEST_FAILED, INVALID_CONFIG, IDENTITY_UNAVAILABLE, UNCONFIRMED -> SiteResult.FAILED;
        };
        return new Response(PROTOCOL, runId, status, List.of(new Step(actionName, outcome.name())));
    }

    private static Map<String, String> credentials(JsonNode config, JsonNode secrets) {
        requireFields(config, "loginMode");
        String mode = text(config, "loginMode");
        return switch (mode) {
            case "password" -> {
                requireFields(secrets, "username", "password");
                yield Map.of("TIDB_LOGIN_MODE", mode, "TIDB_USERNAME", text(secrets, "username"),
                        "TIDB_PASSWORD", text(secrets, "password"));
            }
            case "cookie" -> {
                requireFields(secrets, "cookie");
                yield Map.of("TIDB_LOGIN_MODE", mode, "TIDB_COOKIE", text(secrets, "cookie"));
            }
            default -> throw new IllegalArgumentException();
        };
    }

    private static void requireFields(JsonNode object, String... fields) {
        if (!object.isObject() || object.size() != fields.length) {
            throw new IllegalArgumentException();
        }
        for (String field : fields) {
            if (!object.hasNonNull(field)) {
                throw new IllegalArgumentException();
            }
        }
    }

    private static String text(JsonNode object, String key) {
        String value = object.path(key).textValue();
        if (value == null || value.isBlank() || value.contains("\r") || value.contains("\n")) {
            throw new IllegalArgumentException();
        }
        return value;
    }
}
