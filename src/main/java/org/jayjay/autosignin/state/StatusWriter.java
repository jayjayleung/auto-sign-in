package org.jayjay.autosignin.state;

import cn.hutool.core.util.StrUtil;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 站点健康快照的读写。
 * <p>
 * 写走 {@link StateStore#writeAtomic}，读失败一律返回原因而不是 null：
 * 看板要能把「哪个站点、为什么读不出来」显示出来，不能静默当空。
 * <p>
 * 目录结构：{@code <state>/status/<site>.json}，一个实例一份，互相隔离。
 */
public final class StatusWriter {

    /** 快照子目录名，与 run-history、logs 并列。 */
    public static final String DIR_NAME = "status";

    private StatusWriter() {
    }

    /** 快照目录；{@code stateDir} 为空时返回 null。 */
    public static Path directory(Path stateDir) {
        return stateDir == null ? null : stateDir.resolve(DIR_NAME);
    }

    /** 单个站点的快照文件。 */
    public static Path file(Path stateDir, String site) {
        Path dir = directory(stateDir);
        if (dir == null || StrUtil.isBlank(site)) {
            return null;
        }
        return dir.resolve(site.trim() + ".json");
    }

    /**
     * 原子写入。失败只打日志不抛异常：快照是观测数据，
     * 写不进去不该影响签到本身。
     *
     * @return 写入的文件；失败或参数不全时返回 null
     */
    public static Path write(Path stateDir, SiteStatus status) {
        if (status == null || status.site().isEmpty()) {
            return null;
        }
        Path target = file(stateDir, status.site());
        if (target == null) {
            return null;
        }
        return StateStore.of(stateDir).writeAtomic(target, status.toJson().toString());
    }

    /** 读取单个站点的快照；不存在或损坏时返回带原因的失败结果。 */
    public static SiteStatus.Parsed read(Path stateDir, String site) {
        Path file = file(stateDir, site);
        if (file == null || !Files.isRegularFile(file)) {
            return SiteStatus.parse("");
        }
        return SiteStatus.parse(StateStore.readText(file));
    }

    /** 快照是否可读；看板用它决定要不要显示「状态不可读」。 */
    public static boolean exists(Path stateDir, String site) {
        Path file = file(stateDir, site);
        return file != null && Files.isRegularFile(file);
    }
}
