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
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 观猹的站点处罚记录：监猹委给出的限期禁言。
 * <p>
 * 和 {@link WatchaReviewLedger} 的 strikes 是两件不同的事，必须分开记：
 * <ul>
 *   <li><b>strikes 是我们的推断</b>——回查发现猹评不见了就记一次，可能误判，
 *       所以有「一条都没查到就当接口异常」的合理性检查；</li>
 *   <li><b>这里是站点的明确判定</b>——响应里直接写着「你已被监猹委封禁，解封时间 …」，
 *       带了结束时间，没有推断成分；</li>
 *   <li><b>恢复机制相反</b>——strikes 要满 7 天或人工删台账才清零；
 *       站点禁言到期自己解除，我们这边什么都不用做。混用会让解封后本地多停几天，
 *       或者反过来把一次站点处罚算成两次违规、提前熔断。</li>
 * </ul>
 * 判定顺序固定为「站点处罚 → 台账熔断 → 节奏模型」：站点已经说停手了，
 * 再去挑产品、调 AI、等随机延迟纯属白费，反复撞门还可能加重处罚。
 * <p>
 * 文件读不出来时按「仍在禁言」处理（fail-closed），与台账的容错方向一致：
 * 拿不准就不要提交。
 */
public final class WatchaRestriction {

    /** 状态文件名，和会话、台账并列放在站点状态目录下。 */
    public static final String FILE_NAME = "watcha-restriction.json";
    /** 处罚来源：目前只有站点自己给出的。 */
    public static final String SOURCE_SITE = "site";
    /** 处罚种类：限期禁言。封号是登录就失败，不会走到这里。 */
    public static final String KIND_MUTED = "muted";

    /**
     * 解封时间解析不出来时停多久。
     * <p>
     * 不无限期停写：站点改文案、换格式都会让解析失败，那时候停满一天再试一次即可，
     * 不能因为一次解析失败就把猹评永久关掉。
     */
    private static final Duration FALLBACK_WINDOW = Duration.ofHours(24);

    /** 历史最多留多少条。 */
    static final int MAX_HISTORY = 30;

    /**
     * 站点处罚的措辞。命中任意一个才认为「这是站点在说处罚」，
     * 避免把普通报错（比如「帖子已被删除」）误判成禁言。
     */
    private static final String[] MUTE_MARKS = {
            "解封时间", "监猹委", "已被封禁", "被封禁", "禁言"
    };

    /**
     * 从提示里抠出解封时间。站点写的是 {@code 解封时间 2026-12-11 19:09:52}，
     * 冒号可有可无、秒也可能没有，都兼容。
     */
    private static final Pattern UNTIL_PATTERN = Pattern.compile(
            "解封时间\\s*[:：]?\\s*(\\d{4})-(\\d{1,2})-(\\d{1,2})[ T]+(\\d{1,2}):(\\d{2})(?::(\\d{2}))?");

    /** 展示用：只到分钟，与通知里其他时间保持同一精度。 */
    private static final DateTimeFormatter UNTIL_TEXT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(Clock.SHANGHAI);

    private String kind = KIND_MUTED;
    private String reason = "";
    private Instant since;
    private Instant until;
    /** 文件存在但读不出来。此时按仍在禁言处理，且不覆盖原文件，等人看过再删。 */
    private boolean unreadable;
    private final List<Record> history = new ArrayList<Record>();

    private WatchaRestriction() {
    }

    /** 从文件读；文件不存在返回空记录（没有处罚）。 */
    public static WatchaRestriction read(File file) {
        WatchaRestriction restriction = new WatchaRestriction();
        if (file == null || WatchaState.missing(file.toPath())) {
            return restriction;
        }
        try {
            JSONObject json = WatchaState.read(file.toPath());
            restriction.kind = StrUtil.blankToDefault(json.getStr("kind"), KIND_MUTED);
            restriction.reason = StrUtil.nullToEmpty(json.getStr("reason"));
            restriction.since = parseInstant(json.getStr("since"));
            restriction.until = parseInstant(json.getStr("until"));
            if (restriction.since == null || (json.containsKey("until") && restriction.until == null)) {
                throw new IllegalArgumentException("缺少有效的停写时间");
            }
            JSONArray array = json.getJSONArray("history");
            if (array != null) {
                for (int index = 0; index < array.size(); index++) {
                    JSONObject item = array.getJSONObject(index);
                    if (item == null) {
                        continue;
                    }
                    restriction.history.add(new Record(StrUtil.nullToEmpty(item.getStr("at")),
                            StrUtil.nullToEmpty(item.getStr("until")),
                            StrUtil.nullToEmpty(item.getStr("reason"))));
                }
            }
        } catch (Exception e) {
            // 读不出来就当作仍在禁言：拿不准的时候不提交，代价只是少发一天。
            restriction.unreadable = true;
            restriction.reason = "处罚记录读取失败，已按禁言处理";
            System.out.println("[观猹] 处罚记录读取失败，按禁言处理：" + StrUtil.maxLength(e.getMessage(), 100));
        }
        return restriction;
    }

    /**
     * 记一次站点给的处罚。重复调用不会重复记历史
     * （同一轮里既在编排层 catch 识别、又可能被多处抛出，是正常的）。
     *
     * @return true 表示这是一次新记录
     */
    public boolean record(String message, Instant now) {
        if (unreadable) {
            return false;
        }
        String text = StrUtil.nullToEmpty(message).trim();
        if (text.isEmpty()) {
            return false;
        }
        Instant at = now == null ? Instant.now() : now;
        Instant parsed = untilOf(text);
        if (isRecorded(text, parsed)) {
            return false;
        }
        since = at;
        until = parsed;
        reason = StrUtil.maxLength(text, 200);
        kind = KIND_MUTED;
        history.add(new Record(at.toString(), parsed == null ? "" : parsed.toString(), reason));
        while (history.size() > MAX_HISTORY) {
            history.remove(0);
        }
        return true;
    }

