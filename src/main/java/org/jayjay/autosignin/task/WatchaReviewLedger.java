package org.jayjay.autosignin.task;

import cn.hutool.core.util.StrUtil;
import org.jayjay.autosignin.state.StateStore;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import org.jayjay.autosignin.util.Clock;

import java.io.File;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * 猹评台账：记下发过的每条猹评，下次运行回查它们还在不在。
 * <p>
 * 这是「不封号」里唯一真正的安全阀。内容和节奏做得再像人，只要开始被折叠，
 * 继续按同样频率发就一定会升级成删帖、禁言、封号。所以：
 * 发过 → 回查 → 少了一条就记一次违规 → 累计两次自动停写一周，等人看。
 */
final class WatchaReviewLedger {

    /** 累计几次违规就停写。 */
    private static final int STRIKE_LIMIT = 2;
    /** 停写天数。 */
    private static final int PAUSE_DAYS = 7;
    /** 发布不足一天的先不判违规，服务端审核有延迟。 */
    private static final int GRACE_HOURS = 24;
    /**
     * 只核对最近这段时间的条目。回查接口一次最多取 50 条，
     * 更早的猹评根本不在返回里，不设窗口就会把「查不到」误当成「被删」，攒够两次就误熔断。
     */
    private static final int RECONCILE_DAYS = 30;

    private final List<Entry> published = new ArrayList<Entry>();
    private int strikes;
    /**
     * 停写开始的那天（上海时区）。null 表示没在停写期。
     * <p>
     * 以前暂停只看 {@code strikes >= STRIKE_LIMIT}，而 strikes 只增不减，
     * 于是「停写一周」实际是永久停写：通知里那句「停到 X 月 X 日」每天跟着今天往后漂，
     * 用户照文档等它自动恢复，永远等不到。现在停写从第一次达到阈值那天开始计时。
     */
    private LocalDate pausedSince;
    /**
     * 上次对账一条都没命中，怀疑是接口异常而不是真被删。
     * 只用于日志和通知，不参与停写判定。
     */
    private boolean suspect;
    /** 台账文件存在但读不出来。此时按停写处理，且不覆盖原文件，等人看过再删。 */
    private boolean unreadable;
    /** 本次对账里被站点折叠的条数，供通知区分「折叠」与「查不到」。 */
    private int lastFolded;
    private JSONObject pending;

    static WatchaReviewLedger load(File file) {
        return load(file, file);
    }

    static WatchaReviewLedger load(File file, File destination) {
        WatchaReviewLedger ledger = new WatchaReviewLedger();
        if (file == null || WatchaState.missing(file.toPath())) {
            return ledger;
        }
        try {
            JSONObject json = WatchaState.ledgerData(file.toPath());
            ledger.pending = json.getJSONObject("pending");
            ledger.strikes = json.getInt("strikes", 0);
            if (json.containsKey("paused_since")) {
                ledger.pausedSince = LocalDate.parse(json.getStr("paused_since"));
            }
            JSONArray array = json.getJSONArray("published");
            for (int index = 0; index < array.size(); index++) {
                JSONObject item = array.getJSONObject(index);
                ledger.published.add(new Entry(item.getLong("id"), item.getInt("product_id"),
                        item.getStr("created_at"), item.getBool("gone", false)));
            }

            // 老台账没有 paused_since：已经够阈值的按「今天刚开始停」处理，
            // 不写这一行的话，升级后的第一次判断会把过去的停写当成不存在而直接放行。
            // 必须当场落盘：published 为空时 reconcileLedger 会早 return，兜底值留在内存里
            // 永远写不进文件，看板每次读到缺字段又按「今天」重算一遍，照样是永久停写。
            if (ledger.pausedSince == null && ledger.strikes >= STRIKE_LIMIT) {
                ledger.pausedSince = LocalDate.now(Clock.SHANGHAI);
                ledger.save(destination);
            }
        } catch (Exception e) {
            // 读不出来就当作已经熔断：按空台账处理等于把违规次数清零，安全阀会悄悄失效。
            ledger.published.clear();
            ledger.strikes = STRIKE_LIMIT;
            ledger.pausedSince = LocalDate.now(Clock.SHANGHAI);
            ledger.unreadable = true;
            System.out.println("[观猹] 台账读取失败，按停写处理：" + StrUtil.maxLength(e.getMessage(), 100));
        }
        return ledger;
    }

