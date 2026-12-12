# LanZouParser

[![JitPack](https://jitpack.io/com/github/mouren-h/LanZouParser/1.0/badge.svg)](https://jitpack.io/com/github/mouren-h/LanZouParser/1.0)
[![License](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
![API](https://img.shields.io/badge/minSdk-21-green.svg)
![Platform](https://img.shields.io/badge/platform-Android%20%7C%20Java-orange.svg)

> Android 端蓝奏云（Lanzou）分享链接解析库。一行代码拿到直链与文件名，内置 WAF 质询处理、多种解析路径兜底。

---

## 目录

- [特性](#特性)
- [环境要求](#环境要求)
- [依赖引入](#依赖引入)
- [快速开始](#快速开始)
- [API 文档](#api-文档)
- [解析流程](#解析流程)
- [错误信息对照](#错误信息对照)
- [完整使用示例](#完整使用示例)
- [常见问题](#常见问题)
- [注意事项](#注意事项)
- [免责声明](#免责声明)
- [许可证](#许可证)

---

## 特性

- **自动提取链接与提取码**：直接传入整段分享文本即可，URL 与密码（提取码）自动识别。
- **多域名容灾**：主域名失败时自动回退 `www.lanzouq.com` / `www.lanzoui.com` / `www.lanzoux.com`。
- **WAF 质询处理**：检测到 `arg1=` 的 JS 质询页时，自动降级到真实 WebView 执行 JS 取 Cookie，再回源请求。
- **多条解析路径兜底**：`/tp/…webtp=` 签名页 → `ajaxm.php` 下单接口 → 第三方公共 API 备份，逐级降级，成功率高。
- **支持带密码链接**：自动带上 `p=` 参数请求，密码错误时明确提示「密码错误」。
- **线程安全**：
  - `parse()` 阻塞式，**必须在子线程调用**；
  - `parseAsync()` 内部使用单线程池，回调自动切回主线程，UI 层零心智负担。
- **零第三方依赖**：仅使用 Android Framework（`HttpURLConnection` + `WebView`）与 `org.json`，不引入 OkHttp / Glide 等额外依赖。

---

## 环境要求

| 项目 | 要求 |
| :--- | :--- |
| minSdkVersion | 21 (Android 5.0) |
| compileSdkVersion | 33+ |
| Java | 8+ |
| 权限 | `<uses-permission android:name="android.permission.INTERNET" />` |
| 运行环境 | 需真实 WebView（用于蓝奏云 JS 质询），建议传入 **Activity Context** |

---

## 依赖引入

### 1. 项目根目录 `settings.gradle`

```gradle
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        maven { url 'https://jitpack.io' }
    }
}
```

### 2. 模块 `build.gradle`

```gradle
dependencies {
    implementation 'com.github.mouren-h:LanZouParser:1.0'
}
```

### 3. 手动引入（可选）

将 `LanZouParser.java` 放入 `app/src/main/java/mr/x/lzy/` 目录即可，无任何依赖。

---

## 快速开始

### 最简用法

```java
LanZouParser parser = new LanZouParser(this);
parser.parseAsync("【蓝奏云】https://www.lanzoux.com/xxx 提取码: abcd", result -> {
    if (result.success) {
        // result.downloadUrl  —— 可直接下载的直链
        // result.fileName    —— 文件名
        Log.d("LanZou", result.downloadUrl);
    } else {
        // result.sb —— 统一错误文案
        Toast.makeText(this, result.sb, Toast.LENGTH_SHORT).show();
    }
});
```

### 子线程调用（同步）

```java
new Thread(() -> {
    LanZouParser parser = new LanZouParser(context);
    LanZouParser.Result result = parser.parse(shareText);
    // 此处已在子线程，可直接进行耗时操作
}).start();
```

---

## API 文档

### `LanZouParser`

```java
public final class LanZouParser {
    public LanZouParser(Context context);
    public Result parse(String shareText);                 // 阻塞，必须子线程
    public void parseAsync(String shareText, Callback cb); // 异步，回调在主线程
    public void shutdown();                                // 释放线程池，建议在 onDestroy 调用
}
```

| 方法 | 说明 |
| :--- | :--- |
| `parse(String shareText)` | 同步解析。**阻塞**，务必在子线程调用；返回 `Result`。 |
| `parseAsync(String shareText, Callback callback)` | 异步解析。内部单线程池执行，结果回调在主线程 `Handler` 抛出。`callback` 为 `null` 时静默忽略。 |
| `shutdown()` | 关闭内部线程池。建议在 `Activity#onDestroy()` 中调用，避免线程泄漏。 |

### `LanZouParser.Result`

| 字段 | 类型 | 说明 |
| :--- | :--- | :--- |
| `success` | `boolean` | 是否解析成功（判定标准：直链长度 > 10）。 |
| `inputUrl` | `String` | 原始输入文本（未找到链接时为空串）。 |
| `downloadUrl` | `String` | **解析出的直链**，可直接交给下载器使用。 |
| `fileName` | `String` | 文件名（部分解析路径可取到，部分为空串）。 |
| `password` | `String` | 从分享文本 / URL 中识别出的提取码。 |
| `sb` | `String` | 统一输出文案：成功为「解析成功」，失败为具体错误原因。 |

### `LanZouParser.Callback`

```java
public interface Callback {
    void onComplete(Result result);
}
```

---

## 解析流程

```mermaid
flowchart TD
    A[分享文本] --> B[提取 URL 与提取码]
    B --> C[请求分享页<br/>主域名 + 3 个备用域名]
    C --> D{是否 JS 质询<br/>含 arg1=}
    D -- 是 --> E[WebView 执行质询<br/>取 HTML 与 Cookie]
    D -- 否 --> F[解析 iframe 签名页]
    E --> F
    F --> G{路径 1: /tp/…webtp=}
    G -- 命中 --> G1[解析 vkjxld / hyggid / lanosso<br/>拼接直链]
    G -- 未命中 --> H{路径 2: ajaxm.php}
    H -- 命中 --> H1[POST downprocess<br/>取 dom + url + name]
    H -- 未命中 --> I{路径 3: 公共 API 兜底}
    I -- 命中 --> I1[提取直链]
    I -- 未命中 --> J[返回失败<br/>并给出错误文案]
```

**路径 1（`/tp/…webtp=` 签名页）**：拉取签名页中的 `hyggid`、`vkjxld`（域名）、`lanosso`（后缀），拼成 `https://域名/文件ID后缀` 形式的直链。

**路径 2（`ajaxm.php`）**：从页面提取 `sign`，POST `action=downprocess`（带提取码时附加 `p=`），返回 JSON 中 `dom` + `url` 组合成直链，并附带 `name` 文件名。

**路径 3（公共 API 兜底）**：调用第三方公共解析接口 `api.kxzjoker.cn` / `api.pearktrue.cn` 正则提取直链。**该路径依赖外部服务，可能不稳定或随时下线**，建议仅作最后兜底；若不希望走第三方，可在 `tryBackupApi()` 中直接返回空串禁用。

---

## 错误信息对照

解析失败时，`Result.sb` 会返回以下文案之一：

| 文案 | 触发条件 | 建议处理 |
| :--- | :--- | :--- |
| 解析成功 | 成功拿到直链 | — |
| 链接不正确 | 输入文本中未提取到合法 URL | 检查分享文本是否完整 |
| 网络错误 | 请求分享页时抛出异常（超时、DNS 等） | 提示用户检查网络后重试 |
| 访问被拦截 | 命中蓝奏云 WAF 且 WebView 质询未通过 | 传入 Activity Context，确认可创建 WebView |
| 密码错误 | 带密码链接且未提供正确提取码 | 提示用户补充提取码 |
| 解析失败 | 页面结构变化或所有解析路径均未命中 | 更新库版本或反馈 Issue |

---

## 完整使用示例

### Activity 中解析并下载

```java
public class MainActivity extends AppCompatActivity {

    private LanZouParser parser;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        // 建议传 Activity Context，WebView 质询需要真实渲染环境
        parser = new LanZouParser(this);

        EditText input = findViewById(R.id.et_share);
        Button btn = findViewById(R.id.btn_parse);

        btn.setOnClickListener(v -> {
            String text = input.getText().toString();
            if (text.isEmpty()) {
                Toast.makeText(this, "请输入分享链接", Toast.LENGTH_SHORT).show();
                return;
            }

            btn.setEnabled(false);
            parser.parseAsync(text, result -> {
                btn.setEnabled(true);
                if (!result.success) {
                    Toast.makeText(this, result.sb, Toast.LENGTH_LONG).show();
                    return;
                }
                Toast.makeText(this, "解析成功：" + result.fileName, Toast.LENGTH_SHORT).show();
                startDownload(result.downloadUrl, result.fileName);
            });
        });
    }

    private void startDownload(String url, String fileName) {
        // 使用任意下载器即可，例如 OkHttp / DownloadManager
        Request request = new Request.Builder().url(url).build();
        // ...
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (parser != null) parser.shutdown();
    }
}
```

### 带提取码的链接

```java
// 以下三种形式均可被自动识别
parser.parseAsync("https://www.lanzoux.com/abcdef", cb);
parser.parseAsync("https://www.lanzoux.com/abcdef?pwd=1a2b", cb);
parser.parseAsync("【蓝奏云】https://www.lanzoux.com/abcdef  提取码：1a2b", cb);
```

### 密码错误提示

```java
parser.parseAsync(text, result -> {
    if ("密码错误".equals(result.sb)) {
        // 引导用户输入提取码后重试
        showPasswordDialog();
    }
});
```

---

## 常见问题

**Q: `parse()` 能不能在主线程调用？**
不能。`parse()` 是阻塞方法，内部包含多次网络请求与 WebView 质询，主线程调用会触发 `NetworkOnMainThreadException` 或直接 ANR。请使用 `parseAsync()`，或在子线程中调用 `parse()`。

**Q: 为什么解析失败提示「访问被拦截」？**
蓝奏云对非浏览器请求会返回 JS 质询页（包含 `arg1=`）。库会尝试用真实 WebView 执行质询并取回 Cookie，但如果传入的是 Application Context、WebView 被禁用，或设备网络环境异常，质询就无法通过。请传入 Activity Context 并确认 WebView 可用。

**Q: WebView 相关代码为什么必须跑在主线程？**
`WebView` 的创建、`loadUrl`、`evaluateJavascript` 只能在主线程调用。库内部通过 `Handler(Looper.getMainLooper())` + `CountDownLatch` 把 WebView 操作调度到主线程，并阻塞等待结果，因此对外仍是同步语义。

**Q: 文件名 `fileName` 为什么有时是空的？**
蓝奏云不同版本/不同路径返回的字段不一致：`ajaxm.php` 路径会返回 `name`，而 `/tp/` 签名页路径与公共 API 兜底路径一般不含文件名。若必须要文件名，可在拿到直链后通过 `Content-Disposition` 解析或自行推断。

**Q: `shutdown()` 必须调用吗？**
建议调用。不调用不会崩溃，但线程池中的线程会继续存活，直到进程结束；在 `Activity#onDestroy()` 中调用可避免资源泄漏。

**Q: 支持哪些蓝奏云域名？**
以输入链接的域名为第一优先，因此 `lanzou.com` / `lanzouc.com` / `lanzoue.com` / `lanzouf.com` / `lanzoug.com` / `lanzouh.com` / `lanzoui.com` / `lanzouj.com` / `lanzouk.com` / `lanzoul.com` / `lanzoum.com` / `lanzoup.com` / `lanzouq.com` / `lanzous.com` / `lanzout.com` / `lanzouu.com` / `lanzouv.com` / `lanzouw.com` / `lanzoux.com` 等所有子域均可解析。
当原域名请求失败时，会自动按顺序回退到 `www.lanzouq.com` → `www.lanzoui.com` → `www.lanzoux.com`。

---

## 注意事项

1. **本站/本库为学习交流性质的开源工具**，请勿用于商业用途或任何违反蓝奏云服务条款的场景。
2. 蓝奏云前端页面结构会不定期调整，解析规则依赖正则与固定字段，**可能随时失效**，建议关注版本更新。
3. 第三方兜底 API 会把你的分享链接发送给外部服务，介意隐私可自行移除该路径。
4. 解析出的直链通常带有时效性，请尽快使用，失效后需重新解析。
5. 请遵守目标网站的版权与使用条款，仅下载你有权获取的内容。

---

## 更新日志

| 版本 | 说明 |
| :--- | :--- |
| 1.0 | 首个可用版本：URL/提取码提取、域名回退、WAF 质询处理、三条解析路径、异步与同步 API。 |

---

## 免责声明

本项目仅供学习与研究使用。开发者不对因使用本库产生的任何直接或间接损失承担责任。使用者应自行确保其行为符合相关法律法规及各平台服务条款。

---

## 许可证

本项目基于 [MIT](LICENSE) 许可证开源。

---

## 相关链接

- 蓝奏云官网：https://www.lanzou.com
- JitPack 构建：https://jitpack.io/#/com.github.mouren-h/LanZouParser/1.0
- 问题反馈：https://github.com/mouren-h/LanZouParser/issues
