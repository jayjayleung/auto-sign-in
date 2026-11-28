package org.jayjay.autosignin.dashboard;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 日志尾部读取与噪声过滤。
 * <p>
 * 首次运行会解压 Chrome，日志里大半是 {@code inflating: xxx.pak}、依赖安装报错和下载进度条，
 * 不过滤的话看板上只能看到这些过程输出，真正的签到结果反而被淹没。
 * <p>
 * 过滤规则放在资源文件 {@code dashboard/log-noise.txt} 里：换掉浏览器实现或基础镜像时
 * 只改文本，不必动代码。资源缺失或解析失败时退回内置默认规则并打一行日志，
 * 不会静默变成「什么都不过滤」（那会让看板重新被噪声淹没）。
 */
final class LogTail {

    private static final String RULES_RESOURCE = "/dashboard/log-noise.txt";
    /** 正则规则的前缀，用来和普通子串规则区分。 */
    private static final String REGEX_PREFIX = "regex:";

    /** 规则集合：子串规则与正则规则分开存，匹配时各走各的。 */
    static final class Rules {
        private final List<String> fragments;
        private final List<Pattern> patterns;

        private Rules(List<String> fragments, List<Pattern> patterns) {
            this.fragments = fragments;
            this.patterns = patterns;
        }

        boolean matches(String line) {
            for (String fragment : fragments) {
                if (line.contains(fragment)) {
                    return true;
                }
            }
            for (Pattern pattern : patterns) {
                if (pattern.matcher(line).matches()) {
                    return true;
                }
            }
            return false;
        }

        int size() {
            return fragments.size() + patterns.size();
        }
    }

    /**
     * 内置默认规则。
     * <p>
     * 与 {@code log-noise.txt} 的内容保持一致；这个兜底存在的原因是
     * 「资源文件丢失」不该改变看板行为。
     */
    private static final Rules DEFAULT = new Rules(
            java.util.Arrays.asList(
                    "[INFO]   inflating:",
                    "[INFO]  extracting:",
                    "[INFO]    creating:",
                    "[INFO] + ",
                    "has no installation candidate",
                    "Unable to locate package",
                    "is only available from another source",
                    "This may mean that the package is missing"),
            java.util.Arrays.asList(
                    Pattern.compile("^\\d+\\s+\\d+(\\.\\d+)?[KMG]?\\s+\\d+\\s+\\d+(\\.\\d+)?[KMG]?\\s+\\d+\\s+\\d+.*"),
                    Pattern.compile("^\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d+ \\[INFO\\]\\s+\\d+\\s+\\d+[KMG]?.*")));

    /** 启动时解析一次；解析失败退回默认并留痕。 */
    private static final Rules RULES = load();

    private LogTail() {
    }

    /**
     * 读文件末尾若干行（过滤噪声后）。
     */
    static String read(Path file, int lines) {
        List<String> kept = new ArrayList<String>();
        for (String line : StateFiles.lines(file)) {
            if (!isNoise(line)) {
                kept.add(line);
            }
        }
        int from = Math.max(0, kept.size() - Math.max(1, lines));
        return String.join("\n", kept.subList(from, kept.size()));
    }

    /** 浏览器解压、依赖安装、下载进度条之类的过程输出，对看板没有价值。 */
    static boolean isNoise(String line) {
        return RULES.matches(line == null ? "" : line.trim());
    }

    /**
     * 从 jar 内资源读规则。读不到或一条有效规则都没有时用内置默认，
     * 并打印一行提示——不能静默降级，否则「过滤失效」会以「日志变得很吵」的形式
     * 慢慢恶化，而没人知道原因。
     */
    private static Rules load() {
        try (InputStream input = LogTail.class.getResourceAsStream(RULES_RESOURCE)) {
            if (input == null) {
                System.out.println("[看板] 日志过滤规则缺失，使用内置默认规则");
                return DEFAULT;
            }
            String text = new String(readAll(input), StandardCharsets.UTF_8);
            Rules parsed = parse(text);
            if (parsed.size() == 0) {
                System.out.println("[看板] 日志过滤规则为空，使用内置默认规则");
                return DEFAULT;
            }
            return parsed;
        } catch (Exception e) {
            System.out.println("[看板] 日志过滤规则加载失败（" + e.getMessage() + "），使用内置默认规则");
            return DEFAULT;
        }
    }

    /** 解析规则文本：忽略注释与空行，{@code regex:} 开头按正则处理。 */
    static Rules parse(String text) {
        List<String> fragments = new ArrayList<String>();
        List<Pattern> patterns = new ArrayList<Pattern>();
        for (String raw : (text == null ? "" : text).split("\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith(REGEX_PREFIX)) {
                String expression = line.substring(REGEX_PREFIX.length()).trim();
                if (expression.isEmpty()) {
                    continue;
                }
                try {
                    patterns.add(Pattern.compile(expression));
                } catch (Exception e) {
                    // 单条正则写错不该让整份规则失效，跳过它并留痕。
                    System.out.println("[看板] 日志规则正则无效，已跳过：" + expression);
                }
                continue;
            }
            fragments.add(line);
        }
        return new Rules(fragments, patterns);
    }

    /** 当前生效的规则条数，供测试断言。 */
    static int ruleCount() {
        return RULES.size();
    }

    private static byte[] readAll(InputStream input) throws java.io.IOException {
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int count;
        while ((count = input.read(buffer)) != -1) {
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }
}
