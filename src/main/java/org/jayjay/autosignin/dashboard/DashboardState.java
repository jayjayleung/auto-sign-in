package org.jayjay.autosignin.dashboard;

import org.jayjay.autosignin.util.Clock;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import org.jayjay.autosignin.history.RunHistory;
import org.jayjay.autosignin.state.SiteStatus;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 看板的数据入口：把多个实例的只读聚合拼成各页面需要的形状。
 * <p>
 * 每个页面只要自己那一份数据，所以按用途分成多个方法，
 * 而不是一次返回一个大 JSON——实例变多以后全量下发会成为瓶颈。
 */
public final class DashboardState {

    /**
     * 快照过期阈值默认值（小时）。
     * <p>
     * 与 {@code StaleRunCheck} 的 STALE_CHECK_HOURS 保持一致：签到每天跑一次，
     * 快照超过一天多没更新才是真的出了问题。取 26 是为了覆盖「9:11 启动、
     * 最长约一小时」的运行波动。
     */
    public static final int DEFAULT_STALE_HOURS = 26;

    private final Path stateRoot;
    private final List<String> instances;
    private final ConfigMatrix config;
    private final int staleHours;

    public DashboardState(Path stateRoot, List<String> instances, Path configDir) {
        this(stateRoot, instances, configDir, Collections.<org.jayjay.autosignin.config.OptionSpec>emptyList());
    }

    /**
     * @param specs 站点声明的配置项元数据，由入口注入；看板自己不认识任何键名。
     */
    public DashboardState(Path stateRoot, List<String> instances, Path configDir,
                          List<org.jayjay.autosignin.config.OptionSpec> specs) {
        this(stateRoot, instances, configDir, specs, DEFAULT_STALE_HOURS);
    }

    /**
     * @param staleHours 快照多久没更新算「可能已过期」。
     *                   <p>
     *                   以前前端把这数字硬编码成 12 小时，而签到是每天一次，
     *                   于是每天固定误报 12 小时，还与 StaleRunCheck 的 26 小时互相矛盾。
     *                   现在由入口按 STALE_CHECK_HOURS 的同一个口径注入。
     */
    public DashboardState(Path stateRoot, List<String> instances, Path configDir,
                          List<org.jayjay.autosignin.config.OptionSpec> specs, int staleHours) {
        this.stateRoot = stateRoot;
        this.instances = instances == null ? new ArrayList<String>() : instances;
        this.config = new ConfigMatrix(configDir, specs);
        this.staleHours = staleHours > 0 ? staleHours : DEFAULT_STALE_HOURS;
    }

    /** 空状态：配置缺失时供降级模式使用，不读任何目录。 */
    public static DashboardState empty() {
        return new DashboardState(null, Collections.<String>emptyList(), null);
    }

    /** 实例名列表，顺序即页面上的顺序。 */
    List<String> instanceNames() {
        return Collections.unmodifiableList(instances);
    }

    /** 按名字取实例；名字不在白名单里返回 null，避免用路径穿出 state 目录。 */
    InstanceState instance(String name) {
        if (name == null || !instances.contains(name)) {
            return null;
        }
        Path dir = stateRoot == null ? null : stateRoot.resolve(name);
        return new InstanceState(name, dir, config, staleHours);
    }

    /**
     * 概览页：实例摘要列表 + 汇总计数。
     * <p>
     * 不再单独拼一份「互评闭环」：站点相关的统计都在各自的快照卡片里，
     * 汇总只做计数，不认识任何站点。
     */
    JSONObject overview() {
        JSONObject root = new JSONObject();
        root.set("generatedAt", RunHistory.displayTime(Instant.now().toString()));
        root.set("today", LocalDate.now(Clock.SHANGHAI).toString());
        // 前端用它判断站点快照是否过期，避免再维护一份硬编码阈值。
        root.set("staleHours", staleHours);
        JSONArray list = new JSONArray();
        int ranToday = 0;
        int withTodayRecord = 0;
        int exceptions = 0;
        int warn = 0;
        int bad = 0;
        int unavailable = 0;
        for (String name : instances) {
            JSONObject summary = instance(name).summary();
            list.add(summary);
            if (summary.getBool("ranToday", false)) {
                ranToday++;
            }
            JSONObject lastRun = summary.getJSONObject("lastRun");
            if (lastRun != null && lastRun.getBool("isToday", false)) {
                withTodayRecord++;
                exceptions += lastRun.getInt("exceptionCount", 0);
            }
            String level = summary.getStr("level", "MUTE");
            if (SiteStatus.Level.BAD.name().equals(level)) {
                bad++;
            } else if (SiteStatus.Level.WARN.name().equals(level)) {
                warn++;
            }
            if (!summary.getBool("available", false)) {
                unavailable++;
            }
        }
        root.set("instances", list);
        root.set("totals", new JSONObject()
                .set("instances", instances.size())
                .set("ranToday", ranToday)
                .set("withTodayRecord", withTodayRecord)
                .set("exceptions", exceptions)
                .set("warn", warn)
                .set("bad", bad)
                .set("unavailable", unavailable));
        return root;
    }

