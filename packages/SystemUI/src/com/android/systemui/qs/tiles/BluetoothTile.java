/*
 * Copyright (C) 2014 The Android Open Source Project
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

package com.android.systemui.qs.tiles;

import static com.android.settingslib.flags.Flags.refactorBatteryLevelDisplay;
import static com.android.settingslib.satellite.SatelliteDialogUtils.TYPE_IS_BLUETOOTH;
import static com.android.systemui.Flags.iconRefresh2025;
import static com.android.systemui.util.PluralMessageFormaterKt.icuMessageFormat;

import android.annotation.Nullable;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.content.Intent;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.HandlerExecutor;
import android.os.Looper;
import android.os.UserManager;
import android.provider.Settings;
import android.service.quicksettings.Tile;
import android.text.TextUtils;
import android.util.Log;
import android.util.Pair;
import android.widget.Button;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.provider.MediaStore;
import androidx.annotation.NonNull;
import androidx.annotation.VisibleForTesting;

import com.android.settingslib.utils.ThreadUtils;

import java.io.InputStream;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.android.internal.logging.MetricsLogger;
import com.android.internal.logging.nano.MetricsProto.MetricsEvent;
import com.android.settingslib.Utils;
import com.android.settingslib.bluetooth.BatteryLevelsInfo;
import com.android.settingslib.bluetooth.BluetoothUtils;
import com.android.settingslib.bluetooth.CachedBluetoothDevice;
import com.android.settingslib.satellite.SatelliteDialogUtils;
import com.android.systemui.animation.Expandable;
import com.android.systemui.bluetooth.ui.viewModel.BluetoothDetailsContentViewModel;
import com.android.systemui.bluetooth.ui.viewModel.BluetoothDetailsViewModel;
import com.android.systemui.dagger.qualifiers.Background;
import com.android.systemui.dagger.qualifiers.Main;
import com.android.systemui.flags.FeatureFlags;
import com.android.systemui.flags.Flags;
import com.android.systemui.plugins.ActivityStarter;
import com.android.systemui.plugins.FalsingManager;
import com.android.systemui.plugins.qs.QSTile.BooleanState;
import com.android.systemui.plugins.qs.TileDetailsViewModel;
import com.android.systemui.plugins.statusbar.StatusBarStateController;
import com.android.systemui.qs.QSHost;
import com.android.systemui.qs.QsEventLogger;
import com.android.systemui.qs.logging.QSLogger;
import com.android.systemui.qs.tileimpl.QSTileImpl;
import com.android.systemui.res.R;
import com.android.systemui.statusbar.policy.BluetoothController;

import dagger.Lazy;

import kotlinx.coroutines.Job;

import java.util.List;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

import javax.inject.Inject;

/** Quick settings tile: Bluetooth **/
public class BluetoothTile extends QSTileImpl<BooleanState> {

    public static final String TILE_SPEC = "bt";

    private static final Intent BLUETOOTH_SETTINGS = new Intent(Settings.ACTION_BLUETOOTH_SETTINGS);

    private static final String TAG = BluetoothTile.class.getSimpleName();

    private final BluetoothController mController;

    private CachedBluetoothDevice mMetadataRegisteredDevice = null;
    private CachedBluetoothDevice mBatteryCallbackRegisteredDevice = null;
    private final Map<String, Drawable> mDeviceIconCache = new ConcurrentHashMap<>();

    private final Executor mExecutor;

    private final Lazy<BluetoothDetailsContentViewModel> mDetailsContentViewModel;

    private final FeatureFlags mFeatureFlags;
    @Nullable
    @VisibleForTesting
    Job mClickJob;

    @Inject
    public BluetoothTile(
            QSHost host,
            QsEventLogger uiEventLogger,
            @Background Looper backgroundLooper,
            @Main Handler mainHandler,
            FalsingManager falsingManager,
            MetricsLogger metricsLogger,
            StatusBarStateController statusBarStateController,
            ActivityStarter activityStarter,
            QSLogger qsLogger,
            BluetoothController bluetoothController,
            FeatureFlags featureFlags,
            Lazy<BluetoothDetailsContentViewModel> detailsContentViewModel
    ) {
        super(host, uiEventLogger, backgroundLooper, mainHandler, falsingManager, metricsLogger,
                statusBarStateController, activityStarter, qsLogger);
        mController = bluetoothController;
        mController.observe(getLifecycle(), mCallback);
        mExecutor = new HandlerExecutor(mainHandler);
        mFeatureFlags = featureFlags;
        mDetailsContentViewModel = detailsContentViewModel;
    }

