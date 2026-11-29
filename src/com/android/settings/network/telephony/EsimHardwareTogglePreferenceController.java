/*
 * Copyright (C) 2026 ridhzxlabs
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

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.util.Log;
import android.widget.Toast;

import androidx.preference.Preference;
import androidx.preference.PreferenceScreen;
import androidx.preference.TwoStatePreference;

import com.android.settings.R;
import com.android.settings.core.TogglePreferenceController;
import com.android.settingslib.core.lifecycle.events.OnStart;
import com.android.settingslib.core.lifecycle.events.OnStop;

/**
 * Switches the shared SIM 2 connection between the physical SIM and the eUICC.
 *
 * <p>The request goes to the platform-signed, MODIFY_PHONE_STATE-protected
 * bridge in TeleService. It does not use root: release ("user") builds do not
 * ship {@code su}, and a second owner of the modem client would conflict with
 * the bridge. The bridge verifies the caller's signature before touching the
 * modem and re-reads the state after a selection.
 */
public class EsimHardwareTogglePreferenceController extends TogglePreferenceController
        implements OnStart, OnStop {
    private static final String TAG = "EsimHwToggle";
    private static final String PREF_NAME = "esim_hardware";
    private static final String STATE_KEY = "esim_hardware_enabled";

    private static final String TELEPHONY_PACKAGE = "com.android.phone";
    private static final String SERVICE_CLASS =
            "com.android.phone.euicc.SharedSimSlotService";

    private static final int MSG_READ = 1;
    private static final int MSG_SELECT = 2;
    private static final int RESULT_OK = 0;
    private static final int RESULT_ERROR = 1;
    private static final int RESULT_BLOCKED = 2;

    private static final int PHYSICAL = 0;
    private static final int EMBEDDED = 1;

    private final Context mContext;
    private final SharedPreferences mPrefs;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final Messenger mIncoming = new Messenger(new IncomingHandler());

    private final ServiceConnection mConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            mService = new Messenger(service);
            request(MSG_READ, PHYSICAL);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            mService = null;
        }

        @Override
        public void onNullBinding(ComponentName name) {
            mService = null;
        }

        @Override
        public void onBindingDied(ComponentName name) {
            mService = null;
        }
    };

    private Messenger mService;
    private TwoStatePreference mPreference;
    private boolean mPendingRead;
    private boolean mPendingSelect;
    private boolean mBound;

    public EsimHardwareTogglePreferenceController(Context context, String preferenceKey) {
        super(context, preferenceKey);
        mContext = context;
        mPrefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    @Override
    public int getAvailabilityStatus() {
        return mContext.getResources().getBoolean(R.bool.config_mtk_euicc_slot_switch)
                ? AVAILABLE : UNSUPPORTED_ON_DEVICE;
    }

    @Override
    public boolean isChecked() {
        return mPrefs.getBoolean(STATE_KEY, false);
    }

    @Override
    public boolean setChecked(boolean isChecked) {
        if (mService == null || mPendingSelect) {
            show(R.string.esim_toggle_unavailable);
            return false;
        }
        mPendingSelect = true;
        request(MSG_SELECT, isChecked ? EMBEDDED : PHYSICAL);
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
    public void onStart() {
        if (!mBound) {
            Intent intent = new Intent()
                    .setComponent(new ComponentName(TELEPHONY_PACKAGE, SERVICE_CLASS));
            mBound = mContext.bindService(intent, mConnection, Context.BIND_AUTO_CREATE);
        }
    }

    @Override
    public void onStop() {
        if (mBound) {
            mContext.unbindService(mConnection);
            mBound = false;
        }
        mService = null;
    }

    @Override
    public int getSliceHighlightMenuRes() {
        return R.string.menu_key_network;
    }

    private void request(int what, int state) {
        Messenger service = mService;
        if (service == null) {
            if (what == MSG_READ) {
                mPendingRead = true;
            }
            return;
        }
        Message message = Message.obtain(null, what, state, 0);
        message.replyTo = mIncoming;
        try {
            service.send(message);
        } catch (RemoteException e) {
            Log.w(TAG, "TeleService slot bridge is gone", e);
            mService = null;
            if (what == MSG_SELECT) {
                mPendingSelect = false;
                syncPreference();
            }
        }
    }

    private final class IncomingHandler extends Handler {
        IncomingHandler() {
            super(Looper.getMainLooper());
        }

        @Override
        public void handleMessage(Message message) {
            // arg1 = modem state (0 physical, 1 embedded), arg2 = result code.
            final int state = message.arg1;
            final int result = message.arg2;
            if (message.what == MSG_SELECT) {
                mPendingSelect = false;
                if (result != RESULT_OK) {
                    show(result == RESULT_BLOCKED
                            ? R.string.esim_toggle_blocked : R.string.esim_toggle_failed);
                    syncPreference();
                    return;
                }
            } else if (message.what != MSG_READ) {
                return;
            }
            if (result != RESULT_OK) {
                if (mPendingSelect) {
                    mPendingSelect = false;
                    show(R.string.esim_toggle_failed);
                }
                return;
            }
            if (state != PHYSICAL && state != EMBEDDED) {
                Log.w(TAG, "Unsupported slot state: " + state);
                return;
            }
            mPendingRead = false;
            mPrefs.edit().putBoolean(STATE_KEY, state == EMBEDDED).apply();
            syncPreference();
        }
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

    private void show(int messageRes) {
        mMainHandler.post(() -> Toast.makeText(mContext, messageRes, Toast.LENGTH_SHORT).show());
    }
}
