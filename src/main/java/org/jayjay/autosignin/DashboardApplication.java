package org.jayjay.autosignin;

import cn.hutool.core.util.StrUtil;
import org.jayjay.autosignin.config.OptionSpec;
import org.jayjay.autosignin.config.Options;
import org.jayjay.autosignin.dashboard.DashboardServer;
import org.jayjay.autosignin.dashboard.DashboardState;
import org.jayjay.autosignin.site.SiteModule;
import org.jayjay.autosignin.site.SiteModules;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * 看板容器的入口。
 * <p>
 * 之前 {@code DashboardServer.main} 直接引用站点模块来凑配置清单，
 * 让整个看板包对站点实现产生了编译期依赖。把装配根挪到这里之后：
 * <ul>
 *   <li>{@code dashboard} 包只认识 {@code SiteStatus} 与 {@code OptionSpec} 两个契约；</li>
 *   <li>站点清单、配置项来源这类「组装知识」集中在入口层，一眼能看全；</li>
 *   <li>架构测试可以断言 {@code dashboard} 不依赖 {@code site} 与 {@code task}。</li>
 * </ul>
 * 容器里的启动方式不变，仍指向这个类。
 */
public final class DashboardApplication {

    private DashboardApplication() {
    }

    public static void main(String[] args) throws IOException {
        Options options = Options.fromEnvironment();
        String user = options.text(DashboardServer.USER_KEY, null);
        String password = options.text(DashboardServer.PASSWORD_KEY, null);
        int port = options.integer(DashboardServer.PORT_KEY, 8090);
        String bind = options.text(DashboardServer.BIND_KEY, "0.0.0.0");

        if (StrUtil.isBlank(user) || StrUtil.isBlank(password)) {
            // 没配口令时不能裸奔，也不能直接退出——容器配了 restart 策略会变成无限重启，
            // 反复重启反而比停着更难排查。这里起一个只给提示的服务，所有接口一律 503。
            System.out.println("[看板] 未配置 " + DashboardServer.USER_KEY + " / "
                    + DashboardServer.PASSWORD_KEY + "，仅提供配置提示页，接口一律拒绝");
            new DashboardServer(DashboardState.empty(), "", "").startUnconfigured(bind, port);
            return;
        }

        Path stateRoot = Paths.get(options.text("DASHBOARD_STATE_DIR", "/app/dashboard-state"));
        Path configDir = Paths.get(options.text("DASHBOARD_CONFIG_DIR", "/app/dashboard-config"));
        // 实例清单可以显式配，也可以不配——不配时用默认三个，保持与原行为一致。
        List<String> instances = options.list("DASHBOARD_INSTANCES");
        if (instances.isEmpty()) {
            instances.addAll(java.util.Arrays.asList(
                    "auto-sign-in", "auto-sign-in-fanfan", "auto-sign-in-no1"));
        }
        // 配置项元数据由站点自己声明，看板只负责展示；装配在这里完成，看板包不接触站点类。
        List<OptionSpec> specs = new ArrayList<OptionSpec>();
        for (SiteModule site : SiteModules.all()) {
            specs.addAll(site.options());
        }
        // 快照过期阈值：与 StaleRunCheck 的 STALE_CHECK_HOURS 同口径，
        // 缺省 26 小时——签到每天一次，超过一天多没更新才算真的不对。
        int staleHours = options.integer(DashboardServer.STALE_HOURS_KEY, DashboardState.DEFAULT_STALE_HOURS);
        new DashboardServer(
                new DashboardState(stateRoot, instances, configDir, specs, staleHours), user, password)
                .start(bind, port);
    }

}
