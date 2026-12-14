package org.jayjay.autosignin.site;

import org.jayjay.autosignin.config.OptionSpec;
import org.jayjay.autosignin.config.Options;
import org.jayjay.autosignin.entity.SiteResult;
import org.jayjay.autosignin.state.StatusWriter;
import org.jayjay.autosignin.task.CheckInTask;
import org.jayjay.autosignin.task.MoDbCheckInTask;
import org.jayjay.autosignin.task.TiDbCheckInTask;
import org.jayjay.autosignin.task.WatchaCheckInTask;
import org.jayjay.autosignin.task.WatchaState;
import org.jayjay.autosignin.task.YongHoneCheckInTask;
import org.jayjay.autosignin.task.YunqiaoCheckInTask;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/**
 * 六个站点的模块声明。
 * <p>
 * 这些类只有两件事：给出站点标识与配置清单，以及构造任务。
 * 把配置清单放在这里而不是看板里，是因为只有站点自己知道它读哪些键、
 * 哪些是秘密、哪个开关留空时默认开还是关。
 */
public final class SiteModules {

    private SiteModules() {
    }

    public static List<SiteModule> all() {
        return Arrays.asList(
                new MoDb(),
                new TiDb(),
                new YongHone(),
                new Yunqiao(),
                new Watcha(),
                new Siemens());
    }

    /** 墨天轮。 */
    public static final class MoDb implements SiteModule {
        @Override
        public String id() {
            return "modb";
        }

        @Override
        public String title() {
            return "墨天轮签到";
        }

        @Override
        public CheckInTask newTask() {
            return new MoDbCheckInTask();
        }

        @Override
        public List<OptionSpec> options() {
            return Arrays.asList(
                    OptionSpec.secret("MODB_USERNAME", "墨天轮", "账号"),
                    OptionSpec.secret("MODB_PASSWORD", "墨天轮", "密码"));
        }

        @Override
        public void publishStatus(Path stateDir, Path sharedDir, SiteResult result) {
            SimpleStatus.publish(stateDir, id(), title(), result);
        }
    }

    /** TiDB 社区。用户名密码与 Cookie 二选一，由 TIDB_LOGIN_MODE 决定。 */
    public static final class TiDb implements SiteModule {
        @Override
        public String id() {
            return "tidb";
        }

        @Override
        public String title() {
            return "TiDB 签到";
        }

        @Override
        public CheckInTask newTask() {
            return new TiDbCheckInTask();
        }

        @Override
        public List<OptionSpec> options() {
            return Arrays.asList(
                    OptionSpec.builder("TIDB_LOGIN_MODE", "TiDB").label("登录方式").build(),
                    OptionSpec.secret("TIDB_USERNAME", "TiDB", "账号"),
                    OptionSpec.secret("TIDB_PASSWORD", "TiDB", "密码"),
                    OptionSpec.secret("TIDB_COOKIE", "TiDB", "Cookie"));
        }

        @Override
        public void publishStatus(Path stateDir, Path sharedDir, SiteResult result) {
            SimpleStatus.publish(stateDir, id(), title(), result);
        }
    }

    /** 永洪社区。 */
    public static final class YongHone implements SiteModule {
        @Override
        public String id() {
            return "yonghong";
        }

        @Override
        public String title() {
            return "永洪签到";
        }

        @Override
        public CheckInTask newTask() {
            return new YongHoneCheckInTask();
        }

        @Override
        public List<OptionSpec> options() {
            return Arrays.asList(
                    OptionSpec.secret("YH_USERNAME", "永洪", "账号"),
                    OptionSpec.secret("YH_PASSWORD", "永洪", "密码"));
        }

        @Override
        public void publishStatus(Path stateDir, Path sharedDir, SiteResult result) {
            SimpleStatus.publish(stateDir, id(), title(), result);
        }
    }

    /** 云桥积分中心。支持多账号，序号后缀 1/2 优先于无序号。 */
    public static final class Yunqiao implements SiteModule {
        @Override
        public String id() {
            return "yunqiao";
        }

        @Override
        public String title() {
            return "云桥签到";
        }

        @Override
        public CheckInTask newTask() {
            return new YunqiaoCheckInTask();
        }

        @Override
        public List<OptionSpec> options() {
            return Arrays.asList(
                    OptionSpec.secret("YUNQIAO_USERNAME", "云桥", "账号"),
                    OptionSpec.secret("YUNQIAO_PASSWORD", "云桥", "密码"),
                    OptionSpec.secret("YUNQIAO_USERNAME_1", "云桥", "账号 1"),
                    OptionSpec.secret("YUNQIAO_PASSWORD_1", "云桥", "密码 1"),
                    OptionSpec.secret("YUNQIAO_USERNAME_2", "云桥", "账号 2"),
                    OptionSpec.secret("YUNQIAO_PASSWORD_2", "云桥", "密码 2"));
        }

        @Override
        public void publishStatus(Path stateDir, Path sharedDir, SiteResult result) {
            SimpleStatus.publish(stateDir, id(), title(), result);
        }
    }

    /** 观猹任务中心。写操作默认全关，开启需要文案接口。 */
    public static final class Watcha implements SiteModule {
        @Override
        public String id() {
            return "watcha";
        }

        @Override
        public String title() {
            return "观猹签到";
        }

        @Override
        public CheckInTask newTask() {
            return new WatchaCheckInTask();
        }

        @Override
        public List<OptionSpec> options() {
            return Arrays.asList(
                    OptionSpec.secret("WATCHA_USERNAME", "观猹", "账号"),
                    OptionSpec.secret("WATCHA_PASSWORD", "观猹", "密码"),
                    OptionSpec.switchSpec("WATCHA_AUTO_REVIEW", "观猹", true),
                    OptionSpec.switchSpec("WATCHA_PUBLISH_REVIEW", "观猹", false),
                    OptionSpec.switchSpec("WATCHA_PUBLISH_POST", "观猹", false),
                    OptionSpec.switchSpec("WATCHA_BROWSER", "观猹", false));
        }

        @Override
        public void publishStatus(Path stateDir, Path sharedDir, SiteResult result) {
            StatusWriter.write(stateDir, WatchaStatus.build(new WatchaState(
                    stateDir, Options.fromEnvironment().asMap()), result));
        }
    }

    /** 西门子工业支持中心。 */
    public static final class Siemens implements SiteModule {
        @Override
        public String id() {
            return "siemens";
        }

        @Override
        public String title() {
            return "西门子签到";
        }

        @Override
        public CheckInTask newTask() {
            return new org.jayjay.autosignin.task.SiemensCheckInTask();
        }

        @Override
        public List<OptionSpec> options() {
            return Arrays.asList(
                    OptionSpec.secret("SIEMENS_USERNAME", "西门子", "账号"),
                    OptionSpec.secret("SIEMENS_PASSWORD", "西门子", "密码"),
                    OptionSpec.switchSpec("SIEMENS_ENABLED", "西门子", true),
                    OptionSpec.switchSpec("SIEMENS_DAILY_TASKS", "西门子", true),
                    OptionSpec.switchSpec("SIEMENS_STORY_POST", "西门子", true));
        }

        @Override
        public void publishStatus(Path stateDir, Path sharedDir, SiteResult result) {
            SiemensStatus.publish(stateDir, sharedDir, result);
        }
    }
}
