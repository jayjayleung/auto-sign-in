package org.jayjay.autosignin.dashboard;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 日志噪声规则的外置与解析。
 * <p>
 * 规则从代码移到资源文件之后，有两个新风险需要钉住：
 * <ul>
 *   <li>资源文件丢失或写空 → 不能静默变成「什么都不过滤」，那会让看板重新被噪声淹没；</li>
 *   <li>单条正则写错 → 不能拖垮整份规则。</li>
 * </ul>
 */
public class LogTailRulesTest {

    @Test
    public void 内置规则能过滤掉Chrome解压噪声() {
        assertTrue(LogTail.isNoise("[INFO]   inflating: chrome-linux64/nacl_helper"));
        assertTrue(LogTail.isNoise("[INFO] + 安装完成"));
    }

    @Test
    public void 内置规则能过滤掉apt报错() {
        assertTrue(LogTail.isNoise("E: Unable to locate package chromium"));
        assertTrue(LogTail.isNoise("Package npm has no installation candidate"));
    }

    @Test
    public void 进度条按正则过滤() {
        assertTrue(LogTail.isNoise(" 42  176M   42 75.2M    0     0   461k      0  0:06:32"));
    }

    @Test
    public void 真正的签到日志不会被误杀() {
        assertFalse(LogTail.isNoise("[墨天轮] 签到任务开始"));
        assertFalse(LogTail.isNoise("[观猹] 今日已签到"));
        assertFalse("[看板] 已启动不是噪声", LogTail.isNoise("[看板] 已启动：http://0.0.0.0:8090/"));
    }

    @Test
    public void 空行与null不会崩() {
        assertFalse(LogTail.isNoise(""));
        assertFalse(LogTail.isNoise(null));
    }

    @Test
    public void 资源文件已被打进jar() {
        assertTrue("规则条数应大于内置默认的 10 条，说明读到了资源文件",
                LogTail.ruleCount() >= 10);
    }

    /**
     * 资源文件与内置默认规则必须保持等价。
     * <p>
     * 内置默认存在的意义是「资源丢了也不改变看板行为」，所以两边过滤结果必须一致；
     * 改了文本规则却忘了同步默认值，会退化成「资源在/不在两种行为」。
     */
    @Test
    public void 资源规则与内置默认规则行为一致() throws Exception {
        String text;
        try (java.io.InputStream input = LogTail.class.getResourceAsStream("/dashboard/log-noise.txt")) {
            assertTrue("资源文件必须存在", input != null);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) {
                out.write(buffer, 0, count);
            }
            text = new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        }
        LogTail.Rules fromFile = LogTail.parse(text);

        String[] samples = {
                "[INFO]   inflating: chrome-linux64/nacl_helper",
                "[INFO]  extracting: x.pak",
                "[INFO]    creating: y.bin",
                "[INFO] + 安装完成",
                "E: Unable to locate package chromium",
                "Package npm has no installation candidate",
                "is only available from another source",
                "This may mean that the package is missing",
                " 42  176M   42 75.2M    0     0   461k      0  0:06:32",
                "[墨天轮] 签到任务开始",
                "[观猹] 今日已签到",
                "[看板] 已启动：http://0.0.0.0:8090/"
        };
        for (String sample : samples) {
            assertEquals("内外规则对同一行的判断必须一致：" + sample,
                    LogTail.isNoise(sample), fromFile.matches(sample.trim()));
        }
    }

    // ==================== 解析器 ====================

    @Test
    public void 解析忽略注释与空行() {
        LogTail.Rules rules = LogTail.parse("# 注释\n\n  \n[INFO] + \n");

        assertEquals(1, rules.size());
        assertTrue(rules.matches("[INFO] + 完成"));
    }

    @Test
    public void 正则规则按前缀区分() {
        LogTail.Rules rules = LogTail.parse("regex:^\\d+$\n普通文本\n");

        assertEquals(2, rules.size());
        assertTrue("正则匹配整行", rules.matches("12345"));
        assertTrue("子串规则", rules.matches("这是普通文本内容"));
        assertFalse(rules.matches("12a45"));
    }

    @Test
    public void 单条正则写错只跳过它() {
        LogTail.Rules rules = LogTail.parse("regex:[unclosed\n正常规则\n");

        assertEquals("坏正则被跳过，好的规则仍然生效", 1, rules.size());
        assertTrue(rules.matches("包含正常规则的行"));
    }

    @Test
    public void 空文本解析出零条规则() {
        assertEquals(0, LogTail.parse("").size());
        assertEquals(0, LogTail.parse(null).size());
        assertEquals(0, LogTail.parse("# 只有注释\n").size());
    }

    @Test
    public void regex前缀后面为空时被跳过() {
        assertEquals(0, LogTail.parse("regex:\nregex:   \n").size());
    }
}