    void save(File file) {
        if (unreadable) {
            return;
        }
        try {
            JSONArray array = new JSONArray();
            for (Entry entry : published) {
                array.add(JSONUtil.createObj()
                        .set("id", entry.id)
                        .set("product_id", entry.productId)
                        .set("created_at", entry.createdAt)
                        .set("gone", entry.gone));
            }
            JSONObject json = JSONUtil.createObj().set("strikes", strikes).set("published", array);
            if (pausedSince != null) {
                json.set("paused_since", pausedSince.toString());
            }
            // 走统一入口的原子写：进程在写入途中被终止时，原台账保持完整。
            if (pending != null) {
                json.set("pending", pending);
            }
            if (StateStore.of(file.toPath().getParent()).writeAtomic(file.toPath(), json.toString()) == null) {
                throw new IllegalStateException("台账写入失败");
            }
        } catch (Exception e) {
            unreadable = true;
            throw new IllegalStateException("台账写入失败，暂停发布", e);
        }
    }

    /** 任务进度和个人列表可能同时延迟，用已经确认的提交拦住当天重跑。 */
    boolean publishedOn(LocalDate day) {
        for (Entry entry : published) {
            if (java.time.Instant.parse(entry.createdAt).atZone(Clock.SHANGHAI).toLocalDate().equals(day)) {
                return true;
            }
        }
        return false;
    }

    int pendingProduct() {
        return pending == null ? 0 : pending.getInt("product_id");
    }

    void beginSubmission(int productId, File file) {
        if (unreadable || pending != null) {
            throw new IllegalStateException("台账不可用或还有待核对的猹评");
        }
        pending = JSONUtil.createObj().set("product_id", productId)
                .set("created_at", java.time.Instant.now().toString());
        save(file);
    }

    void finishSubmission(long reviewId, File file) {
        record(reviewId, pendingProduct(), pending.getStr("created_at"));
        clearPending(file);
    }

    void clearPending(File file) {
        pending = null;
        save(file);
    }

    void record(long reviewId, int productId, String createdAt) {
        for (Entry entry : published) {
            if (entry.id == reviewId) {
                return;
            }
        }
        published.add(new Entry(reviewId, productId, createdAt, false));
    }

    /** 兼容只有「存活集合」的调用：折叠集合视为空。 */
    int reconcile(Set<Long> aliveIds) {
        return reconcile(aliveIds, Collections.<Long>emptySet());
    }

    /**
     * 用「还能查到的猹评 id」核对台账，返回这次新发现的消失条数。
     * 只统计发布超过宽限期的，避免把还在审核的当成被删。
     * <p>
     * 有一道合理性检查：如果本次存活集合里<b>一条台账条目都没命中</b>，那更可能是
     * 对账接口出了问题（改版、字段改名、权限半失效返回 200 空列表），而不是真的全被删了。
     * 真实场景下不可能所有历史猹评同时消失。这种情况下只标记 {@code suspect} 并告警，
     * 不计 strikes——否则一次空返回就能把 strikes 直接顶到阈值，误停 7 天且写进文件不会自愈。
     * 代价是「真的全部被删」要等到下一次对账才拦，晚一天不影响账号安全。
     * <p>
     * {@code foldedIds} 是站点自己标了折叠的条目，属于<b>直接证据</b>而不是「查不到」，
     * 所以不受上面那道保护限制：2026-12 实测被折叠的猹评仍会出现在接口里，
     * 只有 {@code status} 变成 2，如果把折叠也走「全部没命中」的宽容分支，
     * 一旦全部被折叠（线上真实发生过），strikes 就永远停在 0，安全阀等于没有。
     */
    int reconcile(Set<Long> aliveIds, Set<Long> foldedIds) {
        Set<Long> folded = foldedIds == null ? Collections.<Long>emptySet() : foldedIds;
        // 每次对账先清零：这两个都是「本次」的结论，留着上一轮的值会让通知重复报同一件事。
        lastFolded = 0;
        int lost = 0;
        int checked = 0;
        int matched = 0;
        boolean foldedEvidence = false;
        for (Entry entry : published) {
            if (entry.gone || entry.id <= 0) {
                continue;
            }
            if (aliveIds.contains(entry.id)) {
                matched++;
                continue;
            }
            if (!withinWindow(entry.createdAt)) {
                continue;
            }
            if (folded.contains(entry.id)) {
                // 站点明说折叠了，不需要等宽限期：这条内容已经被判了。
                checked++;
                foldedEvidence = true;
                continue;
            }
            // 只是「查不到」：只有过了审核宽限期才有资格被判为消失。
            if (!olderThanGrace(entry.createdAt)) {
                continue;
            }
            checked++;
        }
        if (checked > 0 && matched == 0 && !foldedEvidence) {
            suspect = true;
            System.out.println("[观猹] 对账存疑：台账里 " + checked + " 条待核对猹评一条都没查到，"
                    + "更像是接口异常而不是全被删除；本次不计违规");
            return 0;
        }
        suspect = false;
        for (Entry entry : published) {
            if (entry.gone || aliveIds.contains(entry.id) || !withinWindow(entry.createdAt)) {
                continue;
            }
            boolean foldedNow = folded.contains(entry.id);
            if (!foldedNow && !olderThanGrace(entry.createdAt)) {
                continue;
            }
            entry.gone = true;
            lost++;
            if (foldedNow) {
                lastFolded++;
                System.out.println("[观猹] 猹评 " + entry.id + " 已被站点折叠");
            }
        }
        if (lost > 0) {
            strikes += lost;
            if (pausedSince == null && strikes >= STRIKE_LIMIT) {
                // 停写从第一次够阈值的那天开始算，之后不再刷新，
                // 否则每发现一条新的消失都会把结束日期往后推，永远停不下来。
                pausedSince = LocalDate.now(Clock.SHANGHAI);
            }
            System.out.println("[观猹] 发现 " + lost + " 条猹评不见了，累计违规 " + strikes + " 次");
        }
        return lost;
    }

