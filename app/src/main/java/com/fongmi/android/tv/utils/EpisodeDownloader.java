package com.fongmi.android.tv.utils;

import android.app.Activity;
import android.app.DownloadManager;
import android.app.PictureInPictureParams;
import android.content.ActivityNotFoundException;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.widget.Toast;

import androidx.fragment.app.FragmentActivity;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.ui.dialog.ChoiceDialog;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 下载已解析到的播放地址：直链走系统下载器，m3u8 下分片合并成一个文件。
 * 都带上解析时的请求头，存到系统 Download 目录。
 */
public final class EpisodeDownloader {

    private static long pipSuppressUntil;

    private EpisodeDownloader() {
    }

    /** 跳去外部下载器时别让播放页进悬浮窗。 */
    public static boolean isPipSuppressed() {
        return System.currentTimeMillis() < pipSuppressUntil;
    }

    public static void download(Context context, String name, String url, String headersText) {
        if (TextUtils.isEmpty(url)) {
            Toast.makeText(context, "还没有播放地址，先播放一次解析", Toast.LENGTH_SHORT).show();
            return;
        }
        Map<String, String> headers = parseHeaders(headersText);
        String fileName = sanitize(name) + extension(url);
        switch (Setting.getDownloadMode()) {
            case 1 -> downloadBuiltin(context, fileName, url, headers);
            case 2 -> downloadGhost(context, fileName, url, headers);
            default -> askDownloader(context, fileName, url, headers);
        }
    }

    /** 每次询问：用应用现成的选择框，和设置里选下载器同一个样式。 */
    private static void askDownloader(Context context, String fileName, String url, Map<String, String> headers) {
        if (context instanceof FragmentActivity activity) {
            ChoiceDialog.showSingle(activity, R.string.setting_download_downloader,
                    new String[]{"内置", "Ghost Downloader"}, -1, which -> {
                        if (which == 0) downloadBuiltin(context, fileName, url, headers);
                        else downloadGhost(context, fileName, url, headers);
                    });
        } else {
            downloadBuiltin(context, fileName, url, headers);
        }
    }

    private static void downloadBuiltin(Context context, String fileName, String url, Map<String, String> headers) {
        if (isHls(url)) downloadHls(context, fileName, url, headers);
        else if (!TextUtils.isEmpty(Setting.getDownloadDir())) downloadDirectToDir(context, fileName, url, headers);
        else downloadDirect(context, fileName, url, headers);
    }

