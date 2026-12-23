package org.jayjay.autosignin.task;

import cn.hutool.core.util.StrUtil;
import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;
import org.jayjay.autosignin.config.Options;
import org.jayjay.autosignin.entity.MessageBlock;
import org.jayjay.autosignin.entity.MessageLine;
import org.jayjay.autosignin.entity.NotificationSection;

import java.net.HttpCookie;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Data
@EqualsAndHashCode(callSuper = true)
public class TiDbCheckInTask extends CheckInTask {

    static final String LOGIN_MODE_PASSWORD = "password";
    static final String LOGIN_MODE_COOKIE = "cookie";

//    String loginUrl = "https://accounts.pingcap.cn/api/login/password";
    String loginUrl = "https://pingkai.cn/accounts/api/login/password";
    String checkInUrl = "https://pingkai.cn/accounts/api/points/daily-checkin";
    String userUrl = "https://pingkai.cn/accounts/api/me";
    String pointsUrl = "https://pingkai.cn/accounts/api/points/me";
    String redirectTo = "https://pingkai.cn/tidbcommunity/member";
    /** 服务端在会话失效时返回的 detail，用于把失败转成可直接处理的提示。 */
    static final String AUTH_FAILED_DETAIL = "Authentication credentials were not provided.";
    @ToString.Exclude
    private final Map<String, String> environment;
    /** 本次是否走 Cookie 模式，决定会话失效时给出哪种处理建议。 */
    private boolean cookieMode;

    public TiDbCheckInTask() {
        this(Options.fromEnvironment().asMap());
    }

    public TiDbCheckInTask(Map<String, String> environment) {
        this.environment = Map.copyOf(environment);
    }

    public enum Action { VERIFY, CHECKIN }

    /** 仅向独立执行入口返回机器可读的结论，不转发站点原文和账号信息。 */
    public enum Outcome {
        VERIFIED, CHECKED_IN, ALREADY_CHECKED_IN, INVALID_CONFIG, AUTH_FAILED,
        IDENTITY_UNAVAILABLE, REQUEST_FAILED, UNCONFIRMED
    }

    @Override
    public NotificationSection buildNotificationSection() {
        return new NotificationSection("TiDB 签到", messageBlocks);
    }

    @Override
    public CheckInTask run() {
        execute(Action.CHECKIN, false);
        return this;
    }

    /** 新入口在写操作之前要求确认登录态。旧入口保留原有的整轮通知行为。 */
    public Outcome execute(Action action) {
        return execute(Objects.requireNonNull(action), true);
    }

    private Outcome execute(Action action, boolean singleAccount) {
        try {
            String mode = loginMode(environment);
            if (mode == null) {
                System.err.println("[TiDB] TIDB_LOGIN_MODE 仅支持 password 或 cookie");
                addMessage("TiDB 签到失败，请查看日志");
                markFailed();
                return Outcome.INVALID_CONFIG;
            }
            cookieMode = LOGIN_MODE_COOKIE.equals(mode);
            Session session = cookieMode ? cookieSession(singleAccount) : login();
            if (session == null) {
                return enabled && !cookieMode ? Outcome.AUTH_FAILED : Outcome.INVALID_CONFIG;
            }
            String username = readUsername(session);
            if (singleAccount && StrUtil.isBlank(username)) {
                markFailed();
                return Outcome.IDENTITY_UNAVAILABLE;
            }
            if (action == Action.VERIFY) {
                return Outcome.VERIFIED;
            }
            if (username != null) {
                addMessage("用户名：", username);
            }
            readPoints(session);
            requireRunning();
            try {
                return submit(session);
            } catch (Exception e) {
                // 请求可能已到达站点，交给调度端核对，不能直接重试。
                markFailed();
                addMessage("TiDB 签到结果待核实");
                return Outcome.UNCONFIRMED;
            }
        } catch (Exception e) {
            System.err.println("[TiDB] 请求异常 " + e.getClass().getSimpleName());
            addMessage("TiDB 签到失败，请查看日志");
            markFailed();
            return Outcome.REQUEST_FAILED;
        }
    }

    private record Session(List<HttpCookie> cookies, String csrfToken) {
        @Override
        public String toString() {
            return "TiDB session [redacted]";
        }
    }

