package org.jayjay.autosignin;

import org.jayjay.autosignin.config.Options;
import org.jayjay.autosignin.entity.MessageBlock;
import org.jayjay.autosignin.entity.NotificationSection;
import org.jayjay.autosignin.entity.SiteResult;
import org.jayjay.autosignin.history.RunHistory;
import org.jayjay.autosignin.history.RunState;
import org.jayjay.autosignin.site.SiteModule;
import org.jayjay.autosignin.site.Sites;
import org.jayjay.autosignin.state.StateStore;
import org.jayjay.autosignin.task.CheckInTask;
import org.jayjay.autosignin.util.MessageRenderer;
import org.jayjay.autosignin.util.NotificationSender;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public class MainApplication {

    /** 多实例共享目录：容器里三个账号挂同一个 /app/shared，本地运行时不存在。 */
    static final String SHARED_DIR = "/app/shared";

    /**
     * 单个站点的等待上限（分钟）。留空取默认值，设为 0 表示不限。
     * <p>
     * 正常一轮约 22 分钟，单个站点最长的是西门子（发帖、评论、补库），实测 10 分钟出头。
     * 给到 25 分钟是为了覆盖「文案网关很慢但仍能出结果」的情况；
     * 真卡住时也不至于让整轮拖到定时任务下一次触发的时刻。
     */
    static final String SITE_TIMEOUT_KEY = "SITE_TIMEOUT_MINUTES";
    static final int DEFAULT_SITE_TIMEOUT_MINUTES = 25;

    public static void main(String[] args) {
        Instant startedAt = Instant.now();
        Path stateDir = CheckInTask.stateDir();
        // 互斥：上一轮没跑完时（站点卡住、文案网关慢）本轮直接退出，
        // 避免两轮同时写状态文件、同时发帖。进程退出时锁自动释放。
        StateStore.RunLock lock = StateStore.of(stateDir).tryLock();
        if (lock.heldByOther()) {
            System.out.println("[运行锁] 另一轮签到仍在运行，本轮退出以免重复提交（锁文件 "
                    + lock.file() + "）");
            return;
        }
        // 标记「正在跑」：运行记录只在结束后才写，没有这份标记的话，
        // 看板在跑的那二十几分钟里只能显示「今日未跑」，看起来像没跑成。
        try {
            RunState.markRunning(stateDir, startedAt);
            runAll(stateDir, startedAt);
        } finally {
            try {
                RunState.markFinished(stateDir, Instant.now());
            } finally {
                lock.release();
            }
        }
    }

    /** 真正的一轮执行：跑站点、落运行记录、发快照、发通知。 */
    private static void runAll(Path stateDir, Instant startedAt) {
        Path sharedDir = sharedDir();
        int timeoutMinutes = Options.fromEnvironment()
                .integer(SITE_TIMEOUT_KEY, DEFAULT_SITE_TIMEOUT_MINUTES);
        List<NotificationSection> sections = new ArrayList<>();
        List<SiteModule> sites = Sites.defaults().all();
        // 各站点独立执行：任一站点抛异常或超时只影响它自己，后面的站点照常跑，
        // 结果也照常落盘和推送。
        for (SiteModule site : sites) {
            sections.add(runSite(site, timeoutMinutes));
        }
        System.out.println("================================================================================================================");
        System.out.print(MessageRenderer.toPlainText(sections));
        // 容器日志在重建后会清空，这里额外落一份结构化结果，供看板回看当天各站点的真实产出。
        // 记录放在通知之前：通知通道不可用时，看板上仍然能看到今天的真实结果。
        RunHistory.record(stateDir, sections, startedAt, Instant.now());
        // 快照必须等运行记录写完再发：有一部分站点的「上次结果」就是从运行记录里取的，
        // 先发会让页面永远停在前一天。
        publishStatuses(sites, sections, stateDir, sharedDir);
        new NotificationSender().send(sections);
    }

    /**
     * 逐个站点写健康快照。
     * <p>
     * 写失败只打日志，不影响签到结果与通知；某个站点快照坏掉时看板只会把那一块显示成
     * 「状态不可读」，其余站点照常。
     */
    private static void publishStatuses(List<SiteModule> sites, List<NotificationSection> sections,
                                        Path stateDir, Path sharedDir) {
        for (int index = 0; index < sites.size() && index < sections.size(); index++) {
            SiteModule site = sites.get(index);
            SiteResult result = sections.get(index) == null || sections.get(index).getResult() == null
                    ? SiteResult.OK : sections.get(index).getResult();
            try {
                site.publishStatus(stateDir, sharedDir, result);
            } catch (Exception e) {
                System.out.println("[快照] " + site.id() + " 写入失败：" + e.getMessage());
            }
        }
    }

    /**
     * 执行单个站点并兜住异常，不传超时（测试与旧调用点用）。
     */
    static NotificationSection runSite(SiteModule site) {
        return runSite(site, 0);
    }

    /**
     * 执行单个站点，带超时上限。
     * <p>
     * 任务内部大多已自行处理失败，但入口处抛出的异常（配置错、依赖缺失、站点改版）会一路冒泡，
     * 那样后面的站点全都不会执行，运行记录和通知也一起丢掉。这里统一转成一条失败消息，
     * 让「一个站点出事不影响其他站点」在入口层真正成立。
     * <p>
     * 超时后请求中断工作线程。站点内的可选步骤要留意截止时间，已发出的请求可能仍在处理。
     *
     * @param timeoutMinutes 等待上限（分钟）；≤0 表示不限
     */
    static NotificationSection runSite(SiteModule site, int timeoutMinutes) {
        return timeoutMinutes <= 0
                ? runSiteNow(site, 0)
                : runSiteWithTimeout(site, java.time.Duration.ofMinutes(timeoutMinutes));
    }

    /**
     * 带超时执行。参数用 Duration 而不是分钟数，是为了让测试能用秒级超时，
     * 不必真等一分钟去验证「超时会放弃」。
     */
    static NotificationSection runSiteWithTimeout(SiteModule site, java.time.Duration timeout) {
        ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "site-" + site.id());
            // 守护线程：超时放弃后不阻止 JVM 退出。
            thread.setDaemon(true);
            return thread;
        });
        try {
            long deadline = System.nanoTime() + timeout.toNanos();
            Future<NotificationSection> future = executor.submit(() -> runSiteNow(site, deadline));
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return timeoutSection(site, timeout);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return timeoutSection(site, timeout);
        } catch (Exception e) {
            // Future.get 会把任务内的异常包一层，这里拆出真实原因。
            Throwable cause = e.getCause() == null ? e : e.getCause();
            return failureSection(site, null, cause);
        } finally {
            executor.shutdownNow();
        }
    }

    /** 真正执行任务的那一层，不含超时逻辑。 */
    private static NotificationSection runSiteNow(SiteModule site, long deadline) {
        CheckInTask task = null;
        try {
            task = site.newTask();
            task.setDeadlineNanos(deadline);
            return task.run().getNotificationSection();
        } catch (Exception e) {
            return failureSection(site, task, e);
        }
    }

    private static NotificationSection failureSection(SiteModule site, CheckInTask task, Throwable error) {
        String reason = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        String title = titleOf(site, task);
        System.out.println("[" + title + "] 任务异常：" + reason);
        error.printStackTrace();
        return new NotificationSection(title,
                Collections.singletonList(MessageBlock.text("签到失败：" + reason)), SiteResult.FAILED);
    }

    /**
     * 超时后的结果。
     * <p>
     * 文案要说明「已经放弃等待」而不是「失败」，因为任务可能仍在后台继续，
     * 站点那边的状态是未知的——明天重跑时站点自己的去重标记会兜住。
     */
    private static NotificationSection timeoutSection(SiteModule site, java.time.Duration timeout) {
        String title = site.title();
        long minutes = Math.max(1, timeout.toMinutes());
        System.out.println("[" + title + "] 超过 " + minutes + " 分钟未结束，放弃等待，继续下一个站点");
        return new NotificationSection(title,
                Collections.singletonList(MessageBlock.text(
                        "签到超时：超过 " + minutes + " 分钟未结束，已放弃等待（站点状态未知，下次运行会按站点标记去重）")),
                SiteResult.FAILED);
    }

    /**
     * 取任务的通知标题；构造阶段就失败时用模块声明里的标题。
     * 只对已有实例取标题，避免为了拿标题再构造一次任务。
     */
    private static String titleOf(SiteModule site, CheckInTask task) {
        if (task != null) {
            try {
                String title = task.buildNotificationSection().getTitle();
                if (title != null && !title.isEmpty()) {
                    return title;
                }
            } catch (Exception e) {
                // 落到模块标题
            }
        }
        return site.title();
    }

    /** 共享目录存在且可写才用，本地运行或测试没有这个目录。 */
    static Path sharedDir() {
        Path shared = Paths.get(SHARED_DIR);
        return Files.isDirectory(shared) && Files.isWritable(shared) ? shared : null;
    }
}
