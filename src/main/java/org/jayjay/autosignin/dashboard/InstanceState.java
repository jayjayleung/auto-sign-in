package org.jayjay.autosignin.dashboard;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import org.jayjay.autosignin.history.RunHistory;
import org.jayjay.autosignin.history.RunState;
import org.jayjay.autosignin.state.SiteStatus;
import org.jayjay.autosignin.state.StatusWriter;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 单个实例的状态聚合。
 * <p>
 * 只读，不写任何文件；也刻意不回显配置值与会话令牌。
 * <p>
 * 站点状态一律来自 {@code state/status/<site>.json} 快照——这个类不再认识
 * 任何一个站点的私有文件名、字段名或业务阈值。改站点状态结构时不需要动这里。
 */
final class InstanceState {

    /** 详情页默认展示站点快照的原始结构，前端按 schema 渲染。 */
    private final String name;
    private final Path dir;
    private final ConfigMatrix config;
    private final int staleHours;

    InstanceState(String name, Path dir, ConfigMatrix config) {
        this(name, dir, config, DashboardState.DEFAULT_STALE_HOURS);
    }

    InstanceState(String name, Path dir, ConfigMatrix config, int staleHours) {
        this.name = name;
        this.dir = dir;
        this.config = config;
        this.staleHours = staleHours > 0 ? staleHours : DashboardState.DEFAULT_STALE_HOURS;
    }

    String name() {
        return name;
    }

    Path dir() {
        return dir;
    }

    /**
     * 概要：列表页和概览卡只需要的字段，不含日志内容和历史明细。
     * 分开返回是必要的，详情页要读的东西比一行摘要重得多。
     */
    JSONObject summary() {
        JSONObject json = new JSONObject();
        json.set("name", name);
        if (dir == null || !Files.isDirectory(dir)) {
            json.set("available", false);
            json.set("reason", "状态目录不存在");
            return json;
        }
        json.set("available", true);
        JSONArray sites = sites();
        JSONObject lastRun = lastRun();
        json.set("sites", sites);
        // 全部站点都按配置关闭时，实例显示「已关闭」而不是灰色「未知」。
        boolean enabled = enabled(sites);
        json.set("enabled", enabled);
        json.set("level", overallLevel(sites));
        json.set("problems", problems(sites));
        json.set("lastRun", lastRun);
        json.set("exceptionCount", lastRun.getInt("exceptionCount", 0));
        boolean today = ranToday(lastRun);
        json.set("ranToday", today);
        // 「还没到点 / 正在跑 / 真漏了」：只看运行记录区分不出来，
        // 以前这三者一律显示成「今日未跑」，每天凌晨到跑完都在误报。
        json.set("runState", runState(today, lastRun));
        return json;
    }

    /**
     * 详情：在概要基础上补配置矩阵、最近若干条历史与日志尾部。
     * 站点明细已经在 {@link #sites()} 里，不再单独拼装。
     */
    JSONObject detail(int historyLimit, int logLimit, int logTailLines) {
        JSONObject json = summary();
        if (!json.getBool("available", false)) {
            return json;
        }
        json.set("config", config == null ? new ConfigMatrix(null).of(name) : config.of(name));
        json.set("history", history(0, historyLimit));
        json.set("logs", logs(logLimit, logTailLines));
        return json;
    }

    // ==================== 站点快照 ====================

    /**
     * 读出全部可用的站点快照。
     * <p>
     * 文件名即站点标识，由 {@link StatusWriter} 的写入方决定；
     * 这里只做「有哪些文件就读哪些」，不预设站点清单，
     * 所以新增站点只要开始写快照，页面自动能看到。
     */
    JSONArray sites() {
        JSONArray array = new JSONArray();
        Path statusDir = StatusWriter.directory(dir);
        if (statusDir == null || !Files.isDirectory(statusDir)) {
            return array;
        }
        List<Path> files = new ArrayList<Path>();
        try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(statusDir, "*.json")) {
            for (Path file : stream) {
                if (Files.isRegularFile(file)) {
                    files.add(file);
                }
            }
        } catch (Exception e) {
            return array;
        }
        // 按文件名排序，保证页面顺序稳定（不随文件系统返回顺序跳动）。
        java.util.Collections.sort(files, java.util.Comparator.comparing(
                path -> path.getFileName().toString()));

