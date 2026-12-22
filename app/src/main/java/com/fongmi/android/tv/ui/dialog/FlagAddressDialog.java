package com.fongmi.android.tv.ui.dialog;

import android.content.Context;
import android.net.Uri;
import android.text.TextUtils;

import androidx.appcompat.app.AlertDialog;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Flag;
import com.fongmi.android.tv.theme.WebHtvAlertDialogBuilder;
import com.fongmi.android.tv.utils.Util;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 长按线路名时展示该线路对应的播放地址。
 * URL 编码的 article/player JSON 会自动解码并分开展示。
 */
public final class FlagAddressDialog {

    private FlagAddressDialog() {
    }

    public static void show(Context context, Flag flag) {
        if (context == null || flag == null) return;
        List<String> allUrls = new ArrayList<>();
        List<String> articleUrls = new ArrayList<>();
        List<String> playerUrls = new ArrayList<>();
        StringBuilder message = new StringBuilder();
        message.append(context.getString(R.string.flag_address_name, flag.getShow()));
        String key = flag.getFlag();
        if (!TextUtils.isEmpty(key) && !key.equals(flag.getShow())) {
            message.append('\\n').append(context.getString(R.string.flag_address_key, key));
        }

        List<Episode> episodes = flag.getEpisodes();
        int count = episodes == null ? 0 : episodes.size();
        if (count == 0) {
            appendAddress(context, message, flag.getUrls(), null, allUrls, articleUrls, playerUrls);
        } else {
            message.append('\\n').append(context.getString(R.string.flag_address_count, count));
            for (Episode episode : episodes) {
                if (episode == null) continue;
                message.append("\\n\\n");
                if (!TextUtils.isEmpty(episode.getName())) message.append(episode.getName()).append('\\n');
                appendAddress(context, message, episode.getUrl(), null, allUrls, articleUrls, playerUrls);
            }
        }

        if (allUrls.isEmpty()) message.append("\\n\\n").append(context.getString(R.string.flag_address_empty));
        AlertDialog.Builder builder = new WebHtvAlertDialogBuilder(context)
                .setTitle(R.string.flag_address_title)
                .setMessage(message.toString());

        if (!articleUrls.isEmpty() || !playerUrls.isEmpty()) {
            builder.setNeutralButton(R.string.flag_address_copy_article, (d, which) -> {
                if (!articleUrls.isEmpty()) Util.copy(TextUtils.join("\\n", articleUrls));
            });
            builder.setPositiveButton(R.string.flag_address_copy_player, (d, which) -> {
                if (!playerUrls.isEmpty()) Util.copy(TextUtils.join("\\n", playerUrls));
            });
        } else {
            builder.setPositiveButton(R.string.flag_address_copy, (d, which) -> {
                if (!allUrls.isEmpty()) Util.copy(TextUtils.join("\\n", allUrls));
            });
        }
        builder.setNegativeButton(R.string.flag_address_close, null).show();
    }

    private static void appendAddress(Context context, StringBuilder message, String raw,
                                      String ignored, List<String> allUrls,
                                      List<String> articleUrls, List<String> playerUrls) {
        if (TextUtils.isEmpty(raw)) return;
        allUrls.add(raw);
        AddressPair pair = decodePair(raw);
        if (pair == null) {
            message.append(raw);
            return;
        }
        if (!TextUtils.isEmpty(pair.article)) {
            articleUrls.add(pair.article);
            message.append(context.getString(R.string.flag_address_article))
                    .append('\\n').append(pair.article);
        }
        if (!TextUtils.isEmpty(pair.player)) {
            playerUrls.add(pair.player);
            if (!TextUtils.isEmpty(pair.article)) message.append("\\n\\n");
            message.append(context.getString(R.string.flag_address_player))
                    .append('\\n').append(pair.player);
        }
        if (TextUtils.isEmpty(pair.article) && TextUtils.isEmpty(pair.player)) message.append(raw);
    }

    private static AddressPair decodePair(String raw) {
        try {
            String decoded = raw.trim();
            // 兼容一次或多次 URL 编码；最多解码两轮，避免无意义循环。
            for (int i = 0; i < 2 && decoded.indexOf('%') >= 0; i++) {
                String next = Uri.decode(decoded);
                if (next.equals(decoded)) break;
                decoded = next;
            }
            JSONObject json = new JSONObject(decoded);
            if (!json.has("article") && !json.has("player")) return null;
            return new AddressPair(json.optString("article", ""), json.optString("player", ""));
        } catch (Exception e) {
            return null;
        }
    }

    private static final class AddressPair {
        final String article;
        final String player;

        AddressPair(String article, String player) {
            this.article = article;
            this.player = player;
        }
    }
}
