package org.jayjay.autosignin;

import cn.hutool.core.util.StrUtil;
import org.jayjay.autosignin.config.OptionSpec;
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
        String user = System.getenv(DashboardServer.USER_KEY);
        String password = System.getenv(DashboardServer.PASSWORD_KEY);
        int port = integer(System.getenv(DashboardServer.PORT_KEY), 8090);
        String bind = StrUtil.blankToDefault(
                StrUtil.trimToEmpty(System.getenv(DashboardServer.BIND_KEY)), "0.0.0.0");

        if (StrUtil.isBlank(user) || StrUtil.isBlank(password)) {
            // 没配口令时不能裸奔，也不能直接退出——容器配了 restart 策略会变成无限重启，
            // 反复重启反而比停着更难排查。这里起一个只给提示的服务，所有接口一律 503。
            System.out.println("[看板] 未配置 " + DashboardServer.USER_KEY + " / "
                    + DashboardServer.PASSWORD_KEY + "，仅提供配置提示页，接口一律拒绝");
            new DashboardServer(DashboardState.empty(), "", "").startUnconfigured(bind, port);
            return;
        }

        Path stateRoot = Paths.get(StrUtil.blankToDefault(
                System.getenv("DASHBOARD_STATE_DIR"), "/app/dashboard-state"));
        Path configDir = Paths.get(StrUtil.blankToDefault(
                System.getenv("DASHBOARD_CONFIG_DIR"), "/app/dashboard-config"));
        List<String> instances = new ArrayList<String>();
        for (String name : StrUtil.blankToDefault(System.getenv("DASHBOARD_INSTANCES"),
                "auto-sign-in,auto-sign-in-fanfan,auto-sign-in-no1").split(",")) {
            if (StrUtil.isNotBlank(name)) {
                instances.add(name.trim());
            }
        }
        // 配置项元数据由站点自己声明，看板只负责展示；装配在这里完成，看板包不接触站点类。
        List<OptionSpec> specs = new ArrayList<OptionSpec>();
        for (SiteModule site : SiteModules.all()) {
            specs.addAll(site.options());
        }
        new DashboardServer(new DashboardState(stateRoot, instances, configDir, specs), user, password)
                .start(bind, port);
    }

    private static int integer(String text, int fallback) {
        try {
            return StrUtil.isBlank(text) ? fallback : Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
