package org.jayjay.autosignin.history;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import org.jayjay.autosignin.config.Options;
import org.jayjay.autosignin.state.StateStore;
import org.jayjay.autosignin.util.Clock;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;

/**
 * 「这一轮现在是什么状态」的落盘记录。
 * <p>
 * 运行记录只在跑完之后才有，所以只看它无法区分下面三件事：
 * 还没到点、正在跑、今天该跑却没跑。以前看板把三者一律显示成「今日未跑」，
 * 于是每天从零点到跑完的那半小时都在误报，正在跑的那 26 分钟也一样。
 * <p>
 * 这里在开跑时写一份 {@code run-state.json}、跑完再写一次，页面据此判断。
 * 写失败只打日志：它是观测数据，坏掉不该影响签到。
 */
public final class RunState {

    /** 状态文件名，落在实例自己的 state 目录下。 */
    public static final String FILE_NAME = "run-state.json";

    /** 计划时间取自哪个环境变量；entrypoint.sh 里也是同一个键。 */
    public static final String SCHEDULE_KEY = "CRON_SCHEDULE";

    /**
     * 「正在跑」的判定上限（小时）。
     * <p>
     * 一轮实测约 22 分钟，单站超时上限 25 分钟。留到 3 小时是为了覆盖
     * 站点整体变慢的情况；超过这个时间仍标着 running，说明上次被 kill 了，
     * 必须显示成「上次未正常结束」而不是一直转圈。
     */
    public static final Duration RUNNING_LIMIT = Duration.ofHours(3);

    /** 过了计划时间多久还没开始，才算真的漏了。 */
    public static final Duration GRACE = Duration.ofMinutes(60);

    private RunState() {
    }

    /** 状态文件路径；{@code stateDir} 为空时返回 null。 */
    public static Path file(Path stateDir) {
        return stateDir == null ? null : stateDir.resolve(FILE_NAME);
    }

    /**
     * 开跑时标成「正在跑」。
     * <p>
     * 顺手把计划时间抄进来：它是判断「还没到点」的唯一依据，而看板容器读不到
     * 签到容器的环境变量。解析不出来就留空，页面退回按「上次完成时间」推断。
     */
    public static void markRunning(Path stateDir, Instant startedAt) {
        JSONObject json = new JSONObject();
        json.set("running", true);
        json.set("startedAt", iso(startedAt));
        String schedule = StrUtil.trimToEmpty(Options.fromEnvironment().text(SCHEDULE_KEY, null));
        if (!schedule.isEmpty()) {
            json.set("schedule", schedule);
        }
        StateStore.of(stateDir).writeAtomic(file(stateDir), json.toString());
    }

    /** 跑完（或放弃等待）后清掉标记。失败同样只打日志。 */
    public static void markFinished(Path stateDir, Instant finishedAt) {
        JSONObject json = new JSONObject();
        json.set("running", false);
        json.set("finishedAt", iso(finishedAt));
        StateStore.of(stateDir).writeAtomic(file(stateDir), json.toString());
    }

    /** 读状态文件；不存在或读不出来返回空对象，由调用方按「没有信息」处理。 */
    public static JSONObject read(Path stateDir) {
        Path file = file(stateDir);
        if (file == null || !Files.isRegularFile(file)) {
            return new JSONObject();
        }
        try {
            return JSONUtil.parseObj(StateStore.readText(file));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /**
     * 综合运行记录与状态文件得出「现在处于哪种情况」。
     * <p>
     * 返回值就是页面直接渲染的枚举名，判定顺序固定：
     * 正在跑 → 上次没正常结束 → 今天已完成 → 还没到点 → 漏跑。
     *
     * @param state           {@link #read(Path)} 的结果
     * @param hasToday        今天是否已有完成的运行记录
     * @param now             当前时间
     * @param staleHours      没有计划时间时，距上次完成多少小时算漏跑的兜底阈值
     * @param lastFinishedAt  上次完成时间；没有记录时为 null
     * @return running / interrupted / done / notDue / missed / unknown
     */
    public static String classify(JSONObject state, boolean hasToday, Instant now,
                                  int staleHours, Instant lastFinishedAt) {
        if (state != null && state.getBool("running", false)) {
            Instant startedAt = parseInstant(state.getStr("startedAt"));
            if (startedAt != null && Duration.between(startedAt, now).compareTo(RUNNING_LIMIT) <= 0) {
                return "running";
            }
            // 标着在跑却早就超时：上次大概率被 kill 或容器重建了。
            return "interrupted";
        }
        if (hasToday) {
            return "done";
        }
        LocalDateTime today = now.atZone(Clock.SHANGHAI).toLocalDateTime();
        LocalTime planned = plannedToday(state == null ? null : state.getStr("schedule"));
        if (planned != null) {
            // 有计划时间时以它为准：还没到点就不该报「没跑」。宽限期可能跨零点，用绝对时间比较。
            // 宽限末尾那一分钟仍算「等待」：宁可晚一分钟提醒，也不要多报一次漏跑。
            ZonedDateTime deadline = ZonedDateTime.of(today.toLocalDate(), planned, Clock.SHANGHAI)
                    .plus(GRACE);
            return now.atZone(Clock.SHANGHAI).isAfter(deadline) ? "missed" : "notDue";
        }
        // 没有计划时间（老版本没写过 run-state，或 CRON_SCHEDULE 不是标准五段式）：
        // 退回「距上次完成多久」。没有历史记录时不判定遗漏，避免新部署立刻标红。
        if (lastFinishedAt == null) {
            return "unknown";
        }
        long hours = Duration.between(lastFinishedAt, now).toHours();
        return hours >= Math.max(1, staleHours) ? "missed" : "notDue";
    }

    /**
     * 解析五段式 cron 的「分 时」两段，返回今天的计划时间。
     * <p>
     * 只认固定值：{@code *}、区间、步长这些写法在签到场景没意义，遇到就返回 null
     * 让调用方退回兜底判断，而不是猜一个时间点出来。
     */
    static LocalTime plannedToday(String schedule) {
        if (StrUtil.isBlank(schedule)) {
            return null;
        }
        String[] parts = schedule.trim().split("\\s+");
        if (parts.length != 5) {
            // 只认标准五段式：两段、六段之类是别的调度语法，不能按 cron 猜。
            return null;
        }
        try {
            int minute = Integer.parseInt(parts[0].trim());
            int hour = Integer.parseInt(parts[1].trim());
            if (minute < 0 || minute > 59 || hour < 0 || hour > 23) {
                return null;
            }
            return LocalTime.of(hour, minute);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 统一用上海时区记时间，跨时区查看不会错位。 */
    static String iso(Instant instant) {
        return instant.atZone(Clock.SHANGHAI).toOffsetDateTime()
                .truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString();
    }

    /** 解析落盘的 ISO 时间；格式不对返回 null。 */
    static Instant parseInstant(String text) {
        if (StrUtil.isBlank(text)) {
            return null;
        }
        try {
            return OffsetDateTime.parse(text.trim()).toInstant();
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
