package org.jayjay.autosignin.task;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import org.jayjay.autosignin.state.StateStore;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * 站点会话的落地缓存。
 * <p>
 * 站点把令牌放在 localStorage 的 {@code watcha.accessToken} 和 {@code watcha.refreshToken}，
 * 前端平时就是拿 refresh_token 换新 access_token，而不是每天重新输密码。
 * 这里照做：先复用 access_token，过期了用 refresh_token 换，两条都不行才真的登录。
 * 登录是整套流程里唯一会把密码送到服务端、也最容易被 449 拦下来的动作，能不登就不登。
 */
final class WatchaSession {

    private final String accessToken;
    private final String refreshToken;
    private final long savedAt;

    private WatchaSession(String accessToken, String refreshToken, long savedAt) {
        this.accessToken = accessToken == null ? "" : accessToken;
        this.refreshToken = refreshToken == null ? "" : refreshToken;
        this.savedAt = savedAt;
    }

    static WatchaSession load(File file) {
        if (file == null || !file.isFile()) {
            return empty();
        }
        try {
            JSONObject json = JSONUtil.parseObj(StateStore.readText(file.toPath()));
            return new WatchaSession(json.getStr("access_token"), json.getStr("refresh_token"),
                    json.getLong("saved_at", 0L));
        } catch (Exception e) {
            return empty();
        }
    }

    static WatchaSession empty() {
        return new WatchaSession("", "", 0L);
    }

    void save(File file) {
        if (StrUtil.isBlank(accessToken) && StrUtil.isBlank(refreshToken)) {
            return;
        }
        try {
            JSONObject json = JSONUtil.createObj()
                    .set("access_token", accessToken)
                    .set("refresh_token", refreshToken)
                    .set("saved_at", System.currentTimeMillis());
            // 会话文件等于密码：写到一半被 kill 会让下次登录拿到坏 JSON 而误判为「无会话」。
            // 用 secret 版写入：原子改名之外还要把权限收成 0600，
            // 否则默认 umask 会建出 0644，同机任何用户都能读到 refresh_token。
            StateStore.of(file.toPath().getParent()).writeAtomicSecret(file.toPath(), json.toString());
        } catch (Exception e) {
            System.out.println("[观猹] 会话写入失败：" + StrUtil.maxLength(e.getMessage(), 100));
        }
    }

    String accessToken() {
        return accessToken;
    }

    String refreshToken() {
        return refreshToken;
    }

    boolean hasAccess() {
        return StrUtil.isNotBlank(accessToken);
    }

    boolean hasRefresh() {
        return StrUtil.isNotBlank(refreshToken);
    }

    /** 会话存了多久，日志里用。 */
    long ageHours() {
        return savedAt <= 0 ? -1 : (System.currentTimeMillis() - savedAt) / 3600000L;
    }

    /**
     * 只读 JWT 的 {@code exp}（秒），用来判断令牌还能用多久。本地解码，不校验签名也不发请求。
     * <p>
     * 站点给的 access_token 只有 15 分钟（实测 iat→exp 恰好 900 秒），而猹评的随机延迟
     * 最长 25 分钟，提交前必须先看这个值决定要不要换令牌。
     *
     * @return 过期时间（秒）；不是三段式 JWT 或解不出来返回 -1，由调用方交给服务端裁定
     */
    static long expiresAt(String token) {
        if (StrUtil.isBlank(token)) {
            return -1;
        }
        String[] segments = token.trim().split("\\.");
        if (segments.length < 2) {
            return -1;
        }
        try {
            byte[] payload = java.util.Base64.getUrlDecoder().decode(pad(segments[1]));
            Integer exp = JSONUtil.parseObj(new String(payload, StandardCharsets.UTF_8)).getInt("exp");
            return exp == null ? -1 : exp;
        } catch (Exception e) {
            return -1;
        }
    }

    /** Base64url 解码要求长度补齐；JWT 段本身不带 padding。 */
    private static String pad(String segment) {
        int remainder = segment.length() % 4;
        return remainder == 0 ? segment : segment + "====".substring(remainder);
    }

    static WatchaSession of(String accessToken, String refreshToken) {
        return new WatchaSession(accessToken, refreshToken, System.currentTimeMillis());
    }
}