    @Override
    public BooleanState newTileState() {
        BooleanState s = new BooleanState();
        s.handlesSecondaryClick = true;
        return s;
    }

    @Override
    protected void handleClick(@Nullable Expandable expandable) {
        handleClickWithSatelliteCheck(() -> handleClickEvent(expandable));
    }

    @Override
    public boolean getDetailsViewModel(Consumer<TileDetailsViewModel> callback) {
        handleClickWithSatelliteCheck(() ->
                callback.accept(new BluetoothDetailsViewModel(() -> {
                    longClick(null);
                    return null;
                }, mDetailsContentViewModel.get()))
        );
        return true;
    }

    private void handleClickWithSatelliteCheck(Runnable clickCallback) {
        if (mClickJob != null && !mClickJob.isCompleted()) {
            return;
        }
        mClickJob = SatelliteDialogUtils.mayStartSatelliteWarningDialog(
                mContext, this, TYPE_IS_BLUETOOTH, isAllowClick -> {
                    if (!isAllowClick) {
                        return null;
                    }
                    clickCallback.run();
                    return null;
                });
    }

    private void handleClickEvent(@Nullable Expandable expandable) {
        if (mFeatureFlags.isEnabled(Flags.BLUETOOTH_QS_TILE_DIALOG)) {
            mDetailsContentViewModel.get().showDialog(expandable);
        } else {
            // Secondary clicks are header clicks, just toggle.
            toggleBluetooth();
        }
    }

    @Override
    public Intent getLongClickIntent() {
        return new Intent(Settings.ACTION_BLUETOOTH_SETTINGS);
    }

    @Override
    protected void handleSecondaryClick(@Nullable Expandable expandable) {
        handleClickWithSatelliteCheck(() -> {
            if (!mController.canConfigBluetooth()) {
                mActivityStarter.postStartActivityDismissingKeyguard(
                        new Intent(Settings.ACTION_BLUETOOTH_SETTINGS), 0);
            } else {
                toggleBluetooth();
            }
        });
    }

    @Override
    public CharSequence getTileLabel() {
        return mContext.getString(R.string.quick_settings_bluetooth_label);
    }

    @Override
    protected void handleSetListening(boolean listening) {
        super.handleSetListening(listening);

        if (!listening) {
            unregisterBatteryChangedCallback();
            stopListeningToStaleDeviceMetadata();
        }
    }

    @Override
    protected void handleUpdateState(BooleanState state, Object arg) {
        checkIfRestrictionEnforcedByAdminOnly(state, UserManager.DISALLOW_BLUETOOTH);
        final boolean transientEnabling = arg == ARG_SHOW_TRANSIENT_ENABLING;
        final boolean transientDisabling = arg == ARG_SHOW_TRANSIENT_DISABLING;
        final boolean enabled =
                transientEnabling || (mController.isBluetoothEnabled() && !transientDisabling);
        final boolean connected = mController.isBluetoothConnected();
        final boolean connecting = mController.isBluetoothConnecting();
        final List<CachedBluetoothDevice> connectedDevices = mController.getConnectedDevices();
        state.isTransient = transientEnabling || transientDisabling || connecting
                || mController.getBluetoothState() == BluetoothAdapter.STATE_TURNING_ON
                || mController.getBluetoothState() == BluetoothAdapter.STATE_TURNING_OFF;

        if (!enabled || !connected || state.isTransient) {
            unregisterBatteryChangedCallback();
            stopListeningToStaleDeviceMetadata();
        }
        state.dualTarget = true;
        state.value = enabled;
        state.label = mContext.getString(R.string.quick_settings_bluetooth_label);
        state.secondaryLabel = TextUtils.emptyIfNull(
                getSecondaryLabel(enabled, connecting, connected,
                        state.isTransient && transientEnabling));
        state.contentDescription = mContext.getString(
                R.string.accessibility_quick_settings_bluetooth);
        state.stateDescription = "";

        if (enabled) {
            if (connected) {
                state.icon = getConnectedDeviceIcon(connectedDevices);
                if (!TextUtils.isEmpty(mController.getConnectedDeviceName())) {
                    state.label = mController.getConnectedDeviceName();
                }
                state.stateDescription =
                        mContext.getString(R.string.accessibility_bluetooth_name, state.label)
                                + ", " + state.secondaryLabel;
            } else if (state.isTransient) {
                state.icon = maybeLoadResourceIcon(R.drawable.qs_bluetooth_icon_search);
                state.stateDescription = state.secondaryLabel;
            } else {
                state.icon = maybeLoadResourceIcon(
                        iconRefresh2025() ? R.drawable.qs_bluetooth_icon_disconnected
                                : R.drawable.qs_bluetooth_icon_off);
                state.stateDescription = mContext.getString(R.string.accessibility_not_connected);
            }
            state.state = Tile.STATE_ACTIVE;
        } else {
            state.icon = maybeLoadResourceIcon(R.drawable.qs_bluetooth_icon_off);
            state.state = Tile.STATE_INACTIVE;
        }

        state.expandedAccessibilityClassName = Button.class.getName();
        state.forceExpandIcon = mFeatureFlags.isEnabled(Flags.BLUETOOTH_QS_TILE_DIALOG);
    }

