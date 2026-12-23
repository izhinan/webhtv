package com.fongmi.android.tv.ui.dialog;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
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
        int padding = ResUtil.dp2px(20);
        container.setPadding(padding, ResUtil.dp2px(8), padding, 0);
        if (!TextUtils.isEmpty(page)) addAddress(context, container, "页面地址:", page, false);
        if (hasResolved) addAddress(context, container, "播放地址:", resolved, !TextUtils.isEmpty(page));

        ScrollView scrollView = new ScrollView(context);
        scrollView.addView(container, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        String title = TextUtils.isEmpty(episode.getName()) ? "地址" : episode.getName();
        AlertDialog dialog = new WebHtvAlertDialogBuilder(context)
                .setTitle(title)
                .setView(scrollView)
                .setPositiveButton("关闭", null)
                .create();
        dialog.setCanceledOnTouchOutside(true);
        if (current != null && current.isShowing()) current.dismiss();
        current = dialog;
        dialog.setOnDismissListener(d -> {
            if (current == dialog) current = null;
        });
        dialog.show();
        return true;
    }

    private static void addAddress(Context context, LinearLayout container, String label,
                                   String address, boolean topMargin) {
        TextView labelView = new TextView(context);
        labelView.setText(label);
        labelView.setTextSize(14);
        if (topMargin) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            params.topMargin = ResUtil.dp2px(16);
            labelView.setLayoutParams(params);
        }
        container.addView(labelView);

        TextView addressView = new TextView(context);
        addressView.setText(address);
        addressView.setTextSize(14);
        addressView.setPadding(0, ResUtil.dp2px(4), 0, ResUtil.dp2px(4));
        // 长按整块地址直接复制这一条，不用拖选区；整块高亮闪一下，让用户看清复制的是哪块
        addressView.setOnLongClickListener(view -> {
            Util.copy(address);
            GradientDrawable highlight = new GradientDrawable();
            highlight.setColor(0x334D9FFF);
            highlight.setCornerRadius(ResUtil.dp2px(6));
            addressView.setBackground(highlight);
            addressView.postDelayed(() -> addressView.setBackground(null), 600);
            String name = label.replace(":", "").replace("：", "");
            Toast.makeText(context, "已复制" + name, Toast.LENGTH_SHORT).show();
            return true;
        });
        container.addView(addressView);
    }
}
