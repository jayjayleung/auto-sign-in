package org.jayjay.autosignin.site;

import cn.hutool.core.util.StrUtil;
import org.jayjay.autosignin.entity.MessageBlock;
import org.jayjay.autosignin.entity.MessageLine;
import org.jayjay.autosignin.entity.SiteResult;
import org.jayjay.autosignin.history.RunHistory;
import org.jayjay.autosignin.state.SiteStatus;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 没有独立状态文件的站点的快照。
 * <p>
 * 墨天轮、TiDB、永洪、云桥都不落自己的标记文件，但它们的结果会写进运行记录。
 * 所以这里从最近一次运行记录里取出该站点的分组，压成「结果」卡片——
 * 这样页面看到的是真实的签到产出（积分、连续天数、失败原因），
 * 而不是一句「正常」。
 * <p>
 * 找不到运行记录时只给本次结果，不编造内容。
 */
final class SimpleStatus {

    /** 从运行记录里取多少条消息块，够覆盖一个站点的一次结果。 */
    private static final int MAX_BLOCKS = 12;

    private SimpleStatus() {
    }

    static SiteStatus build(Path stateDir, String site, String title, SiteResult result) {
        SiteStatus.Level level = levelOf(result);
        String text = textOf(result);

        SiteStatus.Builder builder = SiteStatus.builder(site)
                .title(title)
                .updatedAt(StatusFiles.now())
                .level(level)
                .applied(result != SiteResult.SKIPPED)
                .headline(text);

        // 上次运行的产出才是页面真正要看的东西；没有记录时退回一句「本次结果」。
        List<MessageBlock> blocks = latestBlocks(stateDir, title);
        if (blocks.isEmpty()) {
            builder.card(SiteStatus.Card.of("本次运行",
                    java.util.Collections.singletonList(SiteStatus.Field.of("结果", text, level))));
        } else {
            builder.card(SiteStatus.Card.of("上次结果", blockFields(blocks)));
        }
        addResultProblem(builder, result);
        return builder.build();
    }

    /**
     * 从最近若干条运行记录里找该站点的分组。
     * <p>
     * 只找最近 3 条：站点没跑的时候记录里根本没有它，翻太多条只是白读文件。
     */
    private static List<MessageBlock> latestBlocks(Path stateDir, String title) {
        List<cn.hutool.json.JSONObject> records = RunHistory.read(stateDir, 3);
        for (cn.hutool.json.JSONObject record : records) {
            cn.hutool.json.JSONArray sections = record.getJSONArray("sections");
            if (sections == null) {
                continue;
            }
            for (int index = 0; index < sections.size(); index++) {
                cn.hutool.json.JSONObject section = sections.getJSONObject(index);
                if (section != null && title.equals(section.getStr("title"))) {
                    return blocksOf(section);
                }
            }
        }
        return java.util.Collections.emptyList();
    }

    /** 把运行记录里的块结构还原成纯文本行。 */
    private static List<MessageBlock> blocksOf(cn.hutool.json.JSONObject section) {
        List<MessageBlock> blocks = new ArrayList<MessageBlock>();
        cn.hutool.json.JSONArray raw = section.getJSONArray("blocks");
        if (raw == null) {
            return blocks;
        }
        for (int index = 0; index < raw.size() && blocks.size() < MAX_BLOCKS; index++) {
            cn.hutool.json.JSONObject item = raw.getJSONObject(index);
            if (item == null) {
                continue;
            }
            MessageBlock block = new MessageBlock();
            cn.hutool.json.JSONArray lines = item.getJSONArray("lines");
            if (lines == null) {
                continue;
            }
            for (int line = 0; line < lines.size(); line++) {
                cn.hutool.json.JSONObject lineJson = lines.getJSONObject(line);
                if (lineJson == null) {
                    continue;
                }
                MessageLine messageLine = new MessageLine();
                cn.hutool.json.JSONArray parts = lineJson.getJSONArray("parts");
                if (parts == null) {
                    continue;
                }
                for (int part = 0; part < parts.size(); part++) {
                    cn.hutool.json.JSONObject item2 = parts.getJSONObject(part);
                    if (item2 == null) {
                        continue;
                    }
                    String text = StrUtil.nullToEmpty(item2.getStr("text"));
                    if (item2.getBool("bold", false)) {
                        messageLine.appendBold(text);
                    } else {
                        messageLine.append(text);
                    }
                }
                block.addLine(messageLine);
            }
            if (!block.isBlank()) {
                blocks.add(block);
            }
        }
        return blocks;
    }

    /** 每个消息块压成一行字段；标签用序号，避免页面出现空标签。 */
    private static List<SiteStatus.Field> blockFields(List<MessageBlock> blocks) {
        List<SiteStatus.Field> fields = new ArrayList<SiteStatus.Field>();
        for (MessageBlock block : blocks) {
            String text = block.toPlainText().replace('\n', ' ').trim();
            if (!text.isEmpty()) {
                fields.add(SiteStatus.Field.of("·", text));
            }
        }
        return fields;
    }

    static SiteStatus build(String site, String title, SiteResult result) {
        SiteStatus.Level level = levelOf(result);
        String text = textOf(result);
        List<SiteStatus.Field> fields = new ArrayList<SiteStatus.Field>();
        fields.add(SiteStatus.Field.of("本次结果", text, level));

        SiteStatus.Builder builder = SiteStatus.builder(site)
                .title(title)
                .updatedAt(StatusFiles.now())
                .level(level)
                .applied(result != SiteResult.SKIPPED)
                .headline(text)
                .card(SiteStatus.Card.of("本次运行", fields));
        addResultProblem(builder, result);
        return builder.build();
    }

    /**
     * 把本次结果说成人话，同时避免「签到成功」和「本次签到失败」并存。
     * <p>
     * FAILED 才是签到本身没成；PARTIAL 是签到成了、后续动作真失败（如猹评提交被拒），
     * 两种都标红，但文案必须不同，否则卡片正文写着「签到成功」而问题列表写「签到失败」。
     */
    private static void addResultProblem(SiteStatus.Builder builder, SiteResult result) {
        if (result == SiteResult.FAILED) {
            builder.problem("本次签到失败");
        } else if (result == SiteResult.PARTIAL) {
            builder.problem("签到成功，但有一项没做完");
        }
    }

    /** 按配置关闭是用户的主动选择，显示成「未知」级提示，不算问题。 */
    private static SiteStatus.Level levelOf(SiteResult result) {
        if (result == SiteResult.FAILED || result == SiteResult.PARTIAL) {
            return SiteStatus.Level.BAD;
        }
        return result == SiteResult.SKIPPED ? SiteStatus.Level.MUTE : SiteStatus.Level.OK;
    }

    private static String textOf(SiteResult result) {
        if (result == SiteResult.FAILED) {
            return "签到失败";
        }
        if (result == SiteResult.PARTIAL) {
            return "部分未完成";
        }
        return result == SiteResult.SKIPPED ? "已按配置关闭" : "正常";
    }

    /** 供只有「本次结果」的站点复用：把快照写进状态目录。 */
    static Path publish(Path stateDir, String site, String title, SiteResult result) {
        return org.jayjay.autosignin.state.StatusWriter.write(stateDir, build(stateDir, site, title, result));
    }
}
