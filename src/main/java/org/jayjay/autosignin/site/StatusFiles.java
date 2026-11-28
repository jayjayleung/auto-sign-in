package org.jayjay.autosignin.site;

import cn.hutool.core.util.StrUtil;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 站点状态读取的公共工具。
 * <p>
 * 每个站点都在自己 {@code state} 目录下留了一些标记文件（当天是否已跑、连败计数等），
 * 这些文件的名称与格式原本只被看板认识，现在改为站点自己读、自己算，
 * 汇总成一个 {@link org.jayjay.autosignin.state.SiteStatus} 交给看板。
 * <p>
 * 这里的读法一律「读不出来就当没有」，与各站点原本的容错行为一致：
 * 状态文件缺失只是少一个数字，不该让签到或看板失败。
 */
final class StatusFiles {

    static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TIME_TEXT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private StatusFiles() {
    }

    /** 当前时间，截到秒，带上海时区偏移。快照里的时间统一用这个格式。 */
    static String now() {
        // 用 OffsetDateTime 而不是 ZonedDateTime：后者 toString 会带上 [Asia/Shanghai]，
        // RunHistory.displayTime 解析不了就原样返回，页面上会显示成一长串。
        return java.time.OffsetDateTime.now(SHANGHAI).withNano(0).toString();
    }

    static String today() {
        return LocalDate.now(SHANGHAI).toString();
    }

    /** 毫秒时间戳转展示文本；非法返回空串。 */
    static String time(long millis) {
        if (millis <= 0) {
            return "";
        }
        return TIME_TEXT.format(java.time.Instant.ofEpochMilli(millis).atZone(SHANGHAI));
    }

    /** 按前缀找最新的那个文件；目录不存在或没有匹配返回 null。 */
    static Path latest(Path dir, String prefix) {
        if (dir == null || StrUtil.isBlank(prefix)) {
            return null;
        }
        Path latest = null;
        try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(dir, prefix + "*")) {
            for (Path file : stream) {
                if (!Files.isRegularFile(file)) {
                    continue;
                }
                if (latest == null || modifiedMillis(file) > modifiedMillis(latest)) {
                    latest = file;
                }
            }
        } catch (Exception e) {
            return null;
        }
        return latest;
    }

    /** 读同名前缀里最新文件的第一个非空行；没有返回空串。 */
    static String latestContent(Path dir, String prefix) {
        Path file = latest(dir, prefix);
        if (file == null) {
            return "";
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (StrUtil.isNotBlank(line)) {
                    return line.trim();
                }
            }
        } catch (Exception e) {
            return "";
        }
        return "";
    }

    /** 非空行数；文件不存在返回 -1（区分「没有文件」与「文件为空」）。 */
    static int countLines(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return -1;
        }
        int count = 0;
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (StrUtil.isNotBlank(line)) {
                    count++;
                }
            }
        } catch (Exception e) {
            return -1;
        }
        return count;
    }

    static long modifiedMillis(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (Exception e) {
            return 0L;
        }
    }

    /** 读整数；缺失或非法返回 null，便于页面上显示「—」而不是 0。 */
    static Integer integer(String text) {
        if (StrUtil.isBlank(text)) {
            return null;
        }
        try {
            return Integer.valueOf(text.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 解析 JSON 对象；失败返回空 Map。 */
    static Map<String, Object> jsonObject(Path file) {
        Map<String, Object> empty = new LinkedHashMap<String, Object>();
        if (file == null || !Files.isRegularFile(file)) {
            return empty;
        }
        try {
            String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            cn.hutool.json.JSONObject json = cn.hutool.json.JSONUtil.parseObj(text);
            return json == null ? empty : new LinkedHashMap<String, Object>(json);
        } catch (Exception e) {
            return empty;
        }
    }

    /** 把一组「标签 → 值」转成卡片字段，值为空时给「—」。 */
    static List<org.jayjay.autosignin.state.SiteStatus.Field> fields(
            List<String> labels, List<String> values) {
        List<org.jayjay.autosignin.state.SiteStatus.Field> result = new ArrayList<>();
        for (int index = 0; index < labels.size() && index < values.size(); index++) {
            String value = StrUtil.isBlank(values.get(index)) ? "—" : values.get(index);
            result.add(org.jayjay.autosignin.state.SiteStatus.Field.of(labels.get(index), value));
        }
        return result;
    }
}