    /** 分享给 Ghost Downloader：地址、文件名、请求头一起带过去，它认这些字段。 */
    private static void downloadGhost(Context context, String fileName, String url, Map<String, String> headers) {
        try {
            StringBuilder headerText = new StringBuilder();
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                headerText.append(entry.getKey()).append(": ").append(entry.getValue()).append("\n");
            }
            Intent intent = new Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .setPackage("com.xychr.ghostdownloader")
                    .putExtra(Intent.EXTRA_TEXT, url)
                    .putExtra("extra_filename", fileName)
                    .putExtra("headers", headerText.toString().trim());
            pipSuppressUntil = System.currentTimeMillis() + 3000;
            if (context instanceof Activity activity && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                activity.setPictureInPictureParams(new PictureInPictureParams.Builder()
                        .setAutoEnterEnabled(false).build());
            }
            context.startActivity(intent);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(context, "没装 Ghost Downloader", Toast.LENGTH_LONG).show();
        }
    }

    /** 选了下载目录时直链也自己下，系统下载器写不了任意文件夹。 */
    private static void downloadDirectToDir(Context context, String fileName, String url, Map<String, String> headers) {
        Toast.makeText(context, "开始下载 " + fileName, Toast.LENGTH_SHORT).show();
        Context app = context.getApplicationContext();
        new Thread(() -> {
            try (InputStream in = open(url, headers); OutputStream out = openOutput(app, fileName)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
                toast(app, "下载完成 " + fileName);
            } catch (Exception e) {
                toast(app, "下载失败: " + e.getMessage());
            }
        }).start();
    }

    private static void downloadDirect(Context context, String fileName, String url, Map<String, String> headers) {
        try {
            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                request.addRequestHeader(entry.getKey(), entry.getValue());
            }
            request.setTitle(fileName);
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName);
            DownloadManager manager = (DownloadManager) context.getSystemService(Context.DOWNLOAD_SERVICE);
            manager.enqueue(request);
            Toast.makeText(context, "开始下载 " + fileName, Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(context, "下载失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private static void downloadHls(Context context, String fileName, String url, Map<String, String> headers) {
        Toast.makeText(context, "开始下载 " + fileName, Toast.LENGTH_SHORT).show();
        Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                List<String> segments = collectSegments(url, headers, 0);
                if (segments.isEmpty()) throw new IllegalStateException("没有找到分片");
                try (OutputStream out = openOutput(app, fileName)) {
                    byte[] buffer = new byte[64 * 1024];
                    for (String segment : segments) {
                        try (InputStream in = open(segment, headers)) {
                            int read;
                            while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
                        }
                    }
                }
                toast(app, "下载完成 " + fileName);
            } catch (Exception e) {
                toast(app, "下载失败: " + e.getMessage());
            }
        }).start();
    }

    /** 收集分片地址：master 清单先选第一条子清单，带初始化段的一并收。 */
    private static List<String> collectSegments(String playlistUrl, Map<String, String> headers, int depth) throws Exception {
        List<String> lines = readLines(playlistUrl, headers);
        List<String> segments = new ArrayList<>();
        String variant = null;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("#EXT-X-MAP:")) {
                String uri = attribute(trimmed, "URI");
                if (!TextUtils.isEmpty(uri)) segments.add(resolve(playlistUrl, uri));
            } else if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                variant = "";
            } else if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                if (variant != null && depth == 0) return collectSegments(resolve(playlistUrl, trimmed), headers, depth + 1);
                segments.add(resolve(playlistUrl, trimmed));
            }
        }
        return segments;
    }

    private static List<String> readLines(String url, Map<String, String> headers) throws Exception {
        List<String> lines = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(open(url, headers), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) lines.add(line);
        }
        return lines;
    }

    private static InputStream open(String url, Map<String, String> headers) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(30000);
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            connection.setRequestProperty(entry.getKey(), entry.getValue());
        }
        int code = connection.getResponseCode();
        if (code < 200 || code >= 300) throw new IllegalStateException("HTTP " + code);
        return connection.getInputStream();
    }

    private static OutputStream openOutput(Context context, String fileName) throws Exception {
        String dirUri = Setting.getDownloadDir();
        if (!TextUtils.isEmpty(dirUri)) {
            Uri tree = Uri.parse(dirUri);
            Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
            String mime = fileName.endsWith(".ts") ? "video/mp2t" : "video/mp4";
            Uri file = DocumentsContract.createDocument(context.getContentResolver(), parent, mime, fileName);
            if (file == null) throw new IllegalStateException("无法在下载目录创建文件");
            OutputStream out = context.getContentResolver().openOutputStream(file);
            if (out == null) throw new IllegalStateException("无法写入文件");
            return out;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
            values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            Uri uri = context.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) throw new IllegalStateException("无法创建文件");
            OutputStream out = context.getContentResolver().openOutputStream(uri);
            if (out == null) throw new IllegalStateException("无法写入文件");
            return out;
        }
        File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (!dir.exists()) dir.mkdirs();
        return new FileOutputStream(new File(dir, fileName));
    }

    private static Map<String, String> parseHeaders(String text) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (TextUtils.isEmpty(text)) return headers;
        for (String line : text.split("\n")) {
            int index = line.indexOf(':');
            if (index <= 0) continue;
            headers.put(line.substring(0, index).trim(), line.substring(index + 1).trim());
        }
        return headers;
    }

    private static boolean isHls(String url) {
        String lower = url.toLowerCase();
        return lower.contains(".m3u8") || lower.contains("master.txt") || lower.contains("index-v1");
    }

    private static String extension(String url) {
        if (isHls(url)) return ".ts";
        String lower = url.toLowerCase();
        if (lower.contains(".mp4")) return ".mp4";
        if (lower.contains(".mkv")) return ".mkv";
        if (lower.contains(".webm")) return ".webm";
        return ".mp4";
    }

    private static String sanitize(String name) {
        String clean = TextUtils.isEmpty(name) ? "video" : name.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return clean.isEmpty() ? "video" : clean;
    }

    private static String resolve(String base, String relative) throws Exception {
        return new URL(new URL(base), relative).toString();
    }

    private static String attribute(String line, String name) {
        String key = name + "=\"";
        int start = line.indexOf(key);
        if (start < 0) return "";
        start += key.length();
        int end = line.indexOf('"', start);
        return end < 0 ? "" : line.substring(start, end);
    }

    private static void toast(Context context, String message) {
        new Handler(Looper.getMainLooper()).post(() ->
                Toast.makeText(context, message, Toast.LENGTH_LONG).show());
    }
}
