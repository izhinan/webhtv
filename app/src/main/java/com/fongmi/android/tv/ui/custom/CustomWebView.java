package com.fongmi.android.tv.ui.custom;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.DialogInterface;
import android.net.Uri;
import android.net.http.SslError;
import android.text.TextUtils;
import android.view.ViewGroup;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.annotation.NonNull;
import androidx.webkit.ServiceWorkerClientCompat;
import androidx.webkit.ServiceWorkerControllerCompat;
import androidx.webkit.WebViewFeature;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.Constant;
import com.fongmi.android.tv.api.config.AdBlockStatsStore;
import com.fongmi.android.tv.api.config.RuleConfig;
import com.fongmi.android.tv.api.config.UserAdRuleStore;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.Rule;
import com.fongmi.android.tv.bean.UserAdRule;
import com.fongmi.android.tv.impl.ParseCallback;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.ui.dialog.WebDialog;
import com.fongmi.android.tv.utils.RuleIdUtil;
import com.fongmi.android.tv.utils.WebSniffHeaders;
import com.fongmi.android.tv.utils.WebViewUtil;
import com.fongmi.android.tv.utils.Sniffer;
import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Util;
import com.google.common.net.HttpHeaders;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Request;
import okhttp3.Response;

public class CustomWebView extends WebView implements DialogInterface.OnDismissListener {

    private static final String TAG = CustomWebView.class.getSimpleName();

    private static final Pattern PLAYER = Pattern.compile("player.*https?://");
    private static final String BLANK = "about:blank";
    private static final int MAX_URLS = 5;

