package org.jayjay.autosignin;

import org.jayjay.autosignin.config.Options;
import org.jayjay.autosignin.config.OptionSpec;
import org.jayjay.autosignin.entity.NotificationSection;
import org.jayjay.autosignin.entity.SiteResult;
import org.jayjay.autosignin.site.SiteModule;
import org.jayjay.autosignin.task.CheckInTask;
import org.jayjay.autosignin.task.MoDbCheckInTask;
import org.jayjay.autosignin.task.SiemensCheckInTask;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.Arrays;
import java.util.ArrayList;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 入口层的站点隔离：一个站点抛异常不能影响后面的站点，
 * 而且无论成功失败都要留下一份健康快照。
 */
public class MainApplicationTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    /** 只会抛异常的假任务，模拟配置错或站点改版。 */
    private static final class BoomTask extends MoDbCheckInTask {
        @Override
        public CheckInTask run() {
            throw new IllegalStateException("模拟站点炸了");
        }
    }

    /** 构造阶段就失败的任务，标题也得能兜底。 */
    private static final class BoomOnCreate extends SiemensCheckInTask {
        private BoomOnCreate() {
            throw new IllegalStateException("模拟构造失败");
        }
    }

    /** 用一个独立工厂制造构造失败，避免匿名子类被私有构造器挡住。 */
    private static CheckInTask boomOnCreate() {
        return new BoomOnCreate();
    }

    /** 固定标题、可指定状态的假站点，用来验证快照落盘。 */
    private static class FakeSite implements SiteModule {
        private final String id;
        private final String title;
        private final CheckInTask task;

        private FakeSite(String id, String title, CheckInTask task) {
            this.id = id;
            this.title = title;
            this.task = task;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public String title() {
            return title;
        }

        @Override
        public CheckInTask newTask() {
            return task;
        }

        @Override
        public List<OptionSpec> options() {
            return Collections.emptyList();
        }

        @Override
        public void publishStatus(Path stateDir, Path sharedDir, SiteResult result) {
            org.jayjay.autosignin.state.StatusWriter.write(stateDir,
                    org.jayjay.autosignin.state.SiteStatus.builder(id)
                            .title(title)
                            .level(result == SiteResult.FAILED
                                    ? org.jayjay.autosignin.state.SiteStatus.Level.BAD
                                    : org.jayjay.autosignin.state.SiteStatus.Level.OK)
                            .build());
        }
    }

    private Path stateDir() throws Exception {
        return folder.newFolder("state").toPath();
    }

    @Test
    public void 任务抛异常时转成失败消息而不是冒泡() {
        NotificationSection section = MainApplication.runSite(
                new FakeSite("modb", "墨天轮签到", new BoomTask()));

        assertTrue(section.hasContent());
        assertEquals("墨天轮签到", section.getTitle());
        assertTrue(section.getBlocks().get(0).toPlainText().contains("签到失败"));
        assertTrue(section.getBlocks().get(0).toPlainText().contains("模拟站点炸了"));
        assertEquals("异常必须标记成 FAILED，否则统计不到", SiteResult.FAILED, section.getResult());
    }

    @Test
    public void 构造失败时用模块声明标题兜底() {
        SiteModule broken = new FakeSite("siemens", "西门子签到", null) {
            @Override
            public CheckInTask newTask() {
                return boomOnCreate();
            }
        };

        NotificationSection section = MainApplication.runSite(broken);

        assertTrue(section.hasContent());
        assertEquals("西门子签到", section.getTitle());
        assertEquals(SiteResult.FAILED, section.getResult());
    }

    @Test
    public void 正常任务原样返回自己的结果() {
        // 用「不发请求、直接声明跳过」的替身：不能依赖进程环境里恰好没配账号，
        // 否则开发机上有 .env 时这条测试会真的去登录站点。
        CheckInTask skipping = new MoDbCheckInTask() {
            @Override
            public CheckInTask run() {
                markSkipped();
                return this;
            }
        };
        NotificationSection section = MainApplication.runSite(
                new FakeSite("modb", "墨天轮签到", skipping));

        // 主动跳过时不参与通知，但标题与状态要保留给快照。
        assertFalse(section.hasContent());
        assertEquals("墨天轮签到", section.getTitle());
        assertEquals("跳过不是失败", SiteResult.SKIPPED, section.getResult());
    }

    @Test
    public void 站点快照在运行结束后生成() throws Exception {
        Path stateDir = stateDir();
        SiteModule site = new FakeSite("modb", "墨天轮签到", new BoomTask());

        NotificationSection section = MainApplication.runSite(site);
        site.publishStatus(stateDir, null, section.getResult());

        Path snapshot = org.jayjay.autosignin.state.StatusWriter.file(stateDir, "modb");
        assertNotNull("异常也要留快照，否则看板看不到这个站点", snapshot);
        assertTrue(java.nio.file.Files.isRegularFile(snapshot));
    }

    @Test
    public void 快照写失败不影响通知结果() {
        // stateDir 传 null：写入方会安静返回 null，不该抛异常打断整轮运行。
        // 任务用「直接跳过」的替身，避免依赖进程环境、也避免真的去登录站点。
        CheckInTask skipping = new MoDbCheckInTask() {
            @Override
            public CheckInTask run() {
                markSkipped();
                return this;
            }
        };
        SiteModule site = new FakeSite("modb", "墨天轮签到", skipping);
        NotificationSection section = MainApplication.runSite(site);

        site.publishStatus(null, null, section.getResult());

        assertNotNull(section);
        assertEquals("墨天轮签到", section.getTitle());
    }

    // ==================== 单站点超时 ====================

    /** 卡住不返回的任务，用来验证超时会放弃等待而不是一直等。 */
    private static final class StuckTask extends MoDbCheckInTask {
        @Override
        public CheckInTask run() {
            try {
                Thread.sleep(60000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return this;
        }
    }

    @Test(timeout = 10000)
    public void 站点超时后放弃等待并标记失败() {
        SiteModule site = new FakeSite("modb", "墨天轮签到", new StuckTask());

        long started = System.currentTimeMillis();
        NotificationSection section = MainApplication.runSiteWithTimeout(
                site, java.time.Duration.ofMillis(300));
        long elapsed = System.currentTimeMillis() - started;

        assertTrue("必须真的放弃等待，实际耗时 " + elapsed + "ms", elapsed < 5000);
        assertTrue(section.hasContent());
        assertEquals("墨天轮签到", section.getTitle());
        assertTrue("文案要说清是超时而非普通失败",
                section.getBlocks().get(0).toPlainText().contains("超时"));
        assertEquals("超时要按失败上报，让人知道今天没跑成", SiteResult.FAILED, section.getResult());
    }

    @Test(timeout = 10000)
    public void 超时不影响后续站点继续执行() {
        // 模拟一轮里「先卡住一个站点、再跑一个正常站点」。
        List<SiteModule> sites = Arrays.asList(
                new FakeSite("modb", "墨天轮签到", new StuckTask()),
                new FakeSite("tidb", "TiDB 签到", new MoDbCheckInTask() {
                    @Override
                    public CheckInTask run() {
                        markSkipped();
                        return this;
                    }
                }));

        List<NotificationSection> sections = new ArrayList<NotificationSection>();
        for (SiteModule site : sites) {
            sections.add(MainApplication.runSiteWithTimeout(site, java.time.Duration.ofMillis(300)));
        }

        assertEquals(2, sections.size());
        assertTrue("第一个站点超时", sections.get(0).getBlocks().get(0).toPlainText().contains("超时"));
        assertEquals("第二个站点照常跑完，不受前一个超时影响",
                SiteResult.SKIPPED, sections.get(1).getResult());
    }

    @Test(timeout = 10000)
    public void 超时为零表示不限时() {
        SiteModule site = new FakeSite("modb", "墨天轮签到", new MoDbCheckInTask() {
            @Override
            public CheckInTask run() {
                markSkipped();
                return this;
            }
        });

        NotificationSection section = MainApplication.runSite(site, 0);

        assertEquals(SiteResult.SKIPPED, section.getResult());
    }

    @Test
    public void 超时配置读取默认值() {
        // 留空时用默认 25 分钟；显式写 0 表示不限。
        assertEquals(25, Options.empty().integer(MainApplication.SITE_TIMEOUT_KEY, 25));
        assertEquals(10, Options.of(java.util.Collections.singletonMap(
                MainApplication.SITE_TIMEOUT_KEY, "10"))
                .integer(MainApplication.SITE_TIMEOUT_KEY, 25));
    }
}
