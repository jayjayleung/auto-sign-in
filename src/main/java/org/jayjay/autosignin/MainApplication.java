package org.jayjay.autosignin;


import org.jayjay.autosignin.entity.MessageBlock;
import org.jayjay.autosignin.entity.NotificationSection;
import org.jayjay.autosignin.entity.SiteResult;
import org.jayjay.autosignin.history.RunHistory;
import org.jayjay.autosignin.site.SiteModule;
import org.jayjay.autosignin.site.Sites;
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

public class MainApplication {

    /** 多实例共享目录：容器里三个账号挂同一个 /app/shared，本地运行时不存在。 */
    static final String SHARED_DIR = "/app/shared";

    public static void main(String[] args) {
        Instant startedAt = Instant.now();
        Path stateDir = CheckInTask.stateDir();
        Path sharedDir = sharedDir();
        List<NotificationSection> sections = new ArrayList<>();
        List<SiteModule> sites = Sites.defaults().all();
        // 各站点独立执行：任一站点抛异常只影响它自己，后面的站点照常跑，
        // 结果也照常落盘和推送。
        for (SiteModule site : sites) {
            sections.add(runSite(site));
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
     * 执行单个站点并兜住异常。
     * <p>
     * 任务内部大多已自行处理失败，但入口处抛出的异常（配置错、依赖缺失、站点改版）会一路冒泡，
     * 那样后面的站点全都不会执行，运行记录和通知也一起丢掉。这里统一转成一条失败消息，
     * 让「一个站点出事不影响其他站点」在入口层真正成立。
     */
    static NotificationSection runSite(SiteModule site) {
        CheckInTask task = null;
        try {
            task = site.newTask();
            return task.run().getNotificationSection();
        } catch (Exception e) {
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            String title = titleOf(site, task);
            System.out.println("[" + title + "] 任务异常：" + reason);
            e.printStackTrace();
            return new NotificationSection(title,
                    Collections.singletonList(MessageBlock.text("签到失败：" + reason)), SiteResult.FAILED);
        }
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
