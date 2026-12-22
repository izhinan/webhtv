package com.fongmi.android.tv.ui.dialog;

import android.content.Context;
import android.text.TextUtils;

import androidx.appcompat.app.AlertDialog;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Flag;
import com.fongmi.android.tv.theme.WebHtvAlertDialogBuilder;
import com.fongmi.android.tv.utils.Util;

import java.util.ArrayList;
import java.util.List;

/**
 * 长按线路名时展示该线路对应的播放地址，方便核对「线路名称 ↔ 线路地址」。
 * 单集线路直接展示 / 复制该地址；多集线路列出全部集名与地址，复制时每行一个地址。
 */
public final class FlagAddressDialog {

    private FlagAddressDialog() {
    }

    public static void show(Context context, Flag flag) {
        if (context == null || flag == null) return;
        List<String> urls = new ArrayList<>();
        StringBuilder message = new StringBuilder();
        message.append(context.getString(R.string.flag_address_name, flag.getShow()));
        String key = flag.getFlag();
        if (!TextUtils.isEmpty(key) && !key.equals(flag.getShow())) {
            message.append('\n').append(context.getString(R.string.flag_address_key, key));
        }
        List<Episode> episodes = flag.getEpisodes();
        int count = episodes == null ? 0 : episodes.size();
        if (count == 0) {
            String raw = flag.getUrls();
            if (TextUtils.isEmpty(raw)) {
                message.append("\n\n").append(context.getString(R.string.flag_address_empty));
            } else {
                urls.add(raw);
                message.append("\n\n").append(raw);
            }
        } else {
            message.append('\n').append(context.getString(R.string.flag_address_count, count));
            for (Episode episode : episodes) {
                String url = episode == null ? null : episode.getUrl();
                if (TextUtils.isEmpty(url)) continue;
                urls.add(url);
                String name = episode.getName();
                message.append("\n\n");
                if (!TextUtils.isEmpty(name)) message.append(name).append('\n');
                message.append(url);
            }
            if (urls.isEmpty()) {
                message.append("\n\n").append(context.getString(R.string.flag_address_empty));
            }
        }
        final String copyText = TextUtils.join("\n", urls);
        AlertDialog dialog = new WebHtvAlertDialogBuilder(context)
                .setTitle(R.string.flag_address_title)
                .setMessage(message.toString())
                .setPositiveButton(R.string.flag_address_copy, (d, which) -> {
                    if (!TextUtils.isEmpty(copyText)) Util.copy(copyText);
                })
                .setNegativeButton(R.string.flag_address_close, null)
                .create();
        dialog.show();
    }
}
