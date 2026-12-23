package com.fongmi.android.tv.utils;

import android.net.Uri;
import android.text.TextUtils;

import org.json.JSONObject;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 记住每集解析到的播放直链，供长按选集时展示。
 * key 是选集的原始地址（playId），value 是解析后的播放地址。
 */
public final class EpisodeAddressCache {

    private static final Map<String, String> RESOLVED = new ConcurrentHashMap<>();
    private static final Map<String, String> HEADERS = new ConcurrentHashMap<>();
    private static final Map<String, String> TITLES = new ConcurrentHashMap<>();

    private EpisodeAddressCache() {
    }

    public static void put(String episodeUrl, String resolvedUrl) {
        if (TextUtils.isEmpty(episodeUrl) || TextUtils.isEmpty(resolvedUrl)) return;
        RESOLVED.put(episodeUrl, resolvedUrl);
        // 再按页面地址存一份：选集地址的编码形式可能和解析时传入的不完全一致
        String page = pageAddress(episodeUrl);
        if (!TextUtils.isEmpty(page)) RESOLVED.put(page, resolvedUrl);
    }

    public static void putHeaders(String episodeUrl, Map<String, String> headers) {
        if (TextUtils.isEmpty(episodeUrl) || headers == null || headers.isEmpty()) return;
        StringBuilder text = new StringBuilder();
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (TextUtils.isEmpty(entry.getKey()) || TextUtils.isEmpty(entry.getValue())) continue;
            if (text.length() > 0) text.append('\n');
            text.append(entry.getKey()).append(": ").append(entry.getValue());
        }
        if (text.length() == 0) return;
        HEADERS.put(episodeUrl, text.toString());
        String page = pageAddress(episodeUrl);
        if (!TextUtils.isEmpty(page)) HEADERS.put(page, text.toString());
    }

    public static String getHeaders(String episodeUrl) {
        if (TextUtils.isEmpty(episodeUrl)) return "";
        String value = HEADERS.get(episodeUrl);
        if (value == null) value = HEADERS.get(pageAddress(episodeUrl));
        return value == null ? "" : value;
    }

    public static void putTitle(String episodeUrl, String title) {
        if (TextUtils.isEmpty(episodeUrl) || TextUtils.isEmpty(title)) return;
        TITLES.put(episodeUrl, title);
        String page = pageAddress(episodeUrl);
        if (!TextUtils.isEmpty(page)) TITLES.put(page, title);
    }

    public static String getTitle(String episodeUrl) {
        if (TextUtils.isEmpty(episodeUrl)) return "";
        String value = TITLES.get(episodeUrl);
        if (value == null) value = TITLES.get(pageAddress(episodeUrl));
        return value == null ? "" : value;
    }

    public static String get(String episodeUrl) {
        if (TextUtils.isEmpty(episodeUrl)) return "";
        String page = pageAddress(episodeUrl);
        String value = RESOLVED.get(episodeUrl);
        // 嗅探前存的是页面地址本身，嗅探到的直链按页面地址存，优先取直链
        if (value == null || value.equals(page)) {
            String byPage = RESOLVED.get(page);
            if (!TextUtils.isEmpty(byPage) && !byPage.equals(page)) value = byPage;
        }
        return value == null ? "" : value;
    }

    /**
     * 从选集地址里解出页面地址：兼容 URL 编码的 article/player JSON，
     * 解不出就原样返回（本身就是页面地址的情况）。
     */
    public static String pageAddress(String episodeUrl) {
        if (TextUtils.isEmpty(episodeUrl)) return "";
        try {
            String decoded = episodeUrl.trim();
            for (int i = 0; i < 2 && decoded.indexOf('%') >= 0; i++) {
                String next = Uri.decode(decoded);
                if (next.equals(decoded)) break;
                decoded = next;
            }
            JSONObject json = new JSONObject(decoded);
            String player = json.optString("player", "");
            if (!TextUtils.isEmpty(player)) return player;
            String article = json.optString("article", "");
            if (!TextUtils.isEmpty(article)) return article;
        } catch (Exception ignored) {
        }
        return episodeUrl;
    }
}
