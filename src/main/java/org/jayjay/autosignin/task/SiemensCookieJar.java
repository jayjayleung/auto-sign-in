package org.jayjay.autosignin.task;

import cn.hutool.core.util.StrUtil;
import cn.hutool.http.HttpResponse;
import org.jayjay.autosignin.state.StateStore;

import java.net.HttpCookie;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 西门子的会话 Cookie 容器。
 * <p>
 * 从 {@link SiemensCheckInTask} 拆出来，原因是它是一段完整自洽的逻辑：
 * 解析 {@code Set-Cookie}、按 domain/path/secure 匹配、去重覆盖、落盘复用。
 * 与被拆出去时唯一的耦合是「写哪个文件」，所以 {@link #save} 改成接收路径，
 * 不再自己去猜状态目录。
 * <p>
 * 不用 Hutool 的全局 Cookie：那个是进程级共享的，会把别站点的会话带进来，
 * 而且容器里多账号并发跑时互相污染。
 */
final class SiemensCookieJar {

    private final List<StoredCookie> cookies = new ArrayList<>();

    void store(String requestUrl, HttpResponse response) {
        if (response == null || response.headers() == null) {
            return;
        }
        for (Map.Entry<String, List<String>> entry : response.headers().entrySet()) {
            if (entry.getKey() != null && "set-cookie".equalsIgnoreCase(entry.getKey())
                    && entry.getValue() != null) {
                for (String header : entry.getValue()) {
                    store(requestUrl, header);
                }
            }
        }
    }

    void store(String requestUrl, String setCookie) {
        if (StrUtil.isBlank(setCookie)) {
            return;
        }
        List<HttpCookie> parsed;
        try {
            parsed = HttpCookie.parse(setCookie);
        } catch (IllegalArgumentException e) {
            return;
        }
        String host = hostOf(requestUrl);
        for (HttpCookie cookie : parsed) {
            if (StrUtil.isBlank(cookie.getName())) {
                continue;
            }
            if (cookie.getMaxAge() == 0) {
                // Max-Age=0 是服务端的删除指令，不是一条新 cookie。
                remove(cookie.getName(), host);
                continue;
            }
            StoredCookie stored = new StoredCookie();
            stored.name = cookie.getName();
            stored.value = cookie.getValue() == null ? "" : cookie.getValue();
            if (StrUtil.isBlank(cookie.getDomain())) {
                stored.domain = host;
                stored.hostOnly = true;
            } else {
                stored.domain = stripDot(cookie.getDomain().toLowerCase());
                stored.hostOnly = false;
            }
            stored.path = StrUtil.blankToDefault(cookie.getPath(), "/");
            stored.secure = cookie.getSecure();
            replace(stored);
        }
    }

    /** 拼出该 URL 可用的 Cookie 请求头；没有匹配时返回空串。 */
    String headerFor(String url) {
        StringBuilder header = new StringBuilder();
        for (StoredCookie cookie : cookies) {
            if (!matches(cookie, url)) {
                continue;
            }
            if (header.length() > 0) {
                header.append("; ");
            }
            header.append(cookie.name).append('=').append(cookie.value);
        }
        return header.toString();
    }

    /** 同名同域同路径的覆盖掉，避免同一个 cookie 在列表里出现多份。 */
    private void replace(StoredCookie stored) {
        Iterator<StoredCookie> iterator = cookies.iterator();
        while (iterator.hasNext()) {
            StoredCookie current = iterator.next();
            if (current.name.equals(stored.name) && current.domain.equals(stored.domain)
                    && current.path.equals(stored.path)) {
                iterator.remove();
            }
        }
        cookies.add(stored);
    }

    private void remove(String name, String host) {
        cookies.removeIf(cookie -> cookie.name.equals(name)
                && (cookie.domain.equals(host) || host.endsWith("." + cookie.domain)));
    }

    /** domain / path / secure 三项匹配，按 RFC 6265 的简化规则。 */
    private static boolean matches(StoredCookie cookie, String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            return false;
        }
        String host = uri.getHost();
        if (host == null) {
            return false;
        }
        host = host.toLowerCase();
        if (cookie.secure && !"https".equalsIgnoreCase(uri.getScheme())) {
            return false;
        }
        if (cookie.hostOnly) {
            if (!host.equals(cookie.domain)) {
                return false;
            }
        } else if (!host.equals(cookie.domain) && !host.endsWith("." + cookie.domain)) {
            return false;
        }
        String path = StrUtil.blankToDefault(uri.getPath(), "/");
        String cookiePath = cookie.path;
        if (cookiePath.endsWith("/")) {
            return path.startsWith(cookiePath);
        }
        return path.equals(cookiePath) || path.startsWith(cookiePath + "/");
    }

    private static String hostOf(String url) {
        String host = URI.create(url).getHost();
        return host == null ? "" : host.toLowerCase();
    }

    private static String stripDot(String domain) {
        return domain.startsWith(".") ? domain.substring(1) : domain;
    }

    /**
     * 把当前 cookie 写到文件，下次运行不必再密码登录。
     * <p>
     * 路径由调用方给：这个类不知道状态目录在哪，也不该知道。
     */
    void save(Path file) {
        StringBuilder text = new StringBuilder();
        for (StoredCookie cookie : cookies) {
            text.append(cookie.name).append('\t')
                    .append(cookie.value).append('\t')
                    .append(cookie.domain).append('\t')
                    .append(cookie.path).append('\t')
                    .append(cookie.hostOnly ? '1' : '0').append('\t')
                    .append(cookie.secure ? '1' : '0')
                    .append('\n');
        }
        StateStore.of(file.getParent()).writeAtomic(file, text.toString());
        restrictPermissions(file);
    }

    /** 文件里是明文会话凭证，尽量只让当前用户可读。 */
    private static void restrictPermissions(Path file) {
        try {
            Set<java.nio.file.attribute.PosixFilePermission> ownerOnly =
                    java.util.EnumSet.of(java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                            java.nio.file.attribute.PosixFilePermission.OWNER_WRITE);
            Files.setPosixFilePermissions(file, ownerOnly);
        } catch (Exception e) {
            // 非 POSIX 文件系统（比如 Windows 本地调试）不支持就算了，不影响功能。
        }
    }

    /** 从文件读回 cookie；文件不存在或没有有效记录时返回 false。 */
    boolean load(Path file) {
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return false;
        }
        List<StoredCookie> restored = new ArrayList<>();
        for (String line : lines) {
            if (StrUtil.isBlank(line)) {
                continue;
            }
            String[] parts = line.split("\t", -1);
            if (parts.length < 6) {
                continue;
            }
            StoredCookie cookie = new StoredCookie();
            cookie.name = parts[0];
            cookie.value = parts[1];
            cookie.domain = parts[2];
            cookie.path = parts[3];
            cookie.hostOnly = "1".equals(parts[4]);
            cookie.secure = "1".equals(parts[5]);
            if (StrUtil.isNotBlank(cookie.name)) {
                restored.add(cookie);
            }
        }
        if (restored.isEmpty()) {
            return false;
        }
        cookies.clear();
        cookies.addAll(restored);
        return true;
    }

    void clear() {
        cookies.clear();
    }

    /** 一条 cookie。字段都是包级可见，序列化与匹配逻辑都在同一个类里。 */
    private static final class StoredCookie {
        private String name;
        private String value;
        private String domain;
        private String path;
        private boolean hostOnly;
        private boolean secure;
    }
}
