package org.jayjay.autosignin.task;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 会话 Cookie 容器的单元测试。
 * <p>
 * 这段逻辑从 {@link SiemensCheckInTask} 拆出来后单独测：
 * domain/path/secure 三条匹配规则、以及落盘复用。
 * 判错的后果是「该带的 cookie 没带上」——表现为莫名其妙的登录失效，
 * 很难从日志里看出根因。
 */
public class SiemensCookieJarTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void domain_cookie只发给匹配的域() {
        SiemensCookieJar jar = new SiemensCookieJar();
        jar.store("https://oso.siemens.com.cn/sso/idaas/ssocallback",
                "SiemensAuth=ok; Domain=.siemens.com.cn; Path=/; Secure");
        jar.store("https://www.ad.siemens.com.cn/MySupport/index.aspx",
                "ASP.NET_SessionId=abc; Path=/; HttpOnly");

        String supportCookie = jar.headerFor(
                "https://www.ad.siemens.com.cn/MySupport/AjaxAPI/SignInAjax.ashx");
        assertTrue("domain cookie 要覆盖子域", supportCookie.contains("SiemensAuth=ok"));
        assertTrue(supportCookie.contains("ASP.NET_SessionId=abc"));

        assertFalse("secure cookie 不能走 http",
                jar.headerFor("http://www.ad.siemens.com.cn/MySupport/index.aspx").contains("SiemensAuth"));
        assertFalse("host-only cookie 不能串到别的子域",
                jar.headerFor("https://oso.siemens.com.cn/sso/idaas/ssocallback")
                        .contains("ASP.NET_SessionId"));
        assertEquals("完全不相干的域不带任何 cookie", "", jar.headerFor("https://example.com/"));
    }

    @Test
    public void path匹配按前缀且不跨段() {
        SiemensCookieJar jar = new SiemensCookieJar();
        jar.store("https://a.com/MySupport/index.aspx", "Scoped=1; Path=/MySupport");

        assertTrue(jar.headerFor("https://a.com/MySupport/x").contains("Scoped=1"));
        assertTrue(jar.headerFor("https://a.com/MySupport").contains("Scoped=1"));
        assertFalse("不能跨路径段匹配", jar.headerFor("https://a.com/MySupportExtra").contains("Scoped=1"));
        assertFalse(jar.headerFor("https://a.com/").contains("Scoped=1"));
    }

    @Test
    public void 同名的cookie会被新值覆盖() {
        SiemensCookieJar jar = new SiemensCookieJar();
        jar.store("https://a.com/", "Token=old; Path=/");
        jar.store("https://a.com/", "Token=new; Path=/");

        String header = jar.headerFor("https://a.com/");

        assertEquals("Token=new", header);
    }

    @Test
    public void MaxAge为零表示删除该cookie() {
        SiemensCookieJar jar = new SiemensCookieJar();
        jar.store("https://a.com/", "Token=value; Path=/");
        jar.store("https://a.com/", "Token=; Path=/; Max-Age=0");

        assertEquals("服务端发 Max-Age=0 就是要删掉它", "", jar.headerFor("https://a.com/"));
    }

    @Test
    public void 保存后能完整读回() throws Exception {
        SiemensCookieJar jar = new SiemensCookieJar();
        jar.store("https://oso.siemens.com.cn/sso/idaas/ssocallback",
                "SiemensAuth=ok; Domain=.siemens.com.cn; Path=/; Secure");
        jar.store("https://www.ad.siemens.com.cn/MySupport/index.aspx",
                "ASP.NET_SessionId=abc; Path=/; HttpOnly");
        Path file = folder.newFile("session.txt").toPath();

        jar.save(file);

        SiemensCookieJar restored = new SiemensCookieJar();
        assertTrue(restored.load(file));
        String header = restored.headerFor("https://www.ad.siemens.com.cn/MySupport/index.aspx");
        assertTrue(header.contains("SiemensAuth=ok"));
        assertTrue(header.contains("ASP.NET_SessionId=abc"));
        assertFalse("domain 与 secure 标记都要原样保留",
                restored.headerFor("http://www.ad.siemens.com.cn/MySupport/index.aspx")
                        .contains("SiemensAuth"));
    }

    @Test
    public void 清空后不再带任何cookie() throws Exception {
        SiemensCookieJar jar = new SiemensCookieJar();
        jar.store("https://a.com/", "Token=v; Path=/");

        jar.clear();

        assertEquals("", jar.headerFor("https://a.com/"));
    }

    @Test
    public void 坏文件读不回来但不抛异常() throws Exception {
        Path file = folder.newFile("broken.txt").toPath();
        Files.write(file, "garbage-line\n".getBytes(StandardCharsets.UTF_8));

        assertFalse(new SiemensCookieJar().load(file));
    }

    @Test
    public void 文件不存在时读回false() throws Exception {
        Path missing = folder.getRoot().toPath().resolve("nope.txt");

        assertFalse(new SiemensCookieJar().load(missing));
    }

    @Test
    public void 保存后文件权限收敛到仅本人可读写() throws Exception {
        SiemensCookieJar jar = new SiemensCookieJar();
        jar.store("https://a.com/", "Token=v; Path=/");
        Path file = folder.newFile("perm.txt").toPath();

        jar.save(file);

        // 非 POSIX 文件系统（Windows）不支持，那就不校验。
        try {
            java.util.Set<java.nio.file.attribute.PosixFilePermission> perms =
                    Files.getPosixFilePermissions(file);
            assertFalse("文件里是明文会话凭证，不该给同组或其他用户读",
                    perms.contains(java.nio.file.attribute.PosixFilePermission.GROUP_READ));
            assertFalse(perms.contains(java.nio.file.attribute.PosixFilePermission.OTHERS_READ));
        } catch (UnsupportedOperationException ignored) {
            // 平台不支持 POSIX 权限，跳过。
        }
    }

    @Test
    public void 空Set_Cookie被忽略() {
        SiemensCookieJar jar = new SiemensCookieJar();

        jar.store("https://a.com/", "");
        jar.store("https://a.com/", (String) null);
        jar.store("https://a.com/", (cn.hutool.http.HttpResponse) null);

        assertEquals("", jar.headerFor("https://a.com/"));
    }

    @Test
    public void 非法URL不会抛异常() {
        SiemensCookieJar jar = new SiemensCookieJar();
        jar.store("https://a.com/", "Token=v; Path=/");

        assertFalse(jar.headerFor("not a url").contains("Token"));
        assertEquals("", jar.headerFor(""));
    }
}
