package com.hippo.ehviewer.ui.fragment;

import android.content.SharedPreferences;
import android.os.Bundle;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.PreferenceScreen;
import androidx.recyclerview.widget.RecyclerView;

import com.hippo.ehviewer.R;
import com.hippo.ehviewer.ui.SettingsActivity;
import com.hippo.ehviewer.ui.scene.download.part.DownloadTranslateHelper;

public class SettingsHeaders extends PreferenceFragmentCompat{
    private static final String KEY_AI_TRANSLATE_SETTINGS = "ai_translate_settings";
    private SettingsActivity activity;
    public SettingsHeaders() {
        super();
    }

    @Override
    public void onCreatePreferences(@Nullable Bundle savedInstanceState, @Nullable String rootKey) {
        setPreferencesFromResource(R.xml.settings_headers, rootKey);
        refreshAiTranslatePref();
    }

    @Override
    public void onResume() {
        super.onResume();
        refreshAiTranslatePref();
    }

    private void refreshAiTranslatePref() {
        DownloadTranslateHelper.refreshSettingsPreferenceSummary(this, KEY_AI_TRANSLATE_SETTINGS);
    }

    @Override
    public void onDisplayPreferenceDialog(@NonNull Preference preference) {
        super.onDisplayPreferenceDialog(preference);
    }

    @Override
    public void onNavigateToScreen(@NonNull PreferenceScreen preferenceScreen) {
        super.onNavigateToScreen(preferenceScreen);
    }

    @Override
    public boolean onPreferenceTreeClick(@NonNull Preference preference) {
        if (KEY_AI_TRANSLATE_SETTINGS.equals(preference.getKey())) {
            if (getContext() != null) {
                DownloadTranslateHelper.showServerSettingsDialogFromSettings(getContext(), this::refreshAiTranslatePref);
            }
            return true;
        }
        if (activity==null){
            activity = (SettingsActivity)getActivity();
        }
        if (activity!=null){
            if (activity.getSupportActionBar()!=null){
                activity.getSupportActionBar().setTitle(preference.getTitle());
            }else {
                activity.setTitle(preference.getTitle());
            }
        }
        preference.setOnPreferenceChangeListener(this::onPreferenceChange);
        return super.onPreferenceTreeClick(preference);
    }

    private boolean onPreferenceChange(Preference preference, Object o) {
        return false;
    }

}
