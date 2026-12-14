package org.jayjay.autosignin.task;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import org.jayjay.autosignin.state.StateStore;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;

/** 会话和浏览器始终按账号隔离。升级时只读旧版的停写记录，不复用归属不明的凭据。 */
public final class WatchaState {
    private final Path root;
    private final Path directory;

    public WatchaState(Path root, Map<String, String> environment) {
        String override = environment == null ? null : environment.get(WatchaCheckInTask.STATE_DIR_KEY);
        this.root = StrUtil.isBlank(override) ? root : Path.of(override.trim());
        String account = environment == null ? "" : environment.get("WATCHA_USERNAME");
        directory = this.root == null || StrUtil.isBlank(account) ? this.root
                : this.root.resolve("watcha").resolve(StateStore.accountKey(account));
    }

    public Path directory() {
        return directory;
    }

    public Path safety(String name) {
        if (directory == null) {
            return null;
        }
        Path scoped = directory.resolve(name);
        Path legacy = root.resolve(name);
        return missing(scoped) && !missing(legacy) ? legacy : scoped;
    }

    public static boolean missing(Path file) {
        return file == null || Files.notExists(file, LinkOption.NOFOLLOW_LINKS);
    }

    static JSONObject read(Path path) {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("安全记录不是普通文件或无法访问");
        }
        String raw = StateStore.readText(path).trim();
        if (!raw.startsWith("{") || !raw.endsWith("}")) {
            throw new IllegalArgumentException("安全记录不完整");
        }
        return JSONUtil.parseObj(raw);
    }

    public static JSONObject ledgerData(Path path) {
        JSONObject data = read(path);
        if (!(data.get("strikes") instanceof Integer strikes) || strikes < 0
                || !(data.get("published") instanceof JSONArray entries)) {
            throw new IllegalArgumentException("台账缺少有效的 strikes 或 published");
        }
        if (data.containsKey("paused_since")) {
            LocalDate.parse(data.getStr("paused_since"));
        }
        if (data.containsKey("pending")) {
            if (!(data.get("pending") instanceof JSONObject pending) || !validProduct(pending)) {
                throw new IllegalArgumentException("待核对记录无效");
            }
            Instant.parse(pending.getStr("created_at"));
        }
        for (Object value : entries) {
            if (!(value instanceof JSONObject item) || !(item.get("id") instanceof Number id)
                    || !(id instanceof Integer || id instanceof Long) || id.longValue() <= 0 || !validProduct(item)
                    || (item.containsKey("gone") && !(item.get("gone") instanceof Boolean))) {
                throw new IllegalArgumentException("猹评记录无效");
            }
            Instant.parse(item.getStr("created_at"));
        }
        return data;
    }

    private static boolean validProduct(JSONObject item) {
        return item.get("product_id") instanceof Integer id && id > 0;
    }
}
