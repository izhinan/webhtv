package com.fongmi.android.tv.ui.dialog;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.theme.WebHtvAlertDialogBuilder;
import com.fongmi.android.tv.utils.EpisodeAddressCache;
import com.fongmi.android.tv.utils.EpisodeDownloader;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.Util;

/**
 * 长按选集时展示该集的页面地址与已解析到的播放地址，方便排查解析卡在哪一段。
 * 每个地址是一整块：长按哪块就整块复制哪个地址，不用手动拖选区。
 */
public final class EpisodeAddressDialog {

    // 长按可能被多个子控件重复触发，短时间内只弹一次，避免叠好几层要点多次关闭
    private static long lastShowAt;
    private static String lastShowKey = "";
    private static AlertDialog current;

    private EpisodeAddressDialog() {
    }

    public static boolean show(Context context, Episode episode) {
        if (context == null || episode == null || TextUtils.isEmpty(episode.getUrl())) return false;
        long now = System.currentTimeMillis();
        if (now - lastShowAt < 800 && episode.getUrl().equals(lastShowKey)) return true;
        lastShowAt = now;
        lastShowKey = episode.getUrl();
        String page = EpisodeAddressCache.pageAddress(episode.getUrl());
        String resolved = EpisodeAddressCache.get(episode.getUrl());
        boolean hasResolved = !TextUtils.isEmpty(resolved) && !resolved.equals(page);
        if (TextUtils.isEmpty(page) && !hasResolved) return false;

        LinearLayout container = new LinearLayout(context);
        container.setOrientation(LinearLayout.VERTICAL);
        // 正文比标题往右缩一点，层次更清楚
        container.setPadding(ResUtil.dp2px(28), ResUtil.dp2px(8), ResUtil.dp2px(20), 0);
        if (!TextUtils.isEmpty(page)) addAddress(context, container, "页面地址:", page, page, false);
        if (hasResolved) addAddress(context, container, "播放地址:", resolved, resolved, !TextUtils.isEmpty(page));
        String headers = EpisodeAddressCache.getHeaders(episode.getUrl());
        if (!TextUtils.isEmpty(headers)) {
            // 界面每行只显示一行、超出用…截断，长按复制完整请求头
            StringBuilder display = new StringBuilder();
            for (String line : headers.split("\n")) {
                if (display.length() > 0) display.append('\n');
                display.append(line.length() > 36 ? line.substring(0, 36) + "…" : line);
            }
            addAddress(context, container, "请求头:", display.toString(), headers, true);
        }

        ScrollView scrollView = new ScrollView(context);
        scrollView.addView(container, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        String title = TextUtils.isEmpty(episode.getName()) ? "地址" : episode.getName();
        WebHtvAlertDialogBuilder builder = new WebHtvAlertDialogBuilder(context);
        builder.setTitle(title);
        builder.setView(scrollView);
        // 还没解析出播放地址时不显示下载按钮
        if (hasResolved) {
            builder.setPositiveButton("下载", (d, which) -> EpisodeDownloader.download(context, downloadName(episode), resolved, headers));
        }
        AlertDialog dialog = builder.create();
        dialog.setCanceledOnTouchOutside(true);
        if (current != null && current.isShowing()) current.dismiss();
        current = dialog;
        dialog.setOnShowListener(d -> {
            TextView titleView = dialog.findViewById(androidx.appcompat.R.id.alertTitle);
            if (titleView != null) titleView.setTextSize(16);
        });
        dialog.setOnDismissListener(d -> {
            if (current == dialog) current = null;
        });
        dialog.show();
        return true;
    }

    /** 下载文件名：文章名 + 序号；单集集名是“播放”时只用文章名。 */
    private static String downloadName(Episode episode) {
        String article = EpisodeAddressCache.getTitle(episode.getUrl());
        String episodeName = episode.getName() == null ? "" : episode.getName().trim();
        if (TextUtils.isEmpty(article)) return episodeName;
        if (episodeName.isEmpty() || "播放".equals(episodeName)) return article;
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("(\\d+)").matcher(episodeName);
        return matcher.find() ? article + " " + matcher.group(1) : article + " " + episodeName;
    }

    private static void addAddress(Context context, LinearLayout container, String label,
                                   String display, String copyText, boolean topMargin) {
        TextView labelView = new TextView(context);
        labelView.setText(label);
        labelView.setTextSize(12);
        labelView.setTextColor(0xFF888888);
        if (topMargin) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            params.topMargin = ResUtil.dp2px(16);
            labelView.setLayoutParams(params);
        }
        container.addView(labelView);

        TextView addressView = new TextView(context);
        addressView.setText(display);
        addressView.setTextSize(14);
        addressView.setPadding(0, ResUtil.dp2px(4), 0, ResUtil.dp2px(4));
        // 水波纹反馈：长按时整块泛起涟漪，让用户看清复制的是哪块
        addressView.setBackground(new RippleDrawable(
                ColorStateList.valueOf(0x554D9FFF), null, new ColorDrawable(Color.WHITE)));
        addressView.setClickable(true);
        // 长按整块地址直接复制这一条，不用拖选区
        addressView.setOnLongClickListener(view -> {
            Util.copy(copyText);
            addressView.setPressed(true);
            addressView.postDelayed(() -> addressView.setPressed(false), 350);
            String name = label.replace(":", "").replace("：", "");
            Toast.makeText(context, "已复制" + name, Toast.LENGTH_SHORT).show();
            return true;
        });
        container.addView(addressView);
    }
}