    /**
     * 今天是否处于停写期。只看状态，不改台账——到期清零由 {@link #expireIfDue(LocalDate)} 负责，
     * 因为它要把结果落盘，必须由调用方在写文件的地方触发。
     * <p>
     * 以前这个方法忽略入参、只看 {@code strikes >= STRIKE_LIMIT}，而 strikes 只增不减，
     * 等于永久停写。
     */
    boolean paused(LocalDate today) {
        if (unreadable) {
            // 台账坏了没法判断停写期是否结束，只能按停写处理，等待人工恢复。
            return true;
        }
        if (pausedSince == null) {
            return false;
        }
        LocalDate day = today == null ? LocalDate.now(Clock.SHANGHAI) : today;
        return day.isBefore(until());
    }

    /**
     * 停写期满就恢复：把 strikes 和 pausedSince 一起清零。
     *
     * @return true 表示本次刚刚恢复（调用方应当落盘并提示）
     */
    boolean expireIfDue(LocalDate today) {
        if (unreadable || pausedSince == null) {
            return false;
        }
        LocalDate day = today == null ? LocalDate.now(Clock.SHANGHAI) : today;
        if (day.isBefore(until())) {
            return false;
        }
        strikes = 0;
        pausedSince = null;
        System.out.println("[观猹] 猹评停写已满 " + PAUSE_DAYS + " 天，恢复发布");
        return true;
    }

    int strikes() {
        return strikes;
    }

    /**
     * 本次对账里新判定为折叠的条数。
     * <p>
     * 不是「接口返回了多少条 status=2」：那些里有发布已久、早被记成 gone 的历史条目，
     * 重复报出来会让人以为今天又被折叠了五条。
     */
    int lastFolded() {
        return lastFolded;
    }

    boolean unreadable() {
        return unreadable;
    }

    /** 上次对账一条都没命中，怀疑是接口异常（不是真被删）。调用方据此提示人工确认。 */
    boolean suspect() {
        return suspect;
    }

    /** 停写结束日期（那天开始恢复），给通知用；没在停写期或台账不可读时返回 null。 */
    String pausedUntilText(LocalDate today) {
        if (unreadable || pausedSince == null) {
            return null;
        }
        return until().toString();
    }

    /** 停写的最后一天之后那天。以 pausedSince 为基准，不随「今天」漂移。 */
    private LocalDate until() {
        return pausedSince.plusDays(PAUSE_DAYS);
    }

    int publishedCount() {
        return published.size();
    }

    /** 发布是否在核对窗口内。 */
    static boolean withinWindow(String createdAt) {
        if (StrUtil.isBlank(createdAt)) {
            return false;
        }
        try {
            java.time.Instant instant = java.time.Instant.parse(createdAt.trim());
            return instant.isAfter(java.time.Instant.now().minusSeconds(RECONCILE_DAYS * 86400L));
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean olderThanGrace(String createdAt) {
        if (StrUtil.isBlank(createdAt)) {
            return true;
        }
        try {
            java.time.Instant instant = java.time.Instant.parse(createdAt.trim());
            return instant.plusSeconds(GRACE_HOURS * 3600L).isBefore(java.time.Instant.now());
        } catch (Exception e) {
            return true;
        }
    }

    /** 台账里的一条。 */
    static final class Entry {
        final long id;
        final int productId;
        final String createdAt;
        boolean gone;

        Entry(long id, int productId, String createdAt, boolean gone) {
            this.id = id;
            this.productId = productId;
            this.createdAt = createdAt;
            this.gone = gone;
        }
    }
}