    private void toggleBluetooth() {
        final boolean isEnabled = mState.value;
        // Immediately enter transient enabling state when toggling bluetooth state.
        refreshState(isEnabled ? ARG_SHOW_TRANSIENT_DISABLING : ARG_SHOW_TRANSIENT_ENABLING);
        mController.setBluetoothEnabled(!isEnabled);
    }

    /**
     * Returns the secondary label to use for the given bluetooth connection in the form of the
     * battery level or bluetooth profile name. If the bluetooth is disabled, there's no connected
     * devices, or we can't map the bluetooth class to a profile, this instead returns {@code null}.
     * @param enabled whether bluetooth is enabled
     * @param connecting whether bluetooth is connecting to a device
     * @param connected whether there's a device connected via bluetooth
     * @param isTransient whether bluetooth is currently in a transient state turning on
     */
    @Nullable
    private String getSecondaryLabel(boolean enabled, boolean connecting, boolean connected,
            boolean isTransient) {
        if (connecting) {
            return mContext.getString(R.string.quick_settings_connecting);
        }
        if (isTransient) {
            return mContext.getString(R.string.quick_settings_bluetooth_secondary_label_transient);
        }

        List<CachedBluetoothDevice> connectedDevices = mController.getConnectedDevices();
        if (enabled && connected && !connectedDevices.isEmpty()) {
            if (connectedDevices.size() > 1) {
                unregisterBatteryChangedCallback();
                stopListeningToStaleDeviceMetadata();
                return icuMessageFormat(mContext.getResources(),
                        R.string.quick_settings_hotspot_secondary_label_num_devices,
                        connectedDevices.size());
            }

            CachedBluetoothDevice device = connectedDevices.get(0);
            registerBatteryChangedCallback(device);
            listenToMetadata(device);

            // Check multi-battery for untethered TWS headsets (Fast Pair)
            int left = BluetoothDevice.BATTERY_LEVEL_UNKNOWN;
            int right = BluetoothDevice.BATTERY_LEVEL_UNKNOWN;
            int caseLevel = BluetoothDevice.BATTERY_LEVEL_UNKNOWN;

            BatteryLevelsInfo batteryLevelsInfo = device.getBatteryLevelsInfo();
            if (batteryLevelsInfo != null) {
                left = batteryLevelsInfo.getLeftBatteryLevel();
                right = batteryLevelsInfo.getRightBatteryLevel();
                caseLevel = batteryLevelsInfo.getCaseBatteryLevel();
            }
            if (left <= BluetoothDevice.BATTERY_LEVEL_UNKNOWN) {
                left = BluetoothUtils.getIntMetaData(device.getDevice(),
                        BluetoothDevice.METADATA_UNTETHERED_LEFT_BATTERY);
            }
            if (right <= BluetoothDevice.BATTERY_LEVEL_UNKNOWN) {
                right = BluetoothUtils.getIntMetaData(device.getDevice(),
                        BluetoothDevice.METADATA_UNTETHERED_RIGHT_BATTERY);
            }
            if (caseLevel <= BluetoothDevice.BATTERY_LEVEL_UNKNOWN) {
                caseLevel = BluetoothUtils.getIntMetaData(device.getDevice(),
                        BluetoothDevice.METADATA_UNTETHERED_CASE_BATTERY);
            }

            String multiBatteryStr = formatMultiBatteryString(left, right, caseLevel);
            if (multiBatteryStr != null) {
                return multiBatteryStr;
            }

            int batteryLevel = BluetoothDevice.BATTERY_LEVEL_UNKNOWN;
            if (batteryLevelsInfo != null) {
                batteryLevel = batteryLevelsInfo.getOverallBatteryLevel();
            }
            if (batteryLevel <= BluetoothDevice.BATTERY_LEVEL_UNKNOWN) {
                batteryLevel = getMetadataBatteryLevel(device);
            }
            if (batteryLevel <= BluetoothDevice.BATTERY_LEVEL_UNKNOWN) {
                batteryLevel = device.getMinBatteryLevelWithMemberDevices();
            }

            if (batteryLevel > BluetoothDevice.BATTERY_LEVEL_UNKNOWN) {
                return mContext.getString(
                        R.string.quick_settings_bluetooth_secondary_label_battery_level,
                        Utils.formatPercentage(batteryLevel));
            } else {
                final BluetoothClass bluetoothClass = device.getBtClass();
                if (bluetoothClass != null) {
                    if (device.isHearingDevice()) {
                        return mContext.getString(
                                R.string.quick_settings_bluetooth_secondary_label_hearing_aids);
                    } else if (bluetoothClass.doesClassMatch(BluetoothClass.PROFILE_A2DP)) {
                        return mContext.getString(
                                R.string.quick_settings_bluetooth_secondary_label_audio);
                    } else if (bluetoothClass.doesClassMatch(BluetoothClass.PROFILE_HEADSET)) {
                        return mContext.getString(
                                R.string.quick_settings_bluetooth_secondary_label_headset);
                    } else if (bluetoothClass.doesClassMatch(BluetoothClass.PROFILE_HID)) {
                        return mContext.getString(
                                R.string.quick_settings_bluetooth_secondary_label_input);
                    }
                }
            }
        }

        return null;
    }