    private Session login() {
        String tidbUsername = environment.get("TIDB_USERNAME");
        String tidbPassword = environment.get("TIDB_PASSWORD");
        if (StrUtil.isBlank(tidbUsername) || StrUtil.isBlank(tidbPassword)) {
            enabled = false;
            markSkipped();
            return null;
        }
        JSONObject bodyJson = JSONUtil.createObj();
        bodyJson.set("identifier", tidbUsername);
        bodyJson.set("password", tidbPassword);
        bodyJson.set("redirect_to", redirectTo);
        // try-with-resources：响应持有底层连接，不关会在长时间运行时耗尽连接池。
        try (HttpResponse loginRes = HttpRequest.post(loginUrl).headerMap(headers(), true)
                .disableCookie()
                .body(bodyJson.toString())
                .execute()) {
            if (!loginRes.isOk() || StrUtil.isBlank(loginRes.getCookieValue("csrftoken"))) {
                System.err.println("[TiDB] 登录失败，HTTP " + loginRes.getStatus());
                addMessage("TiDB 签到失败，请查看日志");
                markFailed();
                return null;
            }
            return new Session(loginRes.getCookies(), loginRes.getCookieValue("csrftoken"));
        }
    }

    private Session cookieSession(boolean strict) {
        String cookieHeader = environment.get("TIDB_COOKIE");
        if (StrUtil.isBlank(cookieHeader)) {
            enabled = false;
            markSkipped();
            return null;
        }
        List<HttpCookie> cookies = parseCookies(cookieHeader);
        String csrfToken = cookieValue(cookies, "csrftoken");
        if (StrUtil.isBlank(csrfToken) || (strict && StrUtil.isBlank(cookieValue(cookies, "ssid")))) {
            System.err.println("[TiDB] Cookie 字段不完整");
            addMessage("TiDB 签到失败，请查看日志");
            markFailed();
            return null;
        }
        return new Session(cookies, csrfToken);
    }

    private String readUsername(Session session) {
        try (HttpResponse meRes = HttpRequest.get(userUrl).disableCookie().cookie(session.cookies())
                .headerMap(checkInHeaders(), true)
                .header("x-csrftoken", session.csrfToken()).execute()) {
            if (meRes.isOk()) {
                JSONObject userBody = toJSON(meRes.body());
                JSONObject data = userBody == null ? null : userBody.getJSONObject("data");
                if (data != null && data.get("username") instanceof String name) {
                    return name;
                }
            }
        }
        return null;
    }

    private void readPoints(Session session) {
        try (HttpResponse pointRes = HttpRequest.get(pointsUrl).disableCookie().cookie(session.cookies())
                .headerMap(checkInHeaders(), true).execute()) {
            if (pointRes.isOk()) {
                JSONObject pointBody = toJSON(pointRes.body());
                JSONObject data = pointBody == null ? null : pointBody.getJSONObject("data");
                if (data != null) {
                    addMessage("当前积分：", data.getStr("current_points"));
                }
            }
        }
    }

    private Outcome submit(Session session) {
        Map<String, String> checkInHeaders = checkInHeaders();
        checkInHeaders.put("x-csrftoken", session.csrfToken());
        // try-with-resources 包住整段：中间有 return，离开块时自动关闭响应。
        try (HttpResponse checkInRes = HttpRequest.post(checkInUrl)
                .disableCookie()
                .cookie(session.cookies())
                .headerMap(checkInHeaders, true)
                .execute()) {
            JSONObject checkInBody = toJSON(checkInRes.body());
            String detail = checkInBody == null ? "" : checkInBody.getStr("detail");
            if (isSessionExpired(checkInRes.getStatus(), detail)) {
                // 会话失效是真的失败：看板不能显示「正常」而正文写着「签到失败」。
                // 以前这里只 addMessage + return，result 仍是 OK，于是同一份快照里
                // headline 说「正常」、卡片说「Cookie 已失效」，自相矛盾。
                addMessage(buildSessionExpiredBlock());
                markFailed();
                return Outcome.AUTH_FAILED;
            }
            JSONObject data = checkInBody == null ? null : checkInBody.getJSONObject("data");
            String message = StrUtil.trimToEmpty(detail);
            boolean already = message.contains("今日已签到") || message.contains("今天已签到")
                    || message.contains("今天已经签到") || message.contains("今日已经签到")
                    || "已签到".equals(message);
            boolean success = "签到成功".equals(message) || "成功".equals(message)
                    || (message.isEmpty() && data != null && data.getInt("points") != null);
            if ((!checkInRes.isOk() && !(already && (checkInRes.getStatus() == 400 || checkInRes.getStatus() == 409)))
                    || (!success && !already)) {
                markFailed();
                addMessage("签到失败：HTTP " + checkInRes.getStatus() + "，"
                        + StrUtil.maxLength(StrUtil.blankToDefault(message, "无有效签到结果"), 120));
                // 已发出写请求。即使是 2xx，缺少可识别的业务回执也不能视为可重试的失败。
                int status = checkInRes.getStatus();
                boolean rejected = status >= 400 && status < 500 && status != 408 && checkInBody != null;
                return rejected ? Outcome.REQUEST_FAILED : Outcome.UNCONFIRMED;
            }
            addMessage("签到结果：", StrUtil.blankToDefault(detail, "签到成功"));
            if (data != null && data.containsKey("points")) {
                MessageLine points = new MessageLine()
                        .append("本次获得 ", data.getStr("points"), " 积分");
                if (data.containsKey("tomorrow_points")) {
                    points.append("，明日签到可获得 ", data.getStr("tomorrow_points"), " 积分");
                }
                addMessage(points);
            }
            return already ? Outcome.ALREADY_CHECKED_IN : Outcome.CHECKED_IN;
        }
    }

