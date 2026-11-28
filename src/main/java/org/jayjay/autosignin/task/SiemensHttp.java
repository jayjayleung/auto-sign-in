package org.jayjay.autosignin.task;

import cn.hutool.core.util.StrUtil;
import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;

import java.util.Map;

/**
 * 西门子的 HTTP 通道：发请求、手动跟随重定向、维护会话 Cookie。
 * <p>
 * 从 {@link SiemensCheckInTask} 抽出来，原因是它有一段完整自洽的职责：
 * <ol>
 *   <li>请求装配（UA、关闭全局 Cookie、超时、自定义头）；</li>
 *   <li>重定向自己跟：站点会 302 到不同子域，跟着跳才能拿到真实的 Location 与 Set-Cookie；</li>
 *   <li>把响应的 Set-Cookie 收进会话容器，后续请求自动带上。</li>
 * </ol>
 * <p>
 * 抽出来之后动作类可以只依赖 {@code SiemensHttp}，不必持有整个任务对象；
 * 内容生成等纯逻辑也不必再绕经任务才能发请求。
 */
final class SiemensHttp {

    /** 单次请求超时。 */
    static final int TIMEOUT_MILLIS = 30000;
    /** 跟随重定向的上限，站点偶尔会连跳几次才能到目标页。 */
    private static final int MAX_REDIRECTS = 10;

    private final SiemensCookieJar cookies;
    private final String userAgent;

    SiemensHttp(SiemensCookieJar cookies, String userAgent) {
        this.cookies = cookies;
        this.userAgent = userAgent;
    }

    SiemensCookieJar cookies() {
        return cookies;
    }

    HttpResult get(String url) {
        return exchange("GET", url, null, null, null, TIMEOUT_MILLIS);
    }

    /** 带自定义头的 GET：评论区等接口需要 Referer 指回帖子详情页。 */
    HttpResult get(String url, Map<String, String> headers) {
        return exchange("GET", url, null, null, headers, TIMEOUT_MILLIS);
    }

    HttpResult post(String url, String body, Map<String, String> headers) {
        return exchange("POST", url, body, "application/x-www-form-urlencoded", headers, TIMEOUT_MILLIS);
    }

    HttpResult post(String url, String body, String contentType,
                    Map<String, String> headers, int timeoutMillis) {
        return exchange("POST", url, body, contentType, headers, timeoutMillis);
    }

    /**
     * 手动跟随重定向直到拿到最终页面。
     * <p>
     * 不用 {@code setFollowRedirects(true)}：跟随过程中每一跳的 Set-Cookie 都要收下，
     * 而 Hutool 自己跟随时拿不到中间响应。超过上限返回 null，调用方按「页面取不到」处理。
     */
    Page follow(String url) {
        String current = url;
        for (int i = 0; i < MAX_REDIRECTS; i++) {
            HttpResult result = get(current);
            if (result.status >= 300 && result.status < 400 && StrUtil.isNotBlank(result.location)) {
                current = resolveUrl(current, result.location.trim());
                continue;
            }
            return new Page(current, result.body);
        }
        return null;
    }

    private HttpResult exchange(String method, String url, String body, String contentType,
                                Map<String, String> headers, int timeoutMillis) {
        HttpRequest request = "POST".equals(method) ? HttpRequest.post(url) : HttpRequest.get(url);
        // cookie("") 关闭 Hutool 全局 Cookie，避免把别的站点会话带进来；本通道自己维护 Cookie。
        request.cookie(StrUtil.blankToDefault(cookies.headerFor(url), ""))
                .setFollowRedirects(false)
                .timeout(timeoutMillis)
                .header("User-Agent", userAgent);
        if (headers != null) {
            request.headerMap(headers, true);
        }
        if (body != null) {
            request.body(body);
        }
        if (contentType != null) {
            request.contentType(contentType);
        }
        // try-with-resources：HttpResponse 持有底层连接，Hutool 默认不复用连接池，
        // 不关就是每次请求泄漏一个 socket。这里读完状态/正文/Location 后立即关闭，
        // HttpResult 里保存的是已读出的值，关闭不影响使用。
        try (HttpResponse response = request.execute()) {
            cookies.store(url, response);
            return new HttpResult(response.getStatus(), response.body(), response.header("Location"));
        }
    }

    /** 一次请求的结果。 */
    static class HttpResult {
        final int status;
        final String body;
        final String location;

        HttpResult(int status, String body, String location) {
            this.status = status;
            this.body = body;
            this.location = location;
        }
    }

    /** 跟随重定向之后的最终页面。 */
    static class Page {
        final String url;
        final String body;

        Page(String url, String body) {
            this.url = url;
            this.body = body;
        }
    }

    /** 把相对 Location 解析成绝对地址。 */
    static String resolveUrl(String current, String location) {
        return java.net.URI.create(current).resolve(location).toString();
    }

    /** 取 URL 的 scheme + host（带端口），用来拼跨子域的绝对地址。 */
    static String origin(String url) {
        java.net.URI uri = java.net.URI.create(url);
        if (uri.getPort() < 0) {
            return uri.getScheme() + "://" + uri.getHost();
        }
        return uri.getScheme() + "://" + uri.getHost() + ":" + uri.getPort();
    }
}