    /** 实例列表页：只有一行摘要，不含详情页的重字段。 */
    JSONObject instanceList() {
        JSONArray list = new JSONArray();
        for (String name : instances) {
            list.add(instance(name).summary());
        }
        return new JSONObject().set("instances", list).set("total", list.size()).set("staleHours", staleHours);
    }

    /** 实例详情页；实例名不合法时返回 null。 */
    JSONObject instanceDetail(String name, int historyLimit, int logLimit, int logTailLines) {
        InstanceState state = instance(name);
        JSONObject detail = state == null ? null : state.detail(historyLimit, logLimit, logTailLines);
        if (detail != null) {
            // 详情页也要显示站点卡片，过期阈值同样得跟着口径走。
            detail.set("staleHours", staleHours);
        }
        return detail;
    }

    /**
     * 运行历史列表页：跨实例汇总，按时间倒序，支持「只看失败」和按实例筛选。
     * <p>
     * 先只看文件名（便宜）算出顺序，命中当前页范围才解析文件内容，
     * 否则翻到第 3 页也要把所有记录读一遍。
     */
    JSONObject runs(int offset, int limit, boolean onlyFailed, String instanceFilter) {
        List<String> targets = StrUtil.isBlank(instanceFilter) || "all".equals(instanceFilter)
                ? instances : Collections.singletonList(instanceFilter);

        List<Row> all = new ArrayList<Row>();
        for (String name : targets) {
            InstanceState state = instance(name);
            if (state == null) {
                continue;
            }
            for (String file : RunHistory.list(state.dir())) {
                all.add(new Row(name, file));
            }
        }
        // 文件名是 yyyy-MM-ddTHH-mm-ss，倒序即时间倒序；同一秒的多实例按名字稳定排序。
        Collections.sort(all, (left, right) -> {
            int byFile = right.file.compareTo(left.file);
            return byFile != 0 ? byFile : left.instance.compareTo(right.instance);
        });

        int safeLimit = Math.max(1, limit);
        JSONArray rows = new JSONArray();
        int skipped = 0;
        for (Row row : all) {
            if (rows.size() >= safeLimit) {
                break;
            }
            InstanceState state = instance(row.instance);
            JSONObject record = RunHistory.readOne(state.dir(), row.file);
            if (record == null) {
                continue;
            }
            JSONObject summary = state.runSummary(record);
            if (onlyFailed && summary.getInt("exceptionCount", 0) == 0) {
                continue;
            }
            if (skipped < Math.max(0, offset)) {
                skipped++;
                continue;
            }
            rows.add(summary);
        }
        return new JSONObject()
                .set("runs", rows)
                .set("offset", Math.max(0, offset))
                .set("limit", safeLimit)
                .set("onlyFailed", onlyFailed)
                .set("instance", StrUtil.blankToDefault(instanceFilter, "all"))
                .set("returned", rows.size());
    }

    /** 单条运行详情：完整的分组结果；实例或文件不合法时返回 null。 */
    JSONObject run(String instanceName, String file) {
        InstanceState state = instance(instanceName);
        if (state == null) {
            return null;
        }
        JSONObject record = RunHistory.readOne(state.dir(), file);
        if (record == null) {
            return null;
        }
        return new JSONObject()
                .set("instance", instanceName)
                .set("summary", state.runSummary(record))
                .set("sections", record.getJSONArray("sections"))
                .set("console", record.getStr("console"));
    }

    /** 配置页：多实例并排对比。 */
    JSONObject configComparison() {
        return config.compare(instances);
    }



    /** 排序用的中间结构：实例名 + 记录文件名。 */
    private static final class Row {
        private final String instance;
        private final String file;

        private Row(String instance, String file) {
            this.instance = instance;
            this.file = file;
        }
    }
}
