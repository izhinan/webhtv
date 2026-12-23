package com.fongmi.android.tv.ui.dialog;

import android.content.Context;
import android.text.TextUtils;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.theme.WebHtvAlertDialogBuilder;
import com.fongmi.android.tv.utils.EpisodeAddressCache;

/**
 * 长按选集时展示该集的页面地址与已解析到的播放地址，方便排查解析卡在哪一段。
 * 样式照备份分支长按线路名的 FlagAddressDialog：标题 + 可长按选中复制的文字 + 关闭按钮。
 */
public final class EpisodeAddressDialog {

    private EpisodeAddressDialog() {
    }

    public static boolean show(Context context, Episode episode) {
        if (context == null || episode == null || TextUtils.isEmpty(episode.getUrl())) return false;
        String page = EpisodeAddressCache.pageAddress(episode.getUrl());
        String resolved = EpisodeAddressCache.get(episode.getUrl());
        boolean hasResolved = !TextUtils.isEmpty(resolved) && !resolved.equals(page);

        StringBuilder message = new StringBuilder();
        if (!TextUtils.isEmpty(page)) message.append("页面地址:\n").append(page);
        if (hasResolved) {
            if (message.length() > 0) message.append("\n\n");
            message.append("播放地址:\n").append(resolved);
        }
        if (message.length() == 0) return false;

        String title = TextUtils.isEmpty(episode.getName()) ? "地址" : episode.getName();
        // 不设复制按钮：长按地址选中后用系统菜单复制，只留右下角关闭
        AlertDialog dialog = new WebHtvAlertDialogBuilder(context)
                .setTitle(title)
                .setMessage(message.toString())
                .setPositiveButton("关闭", null)
                .create();
        dialog.setOnShowListener(d -> {
            TextView messageView = dialog.findViewById(android.R.id.message);
            if (messageView != null) messageView.setTextIsSelectable(true);
        });
        dialog.show();
        return true;
    }
}
