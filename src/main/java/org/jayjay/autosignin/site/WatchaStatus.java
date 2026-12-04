package org.jayjay.autosignin.site;

import org.jayjay.autosignin.state.StateStore;
import cn.hutool.core.codec.Base64;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import org.jayjay.autosignin.entity.SiteResult;
import org.jayjay.autosignin.state.SiteStatus;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 观猹的健康状态快照。
 * <p>
 * 集中了原本在看板里的观猹知识：会话文件、猹评台账、strikes 阈值。
 * 台账读不出来时按「已停写」处理，与任务侧的 fail-closed 行为保持一致——
 * 台账坏了就该停手，不能在页面上显示成「无违规」让人以为可以继续跑。
 */
final class WatchaStatus {

    /** 与 WatchaReviewLedger.STRIKE_LIMIT 对应：strikes 达到 2 就自动停写猹评。 */
    static final int STRIKE_LIMIT = 2;
    /** 与 WatchaReviewLedger 的停写天数对应；期满后台账会自动清零恢复。 */
    static final int PAUSE_DAYS = 7;

    private static final String SESSION_FILE = "watcha-session.json";
    private static final String LEDGER_FILE = "watcha-review-ledger.json";

    private WatchaStatus() {
    }

    /**
     * 停写是否仍然有效。
     * <p>
     * 以前只看 {@code strikes >= 2}，而 strikes 只增不减，页面上会永远显示「已停写」。
     * 现在与任务侧一致：有 {@code paused_since} 时从那天起算 7 天，期满就不算停写；
     * 老台账没有这个字段时按「今天刚开始停」处理，和 {@code WatchaReviewLedger.load} 的兜底一致。
     */
    static boolean pausedNow(int strikes, String pausedSince) {
        if (strikes < STRIKE_LIMIT) {
            return false;
        }
        if (StrUtil.isBlank(pausedSince)) {
            return true;
        }
        try {
            LocalDate since = LocalDate.parse(pausedSince.trim());
            return LocalDate.now(org.jayjay.autosignin.util.Clock.SHANGHAI).isBefore(since.plusDays(PAUSE_DAYS));
        } catch (java.time.format.DateTimeParseException e) {
            // 字段写坏了就按仍在停写处理，不因为解析失败而放开。
            return true;
        }
    }

