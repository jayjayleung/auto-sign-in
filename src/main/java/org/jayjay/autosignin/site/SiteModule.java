package org.jayjay.autosignin.site;

import org.jayjay.autosignin.config.OptionSpec;
import org.jayjay.autosignin.task.CheckInTask;

import java.util.Collections;
import java.util.List;

/**
 * 一个签到站点的模块声明。
 * <p>
 * 这是「新增站点只改一处」的落点：站点标识、通知标题、配置清单、任务构造全在这里，
 * {@link Sites} 负责把它们收集起来交给入口与配置矩阵。
 * <p>
 * 注意看板**不调用**这个接口——它只读 {@code state/status/<site>.json} 快照，
 * 因此新增站点不需要动看板任何一行。
 * <p>
 * 当前阶段任务仍从进程环境变量读配置，所以 {@link #newTask()} 不带参数；
 * 后续把配置读取收敛到 {@code Options} 时，这里再加一个重载即可，
 * 不影响看板侧的任何代码。
 */
public interface SiteModule {

    /** 站点标识：同时是快照文件名，只允许小写字母、数字与连字符。 */
    String id();

    /** 通知分组标题，如「西门子签到」；也是页面上显示的名字。 */
    String title();

    /** 构造一个新的任务实例。每次运行都要新建，任务内部会累积本次运行的状态。 */
    CheckInTask newTask();

    /**
     * 本站点用到的配置项元数据（不含值）。
     * <p>
     * 看板据此算「配了几项」与开关状态；秘密项必须标 {@code secret}，
     * 否则可能被配置矩阵当成普通键展示。
     */
    default List<OptionSpec> options() {
        return Collections.emptyList();
    }

    /**
     * 运行结束后把本站点的健康状态写成快照，供看板读取。
     * <p>
     * 只有站点自己知道自己的状态文件叫什么、字段什么意思，所以这一步放在站点侧；
     * 看板只认 {@code SiteStatus} 契约，不认任何一个站点的文件名。
     * <p>
     * 默认不实现：新增站点可以先不提供状态，看板会显示「状态不可读」而不是报错。
     *
     * @param stateDir  本实例的状态目录
     * @param sharedDir 多实例共享目录；不存在时传 null
     * @param result    本次运行的结果状态，供快照判定 overall level
     */
    default void publishStatus(java.nio.file.Path stateDir, java.nio.file.Path sharedDir,
                               org.jayjay.autosignin.entity.SiteResult result) {
    }
}
