package com.fongmi.android.tv.ui.fragment;

import android.content.Intent;
import android.net.Uri;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.FragmentSettingDownloadBinding;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.ui.base.BaseFragment;
import com.fongmi.android.tv.ui.dialog.ChoiceDialog;
import com.fongmi.android.tv.utils.ResUtil;

public class SettingDownloadFragment extends BaseFragment {

    private FragmentSettingDownloadBinding mBinding;
    private String[] downloader;

    private final ActivityResultLauncher<Uri> dirLauncher = registerForActivityResult(
            new ActivityResultContracts.OpenDocumentTree(), this::onDirSelected);

    public static SettingDownloadFragment newInstance() {
        return new SettingDownloadFragment();
    }

    @Override
    protected ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
        return mBinding = FragmentSettingDownloadBinding.inflate(inflater, container, false);
    }

    @Override
    protected void initView() {
        downloader = ResUtil.getStringArray(R.array.select_downloader);
        setText();
    }

    @Override
    protected void initEvent() {
        mBinding.downloadDir.setOnClickListener(this::setDownloadDir);
        mBinding.downloader.setOnClickListener(this::setDownloader);
    }

    private void setText() {
        String name = Setting.getDownloadDirName();
        mBinding.downloadDirText.setText(TextUtils.isEmpty(name)
                ? getString(R.string.setting_download_dir_default) : name);
        int mode = Math.min(Math.max(Setting.getDownloadMode(), 0), downloader.length - 1);
        mBinding.downloaderText.setText(downloader[mode]);
    }

    private void setDownloadDir(View view) {
        String[] items = {"选择文件夹", getString(R.string.setting_download_dir_default)};
        ChoiceDialog.showSingle(this, R.string.setting_download_dir, items, -1, which -> {
            if (which == 0) dirLauncher.launch(null);
            else {
                Setting.putDownloadDir("");
                Setting.putDownloadDirName("");
                setText();
            }
        });
    }

    private void onDirSelected(Uri uri) {
        if (uri == null || getContext() == null) return;
        int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        requireContext().getContentResolver().takePersistableUriPermission(uri, flags);
        Setting.putDownloadDir(uri.toString());
        String segment = uri.getLastPathSegment();
        Setting.putDownloadDirName(segment == null ? uri.toString() : segment.replace("primary:", ""));
        setText();
    }

    private void setDownloader(View view) {
        ChoiceDialog.showSingle(this, R.string.setting_download_downloader, downloader,
                Setting.getDownloadMode(), which -> {
                    Setting.putDownloadMode(which);
                    setText();
                });
    }
}
