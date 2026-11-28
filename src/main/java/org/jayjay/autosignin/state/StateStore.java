package org.jayjay.autosignin.state;

import cn.hutool.core.util.StrUtil;

import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * 状态目录的唯一入口：路径解析、原子写、账号键都在这里。
 * <p>
 * 改造前「状态放哪」有四套答案，散在四个类里各猜一次：
 * {@code CheckInTask.stateDir()} 硬编码 {@code /app}、
 * {@code SiemensPipeline.sharedDir()} 硬编码 {@code /app/shared}、
 * 观猹用 {@code new File("state")} 依赖进程工作目录、
 * 墨天轮另有 {@code MODB_STATE_DIR}。同一个部署约定被实现四遍，
 * 本地跑与容器跑的行为还不一致。
 * <p>
 * 现在只有两个来源：根目录由 {@link #root()} 决定，站点自己的文件一律放在
 * {@code <root>/site/<siteId>/} 下。共享目录由 {@link #shared()} 决定。
 */
public final class StateStore {

    /** 站点私有文件目录名。 */
    public static final String SITE_DIR = "site";
    /** 多实例共享目录名（容器里是 /app/shared 挂载点）。 */
    public static final String SHARED_DIR = "shared";
    /** 容器内的工作目录，也是状态目录的默认父目录。 */
    private static final String APP_ROOT = "/app";

    /** 账号哈希取前多少位；12 位足够区分同容器里的几个账号，也不会把明文写进文件名。 */
    private static final int ACCOUNT_KEY_LENGTH = 12;

    private final Path root;
    private final Path shared;

    private StateStore(Path root, Path shared) {
        this.root = root;
        this.shared = shared;
    }

    /**
     * 生产入口：容器里用 {@code /app/state}，本地退回系统临时目录。
     * <p>
     * 判断依据是 {@code /app} 存在且可写——容器镜像的 WORKDIR 就是它，
     * 本地开发不会有这个目录。
     */
    public static StateStore defaults() {
        Path app = Paths.get(APP_ROOT);
        Path root = Files.isDirectory(app) && Files.isWritable(app)
                ? app.resolve("state")
                : Paths.get(System.getProperty("java.io.tmpdir"), "auto-sign-in");
        return of(root);
    }

    /**
     * 指定根目录。共享目录取根目录下的 {@code shared}。
     * <p>
     * 多实例部署时这个 {@code shared} 会被三个容器挂到各自的 {@code /app/state/shared}，
     * 或者直接挂 {@code /app/shared}。两种都能工作，见 {@link #shared()}。
     */
    public static StateStore of(Path root) {
        return new StateStore(root, null);
    }

    /** 同时指定根目录与共享目录，测试与特殊部署用。 */
    public static StateStore of(Path root, Path shared) {
        return new StateStore(root, shared);
    }

    /** 状态根目录。 */
    public Path root() {
        return root;
    }

    /**
     * 多实例共享目录。
     * <p>
     * 优先用显式指定的；否则容器里的 {@code /app/shared} 挂载点存在就用它；
     * 都没有时退化为 {@code <root>/shared}，本地运行与单元测试走这条。
     */
    public Path shared() {
        if (shared != null) {
            return shared;
        }
        Path mounted = Paths.get(APP_ROOT, SHARED_DIR);
        if (Files.isDirectory(mounted) && Files.isWritable(mounted)) {
            return mounted;
        }
        return root == null ? null : root.resolve(SHARED_DIR);
    }

    /** 某个站点的私有目录：{@code <root>/site/<siteId>}。 */
    public Path site(String siteId) {
        if (root == null || StrUtil.isBlank(siteId)) {
            return null;
        }
        return root.resolve(SITE_DIR).resolve(siteId.trim());
    }

    /** 站点目录下的一个文件。 */
    public Path siteFile(String siteId, String name) {
        Path dir = site(siteId);
        return dir == null || StrUtil.isBlank(name) ? null : dir.resolve(name.trim());
    }

    /**
     * 站点文件，找不到时回落到旧的扁平路径。
     * <p>
     * 只读兼容是必要的：真实部署里已经有 {@code /app/state/siemens-ran-*.txt} 这类文件，
     * 自动搬家要动挂载的数据，风险比收益大。写入一律走新布局，旧文件随保留策略自然过期。
     *
     * @param siteId    站点标识
     * @param name      新布局下的文件名
     * @param legacyName 旧扁平布局下的文件名；传 null 表示不回落
     */
    public Path siteFileOrLegacy(String siteId, String name, String legacyName) {
        Path current = siteFile(siteId, name);
        if (current != null && Files.exists(current)) {
            return current;
        }
        if (legacyName != null && root != null) {
            Path legacy = root.resolve(legacyName);
            if (Files.exists(legacy)) {
                return legacy;
            }
        }
        return current;
    }

    /**
     * 账号维度的文件名后缀。
     * <p>
     * 多账号在同一容器里共用状态目录，用账号哈希区分可以避免不同账号的凭证互相覆盖，
     * 也不会把账号明文写进文件名。
     */
    public static String accountKey(String account) {
        return sha1Hex(StrUtil.trimToEmpty(account)).substring(0, ACCOUNT_KEY_LENGTH);
    }

    /** 带账号哈希的文件名：{@code <prefix><hash><suffix>}。 */
    public static String accountFileName(String prefix, String account, String suffix) {
        return StrUtil.nullToEmpty(prefix) + accountKey(account) + StrUtil.nullToEmpty(suffix);
    }

    public static String sha1Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(bytes.length * 2);
            for (byte item : bytes) {
                hex.append(String.format("%02x", item & 0xff));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ==================== 读写 ====================

    /**
     * 原子写入：先写同目录临时文件再改名。
     * <p>
     * 全项目只有这里可以直接写状态文件。此前有三份各写各的：
     * 轮次文件与内容库做了临时文件改名，锁定探测直接覆盖——
     * 写到一半被 kill 就留下半截 JSON，读回来当空处理，数据静默丢失。
     *
     * @return 写入的文件；参数不全或失败时返回 null
     */
    public Path writeAtomic(Path file, String text) {
        if (file == null || text == null) {
            return null;
        }
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(temp, text.getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                // 跨文件系统或某些挂载点不支持原子改名，退回普通改名。
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            return file;
        } catch (Exception e) {
            System.out.println("[状态] 写入失败 " + file.getFileName() + "：" + StrUtil.maxLength(
                    String.valueOf(e.getMessage()), 120));
            return null;
        }
    }

    /** 读整个文件为文本；不存在或读失败返回空串，不抛异常。 */
    public static String readText(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return "";
        }
        try {
            return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    /** 按行读，失败返回空列表。 */
    public static List<String> readLines(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return new ArrayList<String>();
        }
        try {
            return Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return new ArrayList<String>();
        }
    }

    /** 逐行追加；文件不存在则创建。用于「一行一条」的去重台账。 */
    public Path appendLine(Path file, String line) {
        if (file == null || StrUtil.isBlank(line)) {
            return null;
        }
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.write(file, (line.trim() + "\n").getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            return file;
        } catch (Exception e) {
            System.out.println("[状态] 追加失败 " + file.getFileName() + "：" + e.getMessage());
            return null;
        }
    }

    /** 文件最后修改时间；不存在返回 0。 */
    public static long modifiedMillis(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (Exception e) {
            return 0L;
        }
    }
}
