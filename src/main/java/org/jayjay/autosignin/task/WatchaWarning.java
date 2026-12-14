package org.jayjay.autosignin.task;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import org.jayjay.autosignin.state.StateStore;
import org.jayjay.autosignin.util.Clock;

import java.io.File;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 观猹的站内警告：审核判定「疑似 AI 生成、缺少真实使用体验」，内容被折叠，再犯封 7 天。
 * <p>
 * 为什么必须单独记一份，而不是等提交被拒：
 * <ul>
 *   <li><b>警告是提前给的</b>——站点在站内通知里明说「再次违规，账号将被封禁 7 天」，
 *       2026-12-03 21:13 就发过，而程序直到 12-04 还在正常发猹评、12-05 才撞到封禁；</li>
 *   <li><b>警告不在接口报错里</b>——它只出现在 {@code /api/v2/notifications}，
 *       不读通知就永远看不见；</li>
 *   <li><b>和处罚、熔断都不是一回事</b>——{@link WatchaRestriction} 是已经封了（带解封时间），
 *       {@link WatchaReviewLedger} 是我们回查推断（可能误判）；这里是站点已经判了但还允许整改。</li>
 * </ul>
 * 收到警告后按站点给出的申诉窗口停写（默认 7 天，与「7 天内发邮件申诉」「再犯封 7 天」同源），
 * 窗口结束才恢复。停写只影响写操作，签到与领奖照常。
 */
public final class WatchaWarning {

    /** 状态文件名，与会话、台账、处罚并列放在站点状态目录下。 */
    public static final String FILE_NAME = "watcha-warning.json";

    /**
     * 警告的认定措辞。命中任意一个就认为站点在说「你的内容被判了」，
     * 避免把奖励到账、任务完成这类普通推送也算进来。
     */
    private static final String[] WARN_MARKS = {
            "疑似 AI 生成", "疑似AI生成", "未符合平台社区规范", "再次违规"
    };

    /**
     * 停写窗口。站点原文是「请在 7 天内发送邮件说明情况」「再次违规，账号将被封禁 7 天」，
     * 两个 7 天都指向同一个观察期，取这个值最保守也最好解释。
     */
    static final int WINDOW_DAYS = 7;

    /** 历史最多留多少条。 */
    static final int MAX_HISTORY = 30;

    private static final DateTimeFormatter TEXT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(Clock.SHANGHAI);

    /** 最近一次警告的时间（站点给的 create_at，不是我们跑任务的时刻）。 */
    private Instant since;
    private Instant recordedUntil;
    /** 警告的原始文案，用来展示与去重。 */
    private String reason = "";
    /** 这条警告对应的站内通知 id，用来判断是不是已经记过。 */
    private String noticeId = "";
    /** 文件存在但读不出来。此时按仍在警告期处理，且不覆盖原文件，等人看过再删。 */
    private boolean unreadable;
    private final List<Record> history = new ArrayList<Record>();

    private WatchaWarning() {
    }

    /** 从文件读；文件不存在返回空记录（没有警告）。 */
    public static WatchaWarning read(File file) {
        WatchaWarning warning = new WatchaWarning();
        if (file == null || WatchaState.missing(file.toPath())) {
            return warning;
        }
        try {
            JSONObject json = WatchaState.read(file.toPath());
            warning.since = parseInstant(json.getStr("since"));
            warning.reason = StrUtil.nullToEmpty(json.getStr("reason"));
            warning.noticeId = StrUtil.nullToEmpty(json.getStr("notice_id"));
            warning.recordedUntil = parseInstant(json.getStr("until"));
            if (warning.since == null || (json.containsKey("until") && warning.recordedUntil == null)) {
                throw new IllegalArgumentException("缺少有效的停写时间");
            }
            JSONArray array = json.getJSONArray("history");
            if (array != null) {
                for (int index = 0; index < array.size(); index++) {
                    JSONObject item = array.getJSONObject(index);
                    if (item == null) {
                        continue;
                    }
                    warning.history.add(new Record(StrUtil.nullToEmpty(item.getStr("at")),
                            StrUtil.nullToEmpty(item.getStr("notice_id")),
                            StrUtil.nullToEmpty(item.getStr("reason"))));
                }
            }
        } catch (Exception e) {
            // 读不出来就按仍在警告期：拿不准的时候不提交，代价只是少发几天。
            warning.unreadable = true;
            warning.reason = "警告记录读取失败，已按警告期处理";
            System.out.println("[观猹] 警告记录读取失败，按停写处理：" + StrUtil.maxLength(e.getMessage(), 100));
        }
        return warning;
    }

