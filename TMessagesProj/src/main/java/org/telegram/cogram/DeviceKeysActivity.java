package org.telegram.cogram;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionIntroActivity;
import org.telegram.ui.CameraScanActivity;
import org.telegram.ui.Cells.TextCell;
import org.telegram.ui.Cells.TextDetailSettingsCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Components.AlertsCreator;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.QRCodeBottomSheet;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.LaunchActivity;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The devices messages to someone are encrypted for, and the way to make sure they are theirs: each device's
 * fingerprint, our QR code to show, and the camera to scan theirs. Our own account's devices are shown the same way.
 * Once a contact has a verified device, the engine sends to no new one before it is verified too.
 */
public class DeviceKeysActivity extends BaseFragment {

    private static final int TYPE_ACTION = 0;
    private static final int TYPE_INFO = 1;
    private static final int TYPE_DEVICE = 2;

    private static final int ROW_SCAN = 0;
    private static final int ROW_SHOW = 1;
    private static final int ROW_INFO = 2;
    private static final int FIRST_DEVICE = 3;

    private long userId;
    private boolean self;
    private RecyclerListView listView;
    private List<GatewayBackend.DeviceKey> devices = new ArrayList<>();
    private boolean loaded;

    public DeviceKeysActivity(Bundle args) {
        super(args);
    }

    /** The devices of someone, or of our own account. */
    public static DeviceKeysActivity of(long userId) {
        Bundle args = new Bundle();
        args.putLong("user_id", userId);
        return new DeviceKeysActivity(args);
    }

    /** Our own account's devices, which Telegram's settings open. */
    public static DeviceKeysActivity own(int account) {
        return of(UserConfig.getInstance(account).getClientUserId());
    }