    /**
     * 停写预计结束日期（那天开始恢复）。没有 paused_since 的旧台账返回 null：
     * 无法知道停写从哪天开始，就不该编一个日期——用「今天 + 7」会每天往后漂，
     * 页面上看起来永远还有一周才恢复。任务侧会把兜底值落盘，正常跑过一次后就有真实日期了。
     */
    static String pausedUntil(int strikes, String pausedSince) {
        if (strikes < STRIKE_LIMIT || StrUtil.isBlank(pausedSince)) {
            return null;
        }
        try {
            return LocalDate.parse(pausedSince.trim()).plusDays(PAUSE_DAYS).toString();
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }

    static SiteStatus build(Path stateDir, SiteResult result) {
        SiteStatus.Builder builder = SiteStatus.builder("watcha")
                .title("观猹签到")
                .updatedAt(StatusFiles.now());

        // 按配置关闭时不把「无会话」「无台账」算成提示：那些是没跑过的正常结果。
        boolean disabled = result == SiteResult.SKIPPED;
        boolean warn = false;
        boolean bad = false;
        List<SiteStatus.Card> cards = new ArrayList<SiteStatus.Card>();

        // ===== 会话 =====
        Path session = stateDir == null ? null : stateDir.resolve(SESSION_FILE);
        List<SiteStatus.Field> sessionFields = new ArrayList<SiteStatus.Field>();
        if (session != null && Files.isRegularFile(session)) {
            sessionFields.add(SiteStatus.Field.of("会话", "已保存", SiteStatus.Level.OK));
            try {
                JSONObject saved = JSONUtil.parseObj(
                        StateStore.readText(session));
                Long savedAt = saved.getLong("saved_at");
                if (savedAt != null) {
                    sessionFields.add(SiteStatus.Field.of("保存于",
                            StatusFiles.time(savedAt)));
                }
                sessionFields.add(SiteStatus.Field.of("refresh 过期",
                        jwtExpiry(saved.getStr("refresh_token"))));
                sessionFields.add(SiteStatus.Field.of("access 过期",
                        jwtExpiry(saved.getStr("access_token"))));
            } catch (Exception e) {
                sessionFields.add(SiteStatus.Field.of("状态", "会话文件解析失败", SiteStatus.Level.WARN));
                warn = warn || !disabled;
            }
        } else {
            sessionFields.add(SiteStatus.Field.of("会话", "无", SiteStatus.Level.WARN));
            warn = warn || !disabled;
        }
        cards.add(SiteStatus.Card.of("会话", sessionFields));

        // ===== 猹评台账 =====
        Path ledger = stateDir == null ? null : stateDir.resolve(LEDGER_FILE);
        List<SiteStatus.Field> ledgerFields = new ArrayList<SiteStatus.Field>();
        if (ledger != null && Files.isRegularFile(ledger)) {
            try {
                JSONObject data = JSONUtil.parseObj(
                        StateStore.readText(ledger));
                int strikes = data.getInt("strikes", 0);
                String pausedSince = data.getStr("paused_since");
                JSONArray published = data.getJSONArray("published");
                int count = published == null ? 0 : published.size();
                boolean paused = pausedNow(strikes, pausedSince);
                ledgerFields.add(SiteStatus.Field.of("已发猹评", count + " 条"));
                ledgerFields.add(SiteStatus.Field.of("strikes", String.valueOf(strikes),
                        strikes > 0 ? (paused ? SiteStatus.Level.BAD : SiteStatus.Level.WARN)
                                : SiteStatus.Level.OK));
                ledgerFields.add(SiteStatus.Field.of("状态", paused ? "已停写" : "正常",
                        paused ? SiteStatus.Level.BAD : SiteStatus.Level.OK));
                if (paused) {
                    bad = true;
                    String until = pausedUntil(strikes, pausedSince);
                    builder.problem("猹评已停写（strikes " + strikes + "）" + (until == null
                            ? "，跑过一次签到后会算出恢复日期" : "，预计 " + until + " 恢复"));
                } else if (strikes > 0) {
                    warn = true;
                }
            } catch (Exception e) {
                // 与任务侧一致：台账坏了按停写处理，不能显示成「无违规」。
                ledgerFields.add(SiteStatus.Field.of("状态", "台账读不出来，已按停写处理",
                        SiteStatus.Level.BAD));
                bad = true;
                builder.problem("猹评台账读不出来");
            }
        } else {
            ledgerFields.add(SiteStatus.Field.of("已发猹评", "0 条"));
            ledgerFields.add(SiteStatus.Field.of("strikes", "0", SiteStatus.Level.OK));
            ledgerFields.add(SiteStatus.Field.of("状态", "正常（还没有台账）", SiteStatus.Level.OK));
        }
        cards.add(SiteStatus.Card.of("猹评台账", ledgerFields));

        // ===== 总体判定 =====
        if (result == SiteResult.FAILED) {
            bad = true;
            builder.problem("本次签到失败");
        }
        for (SiteStatus.Card card : cards) {
            builder.card(card);
        }
        // 按配置关闭是主动选择，显示为「未知」级提示，不算问题也不算正常。
        SiteStatus.Level overall = bad ? SiteStatus.Level.BAD : warn ? SiteStatus.Level.WARN
                : disabled ? SiteStatus.Level.MUTE : SiteStatus.Level.OK;
        return builder.level(overall)
                .headline(disabled ? "已按配置关闭" : bad ? "需要处理" : warn ? "有提示" : "正常")
                .build();
    }

    /**
     * 只读 JWT 的 exp 声明，用来算会话还能用多久。本地解码，不发请求也不校验签名。
     * 解析失败返回「—」，不返回空串以免页面上出现空白单元格。
     */
    static String jwtExpiry(String token) {
        if (StrUtil.isBlank(token)) {
            return "—";
        }
        String[] segments = token.trim().split("\\.");
        if (segments.length < 2) {
            return "—";
        }
        try {
            JSONObject json = JSONUtil.parseObj(Base64.decodeStr(segments[1], StandardCharsets.UTF_8));
            Long exp = json.getLong("exp");
            return exp == null ? "—" : StatusFiles.time(exp * 1000L);
        } catch (Exception e) {
            return "—";
        }
    }
}
