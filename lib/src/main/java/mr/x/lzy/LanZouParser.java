package mr.x.lzy;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.webkit.CookieManager;
import android.webkit.WebView;
import android.webkit.ValueCallback;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.CookieHandler;
import java.net.CookiePolicy;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 蓝奏云分享链接解析器。
 *
 * 1. parse() 阻塞，必须在子线程调用；推荐用 parseAsync()。
 * 2. WebView 质询建议传 Activity Context。
 */
public final class LanZouParser {

    private static final String UA_M =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/122.0.0.0 Mobile Safari/537.36";
    private static final String UA_PC =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36";

    private static final int OK = 0;
    private static final int ERR_URL = 1;
    private static final int ERR_NET = 2;
    private static final int ERR_WAF = 3;
    private static final int ERR_PWD = 4;
    private static final int ERR_FAIL = 5;

    private final Context context;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    public LanZouParser(Context context) {
        if (context == null) throw new IllegalArgumentException("context 不能为空");
        this.context = context;
    }

    // ============ 结果 & 回调 ============

    public static final class Result {
        public final boolean success;
        public final String inputUrl;
        public final String downloadUrl;
        public final String fileName;
        public final String password;
        /** 统一错误输出，成功时为 "解析成功"。 */
        public final String sb;

        private Result(String inputUrl, String downloadUrl, String fileName,
                       String password, int code) {
            this.inputUrl = inputUrl == null ? "" : inputUrl;
            this.downloadUrl = downloadUrl == null ? "" : downloadUrl;
            this.fileName = fileName == null ? "" : fileName;
            this.password = password == null ? "" : password;
            this.success = this.downloadUrl.length() > 10;
            this.sb = this.success ? "解析成功" : messageOf(code);
        }

        private static String messageOf(int code) {
            switch (code) {
                case ERR_URL: return "链接不正确";
                case ERR_NET: return "网络错误";
                case ERR_WAF: return "访问被拦截";
                case ERR_PWD: return "密码错误";
                default:      return "解析失败";
            }
        }

        @Override
        public String toString() {
            return "Result{success=" + success + ", fileName='" + fileName +
                    "', downloadUrl='" + downloadUrl + "', password='" + password +
                    "', sb='" + sb + "'}";
        }
    }

    public interface Callback {
        void onComplete(Result result);
    }

    public void parseAsync(final String shareText, final Callback callback) {
        executor.execute(() -> {
            Result result = parse(shareText);
            if (callback != null) mainHandler.post(() -> callback.onComplete(result));
        });
    }

    // ============ 主流程 ============

    public Result parse(String shareText) {
        String input = shareText == null ? "" : shareText.trim();
        String url = extractUrl(input);
        String password = extractPassword(input, url);

        if (url.isEmpty()) return new Result(input, "", "", password, ERR_URL);

        initCookieManager();

        String sharePath;
        String shareHost;
        try {
            URL u = new URL(url);
            shareHost = u.getHost();
            sharePath = u.getPath() == null || u.getPath().isEmpty() ? "/" : u.getPath();
            if (!sharePath.startsWith("/")) sharePath = "/" + sharePath;
        } catch (Throwable e) {
            return new Result(input, "", "", password, ERR_URL);
        }

        // 1. 拉取分享页
        FetchResult fetch = fetchSharePage(shareHost, sharePath);
        String html = fetch.html;
        String finalUrl = fetch.finalUrl;
        int code = fetch.code;
        String wafCookie = "";

        if (html.isEmpty()) return new Result(input, "", "", password, code);

        // 2. WebView 处理 JS 质询
        if (html.contains("arg1=") && html.length() < 15000) {
            WebViewData wv = solveWithWebView(finalUrl);
            if (wv == null || wv.html.contains("arg1=")) {
                return new Result(input, "", "", password, ERR_WAF);
            }
            if (!wv.html.isEmpty()) html = wv.html;
            if (!wv.cookie.isEmpty()) wafCookie = wv.cookie;
        }
        if (!wafCookie.isEmpty() && (html.contains("arg1=") || html.length() < 5000)) {
            String body = httpGet(finalUrl, null, wafCookie);
            if (body.length() > 2000 && !body.contains("arg1=")) html = body;
        }

        // 3. iframe → 签名页
        String iframeUrl = resolveIframe(html, finalUrl);
        String signPage = iframeUrl.isEmpty()
                ? html : httpGet(iframeUrl, finalUrl, wafCookie);

        // 4. 依次尝试各种解析路径
        String fileName = "";
        String realLink = tryWebtp(signPage, finalUrl, wafCookie);

        if (realLink.length() < 10) {
            String[] r = tryAjaxm(signPage, iframeUrl.isEmpty() ? finalUrl : iframeUrl,
                    wafCookie, password);
            realLink = r[0];
            fileName = r[1];
        }
        if (realLink.length() < 10) {
            realLink = tryBackupApi(url, password);
        }

        if (realLink.length() < 10) {
            return new Result(input, "", fileName, password,
                    password.isEmpty() ? ERR_FAIL : ERR_PWD);
        }
        return new Result(input, realLink, fileName, password, OK);
    }

