package org.jayjay.autosignin.state;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 状态目录入口的测试。
 * <p>
 * 重点钉两件事：路径解析只有一套答案，写入必须原子且不留下临时文件。
 */
public class StateStoreTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    // ==================== 路径 ====================

    @Test
    public void 站点文件落在独立的站点子目录() throws Exception {
        Path root = folder.newFolder("state").toPath();
        StateStore store = StateStore.of(root);

        Path file = store.siteFile("siemens", "session-abc.txt");

        assertEquals(root.resolve("site").resolve("siemens").resolve("session-abc.txt"), file);
    }

    @Test
    public void 不同站点互不踩踏() throws Exception {
        Path root = folder.newFolder("state").toPath();
        StateStore store = StateStore.of(root);

        assertNotEquals(store.siteFile("siemens", "session.txt"),
                store.siteFile("watcha", "session.txt"));
    }

    @Test
    public void 共享目录优先用显式指定() throws Exception {
        Path root = folder.newFolder("state").toPath();
        Path shared = folder.newFolder("shared-explicit").toPath();

        assertEquals(shared, StateStore.of(root, shared).shared());
    }

    @Test
    public void 没有挂载点时共享目录退化到根目录下() throws Exception {
        Path root = folder.newFolder("state").toPath();

        assertEquals(root.resolve("shared"), StateStore.of(root).shared());
    }

    @Test
    public void root为空时站点路径也返回空() {
        assertNull(StateStore.of(null).site("siemens"));
        assertNull(StateStore.of(null).siteFile("siemens", "a.txt"));
    }

    @Test
    public void 站点标识会去掉首尾空白() throws Exception {
        Path root = folder.newFolder("state").toPath();
        StateStore store = StateStore.of(root);

        assertEquals(store.site("siemens"), store.site("  siemens  "));
    }

    // ==================== 旧路径兼容 ====================

    @Test
    public void 旧扁平布局的文件仍能被读到() throws Exception {
        Path root = folder.newFolder("state").toPath();
        // 模拟真实部署：文件还在根目录下，没搬进 site/<id>/
        Files.write(root.resolve("siemens-ran-abc.txt"), "2026-11-28".getBytes(StandardCharsets.UTF_8));
        StateStore store = StateStore.of(root);

        Path found = store.siteFileOrLegacy("siemens", "ran-abc.txt", "siemens-ran-abc.txt");

        assertNotNull(found);
        assertTrue(Files.isRegularFile(found));
        assertEquals("2026-11-28", StateStore.readText(found));
    }

    @Test
    public void 新布局存在时优先用新的() throws Exception {
        Path root = folder.newFolder("state").toPath();
        Files.write(root.resolve("siemens-ran-abc.txt"), "old".getBytes(StandardCharsets.UTF_8));
        Path current = root.resolve("site/siemens/ran-abc.txt");
        Files.createDirectories(current.getParent());
        Files.write(current, "new".getBytes(StandardCharsets.UTF_8));
        StateStore store = StateStore.of(root);

        Path found = store.siteFileOrLegacy("siemens", "ran-abc.txt", "siemens-ran-abc.txt");

        assertEquals("new", StateStore.readText(found));
    }

    @Test
    public void 两处都没有时返回新路径便于后续写入() throws Exception {
        Path root = folder.newFolder("state").toPath();
        StateStore store = StateStore.of(root);

        Path found = store.siteFileOrLegacy("siemens", "ran-abc.txt", "siemens-ran-abc.txt");

        assertEquals(store.siteFile("siemens", "ran-abc.txt"), found);
    }

    // ==================== 账号键 ====================

    @Test
    public void 账号键稳定且不含明文() {
        String key = StateStore.accountKey("15913213996");

        assertEquals(12, key.length());
        assertTrue("只允许十六进制字符", key.matches("[0-9a-f]{12}"));
        assertFalse("文件名里不能出现账号", key.contains("15913"));
        assertEquals("同样的账号必须得到同样的键", key, StateStore.accountKey("  15913213996  "));
    }

    @Test
    public void 不同账号得到不同键() {
        assertNotEquals(StateStore.accountKey("a@example.com"),
                StateStore.accountKey("b@example.com"));
    }

    @Test
    public void 账号文件名按前缀哈希后缀拼装() {
        assertEquals("session-" + StateStore.accountKey("bob") + ".txt",
                StateStore.accountFileName("session-", "bob", ".txt"));
    }

    // ==================== 写入 ====================

    @Test
    public void 原子写入后可读回() throws Exception {
        Path root = folder.newFolder("state").toPath();
        StateStore store = StateStore.of(root);
        Path file = store.siteFile("siemens", "data.json");

        Path written = store.writeAtomic(file, "{\"a\":1}");

        assertEquals(file, written);
        assertEquals("{\"a\":1}", StateStore.readText(file));
    }

    @Test
    public void 写入会覆盖旧内容而不是追加() throws Exception {
        Path root = folder.newFolder("state").toPath();
        StateStore store = StateStore.of(root);
        Path file = store.siteFile("siemens", "data.txt");

        store.writeAtomic(file, "first-longer-content");
        store.writeAtomic(file, "second");

        assertEquals("second", StateStore.readText(file));
    }

    @Test
    public void 写入不留下临时文件() throws Exception {
        Path root = folder.newFolder("state").toPath();
        StateStore store = StateStore.of(root);
        Path file = store.siteFile("siemens", "data.txt");

        store.writeAtomic(file, "content");

        try (java.util.stream.Stream<Path> stream = Files.list(file.getParent())) {
            assertEquals("临时文件必须被改名掉，否则会越积越多",
                    0L, stream.filter(path -> path.getFileName().toString().endsWith(".tmp")).count());
        }
    }

    @Test
    public void 目录不存在时自动创建() throws Exception {
        Path root = folder.newFolder("state").toPath();
        StateStore store = StateStore.of(root);
        Path file = root.resolve("site/deep/nested/data.txt");

        assertNotNull(store.writeAtomic(file, "x"));
        assertTrue(Files.isRegularFile(file));
    }

    @Test
    public void 写入参数不全时安静返回空() {
        StateStore store = StateStore.of(null);
        assertNull(store.writeAtomic(null, "x"));
        assertNull(StateStore.of(folder.getRoot().toPath()).writeAtomic(null, "x"));
    }

    /**
     * 会话、令牌这类文件等价于密码，权限必须是 0600。
     * <p>
     * 实测漏洞：观猹的 watcha-session.json 长期是 0644（进程默认 umask），
     * 同机任何用户都能读到 refresh_token。墨天轮与西门子的会话文件是 0600，
     * 只有走 writeAtomic 的这份漏了，所以把「收紧权限」做进写入入口本身。
     */
    @Test
    public void 敏感文件写入后只有本人可读写() throws Exception {
        Path root = folder.newFolder("state").toPath();
        StateStore store = StateStore.of(root);
        Path file = store.siteFile("watcha", "watcha-session.json");

        Path written = store.writeAtomicSecret(file, "{\"refresh_token\":\"x\"}");

        assertEquals(file, written);
        assertEquals("{\"refresh_token\":\"x\"}", StateStore.readText(file));
        try {
            java.util.Set<java.nio.file.attribute.PosixFilePermission> permissions =
                    Files.getPosixFilePermissions(file);
            assertEquals("凭证文件只允许本人读写：" + permissions,
                    java.util.EnumSet.of(java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                            java.nio.file.attribute.PosixFilePermission.OWNER_WRITE),
                    permissions);
        } catch (UnsupportedOperationException e) {
            // 非 POSIX 文件系统（Windows 本地调试）没有权限位，跳过。
        }
    }

    @Test
    public void 读不存在的文件返回空而不是抛异常() throws Exception {
        Path root = folder.newFolder("state").toPath();
        assertEquals("", StateStore.readText(root.resolve("nope.txt")));
        assertTrue(StateStore.readLines(root.resolve("nope.txt")).isEmpty());
        assertEquals("", StateStore.readText(null));
    }

    @Test
    public void 追加行用于一行一条的台账() throws Exception {
        Path root = folder.newFolder("state").toPath();
        StateStore store = StateStore.of(root);
        Path file = store.siteFile("siemens", "coin-notices.txt");

        store.appendLine(file, "id-1");
        store.appendLine(file, "  id-2  ");

        assertEquals("id-1\nid-2\n", StateStore.readText(file));
    }

    @Test
    public void 追加空行被忽略() throws Exception {
        Path root = folder.newFolder("state").toPath();
        StateStore store = StateStore.of(root);
        Path file = store.siteFile("siemens", "notices.txt");

        store.appendLine(file, "  ");
        assertFalse("空白行不该创建文件", Files.exists(file));
    }

    @Test
    public void 修改时间在文件不存在时为零() throws Exception {
        Path root = folder.newFolder("state").toPath();
        assertEquals(0L, StateStore.modifiedMillis(root.resolve("nope.txt")));
    }

    // ==================== 运行锁 ====================

    @Test
    public void 首次取锁成功() throws Exception {
        StateStore store = StateStore.of(folder.newFolder("state").toPath());

        StateStore.RunLock lock = store.tryLock();
        try {
            assertTrue(lock.acquired());
            assertFalse(lock.heldByOther());
            assertNotNull(lock.file());
            assertTrue(java.nio.file.Files.isRegularFile(lock.file()));
        } finally {
            lock.release();
        }
    }

    @Test
    public void 同一进程重复取锁会被拒绝() throws Exception {
        StateStore store = StateStore.of(folder.newFolder("state").toPath());
        StateStore.RunLock first = store.tryLock();
        assertTrue(first.acquired());
        try {
            // 文件锁是进程级的：同进程再开一个句柄也拿不到。
            StateStore.RunLock second = store.tryLock();
            try {
                assertFalse("上一轮还在跑时，新一轮必须拿不到锁", second.acquired());
                assertTrue(second.heldByOther());
            } finally {
                second.release();
            }
        } finally {
            first.release();
        }
    }

    @Test
    public void 释放后可以重新取锁() throws Exception {
        StateStore store = StateStore.of(folder.newFolder("state").toPath());
        StateStore.RunLock first = store.tryLock();
        first.release();

        StateStore.RunLock second = store.tryLock();
        try {
            assertTrue("释放后下一轮应能接管", second.acquired());
        } finally {
            second.release();
        }
    }

    @Test
    public void 锁文件里写了占用进程号() throws Exception {
        StateStore store = StateStore.of(folder.newFolder("state").toPath());
        StateStore.RunLock lock = store.tryLock();
        try {
            String content = StateStore.readText(lock.file());
            assertTrue("出问题时要能从文件看出是谁占着，实际：" + content,
                    content.contains("pid="));
        } finally {
            lock.release();
        }
    }

    @Test
    public void 根目录为空时不阻塞运行() {
        StateStore.RunLock lock = StateStore.of(null).tryLock();
        try {
            assertTrue("没有状态目录就不做互斥，不该拦住运行", lock.acquired());
            assertFalse(lock.heldByOther());
        } finally {
            lock.release();
        }
    }

    @Test
    public void 关闭句柄等价于释放() throws Exception {
        StateStore store = StateStore.of(folder.newFolder("state").toPath());

        try (StateStore.RunLock lock = store.tryLock()) {
            assertTrue(lock.acquired());
        }

        StateStore.RunLock again = store.tryLock();
        try {
            assertTrue(again.acquired());
        } finally {
            again.release();
        }
    }

    @Test
    public void 重复释放不会抛异常() throws Exception {
        StateStore store = StateStore.of(folder.newFolder("state").toPath());
        StateStore.RunLock lock = store.tryLock();

        lock.release();
        lock.release();
    }

    @Test
    public void invalidLockDirectoryStopsRun() throws Exception {
        Path notADirectory = folder.newFile("broken").toPath();
        org.junit.Assert.assertThrows(IllegalStateException.class, () -> StateStore.of(notADirectory).tryLock());
    }
}