    @Nullable
    private String formatMultiBatteryString(int left, int right, int caseLevel) {
        final boolean hasLeft = left > BluetoothDevice.BATTERY_LEVEL_UNKNOWN;
        final boolean hasRight = right > BluetoothDevice.BATTERY_LEVEL_UNKNOWN;
        final boolean hasCase = caseLevel > BluetoothDevice.BATTERY_LEVEL_UNKNOWN;

        if (!hasLeft && !hasRight && !hasCase) {
            return null;
        }

        final StringBuilder sb = new StringBuilder();
        if (hasLeft) {
            sb.append("L ").append(Utils.formatPercentage(left));
        }
        if (hasRight) {
            if (sb.length() > 0) sb.append(" \u00b7 ");
            sb.append("R ").append(Utils.formatPercentage(right));
        }
        if (hasCase) {
            if (sb.length() > 0) sb.append(" \u00b7 ");
            sb.append("Case ").append(Utils.formatPercentage(caseLevel));
        }

        return sb.length() > 0 ? sb.toString() : null;
    }

    @NonNull
    private Icon getConnectedDeviceIcon(@Nullable List<CachedBluetoothDevice> connectedDevices) {
        if (connectedDevices != null && !connectedDevices.isEmpty()) {
            CachedBluetoothDevice device = connectedDevices.get(0);
            BluetoothDevice btDevice = device.getDevice();

            // Check if Fast Pair product icon URI exists in metadata
            Uri iconUri = BluetoothUtils.getUriMetaData(btDevice, BluetoothDevice.METADATA_MAIN_ICON);
            if (iconUri != null) {
                Drawable cached = mDeviceIconCache.get(iconUri.toString());
                if (cached != null) {
                    return new QSTileImpl.DrawableIcon(cached);
                }
                loadDeviceIconAsync(iconUri);
            }

            Pair<Drawable, String> pair = device.getDrawableWithDescription();
            if (pair != null && pair.first != null) {
                return new QSTileImpl.DrawableIcon(pair.first);
            }
        }
        return maybeLoadResourceIcon(R.drawable.qs_bluetooth_icon_on);
    }

