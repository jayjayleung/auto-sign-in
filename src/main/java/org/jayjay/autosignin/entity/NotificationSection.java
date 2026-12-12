package org.jayjay.autosignin.entity;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 一个签到任务的通知分组，包含分组标题及该任务产生的消息块。
 */
@Data
@NoArgsConstructor
public class NotificationSection {

    private String title;

    private List<MessageBlock> blocks;

    /**
     * 本次运行的结果状态。
     * <p>
     * 缺省为 {@link SiteResult#OK}，这样尚未改造的站点行为不变。
     * 统计异常数只看这个字段，不再从文案里猜。
     */
    private SiteResult result = SiteResult.OK;

    public NotificationSection(String title, List<MessageBlock> blocks) {
        this.title = title;
        this.blocks = blocks;
        this.result = SiteResult.OK;
    }

    /** 带状态的构造，任务按本项结果显式声明。 */
    public NotificationSection(String title, List<MessageBlock> blocks, SiteResult result) {
        this.title = title;
        this.blocks = blocks;
        this.result = result == null ? SiteResult.OK : result;
    }

    /**
     * 只有标题和至少一个非空消息块同时存在时，该任务结果才参与通知。
     */
    public boolean hasContent() {
        return StrUtil.isNotBlank(title)
                && CollUtil.isNotEmpty(blocks)
                && blocks.stream().anyMatch(block -> block != null && !block.isBlank());
    }

    /**
     * 本次是否算异常，用于推送标题与运行记录的异常数。
     * <p>
     * 包含 {@link SiteResult#PARTIAL}：签到成功但猹评/发帖真的失败了，也要在标题里体现，
     * 否则「标题 0 异常」与正文里的「任务结果：未完成」又互相矛盾——那正是这次要修的毛病。
     */
    public boolean failed() {
        return result == SiteResult.FAILED || result == SiteResult.PARTIAL;
    }
}