        for (Path file : files) {
            String site = StrUtil.removeSuffix(file.getFileName().toString(), ".json");
            SiteStatus.Parsed parsed = StatusWriter.read(dir, site);
            array.add(parsed.ok() ? statusJson(site, parsed.status()) : unavailableJson(site, parsed.error()));
        }
        return array;
    }

    /**
     * 把快照原样交给前端：字段名就是契约，页面按 schema 渲染。
     * <p>
     * 这里手工搬运而不是把实体序列化后塞进去，是为了让「看板认识的字段」
     * 集中在 {@link SiteStatus} 一处，不会因为改了实体而悄悄漏字段。
     */
    private static JSONObject statusJson(String site, SiteStatus status) {
        JSONObject json = new JSONObject();
        json.set("site", site);
        json.set("available", true);
        json.set("schema", SiteStatus.SCHEMA);
        json.set("title", status.title());
        json.set("updatedAt", RunHistory.displayTime(status.updatedAt()));
        json.set("level", status.level().name());
        json.set("applied", status.applied());
        json.set("headline", status.headline());
        json.set("problems", new JSONArray(status.problems()));
        json.set("cards", status.toJson().getJSONArray("cards"));
        return json;
    }

    /** 读不出来要如实说，不能当成「没问题」。 */
    private static JSONObject unavailableJson(String site, String reason) {
        JSONObject json = new JSONObject();
        json.set("site", site);
        json.set("available", false);
        json.set("reason", reason);
        json.set("level", SiteStatus.Level.MUTE.name());
        // 读不出来时按「参与」处理：未知状态不该被静默排除出健康度。
        json.set("applied", true);
        json.set("problems", new JSONArray());
        json.set("cards", new JSONArray());
        return json;
    }

    /** 至少有一个站点真的执行了，才算这个实例「开着」。 */
    private static boolean enabled(JSONArray sites) {
        if (sites.isEmpty()) {
            // 一个快照都没有时不能判定为「已关闭」，交给 level 的 MUTE 表达未知。
            return true;
        }
        for (int index = 0; index < sites.size(); index++) {
            if (sites.getJSONObject(index).getBool("applied", true)) {
                return true;
            }
        }
        return false;
    }

    /** 整体等级取最严重的那个站点；一个快照都没有时是「未知」而不是「正常」。 */
    private static String overallLevel(JSONArray sites) {
        if (sites.isEmpty()) {
            // 没有快照说明这个实例还没跑过新版，不能显示成「正常」。
            return SiteStatus.Level.MUTE.name();
        }
        boolean applied = false;
        SiteStatus.Level worst = SiteStatus.Level.OK;
        for (int index = 0; index < sites.size(); index++) {
            JSONObject site = sites.getJSONObject(index);
            if (!site.getBool("applied", true)) {
                // 按配置关闭的站点不参与取最坏值：它是主动选择，不该把实例拉灰。
                continue;
            }
            applied = true;
            SiteStatus.Level level = SiteStatus.Level.parse(site.getStr("level"));
            if (level != null && severity(level) > severity(worst)) {
                worst = level;
            }
        }
        // 所有站点都关了：既不是正常也不是未知，用 MUTE 表达「不适用」。
        return applied ? worst.name() : SiteStatus.Level.MUTE.name();
    }

    /** 严重程度排序，用于取最坏值。MUTE 比 OK 高一级：状态未知不该被当成正常。 */
    private static int severity(SiteStatus.Level level) {
        if (level == SiteStatus.Level.BAD) {
            return 3;
        }
        if (level == SiteStatus.Level.WARN) {
            return 2;
        }
        return level == SiteStatus.Level.MUTE ? 1 : 0;
    }

    /** 汇总各站点上报的问题描述。 */
    private static JSONArray problems(JSONArray sites) {
        JSONArray array = new JSONArray();
        for (int index = 0; index < sites.size(); index++) {
            JSONObject site = sites.getJSONObject(index);
            if (!site.getBool("available", false)) {
                array.add(site.getStr("site") + " 状态不可读");
                continue;
            }
            JSONArray items = site.getJSONArray("problems");
            if (items == null) {
                continue;
            }
            for (int item = 0; item < items.size(); item++) {
                array.add(items.getStr(item));
            }
        }
        return array;
    }

    /** 今天跑过没有：优先看运行记录，其次看任一站点快照的 headline。 */
    private boolean ranToday(JSONObject lastRun) {
        return lastRun.getBool("isToday", false);
    }

    /**
     * 「现在这一轮处于哪种情况」：running / interrupted / done / notDue / missed / unknown。
     * <p>
     * 判定逻辑在 {@link RunState} 里，这里只负责把需要的输入取出来：
     * 状态文件、今天是否有完成记录、上次完成时间。
     */
    private String runState(boolean today, JSONObject lastRun) {
        Instant lastFinished = RunHistory.parseInstant(lastRun.getStr("finishedAtIso"));
        return RunState.classify(RunState.read(dir), today, Instant.now(), staleHours, lastFinished);
    }

    // ==================== 运行记录 ====================

    /** 最近一次运行的摘要；没有记录时只给 hasRecord=false。 */
    JSONObject lastRun() {
        List<JSONObject> records = RunHistory.read(dir, 1);
        JSONObject json = new JSONObject();
        if (records.isEmpty()) {
            json.set("hasRecord", false);
            return json;
        }
        return runSummary(records.get(0));
    }

    /**
     * 分页取历史，跳过 offset 条后取 limit 条。
     * <p>
     * 返回的是列表行摘要而不是原始记录：详情页表格只用时间、耗时、异常数与站点名，
     * 原始记录里的 {@code console} 和 {@code sections} 加起来占了这条接口九成体积。
     * 需要完整内容的点进单条运行详情走 {@code /api/runs/{instance}/{file}}。
     */
    JSONArray history(int offset, int limit) {
        JSONArray array = new JSONArray();
        List<String> names = RunHistory.list(dir);
        for (int index = Math.max(0, offset); index < names.size() && array.size() < limit; index++) {
            JSONObject record = RunHistory.readOne(dir, names.get(index));
            if (record != null) {
                array.add(runSummary(record));
            }
        }
        return array;
    }

    /** 把一条记录压成列表行需要的字段，避免列表页拖着整份 console 走。 */
    JSONObject runSummary(JSONObject record) {
        JSONObject json = new JSONObject();
        json.set("file", record.getStr("file"));
        json.set("instance", name);
        json.set("startedAt", RunHistory.displayTime(record.getStr("startedAt")));
        json.set("finishedAt", RunHistory.displayTime(record.getStr("finishedAt")));
        // 原始 ISO 时间：页面算「距今多久」时不能被展示用的格式化文本影响。
        json.set("finishedAtIso", StrUtil.nullToEmpty(record.getStr("finishedAt")));
        json.set("durationSeconds", record.getLong("durationSeconds", 0L));
        json.set("exceptionCount", record.getInt("exceptionCount", 0));
        JSONArray sections = record.getJSONArray("sections");
        json.set("sectionCount", sections == null ? 0 : sections.size());
        JSONArray titles = new JSONArray();
        if (sections != null) {
            for (int index = 0; index < sections.size(); index++) {
                titles.add(sections.getJSONObject(index).getStr("title"));
            }
        }
        json.set("sectionTitles", titles);
        json.set("hasRecord", true);
        // 按「结束时间」判断今天：定时任务可能跨零点，按开始时间算会让刚跑完的记录显示成昨天。
        json.set("isToday", RunHistory.isToday(record.getStr("finishedAt")));
        return json;
    }

    // ==================== 日志 ====================

    JSONArray logs(int limit, int tailLines) {
        JSONArray array = new JSONArray();
        Path logDir = dir == null ? null : dir.resolve(RunHistory.LOG_DIR_NAME);
        if (logDir == null || !Files.isDirectory(logDir)) {
            return array;
        }
        List<Path> files = new ArrayList<Path>();
        try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(logDir, "*.log")) {
            for (Path file : stream) {
                if (Files.isRegularFile(file)) {
                    files.add(file);
                }
            }
        } catch (Exception e) {
            return array;
        }
        java.util.Collections.sort(files, java.util.Comparator.comparing(
                (Path path) -> path.getFileName().toString()).reversed());
        for (Path file : files) {
            if (array.size() >= limit) {
                break;
            }
            array.add(new JSONObject()
                    .set("file", file.getFileName().toString())
                    .set("updatedAt", StateFiles.modifiedText(file))
                    .set("sizeBytes", StateFiles.size(file))
                    .set("tail", LogTail.read(file, tailLines)));
        }
        return array;
    }
}