    // ===== 移植自 Clint Browser 的嗅探判据常量 =====
    private static final int SNIFF_BYTES = 512;
    private static final long MIN_MEDIA_BYTES = 20_000L;
    private static final long MAX_MANIFEST_BYTES = 3L * 1024 * 1024;
    /** 非媒体目标（Sec-Fetch-Dest），用于排除 document/script/image 等误报。 */
    private static final java.util.Set<String> NON_MEDIA_DESTS = new java.util.HashSet<>(java.util.Arrays.asList(
            "document", "iframe", "script", "style", "image", "font", "worker", "sharedworker",
            "manifest", "report", "object", "embed", "xslt", "websocket"));
    /** 传输流 Content-Type：无扩展名时视为分片，避免误抓 ts 分片。 */
    private static final java.util.Set<String> TRANSPORT_TYPES = new java.util.HashSet<>(java.util.Arrays.asList(
            "video/mp2t", "video/vnd.dlna.mpeg-tts", "video/iso.segment", "audio/iso.segment"));
    private static final Pattern MANIFEST_EXT = Pattern.compile("\\.(m3u8|mpd)([?#]|$)", Pattern.CASE_INSENSITIVE);
    private static final Pattern FILE_NAME = Pattern.compile("filename\\*?=(?:UTF-8''|\"|')?([^\";']+)", Pattern.CASE_INSENSITIVE);
    /** query 里的媒体参数名（只认这些键，避免 ?q=mp4 之类误判）。 */
    private static final Pattern QUERY_MEDIA_KEY = Pattern.compile(
            "(?:^|[&;])(?:file|fileurl|file_url|url|src|source|media|video|vid|v|stream|path|type|format|mime|ext|name|download|key)=([^&#;]+)",
            Pattern.CASE_INSENSITIVE);
    /** 嗅探用的小型后台线程池，避免阻塞主线程。 */
    private static final java.util.Set<CustomWebView> ACTIVE_WEBVIEWS = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
    private static final AtomicBoolean SERVICE_WORKER_INSTALLED = new AtomicBoolean(false);
    private static final ExecutorService PROBE_POOL = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "webview-probe");
        t.setDaemon(true);
        return t;
    });

    /**
     * 增强型 DOM 媒体扫描脚本（借鉴 Clint Browser / media_scanner.js）。
     * 相比旧版内联脚本，新增：data-* 属性、a 链接、meta、embed/object、shadow DOM，
     * 放宽 performance 资源类型（fetch/xhr 中带媒体扩展名的也采），并做去重与长度保护。
     * 用 Java 文本块书写，脚本内不含反斜杠，避免 Java 字符串转义陷阱。
     */
    private static final String MEDIA_SCAN_JS = """
(function () {
  var out = [];
  var seenDoc = [];
  var seenUrl = {};
  var sentCount = 0;
  var MAX_ITEMS = 120;
  var MAX_SCRIPT_CHARS = 4 * 1024 * 1024;
  var EXT = "mp4|m4v|webm|mkv|mov|3gp|3g2|flv|avi|wmv|m3u8|mpd|mp3|m4a|aac|ogg|oga|opus|flac|wav|weba|vtt|srt|ts|m4s";
  var SUB_EXT = /\\.(vtt|srt)$/i;
  var AUDIO_EXT = /\\.(mp3|m4a|aac|oga|ogg|opus|flac|wav|weba)$/i;
  var ABS_RE = new RegExp("https?://[^\\\\s\\"'<>()\\\\[\\\\]{}|^`\\\\\\\\]+?\\\\.(?:" + EXT + ")(?:[?#][^\\\\s\\"'<>()\\\\[\\\\]{}|^`\\\\\\\\]*)?(?=[\\\\s\\"'<>()\\\\[\\\\]{}|^`\\\\\\\\,;]|$)", "gi");
  var QUOTED_RE = new RegExp("[\\"']((?:\\\\.{0,2}/)?[^\\\\s\\"'<>()\\\\[\\\\]{}|^`\\\\\\\\:]{1,1024}?\\\\.(?:" + EXT + ")(?:\\\\?[^\\\\s\\"'<>\\\\\\\\]*)?)[\\"']", "gi");
  var LABEL_ATTRS = ["label", "data-label", "title", "res", "data-res", "size", "data-size", "data-quality", "quality", "data-title"];
  var DATA_SELECTOR = "[data-setup],[data-config],[data-video],[data-videos],[data-sources],[data-src],[data-file],[data-url],[data-hls],[data-mp4],[data-stream],[data-source],[data-video-src],[data-video-url],[data-media],[data-mp4-url],[data-hls-url],[data-dash],[flashvars]";
  var META_SELECTOR = "meta[property^='og:video'],meta[property^='og:audio'],meta[name^='twitter:player:stream'],meta[itemprop='contentUrl'],meta[itemprop='embedUrl'],link[itemprop='contentUrl'],link[rel='preload'][as='video'],link[rel='preload'][as='audio'],link[rel='preload'][as='fetch']";

  function shadowOf(el) {
    try { return el.shadowRoot || null; } catch (e) { return null; }
  }
  function absolute(u) {
    if (!u || typeof u !== 'string') return null;
    var s = u.trim();
    if (!s || s.length > 4096) return null;
    if (/^(blob|data|javascript|mediasource|about):/i.test(s)) return null;
    try {
      var r = new URL(s, document.baseURI || location.href);
      return r.protocol === 'http:' || r.protocol === 'https:' ? r.href.split('#')[0] : null;
    } catch (e) { return null; }
  }
  function hasMediaPath(u) {
    try { return new RegExp("\\\\.(" + EXT + ")$", "i").test(new URL(u).pathname); } catch (e) { return false; }
  }
  function kindOf(u, hint) {
    if (hint) return hint;
    var p = "";
    try { p = new URL(u).pathname; } catch (e) {}
    if (SUB_EXT.test(p)) return "subtitle";
    if (AUDIO_EXT.test(p)) return "audio";
    return "video";
  }
  function cleanLabel(v) {
    if (v === null || v === undefined) return "";
    var s = String(v).replace(/\\s+/g, " ").trim();
    if (/^\\d{3,4}$/.test(s)) s += "p";
    return s.length > 40 ? "" : s;
  }
  function add(raw, hint) {
    if (sentCount + out.length >= MAX_ITEMS) return;
    var u = absolute(raw);
    if (!u || u === location.href || seenUrl[u]) return;
    seenUrl[u] = 1;
    out.push({ u: u, k: kindOf(u, hint) });
  }
  function normalize(text) {
    return text
      .replace(/\\\\u002[fF]/g, "/")
      .replace(/\\\\u0026/g, "&")
      .replace(/\\\\u003[dD]/g, "=")
      .replace(/\\\\\\//g, "/")
      .replace(/&amp;/g, "&");
  }
  function scanText(text, quoted) {
    if (!text || text.indexOf(".") < 0) return;
    var t = normalize(text);
    var m;
    ABS_RE.lastIndex = 0;
    while ((m = ABS_RE.exec(t)) !== null) add(m[0], "");
    if (!quoted) return;
    QUOTED_RE.lastIndex = 0;
    while ((m = QUOTED_RE.exec(t)) !== null) {
      if (m[1].indexOf("/") >= 0) add(m[1], "");
    }
  }
  function labelOf(el) {
    for (var i = 0; i < LABEL_ATTRS.length; i++) {
      var v = el.getAttribute(LABEL_ATTRS[i]);
      if (v) return v;
    }
    return "";
  }
  function roots() {
    var list = [document];
    try {
      var all = document.querySelectorAll("*");
      for (var i = 0; i < all.length; i++) {
        var sr = shadowOf(all[i]);
        if (sr) list.push(sr);
      }
    } catch (e) {}
    return list;
  }
  function scanMediaElements(root) {
    var media = root.querySelectorAll("video,audio");
    for (var i = 0; i < media.length; i++) {
      var el = media[i];
      var hint = el.tagName === "AUDIO" ? "audio" : "video";
      add(el.getAttribute("src"), hint);
      add(el.currentSrc, hint);
      add(el.getAttribute("data-src"), hint);
    }
    var sources = root.querySelectorAll("source");
    for (var j = 0; j < sources.length; j++) {
      var s = sources[j];
      var parent = s.parentElement ? s.parentElement.tagName : "";
      if (parent === "PICTURE") continue;
      var type = (s.getAttribute("type") || "").toLowerCase();
      var sh = parent === "AUDIO" || type.indexOf("audio/") === 0 ? "audio" : "";
      add(s.getAttribute("src"), sh);
      add(s.getAttribute("data-src"), sh);
    }
    var tracks = root.querySelectorAll("track");
    for (var k = 0; k < tracks.length; k++) {
      var tr = tracks[k];
      var kind = (tr.getAttribute("kind") || "subtitles").toLowerCase();
      if (kind !== "subtitles" && kind !== "captions") continue;
      add(tr.getAttribute("src"), "subtitle");
    }
  }
  function scanLinks(root) {
    var links = root.querySelectorAll("a[href]");
    for (var i = 0; i < links.length; i++) {
      var href = absolute(links[i].getAttribute("href"));
      if (href && hasMediaPath(href)) add(href, "");
    }
    var metas = root.querySelectorAll(META_SELECTOR);
    for (var j = 0; j < metas.length; j++) {
      var v = metas[j].getAttribute("content") || metas[j].getAttribute("href");
      var u = absolute(v);
      if (!u) continue;
      var prop = (metas[j].getAttribute("property") || metas[j].getAttribute("name") || metas[j].getAttribute("as") || "").toLowerCase();
      if (hasMediaPath(u) || prop.indexOf("stream") >= 0 || prop === "video" || prop === "audio" ||
          prop.indexOf("og:video") >= 0 || prop.indexOf("og:audio") >= 0) {
        add(u, prop.indexOf("audio") >= 0 ? "audio" : "");
      }
    }
    var embeds = root.querySelectorAll("embed[src],object[data],param[value]");
    for (var k = 0; k < embeds.length; k++) {
      var e = embeds[k];
      var val = e.getAttribute("src") || e.getAttribute("data") || e.getAttribute("value") || "";
      scanText(val, false);
      var abs = absolute(val);
      if (abs && hasMediaPath(abs)) add(abs, "");
    }
  }
  function scanDataAttributes(root) {
    var els = root.querySelectorAll(DATA_SELECTOR);
    for (var i = 0; i < els.length && i < 500; i++) {
      var attrs = els[i].attributes;
      for (var j = 0; j < attrs.length; j++) {
        var name = attrs[j].name;
        if (name.indexOf("data-") !== 0 && name !== "flashvars") continue;
        var value = attrs[j].value;
        if (!value || value.length > 200000) continue;
        scanText(value, true);
        var abs = /^[\\w./-]/.test(value) && value.indexOf(" ") < 0 ? absolute(value) : null;
        if (abs && hasMediaPath(abs)) add(abs, "");
      }
    }
  }
  function scanScripts() {
    var scripts = document.querySelectorAll("script:not([src])");
    var budget = MAX_SCRIPT_CHARS;
    for (var i = 0; i < scripts.length && budget > 0; i++) {
      var s = scripts[i];
      if (s.__whScanned) continue;
      var type = (s.getAttribute("type") || "").toLowerCase();
      if (type && type.indexOf("javascript") < 0 && type.indexOf("json") < 0 && type !== "module" && type.indexOf("text/x-") !== 0) continue;
      var text = s.textContent || "";
      if (!text) continue;
      s.__whScanned = true;
      if (text.length > budget) text = text.slice(0, budget);
      budget -= text.length;
      scanText(text, true);
    }
  }
  function readProp(obj, name) {
    try { return obj ? obj[name] : undefined; } catch (e) { return undefined; }
  }
  function scanPlayerList(list) {
    var n = Math.min(readProp(list, "length") || 0, 50);
    for (var i = 0; i < n; i++) {
      var item = readProp(list, i);
      if (!item) continue;
      var file = readProp(item, "file") || readProp(item, "src") || readProp(item, "url");
      if (typeof file === "string") add(file, "");
      var sources = readProp(item, "sources");
      if (sources) scanPlayerList(sources);
      var tracks = readProp(item, "tracks");
      var tn = Math.min(readProp(tracks, "length") || 0, 50);
      for (var j = 0; j < tn; j++) {
        var tr = readProp(tracks, j);
        var tk = String(readProp(tr, "kind") || "captions").toLowerCase();
        if (tk !== "captions" && tk !== "subtitles") continue;
        var tf = readProp(tr, "file") || readProp(tr, "src");
        if (typeof tf === "string") add(tf, "subtitle");
      }
    }
  }
  function scanPlayers() {
    try {
      var jw = window.jwplayer;
      if (typeof jw === "function") {
        for (var i = 0; i < 10; i++) {
          var p = jw(i);
          if (!p || typeof p.getPlaylist !== "function") break;
          scanPlayerList(p.getPlaylist());
        }
      }
    } catch (e) {}
    try {
      var vjs = window.videojs;
      var players = vjs && typeof vjs.getPlayers === "function" ? vjs.getPlayers() : null;
      if (players) {
        var keys = Object.keys(players);
        for (var k = 0; k < keys.length && k < 10; k++) {
          var pl = players[keys[k]];
          if (!pl) continue;
          if (typeof pl.currentSources === "function") scanPlayerList(pl.currentSources());
          var opts = readProp(pl, "options_");
          if (opts) scanPlayerList(readProp(opts, "sources"));
        }
      }
    } catch (e) {}
    try {
      var plyr = readProp(window, "player");
      var src = plyr ? readProp(plyr, "source") : null;
      if (src && typeof src === "object") scanPlayerList(readProp(src, "sources"));
    } catch (e) {}
  }
  function walk(root) {
    if (!root || seenDoc.indexOf(root) >= 0) return;
    seenDoc.push(root);
    try { scanMediaElements(root); scanLinks(root); scanDataAttributes(root); } catch (e) {}
    try {
      var frames = root.querySelectorAll("iframe,frame");
      for (var f = 0; f < frames.length; f++) {
        try { walk(frames[f].contentDocument); } catch (e) {}
      }
    } catch (e) {}
    try {
      var all = root.querySelectorAll("*");
      for (var s = 0; s < all.length; s++) {
        var sr = shadowOf(all[s]);
        if (sr) walk(sr);
      }
    } catch (e) {}
    try {
      var w = root.defaultView;
      if (w && w.performance) {
        var res = w.performance.getEntriesByType("resource");
        for (var r = 0; r < res.length; r++) {
          var e2 = res[r];
          var it = e2.initiatorType;
          if (it === "video" || it === "audio" || it === "media") add(e2.name, "");
          else if ((it === "fetch" || it === "xmlhttprequest") && hasMediaPath(e2.name)) add(e2.name, "");
        }
      }
    } catch (e) {}
  }
  try {
    var list = roots();
    for (var i = 0; i < list.length; i++) walk(list[i]);
    scanScripts();
    scanPlayers();
  } catch (e) {}
  return JSON.stringify(out);
})();

""";

    private final AtomicReference<ParseCallback> callbackRef = new AtomicReference<>();
    /** 调用方指定的嗅探正则（猫源 /msg 的 sniff 会带 rule）；为空时用默认判定。 */
    private Pattern sniff;
    private LinkedHashSet<String> urls;
    private WebDialog dialog;
    private Runnable timer;
    /** Service Worker 回调线程会读取该字段，需要 volatile 保证可见性。 */
    private volatile boolean stopped;
    private boolean detect;
    private String click;
    private String from;
    private String key;
    private volatile String url;
    private Map<String, String> pageHeaders;
    private int mediaProbeCount;
    private final AtomicBoolean mediaFound = new AtomicBoolean(false);
    private final Map<String, MediaCandidate> mediaCandidates = new LinkedHashMap<>();
    private Runnable candidateFinalize;
    private long firstCandidateAt;
    private static final long CANDIDATE_QUIET_MS = 1800L;
    private static final long CANDIDATE_MAX_WAIT_MS = 5000L;
    /** 探测代际，stop 时自增，避免上一页/已停止的异步探测结果回调污染。 */
    private final AtomicInteger generation = new AtomicInteger();

    public static CustomWebView create(@NonNull Context context) {
        return new CustomWebView(context);
    }

    private CustomWebView(@NonNull Context context) {
        super(context);
        initSettings();
        installServiceWorkerCapture();
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void initSettings() {
        timer = () -> stop(true);
        urls = new LinkedHashSet<>();
        WebViewUtil.configureBase(this, "parse");
        WebSettings setting = getSettings();
        setting.setSupportZoom(true);
        setting.setUseWideViewPort(true);
        setting.setDatabaseEnabled(true);
        setting.setDomStorageEnabled(true);
        setting.setJavaScriptEnabled(true);
        setting.setBuiltInZoomControls(true);
        setting.setDisplayZoomControls(false);
        setting.setLoadWithOverviewMode(true);
        setting.setUserAgentString(Setting.getUa());
        setting.setMediaPlaybackRequiresUserGesture(false);
        setting.setJavaScriptCanOpenWindowsAutomatically(false);
        setting.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        setWebChromeClient(webChromeClient());
        setWebViewClient(webViewClient());
    }

    public CustomWebView start(String key, String from, Map<String, String> headers, String url, String click, ParseCallback callback, boolean detect) {
        SpiderDebug.log("webview-parse", "parse start key=%s from=%s click=%s pageHost=%s pagePath=%s headerNames=%s",
                key, from, click, hostOf(url), pathOf(url), headers == null ? "[]" : headers.keySet());
        App.post(timer, Constant.TIMEOUT_PARSE_WEB);
        callbackRef.set(callback);
        this.detect = detect;
        this.click = click;
        this.from = from;
        this.key = key;
        this.url = url;
        this.mediaProbeCount = 0;
        this.mediaFound.set(false);
        this.mediaCandidates.clear();
        this.firstCandidateAt = 0L;
        if (candidateFinalize != null) removeCallbacks(candidateFinalize);
        candidateFinalize = null;
        ACTIVE_WEBVIEWS.add(this);
        this.generation.incrementAndGet();
        start(headers);
        return this;
    }

    private void start(Map<String, String> headers) {
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true);
        Map<String, String> pageHeaders = WebSniffHeaders.forPage(headers, getSettings().getUserAgentString());
        this.pageHeaders = new HashMap<>(pageHeaders);
        if (!this.pageHeaders.containsKey(HttpHeaders.REFERER)) this.pageHeaders.put(HttpHeaders.REFERER, url);
        checkHeader(url, pageHeaders);
        String pageReferer = headerValue(pageHeaders, HttpHeaders.REFERER);
        SpiderDebug.log("webview-parse", "page headers input=%s applied=%s pageHost=%s pagePath=%s refHost=%s refPath=%s ua=%s",
                headers == null ? "[]" : headers.keySet(), pageHeaders.keySet(), hostOf(url), pathOf(url),
                hostOf(pageReferer), pathOf(pageReferer), getSettings().getUserAgentString());
        loadUrl(url, pageHeaders);
    }

    private void checkHeader(String url, Map<String, String> headers) {
        for (String key : headers.keySet()) {
            if (HttpHeaders.USER_AGENT.equalsIgnoreCase(key)) getSettings().setUserAgentString(headers.get(key));
            else if (HttpHeaders.COOKIE.equalsIgnoreCase(key)) CookieManager.getInstance().setCookie(url, headers.get(key));
        }
    }

    /** Service Worker 请求不保证经过 WebViewClient；AndroidX 回调为全局，因此按 Referer 路由。 */
    private static void installServiceWorkerCapture() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE)
                || !WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST)
                || !SERVICE_WORKER_INSTALLED.compareAndSet(false, true)) return;
        try {
            ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(new ServiceWorkerClientCompat() {
                @Override
                public WebResourceResponse shouldInterceptRequest(WebResourceRequest request) {
                    String refHost = hostOf(headerValue(request.getRequestHeaders(), HttpHeaders.REFERER));
                    CustomWebView target = null;
                    for (CustomWebView candidate : ACTIVE_WEBVIEWS) {
                        if (candidate.stopped) continue;
                        if (!TextUtils.isEmpty(refHost) && refHost.equalsIgnoreCase(hostOf(candidate.url))) {
                            target = candidate;
                            break;
                        }
                        if (target == null && ACTIVE_WEBVIEWS.size() == 1) target = candidate;
                    }
                    if (target == null) {
                        // 多 WebView 并发且 SW 请求不带 Referer 时无法判定归属，跳过以免串台；只记录可能是媒体的请求
                        String reqUrl = request.getUrl().toString();
                        if (Sniffer.isVideoFormat(reqUrl) || PLAYER.matcher(reqUrl).find())
                            SpiderDebug.log("webview-parse", "service-worker candidate skipped (ambiguous owner) url=%s", request.getUrl());
                        return null;
                    }
                    String host = request.getUrl().getHost();
                    if (TextUtils.isEmpty(host) || target.isAd(host, true)) return emptyResponse();
                    target.inspectRequest(request, "service-worker");
                    return null;
                }
            });
        } catch (Throwable ignored) {
            SERVICE_WORKER_INSTALLED.set(false);
        }
    }

    private void inspectRequest(WebResourceRequest request, String source) {
        String requestUrl = request.getUrl().toString();
        String host = request.getUrl().getHost();
        if (TextUtils.isEmpty(host)) return;
        Map<String, String> reqHeaders = request.getRequestHeaders();
        Map<String, String> headers = reqHeaders == null ? new HashMap<>() : new HashMap<>(reqHeaders);
        String cookie = CookieManager.getInstance().getCookie(requestUrl);
        if (!TextUtils.isEmpty(cookie) && TextUtils.isEmpty(headerValue(headers, HttpHeaders.COOKIE)))
            headers.put(HttpHeaders.COOKIE, cookie);
        String referer = headerValue(headers, HttpHeaders.REFERER);
        boolean player = PLAYER.matcher(requestUrl).find();
        boolean directVideo = isVideoFormat(requestUrl) && !isPlaceholderVideoUrl(requestUrl);
        boolean suspect = !directVideo && !isPlaceholderVideoUrl(requestUrl) && looksLikeMediaRequest(requestUrl, headers);
        String ua = headerValue(headers, HttpHeaders.USER_AGENT);
        if ((player || directVideo || suspect) && isM1069Trace(key, from, requestUrl, referer)) {
            SpiderDebug.log("M1069-TRACE", "stage=%s from=%s method=%s host=%s path=%s player=%s media=%s refHost=%s refPath=%s uaPresent=%s uaLength=%d headerNames=%s",
                    source, from, request.getMethod(), host, request.getUrl().getPath(), player, directVideo || suspect,
                    hostOf(referer), pathOf(referer), !TextUtils.isEmpty(ua), ua == null ? 0 : ua.length(), headers.keySet());
        }
        if (detect && player && addUrl(requestUrl)) onParseAdd(headers, requestUrl);
        else if (directVideo) recordMediaCandidate(headers, requestUrl, source);
        else if (suspect) confirmMedia(requestUrl, headers, generation.get());
    }

    private WebViewClient webViewClient() {
        return new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                String requestUrl = request.getUrl().toString();
                String host = request.getUrl().getHost();
                // 广告/空 host 必须先拦掉：返回空响应，且 isAd(record=true) 才记拦截统计
                if (TextUtils.isEmpty(host) || isAd(host, true)) return emptyResponse();
                if (requestUrl.contains("/cdn-cgi/challenge-platform/")) post(() -> showDialog());
                inspectRequest(request, "webview-request");
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                super.onPageStarted(view, url, favicon);
                if (needsWasmSignShim(url)) view.evaluateJavascript(WASM_SIGN_SHIM, null);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (url.equals(BLANK)) return;
                SpiderDebug.log("webview-parse", "page finished key=%s from=%s pageHost=%s pagePath=%s title=%s",
                        key, from, hostOf(url), pathOf(url), view.getTitle());
                evaluate(getScript(url), 0);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, android.webkit.WebResourceError error) {
                super.onReceivedError(view, request, error);
                SpiderDebug.log("webview-parse", "resource error main=%s code=%s desc=%s reqHost=%s reqPath=%s",
                        request.isForMainFrame(), error.getErrorCode(), error.getDescription(),
                        request.getUrl().getHost(), request.getUrl().getPath());
            }

            @Override
            @SuppressLint("WebViewClientOnReceivedSslError")
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                handler.proceed();
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return false;
            }
        };
    }

    private WebChromeClient webChromeClient() {
        return new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage message) {
                if (message != null) SpiderDebug.log("webview-console", "%s %s:%s %s", message.messageLevel(), message.sourceId(), message.lineNumber(), message.message());
                return super.onConsoleMessage(message);
            }
        };
    }


    /**
     * 部分解析站（虾米/jx.m3u8.tv/jx.hls.one 等同源引擎）的签名脚本依赖
     * WebAssembly reference-types 与多值返回，只有 Chrome 96+ 的 WebView 才能实例化。
     * 老模拟器 WebView（如 91）实例化失败后签名不会生成，解析接口根本不会被调用，
     * 表现为“打开解析页后一直嗅探不到地址”。
     *
     * 这里在页面脚本执行前注入同样的签名兜底实现：
     * 先按原样调用 WebAssembly.instantiate，成功则完全走原逻辑；只有失败时才回退到
     * 等价的 JS HMAC-SHA256（sign = HMAC(key, be64(tm) || url)），
     * 让解析页自己完成后续的请求、解密与播放器构建。
     */
    private static final String WASM_SIGN_SHIM = """
(function () {
  if (window.__whWasmShim) return;
  window.__whWasmShim = 1;
  if (typeof WebAssembly === 'undefined' || typeof WebAssembly.instantiate !== 'function') return;
  var KEY = ']QAK[I]DGUHp4$%,145"0$3&3%4';
  var K0 = [0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19];
  var KT = [0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
            0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
            0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
            0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
            0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
            0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
            0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
            0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2];

  function rotr(x, n) { return ((x >>> n) | (x << (32 - n))) >>> 0; }

  function sha256(bytes) {
    var len = bytes.length;
    var withPad = new Uint8Array(((len + 9 + 63) >> 6) << 6);
    withPad.set(bytes, 0);
    withPad[len] = 0x80;
    var bitLenHi = Math.floor(len / 0x20000000);
    var bitLenLo = (len << 3) >>> 0;
    var dv = new DataView(withPad.buffer);
    dv.setUint32(withPad.length - 8, bitLenHi);
    dv.setUint32(withPad.length - 4, bitLenLo);
    var h = K0.slice(0), w = new Array(64);
    for (var off = 0; off < withPad.length; off += 64) {
      for (var i = 0; i < 16; i++) w[i] = dv.getUint32(off + i * 4);
      for (i = 16; i < 64; i++) {
        var s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >>> 3);
        var s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >>> 10);
        w[i] = (w[i - 16] + s0 + w[i - 7] + s1) >>> 0;
      }
      var a = h[0], b = h[1], c = h[2], d = h[3], e = h[4], f = h[5], g = h[6], hh = h[7];
      for (i = 0; i < 64; i++) {
        var S1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
        var ch = (e & f) ^ (~e & g);
        var t1 = (hh + S1 + ch + KT[i] + w[i]) >>> 0;
        var S0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
        var mj = (a & b) ^ (a & c) ^ (b & c);
        var t2 = (S0 + mj) >>> 0;
        hh = g; g = f; f = e; e = (d + t1) >>> 0;
        d = c; c = b; b = a; a = (t1 + t2) >>> 0;
      }
      h[0] = (h[0] + a) >>> 0; h[1] = (h[1] + b) >>> 0; h[2] = (h[2] + c) >>> 0; h[3] = (h[3] + d) >>> 0;
      h[4] = (h[4] + e) >>> 0; h[5] = (h[5] + f) >>> 0; h[6] = (h[6] + g) >>> 0; h[7] = (h[7] + hh) >>> 0;
    }
    var out = new Uint8Array(32);
    var odv = new DataView(out.buffer);
    for (i = 0; i < 8; i++) odv.setUint32(i * 4, h[i]);
    return out;
  }

  function hmacSha256(keyBytes, msgBytes) {
    var block = new Uint8Array(64);
    var k = keyBytes.length > 64 ? sha256(keyBytes) : keyBytes;
    block.set(k, 0);
    var ipad = new Uint8Array(64), opad = new Uint8Array(64);
    for (var i = 0; i < 64; i++) { ipad[i] = block[i] ^ 0x36; opad[i] = block[i] ^ 0x5c; }
    var inner = new Uint8Array(64 + msgBytes.length);
    inner.set(ipad, 0); inner.set(msgBytes, 64);
    var ih = sha256(inner);
    var outer = new Uint8Array(96);
    outer.set(opad, 0); outer.set(ih, 64);
    return sha256(outer);
  }

  var encoder = typeof TextEncoder !== 'undefined' ? new TextEncoder() : null;
  function utf8Bytes(str) {
    if (encoder) return encoder.encode(str);
    var s = unescape(encodeURIComponent(str)), b = new Uint8Array(s.length);
    for (var i = 0; i < s.length; i++) b[i] = s.charCodeAt(i);
    return b;
  }

  function hex64(tm, url) {
    var msg = new Uint8Array(8 + utf8Bytes(url).length);
    var v = tm;
    for (var i = 7; i >= 0; i--) { msg[i] = Number(v & BigInt(0xff)); v = v >> BigInt(8); }
    msg.set(utf8Bytes(url), 8);
    return hmacSha256(Uint8Array.from(KEY.split('').map(function (c) { return c.charCodeAt(0); })), msg);
  }

  function fallbackInstance() {
    var buffer = new ArrayBuffer(1 << 20);
    var heap = new Uint8Array(buffer);
    var next = 4096;
    return {
      instance: {
        exports: {
          memory: { buffer: buffer },
          alloc: function (size) { var p = next; next = (next + size + 15) & ~15; return p; },
          free: function () { },
          gen_sign: function (tm, ptr, len, out) {
            var url = '';
            for (var i = 0; i < len; i++) url += String.fromCharCode(heap[ptr + i]);
            url = decodeURIComponent(escape(url));
            var sig = hex64(tm, url);
            heap.set(sig, out);
            return 0;
          }
        }
      }
    };
  }

  var real = WebAssembly.instantiate;
  WebAssembly.instantiate = function () {
    var args = arguments;
    var p;
    try { p = real.apply(WebAssembly, args); } catch (e) { p = Promise.reject(e); }
    return Promise.resolve(p).then(function (r) { return r; }, function () {
      try { console.log('[wh-wasm] wasm unavailable, using JS HMAC shim'); } catch (e) { }
      return fallbackInstance();
    });
  };
})();
""";

    /** 只有这几个解析站需要 WASM 签名兜底，避免影响其它解析/嗅探站点。 */
    private static boolean needsWasmSignShim(String url) {
        if (TextUtils.isEmpty(url)) return false;
        String lower = url.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("xmflv.com") || lower.contains("m3u8.tv") || lower.contains("hls.one");
    }

    private boolean addUrl(String url) {
        if (urls.size() > MAX_URLS) urls.clear();
        return urls.add(url);
    }

    private void showDialog() {
        if (dialog != null || App.activity() == null) return;
        if (getParent() != null) ((ViewGroup) getParent()).removeView(this);
        dialog = WebDialog.create(this).show();
        App.removeCallbacks(timer);
    }

    private void hideDialog() {
        if (dialog != null) dialog.dismiss();
        dialog = null;
    }

    @Override
    public void onDismiss(DialogInterface dialog) {
        stop(true);
    }

    private List<String> getScript(String url) {
        List<String> script = new ArrayList<>(Sniffer.getScript(Uri.parse(url)));
        if (TextUtils.isEmpty(click) || script.contains(click)) return script;
        script.add(0, click);
        return script;
    }

    private void evaluate(List<String> script, int index) {
        if (index >= script.size()) {
            probeDomMedia(0);
            return;
        }
        String js = script.get(index);
        if (TextUtils.isEmpty(js)) {
            evaluate(script, index + 1);
        } else {
            evaluateJavascript(js, value -> evaluate(script, index + 1));
        }
    }

    /**
     * 部分解析页给 video/src 分配的是没有 .m3u8/.mp4 后缀的签名地址，
     * 这类地址不会经过 URL 正则嗅探；从 DOM/performance 资源中补采一次。
     */
    private void probeDomMedia(int attempt) {
        if (stopped || attempt > 12 || mediaProbeCount++ > 30) return;
        final int gen = generation.get();
        evaluateJavascript(MEDIA_SCAN_JS, value -> {
            if (stopped || gen != generation.get()) return;
            try {
                String payload = value == null ? "" : new org.json.JSONTokener(value).nextValue().toString();
                org.json.JSONArray array = new org.json.JSONArray(payload);
                if (SpiderDebug.isEnabled() && array.length() > 0) SpiderDebug.log("webview-probe", "from=%s attempt=%d candidates=%s", from, attempt, payload);
                // 先收集，按“明确媒体扩展名 > 字幕 > 无扩展名候选”排优先级，视频优先于字幕
                List<String> direct = new ArrayList<>();
                List<String> subtitles = new ArrayList<>();
                List<String> unknown = new ArrayList<>();
                for (int i = 0; i < array.length(); i++) {
                    org.json.JSONObject item = array.optJSONObject(i);
                    if (item == null) continue;
                    String candidate = item.optString("u", "");
                    String kind = item.optString("k", "");
                    if (!isHttpMediaCandidate(candidate)) continue;
                    if ("subtitle".equals(kind)) {
                        subtitles.add(candidate);
                    } else if (Sniffer.isVideoFormat(candidate)) {
                        direct.add(candidate);
                    } else {
                        unknown.add(candidate);
                    }
                }
                Map<String, String> headers = pageHeaders == null ? new HashMap<>() : new HashMap<>(pageHeaders);
                // 1) 明确媒体扩展名：直接接收；m3u8/mpd 走清单解析验证
                for (String c : direct) {
                    if (mediaFound.get()) break;
                    if (MANIFEST_EXT.matcher(c).find()) fetchManifestAndVerify(c, headers, gen);
                    else recordMediaCandidate(headers, c, "dom-probe");
                }
                // 2) 无扩展名候选：主动探测（HEAD→RangedGet→magic bytes）
                int probes = 0;
                for (String c : unknown) {
                    if (mediaFound.get() || probes >= 4) break;
                    confirmMedia(c, headers, gen);
                    probes++;
                }
                // 3) 只有字幕时才回退接收字幕（聊胜于无）
                if (!mediaFound.get() && !subtitles.isEmpty()) {
                    String c = subtitles.get(0);
                    recordMediaCandidate(headers, c, "dom-probe-subtitle");
                }
            } catch (Throwable ignored) {
            }
            if (!stopped) postDelayed(() -> probeDomMedia(attempt + 1), 1000);
        });
    }

    /**
     * 主动探测无扩展名的可疑媒体地址（移植 Clint MediaCaptureDetector.probeAndRecord）：
     * HEAD → 若 Content-Type 缺失则 Ranged GET(bytes=0-0) 回退 → 仍不明确则读前 512 字节做
     * magic bytes 嗅探；配合 Content-Disposition 文件名与字节数阈值过滤，避免误抓占位/分片。
     * 全程异步、短超时，回调切回主线程，并用 generation + mediaFound 防旧结果/重复回调。
     */
    private void confirmMedia(final String candidate, final Map<String, String> headers, final int gen) {
        PROBE_POOL.execute(() -> {
            if (stopped || gen != generation.get()) return;
            ProbeResult probe = probeHead(candidate, headers);
            // HEAD 即使返回成功，只要没有 Content-Type，也必须回退到 Ranged GET。
            if (probe == null || !probe.ok || TextUtils.isEmpty(probe.contentType)) {
                ProbeResult ranged = probeRangedGet(candidate, headers);
                if (ranged != null && ranged.ok) probe = ranged;
                else if (probe == null || !probe.ok) probe = ranged;
            }
            if (stopped || gen != generation.get()) return;

            boolean isManifest = false;
            String type = probe == null ? "" : probe.contentType.toLowerCase(Locale.ROOT);
            if (type.contains("mpegurl") || type.contains("dash+xml") || MANIFEST_EXT.matcher(candidate).find()) {
                isManifest = true;
            }

            String kind = probe == null ? null : kindFromContentType(probe.contentType);
            if (kind == null && probe != null) {
                String cdExt = extensionFromDisposition(probe.contentDisposition);
                if ("vtt".equals(cdExt) || "srt".equals(cdExt)) kind = "subtitle";
                else if (isAudioExt(cdExt)) kind = "audio";
                else if (knownVideoExt(cdExt)) kind = "video";
            }

            // 传输流 Content-Type 且无扩展名 → 视为分片，跳过
            if (kind == null && type != null && TRANSPORT_TYPES.contains(type)) return;

            // 字节阈值：无扩展名候选太小则跳过（占位/小图）
            if (probe != null && probe.sizeBytes > 0 && probe.sizeBytes < MIN_MEDIA_BYTES && !isManifest) return;

            // 仍不明确 → magic bytes 嗅探
            if (kind == null && !isManifest) {
                byte[] head = sniffLeadingBytes(candidate, headers);
                if (head != null) {
                    if (isHlsPlaylist(head) || isDashManifest(head)) isManifest = true;
                    else kind = kindFromMagic(head);
                }
            }

            if (stopped || gen != generation.get()) return;
            final boolean manifest = isManifest;
            final String finalKind = kind;
            post(() -> {
                if (stopped || gen != generation.get() || mediaFound.get()) return;
                if (manifest) {
                    // fetchManifestAndVerify 在验证完成后负责原子占用 mediaFound 并回调；
                    // 这里不能提前置 true，否则清单验证完成时 CAS 永远失败。
                    fetchManifestAndVerify(candidate, headers, gen);
                } else if ("video".equals(finalKind) || "audio".equals(finalKind)) {
                    recordMediaCandidate(headers, candidate, "probe-" + finalKind);
                }
            });
        });
    }

    /** 轻量探测结果：HEAD / Ranged GET 共用的字段。 */
    private static class ProbeResult {
        boolean ok;
        String contentType;
        long sizeBytes;
        String contentDisposition;
    }

    private ProbeResult probeHead(String url, Map<String, String> headers) {
        try {
            Request.Builder b = new Request.Builder().url(url).head();
            applyProbeHeaders(b, headers, url);
            try (Response r = OkHttp.client(4000).newCall(b.build()).execute()) {
                ProbeResult p = new ProbeResult();
                p.ok = r.isSuccessful();
                p.contentType = r.header(HttpHeaders.CONTENT_TYPE, "");
                p.contentDisposition = r.header(HttpHeaders.CONTENT_DISPOSITION, "");
                String len = r.header(HttpHeaders.CONTENT_LENGTH, "");
                try { p.sizeBytes = Long.parseLong(len); } catch (Exception ignored) {}
                return p;
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    private ProbeResult probeRangedGet(String url, Map<String, String> headers) {
        try {
            Request.Builder b = new Request.Builder().url(url).header(HttpHeaders.RANGE, "bytes=0-0");
            applyProbeHeaders(b, headers, url);
            try (Response r = OkHttp.client(4000).newCall(b.build()).execute()) {
                ProbeResult p = new ProbeResult();
                p.ok = r.isSuccessful();
                p.contentType = r.header(HttpHeaders.CONTENT_TYPE, "");
                p.contentDisposition = r.header(HttpHeaders.CONTENT_DISPOSITION, "");
                String cr = r.header(HttpHeaders.CONTENT_RANGE, "");
                if (!TextUtils.isEmpty(cr) && cr.contains("/")) {
                    try { p.sizeBytes = Long.parseLong(cr.substring(cr.lastIndexOf('/') + 1)); } catch (Exception ignored) {}
                } else {
                    String len = r.header(HttpHeaders.CONTENT_LENGTH, "");
                    try { p.sizeBytes = Long.parseLong(len); } catch (Exception ignored) {}
                }
                return p;
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void applyProbeHeaders(Request.Builder b, Map<String, String> headers, String url) {
        String referer = headerValue(headers, HttpHeaders.REFERER);
        if (TextUtils.isEmpty(referer) && !TextUtils.isEmpty(url)) referer = url;
        if (!TextUtils.isEmpty(referer)) b.header(HttpHeaders.REFERER, referer);
        String ua = headerValue(headers, HttpHeaders.USER_AGENT);
        if (TextUtils.isEmpty(ua)) ua = Setting.getUa();
        if (!TextUtils.isEmpty(ua)) b.header(HttpHeaders.USER_AGENT, ua);
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                String name = entry.getKey(), value = entry.getValue();
                if (TextUtils.isEmpty(name) || TextUtils.isEmpty(value)) continue;
                String lower = name.toLowerCase(Locale.ROOT);
                if (lower.equals("host") || lower.equals("content-length") || lower.equals("connection")
                        || lower.equals("keep-alive") || lower.equals("proxy-connection")
                        || lower.equals("transfer-encoding") || lower.equals("upgrade")
                        || lower.equals("accept-encoding") || lower.equals("cookie")
                        || lower.equals("user-agent") || lower.equals("referer") || lower.equals("range")) continue;
                try { b.header(name, value); } catch (IllegalArgumentException ignored) {}
            }
        }
        String cookie = headerValue(headers, HttpHeaders.COOKIE);
        if (TextUtils.isEmpty(cookie)) cookie = CookieManager.getInstance().getCookie(url);
        if (!TextUtils.isEmpty(cookie)) b.header(HttpHeaders.COOKIE, cookie);
    }

    /** 读取前 512 字节用于 magic bytes / 清单文本判定。 */
    private byte[] sniffLeadingBytes(String url, Map<String, String> headers) {
        try {
            Request.Builder b = new Request.Builder().url(url).header(HttpHeaders.RANGE, "bytes=0-" + (SNIFF_BYTES - 1));
            applyProbeHeaders(b, headers, url);
            try (Response r = OkHttp.client(4000).newCall(b.build()).execute()) {
                if (!r.isSuccessful() || r.body() == null) return null;
                InputStream in = r.body().byteStream();
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[512];
                int total = 0;
                while (total < SNIFF_BYTES) {
                    int n = in.read(buf, 0, Math.min(buf.length, SNIFF_BYTES - total));
                    if (n <= 0) break;
                    bos.write(buf, 0, n);
                    total += n;
                }
                return total > 0 ? bos.toByteArray() : null;
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String asciiAt(byte[] b, int off, int len) {
        if (off < 0 || off + len > b.length) return null;
        return new String(b, off, len, java.nio.charset.StandardCharsets.US_ASCII);
    }

    private static boolean isHlsPlaylist(byte[] b) {
        int s = textStart(b);
        return s + 7 <= b.length && "#EXTM3U".equals(asciiAt(b, s, 7));
    }

    private static boolean isDashManifest(byte[] b) {
        int s = textStart(b);
        if (s >= b.length || b[s] != '<') return false;
        String head = new String(b, s, Math.min(b.length - s, 512), java.nio.charset.StandardCharsets.ISO_8859_1);
        return head.contains("<MPD");
    }

    private static int textStart(byte[] b) {
        int i = (b.length >= 3 && (b[0] & 0xFF) == 0xEF && (b[1] & 0xFF) == 0xBB && (b[2] & 0xFF) == 0xBF) ? 3 : 0;
        while (i < b.length && Character.isWhitespace((char) (b[i] & 0xFF))) i++;
        return i;
    }

    /** 与 Clint kindAndFormatFromMagicBytes 等价的文件头判据。 */
    private static String kindFromMagic(byte[] b) {
        if (b.length >= 4 && (b[0] & 0xFF) == 0x1A && (b[1] & 0xFF) == 0x45 && (b[2] & 0xFF) == 0xDF && (b[3] & 0xFF) == 0xA3) return "video";
        if ("ftyp".equals(asciiAt(b, 4, 4))) return "video";
        if ("ID3".equals(asciiAt(b, 0, 3))) return "audio";
        if (b.length >= 2 && (b[0] & 0xFF) == 0xFF && ((b[1] & 0xFF) & 0xE0) == 0xE0) return "audio";
        if ("OggS".equals(asciiAt(b, 0, 4))) return "audio";
        if ("fLaC".equals(asciiAt(b, 0, 4))) return "audio";
        if ("FLV".equals(asciiAt(b, 0, 3))) return "video";
        if ("RIFF".equals(asciiAt(b, 0, 4))) {
            String sub = asciiAt(b, 8, 4);
            if ("WAVE".equals(sub)) return "audio";
            if (sub != null && sub.startsWith("AVI")) return "video";
        }
        return null;
    }

    private static String kindFromContentType(String contentType) {
        if (TextUtils.isEmpty(contentType)) return null;
        String ct = contentType.split(";")[0].trim().toLowerCase(Locale.ROOT);
        if (ct.startsWith("video/")) return "video";
        if (ct.startsWith("audio/")) return "audio";
        if (ct.contains("vtt") || "application/x-subrip".equals(ct)) return "subtitle";
        return null;
    }

    private static String extensionFromDisposition(String disposition) {
        if (TextUtils.isEmpty(disposition)) return null;
        Matcher m = FILE_NAME.matcher(disposition);
        if (!m.find()) return null;
        String name = m.group(1).trim();
        if (name.length() >= 2 && name.charAt(0) == '"' && name.charAt(name.length() - 1) == '"')
            name = name.substring(1, name.length() - 1);
        int dot = name.lastIndexOf('.');
        return dot >= 0 && dot < name.length() - 1 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : null;
    }

    private static boolean knownVideoExt(String ext) {
        if (ext == null) return false;
        return "mp4".equals(ext) || "m4v".equals(ext) || "webm".equals(ext) || "mkv".equals(ext)
                || "mov".equals(ext) || "avi".equals(ext) || "flv".equals(ext) || "ts".equals(ext)
                || "3gp".equals(ext) || "wmv".equals(ext);
    }

    private static boolean isAudioExt(String ext) {
        if (ext == null) return false;
        return "mp3".equals(ext) || "m4a".equals(ext) || "aac".equals(ext) || "ogg".equals(ext)
                || "oga".equals(ext) || "opus".equals(ext) || "flac".equals(ext) || "wav".equals(ext) || "weba".equals(ext);
    }

    /**
     * 清单（m3u8/mpd）验证：抓取有限长度的清单文本，确认内容确实是 HLS/DASH 清单。
     * 校验通过后回传原始清单 URL，变体选择、音轨和分片模板交给播放器处理。
     */
    private void fetchManifestAndVerify(final String manifestUrl, final Map<String, String> headers, final int gen) {
        PROBE_POOL.execute(() -> {
            if (stopped || gen != generation.get()) return;
            String text = fetchText(manifestUrl, headers);
            if (TextUtils.isEmpty(text)) {
                // 抓不到清单正文（网络失败/鉴权拒绝）：不阻塞，回传原地址让播放器尝试
                post(() -> {
                    if (!stopped && gen == generation.get())
                        recordMediaCandidate(headers, manifestUrl, "manifest-unverified");
                });
                return;
            }
            if (!isPlaylistText(text)) {
                // 有响应但不是清单（例如 200 的 HTML 错误页/防盗链页）：拒绝，继续尝试其它候选
                SpiderDebug.log("webview-parse", "manifest rejected (not playlist) key=%s from=%s manifestHost=%s manifestPath=%s",
                        key, from, hostOf(manifestUrl), pathOf(manifestUrl));
                return;
            }
            post(() -> {
                if (!stopped && gen == generation.get())
                    recordMediaCandidate(headers, manifestUrl, "manifest-parsed");
            });
        });
    }

    private static boolean isPlaylistText(String text) {
        return text != null && (text.contains("#EXTM3U") || text.contains("<MPD"));
    }

    /** 抓取文本，先带 Range 再退回全量，最多 MAX_MANIFEST_BYTES。 */
    private String fetchText(String url, Map<String, String> headers) {
        for (boolean ranged : new boolean[]{true, false}) {
            try {
                Request.Builder b = new Request.Builder().url(url);
                if (ranged) b.header(HttpHeaders.RANGE, "bytes=0-" + (MAX_MANIFEST_BYTES - 1));
                applyProbeHeaders(b, headers, url);
                try (Response r = OkHttp.client(6000).newCall(b.build()).execute()) {
                    if (!r.isSuccessful() || r.body() == null) continue;
                    InputStream in = r.body().byteStream();
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buffer = new byte[8192];
                    long total = 0;
                    while (total < MAX_MANIFEST_BYTES) {
                        int count = in.read(buffer, 0, (int) Math.min(buffer.length, MAX_MANIFEST_BYTES - total));
                        if (count < 0) break;
                        if (count == 0) continue;
                        out.write(buffer, 0, count);
                        total += count;
                    }
                    if (total == 0) continue;
                    // 注意：ByteArrayOutputStream.toString(Charset) 是 API 33 才有的重载，
                    // minSdk 24 必须用 API 1 就存在的 String 重载，否则旧设备会 NoSuchMethodError。
                    return out.toString(java.nio.charset.StandardCharsets.UTF_8.name());
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private boolean isHttpMediaCandidate(String candidate) {
        if (TextUtils.isEmpty(candidate) || !candidate.regionMatches(true, 0, "http", 0, 4)) return false;
        if (candidate.equals(url) || candidate.contains("/favicon")) return false;
        return !isPlaceholderVideoUrl(candidate) && (Sniffer.isVideoFormat(candidate) || !candidate.contains(".js") && !candidate.contains(".css") && !candidate.contains(".html"));
    }

    private boolean isPlaceholderVideoUrl(String candidate) {
        String lower = candidate == null ? "" : candidate.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("/404_") || lower.contains("/404.mp4") || lower.contains("/error.mp4");
    }

    private static WebResourceResponse emptyResponse() {
        return new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream("".getBytes()));
    }

    /**
     * @param record 是否记录广告拦截统计。只有真正阻断请求时才传 true，
     *               避免出现“统计已拦截、请求实际放行”的假数据。
     */
    private boolean isAd(String host, boolean record) {
        if (TextUtils.isEmpty(host)) return false;
        for (String ad : RuleConfig.get().getAds()) {
            if (Util.containOrMatch(host, ad)) {
                if (record) {
                    String ruleId = findRuleIdByAdPattern(ad);
                    AdBlockStatsStore.recordBlock(key, ruleId);
                }
                return true;
            }
        }
        return false;
    }

    /**
     * 根据广告规则字符串查找对应的规则 ID
     */
    private String findRuleIdByAdPattern(String adPattern) {
        if (TextUtils.isEmpty(adPattern)) return "unknown";

        // 查找用户自定义规则
        for (UserAdRule rule : UserAdRuleStore.load()) {
            if (!rule.isEnabled()) continue;
            if (matchesRule(adPattern, rule.getHosts()) ||
                matchesRule(adPattern, rule.getRegex()) ||
                matchesRule(adPattern, rule.getExclude())) {
                return rule.getId();
            }
        }

        // 查找默认规则（Rule 使用 getHosts() 而非 getAds()，且需要计算 ID）
        for (Rule rule : RuleConfig.get().getDefaultRules()) {
            List<String> ruleHosts = rule.getHosts();
            if (ruleHosts != null && ruleHosts.contains(adPattern)) {
                return RuleIdUtil.computeRuleId(rule);
            }
        }

        return "unknown";
    }

    /**
     * 检查广告规则字符串是否存在于规则的某个字段列表中
     */
    private boolean matchesRule(String adPattern, List<String> ruleField) {
        if (ruleField == null || ruleField.isEmpty()) return false;
        for (String item : ruleField) {
            if (item != null && adPattern.equals(item.trim())) return true;
        }
        return false;
    }

    /** 指定自定义嗅探正则，需在 start() 之前调用。 */
    public CustomWebView sniff(Pattern pattern) {
        this.sniff = pattern;
        return this;
    }

    private boolean isVideoFormat(String url) {
        try {
            if (!detect && url.equals(this.url)) return false;
            if (sniff != null) return sniff.matcher(url).find();
            Spider spider = VodConfig.get().getSite(key).spider();
            if (spider.manualVideoCheck()) return spider.isVideoFormat(url);
            return Sniffer.isVideoFormat(url);
        } catch (Exception ignored) {
            return Sniffer.isVideoFormat(url);
        }
    }

    /**
     * URL 无扩展名时，用请求头特征判断是否视频流请求（借鉴 Clint Browser 网络判据）：
     - Accept 含 video/ 或 audio/
     - Range: bytes=0-（video/audio 元素发起的典型首段请求）
     - Sec-Fetch-Dest 为 video/audio
     - 从 query 参数里挖出 .mp4/.m3u8 等扩展名
     * 同时排除 document/script/stylesheet/xhr 等非媒体目标，避免误抓。
     */
    private boolean looksLikeMediaRequest(String url, Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) return false;
        String accept = headerValue(headers, "Accept").toLowerCase(Locale.ROOT);
        String dest = headerValue(headers, "Sec-Fetch-Dest").toLowerCase(Locale.ROOT);
        String range = headerValue(headers, "Range").trim().toLowerCase(Locale.ROOT);
        boolean nonMedia = dest.equals("document") || dest.equals("script") || dest.equals("style")
                || dest.equals("font") || dest.equals("image") || dest.equals("websocket")
                || accept.contains("text/html") || accept.contains("application/json")
                || accept.contains("text/css") || accept.contains("application/javascript");
        if (nonMedia) {
            // query 里带明确媒体扩展名的仍是媒体（如 ?url=x.mp4）
            return hasMediaExtensionInQuery(url);
        }
        boolean mediaAccept = accept.contains("video/") || accept.contains("audio/");
        boolean mediaDest = dest.equals("video") || dest.equals("audio") || dest.equals("media");
        boolean mediaRange = range.equals("bytes=0-") || range.startsWith("bytes=0-");
        return mediaAccept || mediaDest || mediaRange || hasMediaExtensionInQuery(url);
    }

    private boolean hasMediaExtensionInQuery(String url) {
        if (TextUtils.isEmpty(url)) return false;
        String q = url.contains("?") ? url.substring(url.indexOf('?') + 1) : "";
        Matcher matcher = QUERY_MEDIA_KEY.matcher(q);
        while (matcher.find()) {
            String value = Uri.decode(matcher.group(1)).toLowerCase(Locale.ROOT);
            if (value.matches(".*\\.(mp4|m3u8|mkv|webm|flv|mov|m4v|mpd|mp3|m4a|aac|ogg|opus)(?:[?#].*)?$")
                    || value.matches("(mp4|m3u8|mkv|webm|flv|mov|m4v|mpd|mp3|m4a|aac|ogg|opus)")) return true;
        }
        return false;
    }

    private static boolean isM1069Trace(String... values) {
        if (values == null) return false;
        for (String value : values) {
            if (value == null) continue;
            String text = value.toLowerCase(java.util.Locale.ROOT);
            if (text.contains("mens1069") || text.contains("streamtape") || text.contains("streamwish")
                    || text.contains("miixdrop") || text.contains("mixdrop")) return true;
        }
        return false;
    }

    private static String headerValue(Map<String, String> headers, String name) {
        if (headers == null || name == null) return "";
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (name.equalsIgnoreCase(entry.getKey())) return entry.getValue() == null ? "" : entry.getValue();
        }
        return "";
    }

    /** Log only host/path; query strings can contain expiring signatures or account tokens. */
    private static String hostOf(String value) {
        if (TextUtils.isEmpty(value)) return "";
        try {
            String host = Uri.parse(value).getHost();
            return host == null ? "" : host;
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    private static String pathOf(String value) {
        if (TextUtils.isEmpty(value)) return "";
        try {
            String path = Uri.parse(value).getPath();
            return path == null ? "" : path;
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    private void onParseAdd(Map<String, String> headers, String url) {
        String referer = headerValue(headers, HttpHeaders.REFERER);
        if (isM1069Trace(key, from, url, referer)) {
            String ua = headerValue(headers, HttpHeaders.USER_AGENT);
            SpiderDebug.log("M1069-TRACE", "stage=player-frame from=%s frameHost=%s framePath=%s refHost=%s refPath=%s uaPresent=%s uaLength=%d headerNames=%s",
                    from, hostOf(url), pathOf(url), hostOf(referer), pathOf(referer),
                    !TextUtils.isEmpty(ua), ua == null ? 0 : ua.length(), headers == null ? "[]" : headers.keySet());
        }
        SpiderDebug.log("webview-parse", "player frame discovered from=%s frameHost=%s framePath=%s refHost=%s refPath=%s ua=%s headerNames=%s",
                from, hostOf(url), pathOf(url), hostOf(referer), pathOf(referer),
                headerValue(headers, HttpHeaders.USER_AGENT), headers == null ? "[]" : headers.keySet());
        ParseCallback cb = callbackRef.get();
        if (cb == null) return;
        post(() -> CustomWebView.create(App.get()).start(key, from, headers, url, click, cb, false));
    }

    /** 收集并比较候选，避免哪个网络请求先完成就直接胜出。 */
    private static class MediaCandidate {
        final Map<String, String> headers;
        final String url;
        final String source;
        final int score;
        MediaCandidate(Map<String, String> headers, String url, String source) {
            this.headers = headers == null ? new HashMap<>() : new HashMap<>(headers);
            this.url = url;
            this.source = source;
            this.score = mediaCandidateScore(url, source);
        }
    }

    private void recordMediaCandidate(Map<String, String> headers, String candidateUrl, String source) {
        if (TextUtils.isEmpty(candidateUrl) || stopped) return;
        post(() -> {
            if (stopped || mediaFound.get()) return;
            MediaCandidate candidate = new MediaCandidate(headers, candidateUrl, source);
            MediaCandidate previous = mediaCandidates.get(candidateUrl);
            if (previous == null || candidate.score > previous.score) mediaCandidates.put(candidateUrl, candidate);
            if (firstCandidateAt == 0L) firstCandidateAt = android.os.SystemClock.uptimeMillis();
            SpiderDebug.log("webview-parse", "candidate queued source=%s host=%s path=%s score=%d count=%d",
                    source, hostOf(candidateUrl), pathOf(candidateUrl), candidate.score, mediaCandidates.size());
            scheduleCandidateFinalize();
        });
    }

    private void scheduleCandidateFinalize() {
        if (candidateFinalize != null) removeCallbacks(candidateFinalize);
        final int gen = generation.get();
        candidateFinalize = () -> {
            if (stopped || gen != generation.get() || mediaFound.get() || mediaCandidates.isEmpty()) return;
            long elapsed = android.os.SystemClock.uptimeMillis() - firstCandidateAt;
            if (elapsed < CANDIDATE_MAX_WAIT_MS && elapsed < CANDIDATE_QUIET_MS) {
                postDelayed(candidateFinalize, Math.min(CANDIDATE_QUIET_MS, CANDIDATE_MAX_WAIT_MS - elapsed));
                return;
            }
            MediaCandidate best = null;
            for (MediaCandidate item : mediaCandidates.values()) {
                if (best == null || item.score > best.score) best = item;
            }
            if (best != null && mediaFound.compareAndSet(false, true)) {
                SpiderDebug.log("webview-parse", "candidate selected source=%s host=%s path=%s score=%d total=%d",
                        best.source, hostOf(best.url), pathOf(best.url), best.score, mediaCandidates.size());
                onParseSuccess(best.headers, best.url, "best-" + best.source);
            }
        };
        postDelayed(candidateFinalize, CANDIDATE_QUIET_MS);
    }

    private static int mediaCandidateScore(String candidateUrl, String source) {
        String value = candidateUrl == null ? "" : candidateUrl.toLowerCase(Locale.ROOT);
        int score;
        if (MANIFEST_EXT.matcher(value).find()) score = 1000;
        else if (Sniffer.isVideoFormat(value)) score = 600;
        else if (value.matches(".*\\.(mp3|m4a|aac|ogg|opus)([?#].*)?$")) score = 300;
        else score = 100;
        if (source != null && source.contains("manifest-parsed")) score += 100;
        if (source != null && source.contains("manifest-unverified")) score -= 100;
        Matcher quality = Pattern.compile("(?:^|[^0-9])(2160|1440|1080|720|480|360|240)p(?:[^0-9]|$)").matcher(value);
        if (quality.find()) score += Integer.parseInt(quality.group(1)) / 10;
        Matcher bitrate = Pattern.compile("(?:^|[^0-9])(\\d{3,5})k(?:[^a-z0-9]|$)").matcher(value);
        if (bitrate.find()) score += Math.min(99, Integer.parseInt(bitrate.group(1)) / 100);
        return score;
    }

    private void onParseSuccess(Map<String, String> headers, String url, String source) {
        String referer = headerValue(headers, HttpHeaders.REFERER);
        if (isM1069Trace(key, from, url, referer)) {
            String ua = headerValue(headers, HttpHeaders.USER_AGENT);
            SpiderDebug.log("M1069-TRACE", "stage=media-candidate source=%s from=%s mediaHost=%s mediaPath=%s refHost=%s refPath=%s uaPresent=%s uaLength=%d headerNames=%s",
                    source, from, hostOf(url), pathOf(url), hostOf(referer), pathOf(referer),
                    !TextUtils.isEmpty(ua), ua == null ? 0 : ua.length(), headers == null ? "[]" : headers.keySet());
        }
        SpiderDebug.log("webview-parse", "media candidate source=%s from=%s mediaHost=%s mediaPath=%s refHost=%s refPath=%s ua=%s headerNames=%s",
                source, from, hostOf(url), pathOf(url), hostOf(referer), pathOf(referer),
                headerValue(headers, HttpHeaders.USER_AGENT), headers == null ? "[]" : headers.keySet());
        ParseCallback cb = callbackRef.getAndSet(null);
        if (cb != null) cb.onParseSuccess(headers, url, from);
        post(() -> stop(false));
    }

    private void onParseError() {
        if (isM1069Trace(key, from, url)) {
            SpiderDebug.log("M1069-TRACE", "stage=webview-parse-error key=%s from=%s pageHost=%s pagePath=%s probes=%d",
                    key, from, hostOf(url), pathOf(url), mediaProbeCount);
        }
        SpiderDebug.log("webview-parse", "parse error key=%s from=%s probes=%d", key, from, mediaProbeCount);
        ParseCallback cb = callbackRef.getAndSet(null);
        if (cb != null) cb.onParseError();
    }

    public void stop(boolean error) {
        if (stopped) return;
        SpiderDebug.log("webview-parse", "parse stop key=%s from=%s error=%s probes=%d callbackPending=%s",
                key, from, error, mediaProbeCount, callbackRef.get() != null);
        stopped = true;
        ACTIVE_WEBVIEWS.remove(this);
        generation.incrementAndGet();
        hideDialog();
        stopLoading();
        loadUrl(BLANK);
        App.removeCallbacks(timer);
        if (error) onParseError();
        else callbackRef.set(null);
    }
}