    // ============ 各解析路径 ============

    private FetchResult fetchSharePage(String host, String path) {
        String[] domains = { host, "www.lanzouq.com", "www.lanzoui.com", "www.lanzoux.com" };
        boolean sawWaf = false, sawNet = false;
        for (String domain : domains) {
            if (domain == null || domain.isEmpty()) continue;
            String tryUrl = "https://" + domain + path;
            for (int attempt = 0; attempt < 2; attempt++) {
                HttpURLConnection c = null;
                try {
                    c = (HttpURLConnection) new URL(tryUrl).openConnection();
                    c.setInstanceFollowRedirects(true);
                    c.setRequestProperty("User-Agent", attempt == 0 ? UA_M : UA_PC);
                    c.setRequestProperty("Accept",
                            "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
                    c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
                    c.setConnectTimeout(10000);
                    c.setReadTimeout(10000);
                    int status = c.getResponseCode();
                    String body = status == HttpURLConnection.HTTP_OK ? readBody(c) : "";
                    boolean waf = status == 403 || status == 503
                            || body.contains("WAF") || body.contains("正在检测");
                    if (waf && attempt == 0) {
                        sawWaf = true;
                        sleep(1500);
                        continue;
                    }
                    if (!body.isEmpty() && !waf) return new FetchResult(body, tryUrl, OK);
                    if (waf) sawWaf = true;
                } catch (Throwable e) {
                    sawNet = true;
                } finally {
                    if (c != null) c.disconnect();
                }
            }
        }
        int code = sawWaf ? ERR_WAF : (sawNet ? ERR_NET : ERR_FAIL);
        return new FetchResult("", "https://" + host + path, code);
    }

    private static String resolveIframe(String html, String base) {
        Matcher m = Pattern.compile("<iframe[^>]+src=[\"']([^\"']+)[\"']",
                Pattern.CASE_INSENSITIVE).matcher(html);
        if (!m.find()) return "";
        String src = m.group(1);
        if (src.startsWith("http")) return src;
        if (src.startsWith("//")) return "https:" + src;
        try {
            URL b = new URL(base);
            return b.getProtocol() + "://" + b.getHost()
                    + (src.startsWith("/") ? "" : "/") + src;
        } catch (Throwable e) {
            return "";
        }
    }

    private String tryWebtp(String signPage, String base, String cookie) {
        Matcher m = Pattern.compile(
                "(/tp/[A-Za-z0-9]{3,30}[^\"'<>\\s]*?webtp=[A-Za-z0-9+/=%]{10,})")
                .matcher(signPage);
        if (!m.find()) return "";
        try {
            URL b = new URL(base);
            String tpBody = httpGet(b.getProtocol() + "://" + b.getHost() + m.group(1), base, cookie);
            if (!tpBody.contains("hyggid")) return "";
            String host = findGroup(tpBody, "var\\s+vkjxld\\s*=\\s*['\"]([^'\"]+)['\"]");
            String id = findGroup(tpBody, "var\\s+hyggid\\s*=\\s*['\"]([^'\"]+)['\"]");
            String suffix = findGroup(tpBody, "var\\s+lanosso\\s*=\\s*['\"]([^'\"]*)['\"]");
            if (id.isEmpty()) return "";
            if (host.isEmpty()) host = "https://slssba.dmpdmp.com/file/";
            return host + id + suffix;
        } catch (Throwable e) {
            return "";
        }
    }

    /** 返回 {直链, 文件名}，失败时两项都为空字符串。 */
    private String[] tryAjaxm(String signPage, String fromUrl, String cookie, String password) {
        String[] out = { "", "" };
        LinkedHashSet<String> signs = new LinkedHashSet<>();
        Matcher ajaxMatcher = Pattern.compile("ajaxm\\.php\\?[^\"'<>\\s)\\]]+").matcher(signPage);
        while (ajaxMatcher.find()) {
            Matcher sm = Pattern.compile("[&?]sign=([^&\"'<>\\s]+)").matcher(ajaxMatcher.group());
            if (sm.find()) signs.add(sm.group(1));
        }
        if (signs.isEmpty()) {
            Matcher om = Pattern.compile("(?:skdklds|ajaxdata|sign)\\s*[=:]\\s*['\"]([^'\"]+)['\"]")
                    .matcher(signPage);
            if (om.find()) signs.add(om.group(1));
        }
        if (signs.isEmpty()) return out;

        try {
            URL from = new URL(fromUrl);
            String fileId = from.getPath();
            int slash = fileId.lastIndexOf('/');
            if (slash >= 0) fileId = fileId.substring(slash + 1);
            int dot = fileId.indexOf('.');
            if (dot > 0) fileId = fileId.substring(0, dot);

            String postUrl = from.getProtocol() + "://" + from.getHost()
                    + "/ajaxm.php?file=" + URLEncoder.encode(fileId, "UTF-8");

            for (String sign : signs) {
                try {
                    StringBuilder post = new StringBuilder("action=downprocess&sign=")
                            .append(URLEncoder.encode(sign, "UTF-8")).append("&ves=1&type=1");
                    if (!password.isEmpty()) {
                        post.append("&p=").append(URLEncoder.encode(password, "UTF-8"));
                    }
                    String resp = httpPost(postUrl, post.toString(), fromUrl, cookie);
                    if (resp.isEmpty()) continue;
                    JSONObject json = new JSONObject(resp);
                    String dom = json.optString("dom", "");
                    String file = json.optString("url", "");
                    if (dom.isEmpty() || file.isEmpty()) continue;
                    if (dom.endsWith("/")) dom = dom.substring(0, dom.length() - 1);
                    out[0] = dom.toLowerCase(Locale.ROOT).endsWith("file")
                            ? dom + "/" + file : dom + "/file/" + file;
                    out[1] = json.optString("name", "");
                    return out;
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private String tryBackupApi(String url, String password) {
        String encoded;
        try { encoded = URLEncoder.encode(url, "UTF-8"); }
        catch (Throwable e) { encoded = url; }
        String pwdParam = password.isEmpty() ? "" : "&pwd=" + encode(password);
        String[] apis = {
                "https://api.kxzjoker.cn/api/lanzou?url=" + encoded + pwdParam,
                "https://api.pearktrue.cn/api/lanzou/?url=" + encoded + pwdParam
        };
        for (String api : apis) {
            try {
                String resp = httpGet(api, null, null);
                String candidate = findGroup(resp, "(https?://[\\w\\-./%?=&#:]+)");
                if (candidate.length() > 10) return candidate;
            } catch (Throwable ignored) {
            }
        }
        return "";
    }

    // ============ HTTP 工具 ============

    private static String httpGet(String url, String referer, String cookie) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", UA_M);
            if (referer != null && !referer.isEmpty()) c.setRequestProperty("Referer", referer);
            if (cookie != null && !cookie.isEmpty()) c.setRequestProperty("Cookie", cookie);
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            return c.getResponseCode() == HttpURLConnection.HTTP_OK ? readBody(c) : "";
        } catch (Throwable e) {
            return "";
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static String httpPost(String url, String body, String referer, String cookie) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("User-Agent", UA_M);
            c.setRequestProperty("Content-Type",
                    "application/x-www-form-urlencoded; charset=UTF-8");
            if (referer != null && !referer.isEmpty()) c.setRequestProperty("Referer", referer);
            if (cookie != null && !cookie.isEmpty()) c.setRequestProperty("Cookie", cookie);
            try {
                URL u = new URL(url);
                c.setRequestProperty("Origin", u.getProtocol() + "://" + u.getHost());
            } catch (Throwable ignored) {}
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            try (OutputStream out = c.getOutputStream()) {
                out.write(body.getBytes("UTF-8"));
            }
            return c.getResponseCode() == HttpURLConnection.HTTP_OK ? readBody(c) : "";
        } catch (Throwable e) {
            return "";
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static String readBody(HttpURLConnection c) throws Exception {
        InputStream in = c.getInputStream();
        String enc = c.getContentEncoding();
        if (enc != null && enc.toLowerCase(Locale.ROOT).contains("gzip")) {
            in = new java.util.zip.GZIPInputStream(in);
        }
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = stream.read(buf)) != -1) out.write(buf, 0, n);
            return new String(out.toByteArray(), "UTF-8");
        }
    }

    private static void initCookieManager() {
        try {
            java.net.CookieManager cm = new java.net.CookieManager();
            cm.setCookiePolicy(CookiePolicy.ACCEPT_ALL);
            CookieHandler.setDefault(cm);
        } catch (Throwable ignored) {}
    }

    // ============ 文本工具 ============

    private static String extractUrl(String text) {
        Matcher m = Pattern.compile("https?://[\\w\\-./%?=&#!:+~,;]+",
                Pattern.CASE_INSENSITIVE).matcher(text == null ? "" : text);
        if (!m.find()) return "";
        String v = m.group();
        while (v.matches(".*[。，,)\\)）]$")) v = v.substring(0, v.length() - 1);
        return v;
    }

    private static String extractPassword(String original, String url) {
        String[][] rules = {
                { "[?&]pwd=([a-zA-Z0-9]+)", "url" },
                { "密码\\s*[:：]?\\s*([a-zA-Z0-9]{2,8})", "orig" },
                { "[?&]([a-zA-Z0-9]{2,8})$", "url" }
        };
        for (String[] r : rules) {
            String src = "orig".equals(r[1]) ? original : url;
            Matcher m = Pattern.compile(r[0]).matcher(src == null ? "" : src);
            if (m.find()) return m.group(1);
        }
        return "";
    }

    private static String findGroup(String source, String regex) {
        Matcher m = Pattern.compile(regex).matcher(source == null ? "" : source);
        return m.find() ? m.group(1) : "";
    }

    private static String encode(String value) {
        try { return URLEncoder.encode(value, "UTF-8"); }
        catch (Exception e) { return value; }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static String unquoteJs(String v) {
        if (v == null || "null".equals(v)) return "";
        try { return new JSONObject("{\"v\":" + v + "}").optString("v", ""); }
        catch (Throwable e) { return v; }
    }

    // ============ WebView 质询 ============

    private static final class FetchResult {
        final String html;
        final String finalUrl;
        final int code;
        FetchResult(String h, String u, int c) {
            html = h == null ? "" : h;
            finalUrl = u == null ? "" : u;
            code = c;
        }
    }

    private static final class WebViewData {
        final String html;
        final String cookie;
        WebViewData(String h, String c) { html = h == null ? "" : h; cookie = c == null ? "" : c; }
    }

    private WebViewData solveWithWebView(final String url) {
        if (Looper.myLooper() == Looper.getMainLooper()) return null;

        final AtomicReference<WebView> wvRef = new AtomicReference<>();
        final AtomicReference<String> htmlRef = new AtomicReference<>("");
        final AtomicReference<String> cookieRef = new AtomicReference<>("");
        final CountDownLatch created = new CountDownLatch(1);

        mainHandler.post(() -> {
            try {
                WebView wv = new WebView(context);
                wv.getSettings().setJavaScriptEnabled(true);
                wv.getSettings().setDomStorageEnabled(true);
                wv.getSettings().setUserAgentString(UA_M);
                wvRef.set(wv);
                wv.loadUrl(url);
            } catch (Throwable ignored) {
            } finally {
                created.countDown();
            }
        });

        WebView webView = null;
        try {
            if (!created.await(8, TimeUnit.SECONDS)) return null;
            webView = wvRef.get();
            if (webView == null) return null;

            final WebView wv = webView;
            for (int i = 0; i < 8; i++) {
                sleep(1500);
                final CountDownLatch done = new CountDownLatch(1);
                mainHandler.post(() -> {
                    try {
                        wv.evaluateJavascript("document.documentElement.outerHTML",
                                (ValueCallback<String>) v -> {
                                    htmlRef.set(unquoteJs(v));
                                    done.countDown();
                                });
                    } catch (Throwable e) {
                        done.countDown();
                    }
                });
                done.await(5, TimeUnit.SECONDS);
                String h = htmlRef.get();
                if (h.length() > 1000 && !h.contains("arg1=")) break;
            }

            final CountDownLatch ck = new CountDownLatch(1);
            mainHandler.post(() -> {
                try { cookieRef.set(CookieManager.getInstance().getCookie(url)); }
                catch (Throwable ignored) {}
                finally { ck.countDown(); }
            });
            ck.await(3, TimeUnit.SECONDS);
            return new WebViewData(htmlRef.get(), cookieRef.get());

        } catch (Throwable e) {
            return null;
        } finally {
            final WebView target = webView;
            if (target != null) {
                mainHandler.post(() -> {
                    try {
                        target.stopLoading();
                        target.loadUrl("about:blank");
                        target.destroy();
                    } catch (Throwable ignored) {}
                });
            }
        }
    }

    public void shutdown() {
        executor.shutdownNow();
    }
}