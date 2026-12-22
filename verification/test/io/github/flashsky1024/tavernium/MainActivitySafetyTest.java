package io.github.flashsky1024.tavernium;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.webkit.CookieManager;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 下载文件名消毒测试。
 *
 * <p>名字来自页面里的 {@code a.download}，攻击者可以塞进 {@code ../../} 或绝对路径，
 * 直接拼进 {@code new File(dir, name)} 就会把文件写到下载目录之外。
 * 这里覆盖穿越、非法字符、空名与超长名。</p>
 */
public final class MainActivitySafetyTest {
    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) {
        section("文件名消毒：路径穿越");
        check("/etc/passwd 剥成 basename",
                "passwd".equals(TextKit.sanitizeFileName("/etc/passwd")));
        check("../../x.png 剥成 x.png",
                "x.png".equals(TextKit.sanitizeFileName("../../x.png")));
        check("反斜杠路径同样剥离",
                "a.png".equals(TextKit.sanitizeFileName("..\\..\\a.png")));
        check(".. 本身退化为 download",
                "download".equals(TextKit.sanitizeFileName("..")));
        check("单点退化为 download",
                "download".equals(TextKit.sanitizeFileName(".")));
        check("前导点被去掉（不产生隐藏文件）",
                "hidden.png".equals(TextKit.sanitizeFileName(".hidden.png")));
        check("中间的点保留",
                "my.card.png".equals(TextKit.sanitizeFileName("my.card.png")));

        section("文件名消毒：非法字符与空值");
        check("路径分隔符与冒号替换为下划线",
                "a_b_c.png".equals(TextKit.sanitizeFileName("a:b|c.png")));
        check("引号尖括号替换",
                "a_b_c.txt".equals(TextKit.sanitizeFileName("a\"b<c.txt")));
        check("控制字符被移除",
                "ab.txt".equals(TextKit.sanitizeFileName("a\u0000b.txt")));
        check("空字符串兜底",
                "download".equals(TextKit.sanitizeFileName("")));
        check("null 兜底",
                "download".equals(TextKit.sanitizeFileName(null)));
        check("纯空格兜底",
                "download".equals(TextKit.sanitizeFileName("   ")));

        section("文件名消毒：长度");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            sb.append('a');
        }
        String longName = TextKit.sanitizeFileName(sb + ".png");
        check("超长名被截断到 100 以内（实际 " + longName.length() + "）",
                longName.length() <= 100);
        check("截断后保留扩展名", longName.endsWith(".png"));
        String longNoExt = TextKit.sanitizeFileName(sb.toString());
        check("无扩展名超长名同样截断", longNoExt.length() <= 100);

        // downloadToLocal 路径：文件名来自服务器 Content-Disposition，是攻击者可控的。
        // saveStreamToDownloads 入口统一消毒，这里模拟该链路的最终落盘名。
        section("下载文件名：Content-Disposition 路径穿越");
        check("../../ 恶意 filename 被消毒",
                !TextKit.sanitizeFileName("../../../evil.apk").contains(".."));
        check("绝对路径 filename 被消毒",
                !TextKit.sanitizeFileName("/data/data/x/evil.png").contains("/"));
        check("消毒后仍保留扩展名",
                TextKit.sanitizeFileName("..\\..\\evil.png").endsWith(".png"));
        check("window.name= 空回退 download",
                "download".equals(TextKit.sanitizeFileName("   ")));

        // saveBlobUrlInPage 会把页面给的 blob URL 拼进 evaluateJavascript。
        // 拼错一个引号，页面就能改写注入脚本、拿到桥凭证。
        section("JS 字符串转义：注入边界");
        check("普通串原样包裹", "'abc'".equals(TextKit.jsQuote("abc")));
        check("null 退化为空串", "''".equals(TextKit.jsQuote(null)));
        check("空串", "''".equals(TextKit.jsQuote("")));
        check("单引号被转义", "'a\\'b'".equals(TextKit.jsQuote("a'b")));
        check("反斜杠被转义", "'a\\\\b'".equals(TextKit.jsQuote("a\\b")));
        check("换行不落在字面量里", !TextKit.jsQuote("a\nb").contains("\n"));
        check("尖括号转 \\x3c", "'\\x3cimg>'".equals(TextKit.jsQuote("<img>")));
        check("blob URL 原样可用",
                "'blob:https://h/1'".equals(TextKit.jsQuote("blob:https://h/1")));
        String evil = "blob:x'+alert(1)+'";
        String quoted = TextKit.jsQuote(evil);
        boolean bareQuote = false;
        for (int i = 1; i < quoted.length() - 1; i++) {
            if (quoted.charAt(i) == '\'' && quoted.charAt(i - 1) != '\\') {
                bareQuote = true;
                break;
            }
        }
        check("闭合引号攻击：内部引号全部带反斜杠", !bareQuote);

        fileChooserChecks();
        documentInjectChecks();
        downloadChecks();
        slowHostDialogChecks();

        System.out.println();
        System.out.println("========================================");
        System.out.println("PASSED: " + passed + "   FAILED: " + failed);
        System.out.println("========================================");
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static final String EXTRA_MULTIPLE = "android.intent.extra.ALLOW_MULTIPLE";

    private static void fileChooserChecks() {
        section("文件选择器：单选/多选");
        check("MODE_OPEN 不附带 ALLOW_MULTIPLE",
                !MainActivity.fileChooserIntent(chooser(WebChromeClient.FileChooserParams.MODE_OPEN))
                        .getBooleanExtra(EXTRA_MULTIPLE, false));
        check("MODE_OPEN_MULTIPLE 附带 ALLOW_MULTIPLE",
                MainActivity.fileChooserIntent(chooser(WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE))
                        .getBooleanExtra(EXTRA_MULTIPLE, false));
        check("单选模式只回传第一个文件", chooserResult(false) == 1);
        check("多选模式回传全部文件", chooserResult(true) == 2);
    }

    private static WebChromeClient.FileChooserParams chooser(final int mode) {
        return new WebChromeClient.FileChooserParams() {
            @Override
            public int getMode() {
                return mode;
            }
        };
    }

    /** 选择器返回两个文件时，回调实际收到的个数；出错返回 -1。 */
    private static int chooserResult(boolean multiple) {
        try {
            TestActivity a = new TestActivity();
            final Uri[][] got = new Uri[1][];
            set(a, "filePathCallback", (ValueCallback<Uri[]>) v -> got[0] = v);
            set(a, "fileChooserMultiple", multiple);
            final Uri[] uris = {Uri.parse("content://doc/1"), Uri.parse("content://doc/2")};
            Intent data = new Intent() {
                @Override
                public ClipData getClipData() {
                    return new ClipData() {
                        @Override
                        public int getItemCount() {
                            return uris.length;
                        }

                        @Override
                        public Item getItemAt(final int index) {
                            return new Item() {
                                @Override
                                public Uri getUri() {
                                    return uris[index];
                                }
                            };
                        }
                    };
                }
            };
            Method m = MainActivity.class.getDeclaredMethod("onActivityResult",
                    int.class, int.class, Intent.class);
            m.setAccessible(true);
            m.invoke(a, 1001, android.app.Activity.RESULT_OK, data);
            return got[0] == null || got[0][0] != uris[0] ? -1 : got[0].length;
        } catch (Exception e) {
            System.out.println("    " + e);
            return -1;
        }
    }

    private static WebResourceRequest request(final String method, final boolean mainFrame) {
        return (WebResourceRequest) Proxy.newProxyInstance(MainActivitySafetyTest.class.getClassLoader(),
                new Class<?>[]{WebResourceRequest.class}, (proxy, m, args) -> {
                    switch (m.getName()) {
                        case "getMethod": return method;
                        case "isForMainFrame": return mainFrame;
                        case "getUrl": return Uri.parse("https://tavern.example.com/");
                        default: return null;
                    }
                });
    }

    /** 本地服务器：记录每个路径最后一次请求的 Cookie / User-Agent。 */
    private static final class Server {
        final HttpServer http;
        final String base;
        final ConcurrentHashMap<String, String> cookies = new ConcurrentHashMap<>();
        final ConcurrentHashMap<String, String> agents = new ConcurrentHashMap<>();

        Server() throws IOException {
            http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            http.createContext("/", ex -> {
                String path = ex.getRequestURI().getPath();
                String c = ex.getRequestHeaders().getFirst("Cookie");
                cookies.put(path, c == null ? "" : c);
                String ua = ex.getRequestHeaders().getFirst("User-Agent");
                agents.put(path, ua == null ? "" : ua);
                if (path.equals("/moved")) {
                    ex.getResponseHeaders().add("Location", "/export.json");
                    ex.sendResponseHeaders(302, -1);
                    ex.close();
                    return;
                }
                byte[] body = "<html><head></head><body>ok</body></html>".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
                ex.getResponseHeaders().add("Set-Cookie", "fresh=1; Path=/; HttpOnly");
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
                ex.close();
            });
            http.start();
            base = "http://127.0.0.1:" + http.getAddress().getPort();
        }
    }

    private static TestActivity serverActivity(String base) throws Exception {
        TestActivity a = new TestActivity();
        set(a, "serverUrl", base + "/");
        set(a, "userAgent", "UA-shell");
        set(a, "authUser", "");
        set(a, "authPass", "");
        set(a, "prefs", a.getSharedPreferences("p", 0));
        set(a, "cacheManager", new CacheManager(a));
        return a;
    }

    private static void documentInjectChecks() {
        section("主文档注入：请求方法与 Cookie");
        check("主框架 POST 不走注入重放",
                !MainActivity.isInjectableDocumentRequest(request("POST", true)));
        check("主框架 GET 走注入", MainActivity.isInjectableDocumentRequest(request("GET", true)));
        check("子资源不走注入", !MainActivity.isInjectableDocumentRequest(request("GET", false)));
        Server s = null;
        try {
            s = new Server();
            TestActivity a = serverActivity(s.base);
            CookieManager.getInstance().setCookie(s.base + "/", "sid=inject");
            Method m = MainActivity.class.getDeclaredMethod("fetchInjectedDocument", String.class);
            m.setAccessible(true);
            WebResourceResponse r = (WebResourceResponse) m.invoke(a, s.base + "/doc");
            check("注入取文档成功", r != null);
            check("注入取文档带上 WebView 会话 Cookie",
                    String.valueOf(s.cookies.get("/doc")).contains("sid=inject"));
            String jar = CookieManager.getInstance().getCookie(s.base + "/");
            check("注入响应的 Set-Cookie 写回 WebView", jar != null && jar.contains("fresh=1"));
        } catch (Exception e) {
            check("主文档注入测试异常：" + e, false);
        } finally {
            if (s != null) s.http.stop(0);
        }
    }

    private static void downloadChecks() {
        section("下载：会话 Cookie、User-Agent 与 MediaStore 清理");
        Server s = null;
        try {
            s = new Server();
            TestActivity a = serverActivity(s.base);
            CookieManager.getInstance().setCookie(s.base + "/", "sid=download");
            Method m = MainActivity.class.getDeclaredMethod("openDownloadStream", String.class, String.class);
            m.setAccessible(true);
            InputStream in = (InputStream) m.invoke(a, s.base + "/export.json", "UA-listener");
            in.readAllBytes();
            in.close();
            check("同源下载带上 WebView 会话 Cookie",
                    String.valueOf(s.cookies.get("/export.json")).contains("sid=download"));
            check("下载沿用 DownloadListener 的 User-Agent",
                    "UA-listener".equals(s.agents.get("/export.json")));
            s.cookies.remove("/export.json");
            in = (InputStream) m.invoke(a, s.base + "/moved", "UA-listener");
            in.readAllBytes();
            in.close();
            check("同源跳转的下载照常跟随并带 Cookie",
                    String.valueOf(s.cookies.get("/export.json")).contains("sid=download"));
        } catch (Exception e) {
            check("下载测试异常：" + e, false);
        } finally {
            if (s != null) s.http.stop(0);
        }
        try {
            TestActivity a = new TestActivity();
            a.resolver.failWrite = true;
            Method m = MainActivity.class.getDeclaredMethod("saveStreamToDownloads",
                    String.class, String.class, InputStream.class);
            m.setAccessible(true);
            boolean threw = false;
            try {
                m.invoke(a, "a.txt", "text/plain", new ByteArrayInputStream(new byte[]{1, 2, 3}));
            } catch (InvocationTargetException e) {
                threw = e.getCause() instanceof IOException;
            }
            check("写入失败时抛出 IOException", threw);
            check("写入失败时删除 is_pending 半成品",
                    a.resolver.deleted.size() == 1 && a.resolver.deleted.get(0) == a.resolver.inserted);
            TestActivity ok = new TestActivity();
            m.invoke(ok, "b.txt", "text/plain", new ByteArrayInputStream(new byte[]{1}));
            check("写入成功时不删除", ok.resolver.deleted.isEmpty() && ok.resolver.updates == 1);
        } catch (Exception e) {
            check("MediaStore 测试异常：" + e, false);
        }
    }

    private static void slowHostDialogChecks() {
        section("不可达域名对话框");
        try {
            TestActivity a = new TestActivity();
            Method m = MainActivity.class.getDeclaredMethod("showSlowHostDialog");
            m.setAccessible(true);
            AlertDialog.Builder.lastPositiveListener = (d, w) -> { };
            m.invoke(a);
            check("名单为空时确定按钮不执行清空", AlertDialog.Builder.lastPositiveListener == null);
            CacheManager cm = new CacheManager(a);
            Method mark = CacheManager.class.getDeclaredMethod("markSlowHost", String.class);
            mark.setAccessible(true);
            mark.invoke(cm, "slow.example.com");
            set(a, "cacheManager", cm);
            m.invoke(a);
            check("名单非空时确定按钮可清空", AlertDialog.Builder.lastPositiveListener != null);
        } catch (Exception e) {
            check("对话框测试异常：" + e, false);
        }
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = MainActivity.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static final class FakeResolver extends ContentResolver {
        boolean failWrite;
        Uri inserted;
        int updates;
        final List<Uri> deleted = new ArrayList<>();

        @Override
        public Uri insert(Uri url, ContentValues values) {
            inserted = Uri.parse("content://media/external/downloads/7");
            return inserted;
        }

        @Override
        public OutputStream openOutputStream(Uri uri) {
            return new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    if (failWrite) throw new IOException("disk full");
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    if (failWrite) throw new IOException("disk full");
                }
            };
        }

        @Override
        public int update(Uri uri, ContentValues values, String where, String[] args) {
            updates++;
            return 1;
        }

        @Override
        public int delete(Uri url, String where, String[] args) {
            deleted.add(url);
            return 1;
        }
    }

    /** 读取返回默认值、写入全部吞掉的偏好实现。 */
    private static Object memoryPrefs(Class<?> type) {
        return Proxy.newProxyInstance(MainActivitySafetyTest.class.getClassLoader(), new Class<?>[]{type},
                (proxy, method, values) -> {
                    String n = method.getName();
                    if (n.startsWith("get")) return values[1];
                    if (n.equals("edit")) return memoryPrefs(SharedPreferences.Editor.class);
                    if (n.startsWith("put") || n.equals("remove") || n.equals("clear")) return proxy;
                    if (n.equals("commit")) return true;
                    return null;
                });
    }

    private static final class TestActivity extends MainActivity {
        final FakeResolver resolver = new FakeResolver();
        private final SharedPreferences testPrefs = (SharedPreferences) memoryPrefs(SharedPreferences.class);
        private final File cache;

        TestActivity() {
            try {
                cache = Files.createTempDirectory("tk-safety").toFile();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public ContentResolver getContentResolver() {
            return resolver;
        }

        @Override
        public SharedPreferences getSharedPreferences(String name, int mode) {
            return testPrefs;
        }

        @Override
        public File getCacheDir() {
            return cache;
        }
    }

    private static void section(String title) {
        System.out.println();
        System.out.println("--- " + title + " ---");
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("  [PASS] " + name);
        } else {
            failed++;
            System.out.println("  [FAIL] " + name);
        }
    }
}