    /**
     * 记一条站内警告。同一通知 id 或更早的警告不会重复记。
     *
     * @param id        站内通知 id
     * @param createdAt 通知时间（站点给的 ISO 时间）
     * @param content   通知正文
     * @return true 表示这是一次新记录
     */
    public boolean record(String id, String createdAt, String content) {
        if (unreadable) {
            return false;
        }
        String text = StrUtil.trimToEmpty(content);
        if (text.isEmpty()) {
            return false;
        }
        Instant at = parseInstant(createdAt);
        if (at == null) {
            // 时间解析不出来就用当前时刻兜底：宁可多停一天，也不要因为格式问题放过警告。
            at = Instant.now();
        }
        String key = StrUtil.nullToEmpty(id).trim();
        // 已经有更新的警告就不回退：补跑历史页时可能先取到旧通知。
        if (since != null && at.isBefore(since)) {
            return false;
        }
        if (since != null && at.equals(since) && key.equals(noticeId)) {
            return false;
        }
        since = at;
        reason = StrUtil.maxLength(text, 240);
        noticeId = key;
        history.add(new Record(at.toString(), key, reason));
        while (history.size() > MAX_HISTORY) {
            history.remove(0);
        }
        return true;
    }

    /** 原子写；文件读不出来时不覆盖（保留现场）。 */
    public void save(File file) {
        if (unreadable || file == null) {
            return;
        }
        JSONObject json = JSONUtil.createObj().set("source", "site").set("kind", "warned");
        if (since != null) {
            json.set("since", since.toString());
            json.set("until", until().toString());
        }
        json.set("notice_id", noticeId).set("reason", reason);
        JSONArray array = new JSONArray();
        for (Record item : history) {
            array.add(JSONUtil.createObj()
                    .set("at", item.at)
                    .set("notice_id", item.noticeId)
                    .set("reason", item.reason));
        }
        json.set("history", array);
        if (StateStore.of(file.toPath().getParent()).writeAtomic(file.toPath(), json.toString()) == null) {
            throw new IllegalStateException("观猹停写记录保存失败");
        }
    }

    /**
     * 现在是否仍在警告观察期内。
     * <p>
     * 窗口从<b>站点发出警告的时刻</b>起算，不是从我们读到的那天起算：
     * 补跑或停跑几天后才读到警告时，不能因此把停写期往后推。
     */
    public boolean active(Instant now) {
        if (unreadable) {
            return true;
        }
        if (since == null) {
            return false;
        }
        Instant at = now == null ? Instant.now() : now;
        return at.isBefore(until());
    }

    /** 是否收到过警告（无论是否已过期）。看板据此决定要不要显示这张卡。 */
    public boolean recorded() {
        return unreadable || since != null;
    }

    public boolean unreadable() {
        return unreadable;
    }

    public Instant since() {
        return since;
    }

    /** 兼容只存 since 的旧记录，已有的较长整改期也不能被缩短。 */
    public Instant until() {
        if (since == null) {
            return null;
        }
        Instant end = since.plus(Duration.ofDays(WINDOW_DAYS));
        return recordedUntil != null && recordedUntil.isAfter(end) ? recordedUntil : end;
    }

    /** 停写结束时间，展示用；没有记录返回空串。 */
    public String untilText() {
        Instant end = until();
        return end == null ? "" : TEXT.format(end);
    }

    /** 收到警告的时间，展示用。 */
    public String sinceText() {
        return since == null ? "" : TEXT.format(since);
    }

    public String reason() {
        return reason;
    }

    public String noticeId() {
        return noticeId;
    }

    public List<Record> history() {
        return Collections.unmodifiableList(history);
    }

    /** 这段站内通知是不是在说「内容被判违规」。 */
    public static boolean isWarning(String content) {
        String text = StrUtil.nullToEmpty(content);
        if (text.isEmpty()) {
            return false;
        }
        for (String mark : WARN_MARKS) {
            if (text.contains(mark)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 从站内通知列表里挑出最新的一条警告；没有返回 null。
     * <p>
     * 只看正文，不看发送者昵称：早期几条警告的发送者字段是空的。
     */
    static JSONObject latestWarning(JSONArray items) {
        if (items == null) {
            return null;
        }
        JSONObject latest = null;
        Instant latestAt = null;
        for (int index = 0; index < items.size(); index++) {
            JSONObject item = items.getJSONObject(index);
            if (item == null) {
                continue;
            }
            JSONObject data = item.getJSONObject("data");
            String content = data == null ? "" : StrUtil.nullToEmpty(data.getStr("content"));
            if (!isWarning(content)) {
                continue;
            }
            Instant at = parseInstant(item.getStr("create_at"));
            if (at == null) {
                at = Instant.EPOCH;
            }
            if (latestAt == null || at.isAfter(latestAt)) {
                latest = item;
                latestAt = at;
            }
        }
        return latest;
    }

    private static Instant parseInstant(String text) {
        if (StrUtil.isBlank(text)) {
            return null;
        }
        try {
            return OffsetDateTime.parse(text.trim()).toInstant();
        } catch (Exception e) {
            return null;
        }
    }

    /** 一条警告历史。只留时间、通知 id 与站点原文，不留任何请求上下文。 */
    static final class Record {
        final String at;
        final String noticeId;
        final String reason;

        Record(String at, String noticeId, String reason) {
            this.at = at;
            this.noticeId = noticeId;
            this.reason = reason;
        }
    }
}