    /** 同一段处罚文案（且解封时间一致）已经记过，就不重复记。 */
    private boolean isRecorded(String text, Instant parsed) {
        if (since == null || !text.equals(reason)) {
            return false;
        }
        if (parsed == null || until == null) {
            return parsed == null && until == null;
        }
        return parsed.equals(until);
    }

    /** 原子写；文件读不出来时不覆盖（保留现场）。 */
    public void save(File file) {
        if (unreadable || file == null) {
            return;
        }
        JSONObject json = JSONUtil.createObj()
                .set("source", SOURCE_SITE)
                .set("kind", kind)
                .set("reason", reason);
        if (since != null) {
            json.set("since", since.toString());
        }
        if (until != null) {
            json.set("until", until.toString());
        }
        JSONArray array = new JSONArray();
        for (Record item : history) {
            array.add(JSONUtil.createObj()
                    .set("at", item.at)
                    .set("until", item.until)
                    .set("reason", item.reason));
        }
        json.set("history", array);
        if (StateStore.of(file.toPath().getParent()).writeAtomic(file.toPath(), json.toString()) == null) {
            throw new IllegalStateException("观猹停写记录保存失败");
        }
    }

    /**
     * 现在是否仍在处罚期内。
     * <p>
     * 解封时间解析不出来时按「记录时间 + 24 小时」算，到期再试一次；
     * 没有记录时间就当作没有处罚（文件里没有实质内容）。
     */
    public boolean active(Instant now) {
        if (unreadable) {
            return true;
        }
        if (since == null) {
            return false;
        }
        Instant at = now == null ? Instant.now() : now;
        Instant end = until != null ? until : since.plus(FALLBACK_WINDOW);
        return at.isBefore(end);
    }

    /** 是否记过处罚（无论是否已过期）。看板据此决定要不要显示这张卡。 */
    public boolean recorded() {
        return unreadable || since != null;
    }

    public boolean unreadable() {
        return unreadable;
    }

    /** 解封时间，展示用；解析不出来时返回空串（不编日期）。 */
    public String untilText() {
        return until == null ? "" : UNTIL_TEXT.format(until);
    }

    /** 记录时间，展示用。 */
    public String sinceText() {
        return since == null ? "" : UNTIL_TEXT.format(since);
    }

    /**
     * 剩余天数（向上取整），用来在推送里给个倒计时。
     * 解析不出解封时间时返回 -1，由调用方改用兜底文案。
     */
    public int remainingDays(Instant now) {
        if (until == null || since == null) {
            return -1;
        }
        Instant at = now == null ? Instant.now() : now;
        long seconds = Duration.between(at, until).getSeconds();
        if (seconds <= 0) {
            return 0;
        }
        return (int) Math.ceil(seconds / 86400.0);
    }

    /**
     * 这次禁言是不是「今天才记下的」。
     * <p>
     * 解封时间是固定的，第一天说清范围就够了；之后每天重复同样的三行只是噪音。
     * 用记录时间与今天（上海时区）比较，跨零点的运行不会误判成新的一天。
     */
    public boolean recordedToday(Instant now) {
        if (since == null) {
            return false;
        }
        Instant at = now == null ? Instant.now() : now;
        return since.atZone(Clock.SHANGHAI).toLocalDate()
                .equals(at.atZone(Clock.SHANGHAI).toLocalDate());
    }

    public Instant since() {
        return since;
    }

    public Instant until() {
        return until;
    }

    public String kind() {
        return kind;
    }

    public String reason() {
        return reason;
    }

    public List<Record> history() {
        return Collections.unmodifiableList(history);
    }

    /** 这段错误信息是不是站点在说处罚。 */
    public static boolean isMuteMessage(String message) {
        String text = StrUtil.nullToEmpty(message);
        if (text.isEmpty()) {
            return false;
        }
        for (String mark : MUTE_MARKS) {
            if (text.contains(mark)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 从提示里解析解封时间；解析不出来返回 null。
     * <p>
     * 站点给的是不带偏移量的本地时间，这里显式按上海时区解释：
     * 容器跑在 UTC 上时按默认时区解析会把解封时间算早 8 小时，提前开始提交。
     */
    static Instant untilOf(String message) {
        String text = StrUtil.nullToEmpty(message);
        Matcher matcher = UNTIL_PATTERN.matcher(text);
        if (!matcher.find()) {
            return null;
        }
        try {
            LocalDateTime local = LocalDateTime.of(
                    Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)),
                    Integer.parseInt(matcher.group(3)), Integer.parseInt(matcher.group(4)),
                    Integer.parseInt(matcher.group(5)),
                    matcher.group(6) == null ? 0 : Integer.parseInt(matcher.group(6)));
            return local.atZone(Clock.SHANGHAI).toInstant();
        } catch (Exception e) {
            System.out.println("[观猹] 解封时间解析失败：" + StrUtil.maxLength(text, 80));
            return null;
        }
    }

    private static Instant parseInstant(String text) {
        if (StrUtil.isBlank(text)) {
            return null;
        }
        try {
            return OffsetDateTime.parse(text.trim()).toInstant();
        } catch (Exception e) {
            // 手写或老记录可能不带偏移量，按上海时区兜底。
            try {
                return LocalDateTime.parse(text.trim()).atZone(Clock.SHANGHAI).toInstant();
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    /** 一条处罚历史。只留时间与站点原文，不留任何请求上下文。 */
    static final class Record {
        final String at;
        final String until;
        final String reason;

        Record(String at, String until, String reason) {
            this.at = at;
            this.until = until;
            this.reason = reason;
        }
    }
}