    /**
     * 会话失效有两种表现：接口返回 401 并带英文 detail，或被网关/WAF 拦成 403 非 JSON 响应，
     * 两者都说明当前 Cookie 不再被服务端认可，需要人工换新 Cookie。
     */
    static boolean isSessionExpired(int status, String detail) {
        return AUTH_FAILED_DETAIL.equals(detail) || status == 401 || status == 403;
    }

    /**
     * 会话失效时把原始英文错误换成可直接处理的中文提示，并区分 Cookie 与账号密码两种模式。
     */
    private MessageBlock buildSessionExpiredBlock() {
        if (cookieMode) {
            return new MessageBlock()
                    .addLine(new MessageLine().appendBold("签到失败：Cookie 已失效"))
                    .addLine("原因：服务端返回未提供登录凭证，说明 cookie 里的会话已被清除。")
                    .addLine("处理：浏览器重新登录 pingkai.cn 抓取 Cookie，覆盖 TIDB_COOKIE")
                    .addLine("要求：必须包含 csrftoken、ssid、uid 三项，之后重启容器");
        }
        return new MessageBlock()
                .addLine(new MessageLine().appendBold("签到失败：登录凭证无效"))
                .addLine("原因：账号密码登录后仍未通过签到鉴权。")
                .addLine("处理：确认 TIDB_USERNAME / TIDB_PASSWORD 正确，或改用 cookie 模式");
    }

    static String loginMode(Map<String, String> environment) {
        if (environment == null) {
            return LOGIN_MODE_PASSWORD;
        }
        String mode = environment.get("TIDB_LOGIN_MODE");
        if (StrUtil.isBlank(mode)) {
            return LOGIN_MODE_PASSWORD;
        }
        String normalized = mode.trim().toLowerCase();
        if (LOGIN_MODE_PASSWORD.equals(normalized) || LOGIN_MODE_COOKIE.equals(normalized)) {
            return normalized;
        }
        return null;
    }

    static List<HttpCookie> parseCookies(String cookieHeader) {
        List<HttpCookie> cookies = new ArrayList<>();
        if (StrUtil.isBlank(cookieHeader)) {
            return cookies;
        }
        for (String part : cookieHeader.split(";")) {
            String item = part.trim();
            int separator = item.indexOf('=');
            if (separator <= 0) {
                continue;
            }
            String name = item.substring(0, separator).trim();
            String value = item.substring(separator + 1).trim();
            if (StrUtil.isNotBlank(name)) {
                HttpCookie cookie = new HttpCookie(name, value);
                // 版本 0 按浏览器 Cookie 头原样发送，避免给值加上引号。
                cookie.setVersion(0);
                cookies.add(cookie);
            }
        }
        return cookies;
    }

    private static String cookieValue(List<HttpCookie> cookies, String name) {
        for (HttpCookie cookie : cookies) {
            if (name.equals(cookie.getName())) {
                return cookie.getValue();
            }
        }
        return null;
    }

    public Map<String, String> headers() {
        Map<String, String> headers = commonHeaders();
        headers.put("Origin", "https://pingkai.cn");
        return headers;
    }

    public Map<String, String> checkInHeaders() {
        Map<String, String> headers = commonHeaders();
        headers.put("Origin", "https://pingkai.cn");
        headers.put("Referer", "https://pingkai.cn/tidbcommunity/member");
        return headers;
    }

}