    /** Tells why a message to a contact whose verified devices are all gone was not sent. */
    static void askToVerify(int account, long userId) {
        BaseFragment fragment = LaunchActivity.getSafeLastFragment();
        if (fragment == null || fragment.getParentActivity() == null) {
            return;
        }
        String name = UserObject.getFirstName(MessagesController.getInstance(account).getUser(userId));
        AlertDialog.Builder builder = new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider());
        builder.setTitle(LocaleController.getString(R.string.PhogramDeviceUnverifiedTitle));
        builder.setMessage(AndroidUtilities.replaceTags(LocaleController.formatString(R.string.PhogramDeviceUnverifiedText, name)));
        builder.setPositiveButton(LocaleController.getString(R.string.PhogramVerifyDevices), (dialog, which) -> fragment.presentFragment(of(userId)));
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        fragment.showDialog(builder.create());
    }

    @Override
    public boolean onFragmentCreate() {
        userId = getArguments().getLong("user_id");
        self = userId == getUserConfig().getClientUserId();
        return super.onFragmentCreate();
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle(LocaleController.getString(self ? R.string.PhogramMyDevices : R.string.PhogramVerifyDevices));
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                }
            }
        });
        FrameLayout frame = new FrameLayout(context);
        frame.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setVerticalScrollBarEnabled(false);
        listView.setAdapter(new Adapter());
        listView.setOnItemClickListener(this::onClick);
        frame.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        fragmentView = frame;
        return frame;
    }

    @Override
    public void onResume() {
        super.onResume();
        load();
    }

    private CogramGateway gateway() {
        return CogramGateway.getInstance(currentAccount);
    }

    private void load() {
        Utilities.globalQueue.postRunnable(() -> {
            List<GatewayBackend.DeviceKey> found = gateway().deviceKeys(userId);
            AndroidUtilities.runOnUIThread(() -> {
                devices = found;
                loaded = true;
                if (listView != null && listView.getAdapter() != null) {
                    listView.getAdapter().notifyDataSetChanged();
                }
            });
        });
    }

    private void onClick(View view, int position) {
        if (position == ROW_SCAN) {
            scan();
        } else if (position == ROW_SHOW) {
            showCode();
        } else if (position >= FIRST_DEVICE && position - FIRST_DEVICE < devices.size()) {
            GatewayBackend.DeviceKey device = devices.get(position - FIRST_DEVICE);
            if (!device.thisDevice) {
                showOptions(view, device);
            }
        }
    }

    private void showOptions(View anchor, GatewayBackend.DeviceKey device) {
        ItemOptions options = ItemOptions.makeOptions(this, anchor);
        if (!device.verified) {
            options.add(R.drawable.msg_select, LocaleController.getString(R.string.PhogramMarkVerified), () -> askToCompare(device));
        }
        if (device.verified || !device.trusted) {
            options.add(R.drawable.msg_secret, LocaleController.getString(
                    device.verified ? R.string.PhogramUnverify : R.string.PhogramSendWithoutVerifying),
                    () -> trust(device, GatewayBackend.DeviceKey.TRUSTED));
        }
        if (device.trusted) {
            options.add(R.drawable.msg_block, LocaleController.getString(R.string.PhogramStopSending), true,
                    () -> trust(device, GatewayBackend.DeviceKey.REFUSED));
        }
        options.show();
    }

    private void askToCompare(GatewayBackend.DeviceKey device) {
        if (getParentActivity() == null) {
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity(), getResourceProvider());
        builder.setTitle(LocaleController.getString(R.string.PhogramMarkVerified));
        builder.setMessage(LocaleController.getString(R.string.PhogramMarkVerifiedText) + "\n\n" + grouped(device.fingerprint));
        builder.setPositiveButton(LocaleController.getString(R.string.PhogramFingerprintsMatch),
                (dialog, which) -> trust(device, GatewayBackend.DeviceKey.VERIFIED));
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        showDialog(builder.create());
    }

    private void trust(GatewayBackend.DeviceKey device, int trust) {
        Utilities.globalQueue.postRunnable(() -> gateway().trustDevice(device.fingerprint, trust));
        // On the same queue, so it reads what was just written.
        load();
    }

    private void showCode() {
        Utilities.globalQueue.postRunnable(() -> {
            String code = gateway().ownDevicesCode();
            AndroidUtilities.runOnUIThread(() -> {
                if (code == null || getParentActivity() == null) {
                    return;
                }
                showDialog(new QRCodeBottomSheet(getParentActivity(), LocaleController.getString(R.string.PhogramShowMyCode),
                        code, LocaleController.getString(R.string.PhogramShowMyCodeInfo), false, getResourceProvider()));
            });
        });
    }

    private void scan() {
        if (getParentActivity() == null) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 23 && getParentActivity().checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            getParentActivity().requestPermissions(new String[]{Manifest.permission.CAMERA}, ActionIntroActivity.CAMERA_PERMISSION_REQUEST_CODE);
            return;
        }
        CameraScanActivity.showAsSheet(this, false, CameraScanActivity.TYPE_QR, new CameraScanActivity.CameraScanActivityDelegate() {
            @Override
            public void didFindQr(String text) {
                Utilities.globalQueue.postRunnable(() -> {
                    int result = gateway().verifyDevices(userId, text);
                    AndroidUtilities.runOnUIThread(() -> tell(result));
                });
                load();
            }
        });
    }

    private void tell(int result) {
        if (getParentActivity() == null) {
            return;
        }
        int text = result == GatewayBackend.DeviceKey.SCAN_VERIFIED ? R.string.PhogramScanVerified
                : result == GatewayBackend.DeviceKey.SCAN_OTHERS_LEFT ? R.string.PhogramScanOthersLeft
                : result == GatewayBackend.DeviceKey.SCAN_NO_MATCH ? R.string.PhogramScanNoMatch
                : result == GatewayBackend.DeviceKey.SCAN_SAVED ? R.string.PhogramScanSaved
                : result == GatewayBackend.DeviceKey.SCAN_WRONG_PERSON ? R.string.PhogramScanWrongPerson
                : R.string.PhogramScanNotCode;
        AlertsCreator.showSimpleAlert(this, LocaleController.getString(R.string.PhogramVerifyDevices), LocaleController.getString(text));
    }

    @Override
    public void onRequestPermissionsResultFragment(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode != ActionIntroActivity.CAMERA_PERMISSION_REQUEST_CODE || getParentActivity() == null) {
            return;
        }
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            scan();
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity(), getResourceProvider());
        builder.setMessage(AndroidUtilities.replaceTags(LocaleController.getString(R.string.QRCodePermissionNoCameraWithHint)));
        builder.setPositiveButton(LocaleController.getString(R.string.PermissionOpenSettings), (dialog, which) -> {
            try {
                Intent intent = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                intent.setData(Uri.parse("package:" + getParentActivity().getPackageName()));
                getParentActivity().startActivity(intent);
            } catch (Exception e) {
                FileLog.e(e);
            }
        });
        builder.setNegativeButton(LocaleController.getString(R.string.ContactsPermissionAlertNotNow), null);
        showDialog(builder.create());
    }

    /** A fingerprint in lines and groups two people can read to each other, left to right in any language. */
    private static String grouped(String fingerprint) {
        // The first byte only names the kind of key, and is the same for everyone.
        String digits = fingerprint.substring(2).toUpperCase(Locale.ROOT);
        StringBuilder text = new StringBuilder();
        for (int line = 0; line < digits.length(); line += 32) {
            text.append(line == 0 ? "⁦" : "\n⁦");
            int end = Math.min(digits.length(), line + 32);
            for (int group = line; group < end; group += 8) {
                if (group > line) {
                    text.append(' ');
                }
                text.append(digits, group, Math.min(end, group + 8));
            }
            text.append('⁩');
        }
        return text.toString();
    }

    private static String stateOf(GatewayBackend.DeviceKey device) {
        return LocaleController.getString(device.thisDevice ? R.string.PhogramThisDevice
                : device.verified ? R.string.PhogramDeviceVerified
                : device.trusted ? R.string.PhogramDeviceNotVerified : R.string.PhogramDeviceRefused);
    }

    private final class Adapter extends RecyclerListView.SelectionAdapter {

        @Override
        public int getItemCount() {
            return loaded ? FIRST_DEVICE + Math.max(1, devices.size()) : 0;
        }

        @Override
        public int getItemViewType(int position) {
            return position < ROW_INFO ? TYPE_ACTION : position == ROW_INFO || devices.isEmpty() ? TYPE_INFO : TYPE_DEVICE;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return holder.getItemViewType() != TYPE_INFO;
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            Context context = parent.getContext();
            View view;
            if (viewType == TYPE_ACTION) {
                view = new TextCell(context);
            } else if (viewType == TYPE_DEVICE) {
                TextDetailSettingsCell cell = new TextDetailSettingsCell(context);
                cell.setMultilineDetail(true);
                view = cell;
            } else {
                view = new TextInfoPrivacyCell(context);
            }
            if (viewType != TYPE_INFO) {
                view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
            }
            view.setLayoutParams(new RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT));
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            View view = holder.itemView;
            if (position == ROW_SCAN) {
                ((TextCell) view).setTextAndIcon(LocaleController.getString(R.string.PhogramScanCode), R.drawable.msg_qr_scan, true);
            } else if (position == ROW_SHOW) {
                ((TextCell) view).setTextAndIcon(LocaleController.getString(R.string.PhogramShowMyCode), R.drawable.msg_qrcode, false);
            } else if (position == ROW_INFO) {
                ((TextInfoPrivacyCell) view).setText(LocaleController.getString(self ? R.string.PhogramMyDevicesInfo : R.string.PhogramVerifyDevicesInfo));
            } else if (devices.isEmpty()) {
                ((TextInfoPrivacyCell) view).setText(LocaleController.getString(R.string.PhogramNoDevicesYet));
            } else {
                int index = position - FIRST_DEVICE;
                GatewayBackend.DeviceKey device = devices.get(index);
                ((TextDetailSettingsCell) view).setTextAndValue(stateOf(device), grouped(device.fingerprint), index < devices.size() - 1);
            }
        }
    }
}
