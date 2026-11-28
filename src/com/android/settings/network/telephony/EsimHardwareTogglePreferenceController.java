/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.settings.network.telephony;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.telephony.TelephonyManager;
import android.util.Log;
import android.widget.Toast;

import androidx.preference.Preference;
import androidx.preference.PreferenceScreen;
import androidx.preference.TwoStatePreference;

import com.android.settings.R;
import com.android.settings.core.TogglePreferenceController;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Switches the shared SIM 2 connection between the physical SIM and the eUICC.
 * Stock uses this modem request before changing the eUICC connection, so the
 * switch deliberately does not touch profiles, EIDs or boot configuration.
 */
public class EsimHardwareTogglePreferenceController extends TogglePreferenceController {
    private static final String TAG = "EsimHwToggle";
    private static final String PREF_NAME = "esim_hardware";
    private static final String STATE_KEY = "esim_hardware_enabled";
    private static final String SERVICE =
            "vendor.mediatek.hardware.mtkradioex.modem.IMtkRadioExModem/slot2";
    private static final String ENABLE_COMMAND = "service call " + SERVICE
            + " 11 i32 192100 i32 2 s16 MIPC_SET_ESIM_STATE s16 1 i32 0";
    private static final String DISABLE_COMMAND = "service call " + SERVICE
            + " 11 i32 193100 i32 2 s16 MIPC_SET_ESIM_STATE s16 0 i32 0";
    private static final String[] SU_PATHS = {
            "/system/bin/su", "/system/xbin/su", "/sbin/su"
    };

    private final Context mContext;
    private final SharedPreferences mPrefs;
    private final TelephonyManager mTelephonyManager;
    private TwoStatePreference mPreference;
    private Boolean mRequestedState;
    private boolean mBusy;

    public EsimHardwareTogglePreferenceController(Context context, String preferenceKey) {
        super(context, preferenceKey);
        mContext = context;
        mPrefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        mTelephonyManager = context.getSystemService(TelephonyManager.class);
    }

    @Override
    public int getAvailabilityStatus() {
        return findSu() != null ? AVAILABLE : CONDITIONALLY_UNAVAILABLE;
    }

    @Override
    public boolean isChecked() {
        return mRequestedState != null ? mRequestedState : mPrefs.getBoolean(STATE_KEY, false);
    }

    @Override
    public boolean setChecked(boolean isChecked) {
        if (mBusy) {
            return false;
        }
        if (mTelephonyManager != null
                && mTelephonyManager.getCallState() != TelephonyManager.CALL_STATE_IDLE) {
            Toast.makeText(mContext, R.string.esim_toggle_call_active, Toast.LENGTH_SHORT).show();
            return false;
        }
        final String su = findSu();
        if (su == null) {
            Toast.makeText(mContext, R.string.esim_toggle_no_root, Toast.LENGTH_SHORT).show();
            return false;
        }

        mBusy = true;
        mRequestedState = isChecked;
        if (mPreference != null) {
            mPreference.setEnabled(false);
        }
        new Thread(() -> {
            final boolean ok = runCommand(su, isChecked ? ENABLE_COMMAND : DISABLE_COMMAND);
            new Handler(Looper.getMainLooper()).post(() -> {
                mBusy = false;
                if (ok) {
                    mPrefs.edit().putBoolean(STATE_KEY, isChecked).apply();
                } else {
                    mRequestedState = mPrefs.getBoolean(STATE_KEY, false);
                    syncPreference();
                    Toast.makeText(mContext, R.string.esim_toggle_failed, Toast.LENGTH_SHORT)
                            .show();
                }
                if (mPreference != null) {
                    mPreference.setEnabled(true);
                }
            });
        }, "esim-hardware-toggle").start();
        return true;
    }

    @Override
    public void displayPreference(PreferenceScreen screen) {
        super.displayPreference(screen);
        Preference preference = screen.findPreference(getPreferenceKey());
        if (preference instanceof TwoStatePreference) {
            mPreference = (TwoStatePreference) preference;
        }
    }

    @Override
    public int getSliceHighlightMenuRes() {
        return R.string.menu_key_network;
    }

    private void syncPreference() {
        if (mPreference == null) {
            return;
        }
        Preference.OnPreferenceChangeListener listener = mPreference.getOnPreferenceChangeListener();
        mPreference.setOnPreferenceChangeListener(null);
        mPreference.setChecked(isChecked());
        mPreference.setOnPreferenceChangeListener(listener);
    }

    private static String findSu() {
        for (String path : SU_PATHS) {
            if (new File(path).exists()) {
                return path;
            }
        }
        return null;
    }

    private static boolean runCommand(String su, String command) {
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder(su, "-c", command);
            builder.redirectErrorStream(true);
            process = builder.start();
            String output = new String(process.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8);
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                Log.w(TAG, "Timed out waiting for the modem request");
                return false;
            }
            if (process.exitValue() != 0 || output.contains("Exception")) {
                Log.w(TAG, "Modem request failed: " + output.trim());
                return false;
            }
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Failed to send the modem request", e);
            return false;
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }
}