    private void loadDeviceIconAsync(@NonNull Uri iconUri) {
        final String uriStr = iconUri.toString();
        if (mDeviceIconCache.containsKey(uriStr)) {
            return;
        }
        ThreadUtils.postOnBackgroundThread(() -> {
            try {
                try {
                    mContext.getContentResolver().takePersistableUriPermission(
                            iconUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (SecurityException ignored) {
                }

                Bitmap bitmap = MediaStore.Images.Media.getBitmap(
                        mContext.getContentResolver(), iconUri);
                if (bitmap == null) {
                    try (InputStream is = mContext.getContentResolver().openInputStream(iconUri)) {
                        if (is != null) {
                            bitmap = BitmapFactory.decodeStream(is);
                        }
                    }
                }
                if (bitmap != null) {
                    BitmapDrawable drawable = new BitmapDrawable(mContext.getResources(), bitmap);
                    mDeviceIconCache.put(uriStr, drawable);
                    mHandler.post(this::refreshState);
                }
            } catch (Exception e) {
                Log.w(TAG, "Failed to load device icon from " + iconUri, e);
            }
        });
    }

    @Override
    public int getMetricsCategory() {
        return MetricsEvent.QS_BLUETOOTH;
    }

    @Override
    public boolean isAvailable() {
        return mController.isBluetoothSupported();
    }

    private int getMetadataBatteryLevel(CachedBluetoothDevice device) {
        return BluetoothUtils.getIntMetaData(device.getDevice(),
                BluetoothDevice.METADATA_MAIN_BATTERY);
    }

    private void listenToMetadata(CachedBluetoothDevice cachedDevice) {
        if (cachedDevice == mMetadataRegisteredDevice) return;
        stopListeningToStaleDeviceMetadata();
        try {
            mController.addOnMetadataChangedListener(cachedDevice,
                    mExecutor,
                    mMetadataChangedListener);
            mMetadataRegisteredDevice = cachedDevice;
        } catch (IllegalArgumentException e) {
            Log.e(TAG, "Battery metadata listener already registered for device.");
        }
    }

    private void stopListeningToStaleDeviceMetadata() {
        if (mMetadataRegisteredDevice == null) return;
        try {
            mController.removeOnMetadataChangedListener(
                    mMetadataRegisteredDevice,
                    mMetadataChangedListener);
            mMetadataRegisteredDevice = null;
        } catch (IllegalArgumentException e) {
            Log.e(TAG, "Battery metadata listener already unregistered for device.");
        }
    }

    private void registerBatteryChangedCallback(CachedBluetoothDevice cachedDevice) {
        if (cachedDevice.equals(mBatteryCallbackRegisteredDevice)) return;
        unregisterBatteryChangedCallback();
        cachedDevice.registerCallback(mExecutor, mBatteryChangedCallback);
        mBatteryCallbackRegisteredDevice = cachedDevice;
    }

    private void unregisterBatteryChangedCallback() {
        if (mBatteryCallbackRegisteredDevice == null) return;
        mBatteryCallbackRegisteredDevice.unregisterCallback(mBatteryChangedCallback);
        mBatteryCallbackRegisteredDevice = null;
    }

    private final BluetoothController.Callback mCallback = new BluetoothController.Callback() {
        @Override
        public void onBluetoothStateChange(boolean enabled) {
            refreshState();
        }

        @Override
        public void onBluetoothDevicesChanged() {
            refreshState();
        }
    };

    private final BluetoothAdapter.OnMetadataChangedListener mMetadataChangedListener =
            (device, key, value) -> {
                if (key == BluetoothDevice.METADATA_MAIN_BATTERY
                        || key == BluetoothDevice.METADATA_UNTETHERED_LEFT_BATTERY
                        || key == BluetoothDevice.METADATA_UNTETHERED_RIGHT_BATTERY
                        || key == BluetoothDevice.METADATA_UNTETHERED_CASE_BATTERY
                        || key == BluetoothDevice.METADATA_MAIN_ICON) {
                    if (key == BluetoothDevice.METADATA_MAIN_ICON && value != null) {
                        mDeviceIconCache.remove(new String(value));
                    }
                    mHandler.post(BluetoothTile.this::refreshState);
                }
            };

    private final CachedBluetoothDevice.Callback mBatteryChangedCallback = this::refreshState;
}
