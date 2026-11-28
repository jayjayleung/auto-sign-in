package org.jayjay.autosignin;

import org.junit.Assume;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 依赖方向守卫：把分层约束钉在测试里，而不是写在文档里靠自觉。
 * <p>
 * 规则是「某层不许依赖某层」。违反时失败信息会列出具体文件与被依赖的类，
 * 便于判断该改代码还是该改规则。
 * <p>
 * 同时守住豁免清单自身的寿命：{@link #KNOWN_VIOLATIONS} 里每一项都必须仍然是真实违规，
 * 修好之后不删这一项测试就会失败。这样豁免只减不增，不会慢慢腐化成永久例外。
 * <p>
 * 扫描的是源码文本而不是编译产物：这里要约束「谁引用谁」，
 * class 文件里的常量池会把间接依赖也算进来，反而看不出真实意图。
 */
public class ArchitectureTest {

    private static final String ROOT_PACKAGE = "org.jayjay.autosignin";

    /** 分层规则：key 是被约束的包，value 是它不许依赖的包（含其子包）。 */
    private static final Map<String, String[]> FORBIDDEN = new LinkedHashMap<String, String[]>();

    static {
        // 消息模型是叶子，不许反向认识任何实现细节。
        FORBIDDEN.put(ROOT_PACKAGE + ".entity", new String[]{
                ROOT_PACKAGE + ".task",
                ROOT_PACKAGE + ".dashboard",
                ROOT_PACKAGE + ".history",
                ROOT_PACKAGE + ".util",
                ROOT_PACKAGE + ".MainApplication",
                ROOT_PACKAGE + ".StaleRunCheck"});
        // 通用工具不认识业务：不依赖站点任务、看板、运行记录。
        FORBIDDEN.put(ROOT_PACKAGE + ".util", new String[]{
                ROOT_PACKAGE + ".task",
                ROOT_PACKAGE + ".dashboard",
                ROOT_PACKAGE + ".history"});
        // 运行记录只依赖模型与渲染，不知道站点和看板。
        FORBIDDEN.put(ROOT_PACKAGE + ".history", new String[]{
                ROOT_PACKAGE + ".task",
                ROOT_PACKAGE + ".dashboard"});
        // 站点任务不认识看板和运行记录；站点产出通过 NotificationSection 往上走。
        FORBIDDEN.put(ROOT_PACKAGE + ".task", new String[]{
                ROOT_PACKAGE + ".dashboard",
                ROOT_PACKAGE + ".history"});
        // 看板只读模型、运行记录与快照契约，不许认识站点实现。
        // 站点标识、配置项元数据这类装配知识一律放在 app 层（DashboardApplication）。
        FORBIDDEN.put(ROOT_PACKAGE + ".dashboard", new String[]{
                ROOT_PACKAGE + ".task",
                ROOT_PACKAGE + ".site"});
    }

    /**
     * 已知违规：{相对源码根的路径, 它引用了的不该引用的包}。
     * <p>
     * 空表示当前没有豁免。新增豁免必须同时说明原因与计划修复的阶段，
     * 且「豁免已过期」这条测试会强制在修好后删除。
     */
    private static final String[][] KNOWN_VIOLATIONS = {
    };

    @Test
    public void 分层依赖方向不被违反() throws Exception {
        List<String> violations = new ArrayList<String>();
        for (Reference reference : scan(sourceRoot())) {
            String[] forbidden = FORBIDDEN.get(reference.packageName);
            if (forbidden == null || !matches(forbidden, reference.target)) {
                continue;
            }
            if (isKnownViolation(reference)) {
                continue;
            }
            violations.add(reference.file + " 引用了 " + reference.target
                    + "（" + reference.packageName + " 不依赖 " + matched(forbidden, reference.target) + "）");
        }
        if (!violations.isEmpty()) {
            fail("分层被打穿：\n  " + String.join("\n  ", violations));
        }
    }

    @Test
    public void 豁免清单里每一项都仍然是真实违规() throws Exception {
        List<Reference> references = scan(sourceRoot());
        List<String> stale = new ArrayList<String>();
        for (String[] known : KNOWN_VIOLATIONS) {
            boolean stillViolating = false;
            for (Reference reference : references) {
                if (endsWith(reference.file, known[0]) && matches(new String[]{known[1]}, reference.target)) {
                    stillViolating = true;
                    break;
                }
            }
            if (!stillViolating) {
                stale.add(known[0] + " 已不再引用 " + known[1] + "，请从 KNOWN_VIOLATIONS 删掉这一项");
            }
        }
        if (!stale.isEmpty()) {
            fail("豁免清单过期：\n  " + String.join("\n  ", stale));
        }
    }

    @Test
    public void 消息模型不带任何内部依赖() throws Exception {
        List<String> dependencies = new ArrayList<String>();
        for (Reference reference : scan(sourceRoot())) {
            if (reference.packageName.equals(ROOT_PACKAGE + ".entity")) {
                dependencies.add(reference.target);
            }
        }
        assertTrue("entity 包应当没有任何内部依赖，实际引用了：" + dependencies, dependencies.isEmpty());
    }

    /**
     * 配置读取只允许出现在 {@code config.Options}。
     * <p>
     * 改造前 {@code System.getenv} 散在 12 个文件、21 处，同一个「留空取默认」
     * 的语义被各站点各实现一遍，测试也只能靠改环境变量。收敛后新增调用点必须走 Options。
     */
    @Test
    public void 环境变量只在配置入口读取() throws Exception {
        List<String> offenders = new ArrayList<String>();
        for (Path file : javaFiles(sourceRoot())) {
            String source = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            String relative = sourceRoot().relativize(file).toString().replace('\\', '/');
            if (relative.endsWith("config/Options.java")) {
                continue;
            }
            for (String line : source.split("\n")) {
                String trimmed = line.trim();
                // 注释里提到 System.getenv 是在解释历史，不算违规。
                if (trimmed.startsWith("*") || trimmed.startsWith("//")) {
                    continue;
                }
                if (trimmed.contains("System.getenv")) {
                    offenders.add(relative);
                    break;
                }
            }
        }
        if (!offenders.isEmpty()) {
            fail("配置读取必须走 config.Options，以下文件直接读了环境变量：\n  "
                    + String.join("\n  ", offenders));
        }
    }

    /**
     * 状态文件读写只允许经过 {@code state.StateStore}。
     * <p>
     * 改造前有 14 处裸 {@code Files.write}，其中锁定探测与会话文件是非原子的：
     * 写到一半被 kill 就留下半截 JSON，读回来当空处理，数据静默丢失。
     * <p>
     * 读侧同理：首轮只收敛了写，读仍有 19 处 {@code new String(Files.readAllBytes(...))}
     * 与 6 处 {@code Files.readAllLines}，各写各的容错。现在统一走
     * StateStore.readText / readLines，失败时的行为由一处保证。
     */
    @Test
    public void 状态读写统一走StateStore() throws Exception {
        List<String> offenders = new ArrayList<String>();
        for (Path file : javaFiles(sourceRoot())) {
            String source = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            String relative = sourceRoot().relativize(file).toString().replace('\\', '/');
            if (relative.endsWith("state/StateStore.java")) {
                continue;
            }
            for (String line : source.split("\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("*") || trimmed.startsWith("//")) {
                    continue;
                }
                if (trimmed.contains("Files.write(") || trimmed.contains("Files.readAllBytes(")
                        || trimmed.contains("Files.readAllLines(")) {
                    offenders.add(relative);
                    break;
                }
            }
        }
        if (!offenders.isEmpty()) {
            fail("状态读写必须走 StateStore（writeAtomic / readText / readLines），以下文件有裸 IO：\n  "
                    + String.join("\n  ", offenders));
        }
    }

    /**
     * HTTP 响应必须用 try-with-resources 关闭。
     * <p>
     * {@code HttpResponse} 持有底层连接，Hutool 默认不复用连接池，不关就是每次请求
     * 泄漏一个 socket。改造前 18 处赋值里有 10 处没关——短期看不出问题，
     * 但这是一类只会越积越多、且很难归因的缺陷。
     */
    @Test
    public void Http响应必须关闭() throws Exception {
        List<String> offenders = new ArrayList<String>();
        for (Path file : javaFiles(sourceRoot())) {
            String relative = sourceRoot().relativize(file).toString().replace('\\', '/');
            String source = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            for (String line : source.split("\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("*") || trimmed.startsWith("//")) {
                    continue;
                }
                // 只有「声明式赋值且没有 try(」才算违规；try (HttpResponse x = ...) 是正确写法。
                if (trimmed.startsWith("HttpResponse ") && trimmed.contains("=")
                        && !trimmed.startsWith("try")
                        && !source.contains("try (HttpResponse " + trimmed.split("\\s+")[1])) {
                    offenders.add(relative + " → " + trimmed);
                    break;
                }
            }
        }
        if (!offenders.isEmpty()) {
            fail("HTTP 响应必须放进 try-with-resources 关闭：\n  "
                    + String.join("\n  ", offenders));
        }
    }

    /**
     * AI 接口调用只允许出现在 {@code util.AiClient}。
     * <p>
     * 改造前三处各拼一份 {@code /chat/completions}：AiClient、ContentBank、
     * SiemensCheckInTask，超时与错误处理各自维护，改一处很难同步到另外两处。
     */
    @Test
    public void AI调用统一走AiClient() throws Exception {
        List<String> offenders = new ArrayList<String>();
        for (Path file : javaFiles(sourceRoot())) {
            String relative = sourceRoot().relativize(file).toString().replace('\\', '/');
            if (relative.endsWith("util/AiClient.java")) {
                continue;
            }
            String source = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            for (String line : source.split("\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("*") || trimmed.startsWith("//")) {
                    continue;
                }
                // 只认真正的请求拼接，注释里解释历史不算。
                if (trimmed.contains("\"/chat/completions\"") || trimmed.contains("\"/responses\"")) {
                    offenders.add(relative);
                    break;
                }
            }
        }
        if (!offenders.isEmpty()) {
            fail("AI 请求必须走 util.AiClient，以下文件自己拼了端点：\n  "
                    + String.join("\n  ", offenders));
        }
    }

    /**
     * 测试代码里不允许用反射访问内部成员。
     * <p>
     * 反射测试是「缺接缝」的客观标志：必须反射才能测，说明那段逻辑没有可注入的边界。
     * 改造前有 49 处（集中在 SiemensCheckInTaskTest），全部改为「把被测成员放到包级」后清零。
     * <p>
     * 这条守卫的价值不在洁癖：反射测试在内部改名或签名变化时只会报
     * NoSuchMethodException，看不出是真实回归还是重构顺手改名，掩盖真正的失败。
     */
    @Test
    public void 测试代码不使用反射访问内部成员() throws Exception {
        Path testRoot = testRoot();
        List<String> offenders = new ArrayList<String>();
        for (Path file : javaFiles(testRoot)) {
            String relative = testRoot.relativize(file).toString().replace('\\', '/');
            // 守卫自身包含这些关键字（用来检测它们），跳过。
            if (relative.endsWith("ArchitectureTest.java")) {
                continue;
            }
            String source = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            for (String line : source.split("\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("*") || trimmed.startsWith("//")) {
                    continue;
                }
                if (trimmed.contains("getDeclaredMethod") || trimmed.contains("getDeclaredField")
                        || trimmed.contains("getDeclaredConstructor") || trimmed.contains("setAccessible")) {
                    offenders.add(relative);
                    break;
                }
            }
        }
        if (!offenders.isEmpty()) {
            fail("测试里不要用反射访问内部成员，把被测成员改成包级可见即可：\n  "
                    + String.join("\n  ", offenders));
        }
    }

    /** 全部 main 源文件。 */
    private static List<Path> javaFiles(Path root) throws IOException {
        List<Path> files = new ArrayList<Path>();
        try (java.util.stream.Stream<Path> stream = Files.walk(root)) {
            stream.filter(path -> path.toString().endsWith(".java"))
                    .filter(Files::isRegularFile)
                    .sorted()
                    .forEach(files::add);
        }
        return files;
    }

    // ==================== 扫描 ====================

    /** 一处内部引用：哪个文件、属于哪个包、引用了哪个全限定类名。 */
    private static final class Reference {
        private final String file;
        private final String packageName;
        private final String target;

        private Reference(String file, String packageName, String target) {
            this.file = file;
            this.packageName = packageName;
            this.target = target;
        }
    }

    private static List<Reference> scan(Path root) throws IOException {
        List<Path> files = new ArrayList<Path>();
        try (java.util.stream.Stream<Path> stream = Files.walk(root)) {
            stream.filter(path -> path.toString().endsWith(".java"))
                    .filter(Files::isRegularFile)
                    .forEach(files::add);
        }
        Collections.sort(files);
        List<Reference> references = new ArrayList<Reference>();
        for (Path file : files) {
            String source = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            String packageName = packageOf(source);
            if (packageName == null) {
                continue;
            }
            String relative = root.relativize(file).toString().replace('\\', '/');
            for (String target : internalReferences(source, packageName)) {
                references.add(new Reference(relative, packageName, target));
            }
        }
        return references;
    }

    /**
     * 源码里引用到的全部内部全限定类名，去重后按字典序返回。
     * <p>
     * 同时覆盖 import 和正文里的全限定写法：项目里有几处直接写了
     * {@code org.jayjay.autosignin.history.RunHistory} 而没有 import，
     * 只看 import 会漏掉。
     */
    private static List<String> internalReferences(String source, String ownPackage) {
        List<String> references = new ArrayList<String>();
        int from = 0;
        while (true) {
            int start = source.indexOf(ROOT_PACKAGE, from);
            if (start < 0) {
                break;
            }
            int end = start;
            while (end < source.length() && (Character.isLetterOrDigit(source.charAt(end))
                    || source.charAt(end) == '.' || source.charAt(end) == '_')) {
                end++;
            }
            String reference = source.substring(start, end);
            from = end > start ? end : start + ROOT_PACKAGE.length();
            // 只保留「包.类」形态，并排除本包内的引用。
            if (!looksLikeClass(reference) || reference.substring(0, reference.lastIndexOf('.')).equals(ownPackage)) {
                continue;
            }
            if (!references.contains(reference)) {
                references.add(reference);
            }
        }
        Collections.sort(references);
        return references;
    }

    /** 末段首字母大写视为类名；子包名一律小写，靠这一点区分。 */
    private static boolean looksLikeClass(String reference) {
        int lastDot = reference.lastIndexOf('.');
        if (lastDot <= ROOT_PACKAGE.length()) {
            return false;
        }
        String simpleName = reference.substring(lastDot + 1);
        return !simpleName.isEmpty() && Character.isUpperCase(simpleName.charAt(0));
    }

    private static boolean matches(String[] forbidden, String reference) {
        return matched(forbidden, reference) != null;
    }

    /** 命中时返回被违反的那条禁止项，未命中返回 null。 */
    private static String matched(String[] forbidden, String reference) {
        for (String candidate : forbidden) {
            if (reference.startsWith(candidate + ".")) {
                return candidate;
            }
        }
        return null;
    }

    private static boolean isKnownViolation(Reference reference) {
        for (String[] known : KNOWN_VIOLATIONS) {
            if (endsWith(reference.file, known[0]) && matches(new String[]{known[1]}, reference.target)) {
                return true;
            }
        }
        return false;
    }

    /** 豁免清单里写的是包内相对路径（{@code dashboard/InstanceState.java}），按后缀比对。 */
    private static boolean endsWith(String file, String suffix) {
        return file.equals(suffix) || file.endsWith("/" + suffix);
    }

    private static String packageOf(String source) {
        Matcher matcher = Pattern.compile("(?m)^package\\s+([\\w.]+)\\s*;").matcher(source);
        return matcher.find() ? matcher.group(1) : null;
    }

    /**
     * 定位 main 源码目录。
     * <p>
     * 从模块目录跑测试时是 {@code src/main/java}，从仓库根跑时还要看子目录。
     * 都找不到就跳过，避免在打包后的环境里误报（与 ComposeProfilesTest 的取舍一致）。
     */
    private static Path sourceRoot() {
        Path[] candidates = {
                Paths.get("src/main/java"),
                Paths.get("..", "src/main/java")
        };
        for (Path candidate : candidates) {
            if (Files.isDirectory(candidate.resolve("org/jayjay/autosignin"))) {
                return candidate;
            }
        }
        Assume.assumeTrue("找不到 main 源码目录，跳过依赖方向检查", false);
        return candidates[0];
    }

    /** 定位测试源码目录，用于反射守卫。 */
    private static Path testRoot() {
        Path[] candidates = {
                Paths.get("src/test/java"),
                Paths.get("..", "src/test/java")
        };
        for (Path candidate : candidates) {
            if (Files.isDirectory(candidate.resolve("org/jayjay/autosignin"))) {
                return candidate;
            }
        }
        Assume.assumeTrue("找不到测试源码目录，跳过反射检查", false);
        return candidates[0];
    }
}
