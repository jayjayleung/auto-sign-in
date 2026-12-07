package org.jayjay.autosignin.state;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 快照契约的测试：序列化往返、版本校验、未知枚举降级、原子写。
 */
public class SiteStatusTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private static SiteStatus sample() {
        return SiteStatus.builder("siemens")
                .title("西门子")
                .updatedAt("2026-11-27T12:00:03+08:00")
                .level(SiteStatus.Level.WARN)
                .headline("今日已签到 · 76232 西币")
                .problem("账号被站点锁定")
                .card(SiteStatus.Card.of("签到", Arrays.asList(
                        SiteStatus.Field.of("最近执行", "2026-11-27", SiteStatus.Level.OK),
                        SiteStatus.Field.of("故事连败", "2", SiteStatus.Level.WARN))))
                .card(SiteStatus.Card.of("站点锁定",
                        Collections.singletonList(SiteStatus.Field.of("持续时间", "已 3 天", SiteStatus.Level.WARN)),
                        new SiteStatus.Table(Arrays.asList("探测时间", "结果"),
                                Arrays.asList(Arrays.asList("2026-11-27 12:00", "被锁定")))))
                .build();
    }

    @Test
    public void 序列化后可完整还原() {
        SiteStatus original = sample();
        SiteStatus.Parsed parsed = SiteStatus.parse(original.toJson().toString());

        assertTrue(parsed.error(), parsed.ok());
        SiteStatus restored = parsed.status();
        assertEquals("siemens", restored.site());
        assertEquals("西门子", restored.title());
        assertEquals(SiteStatus.Level.WARN, restored.level());
        assertEquals("今日已签到 · 76232 西币", restored.headline());
        assertEquals(1, restored.problems().size());
        assertEquals(2, restored.cards().size());

        SiteStatus.Card sign = restored.cards().get(0);
        assertEquals("签到", sign.title());
        assertEquals(2, sign.fields().size());
        assertEquals(SiteStatus.Level.OK, sign.fields().get(0).level());
        assertEquals(SiteStatus.Level.WARN, sign.fields().get(1).level());
        assertNull("第一张卡片没有表格", sign.table());

        SiteStatus.Card lock = restored.cards().get(1);
        assertNotNull(lock.table());
        assertEquals(Arrays.asList("探测时间", "结果"), lock.table().columns());
        assertEquals("被锁定", lock.table().rows().get(0).get(1));
    }

    @Test
    public void 未知版本被判为不兼容() {
        JSONObject json = sample().toJson();
        json.set("schema", 99);

        SiteStatus.Parsed parsed = SiteStatus.fromJson(json);

        assertFalse(parsed.ok());
        assertTrue(parsed.error().contains("版本不兼容"));
    }

    @Test
    public void 未知level降级为MUTE而不是崩() {
        JSONObject json = sample().toJson();
        json.set("level", "ERROR");
        JSONObject card = json.getJSONArray("cards").getJSONObject(0);
        card.getJSONArray("fields").getJSONObject(0).set("level", "critical");

        SiteStatus.Parsed parsed = SiteStatus.fromJson(json);

        assertTrue(parsed.ok());
        assertEquals(SiteStatus.Level.MUTE, parsed.status().level());
        assertEquals(SiteStatus.Level.MUTE, parsed.status().cards().get(0).fields().get(0).level());
    }

    @Test
    public void 关闭的站点往返后仍是关闭() {
        SiteStatus closed = SiteStatus.builder("siemens")
                .title("西门子")
                .level(SiteStatus.Level.MUTE)
                .applied(false)
                .headline("已按配置关闭")
                .build();

        assertTrue(closed.toJson().containsKey("applied"));
        SiteStatus restored = SiteStatus.parse(closed.toJson().toString()).status();

        assertFalse(restored.applied());
        assertEquals("关闭不改变级别语义", SiteStatus.Level.MUTE, restored.level());
    }

    @Test
    public void 未声明applied的快照按参与处理() {
        // 兼容旧快照：升级前写的文件没有这个字段，语义应当与升级前完全一致。
        JSONObject json = sample().toJson();

        assertFalse("默认不写这个键，避免给旧读法制造无关差异", json.containsKey("applied"));
        assertTrue(SiteStatus.fromJson(json).status().applied());
    }

    @Test
    public void 非法JSON返回原因而不是空快照() {
        assertFalse(SiteStatus.parse("not a json").ok());
        assertFalse(SiteStatus.parse("").ok());
        assertFalse(SiteStatus.fromJson(null).ok());
    }

    @Test
    public void 缺站点标识被判为无效() {
        JSONObject json = sample().toJson();
        json.set("site", "");

        assertFalse(SiteStatus.fromJson(json).ok());
    }

    @Test
    public void 原子写入后可以读回() throws Exception {
        Path stateRoot = folder.newFolder("state").toPath();

        Path written = StatusWriter.write(stateRoot, sample());

        assertNotNull(written);
        assertTrue(Files.isRegularFile(written));
        assertEquals("siemens.json", written.getFileName().toString());
        assertEquals("status", written.getParent().getFileName().toString());

        SiteStatus.Parsed parsed = StatusWriter.read(stateRoot, "siemens");
        assertTrue(parsed.ok());
        assertEquals("今日已签到 · 76232 西币", parsed.status().headline());
    }

    @Test
    public void 写入不留下临时文件() throws Exception {
        Path stateRoot = folder.newFolder("state").toPath();
        StatusWriter.write(stateRoot, sample());

        try (java.util.stream.Stream<Path> stream = Files.list(StatusWriter.directory(stateRoot))) {
            long temps = stream.filter(path -> path.getFileName().toString().endsWith(".tmp")).count();
            assertEquals("临时文件必须被改名掉，否则会越积越多", 0L, temps);
        }
    }

    @Test
    public void 读不存在的快照返回失败结果() throws Exception {
        Path stateRoot = folder.newFolder("state").toPath();

        SiteStatus.Parsed parsed = StatusWriter.read(stateRoot, "siemens");

        assertFalse(parsed.ok());
        assertFalse(StatusWriter.exists(stateRoot, "siemens"));
    }

    @Test
    public void 半截JSON不会被当成有效快照() throws Exception {
        Path stateRoot = folder.newFolder("state").toPath();
        Path dir = StatusWriter.directory(stateRoot);
        Files.createDirectories(dir);
        Files.write(dir.resolve("siemens.json"), "{\"schema\":1,\"site\":\"siem".getBytes(StandardCharsets.UTF_8));

        SiteStatus.Parsed parsed = StatusWriter.read(stateRoot, "siemens");

        assertFalse("坏文件必须报错，不能当成空快照让看板显示「正常」", parsed.ok());
    }
}
