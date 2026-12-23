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
import org.telegram.tgnet.TLRPC;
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

    /**
     * Tells why a message was not sent: the contact's verified devices are all gone, or ({@code newDevice}) they have
     * one they did not have before, which the user may also just agree to.
     */
    static void askToVerify(int account, long userId, boolean newDevice) {
        BaseFragment fragment = LaunchActivity.getSafeLastFragment();
        if (fragment == null || fragment.getParentActivity() == null) {
            return;
        }
        String name = UserObject.getFirstName(MessagesController.getInstance(account).getUser(userId));
        AlertDialog.Builder builder = new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider());
        builder.setTitle(LocaleController.getString(R.string.PhogramDeviceUnverifiedTitle));
        builder.setMessage(AndroidUtilities.replaceTags(LocaleController.formatString(R.string.PhogramDeviceUnverifiedText, name)));
        builder.setPositiveButton(LocaleController.getString(R.string.PhogramVerifyDevices), (dialog, which) -> fragment.presentFragment(of(userId)));
        if (newDevice) {
            builder.setNeutralButton(LocaleController.getString(R.string.PhogramSendWithoutVerifying),
                    (dialog, which) -> CogramGateway.getInstance(account).acceptNewDevices(userId));
        }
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
                showOptions(this, device, this::load);
            }
        }
    }

    // Also used by Telegram's devices page (SessionsActivity) and its sheet (SessionBottomSheet) for our own devices.

    /** Verifies our other devices by the code one of them shows; {@code after} runs once the result is shown. */
    public static void scanOwnDevices(BaseFragment fragment, Runnable after) {
        scan(fragment, UserConfig.getInstance(fragment.getCurrentAccount()).getClientUserId(), after);
    }

    /** Our code, which another of our devices, or a contact, scans to verify this one. */
    public static void showOwnCode(BaseFragment fragment) {
        CogramGateway gateway = CogramGateway.getInstance(fragment.getCurrentAccount());
        Utilities.globalQueue.postRunnable(() -> {
            String code = gateway.ownDevicesCode();
            AndroidUtilities.runOnUIThread(() -> {
                if (code == null || fragment.getParentActivity() == null) {
                    return;
                }
                fragment.showDialog(new QRCodeBottomSheet(fragment.getParentActivity(), LocaleController.getString(R.string.PhogramShowMyCode),
                        code, LocaleController.getString(R.string.PhogramShowMyCodeInfo), false, fragment.getResourceProvider()));
            });
        });
    }

    /** The fingerprint of a device on Telegram's devices page, in groups; null when its key isn't known. */
    public static String keyText(TLRPC.TL_authorization session) {
        AccountDevices.Key key = AccountDevices.keyOf(session.hash);
        return key == null || key.fingerprint == null || key.fingerprint.length() < 4 ? null : grouped(key.fingerprint);
    }

    /** What that key is, under the fingerprint: "Encryption key · Verified". */
    public static String keyState(TLRPC.TL_authorization session) {
        AccountDevices.Key key = AccountDevices.keyOf(session.hash);
        return key == null ? null : LocaleController.formatString(R.string.PhogramDeviceKeyState, stateOf(key.asDeviceKey()));
    }

    /** What can be done with a device's key: verify it, stop encrypting for it, and the like. */
    public static void showKeyOptions(BaseFragment fragment, TLRPC.TL_authorization session, Runnable after) {
        AccountDevices.Key key = AccountDevices.keyOf(session.hash);
        if (key != null && !key.thisDevice) {
            showOptions(fragment, key.asDeviceKey(), after);
        }
    }

    /** Whether a device on the page can be ended: one only connected, whose key isn't known, can't. */
    public static boolean canEnd(TLRPC.TL_authorization session) {
        return session.api_id != AccountDevices.KIND_CONNECTED;
    }

    /** What ending a device does, said before it is done; null for Telegram's own text. */
    public static String endText(TLRPC.TL_authorization session) {
        if (session.api_id == AccountDevices.KIND_PHOGRAM) {
            return LocaleController.getString(R.string.PhogramDeviceEndPhogram);
        } else if (session.api_id == AccountDevices.KIND_OTHER) {
            return LocaleController.getString(R.string.PhogramDeviceEndOther);
        }
        return null;
    }

    /** As a dialog, not a popup, so it also shows above the sheet of one device. */
    private static void showOptions(BaseFragment fragment, GatewayBackend.DeviceKey device, Runnable after) {
        if (fragment.getParentActivity() == null) {
            return;
        }
        ArrayList<CharSequence> texts = new ArrayList<>();
        ArrayList<Integer> icons = new ArrayList<>();
        ArrayList<Runnable> actions = new ArrayList<>();
        if (!device.verified) {
            texts.add(LocaleController.getString(R.string.PhogramMarkVerified));
            icons.add(R.drawable.msg_select);
            actions.add(() -> askToCompare(fragment, device, after));
        }
        if (device.verified || !device.trusted) {
            texts.add(LocaleController.getString(device.verified ? R.string.PhogramUnverify : R.string.PhogramSendWithoutVerifying));
            icons.add(R.drawable.msg_secret);
            actions.add(() -> trust(fragment, device, GatewayBackend.DeviceKey.TRUSTED, after));
        }
        if (device.trusted) {
            texts.add(LocaleController.getString(R.string.PhogramStopSending));
            icons.add(R.drawable.msg_block);
            actions.add(() -> trust(fragment, device, GatewayBackend.DeviceKey.REFUSED, after));
        }
        int[] iconIds = new int[icons.size()];
        for (int i = 0; i < iconIds.length; i++) {
            iconIds[i] = icons.get(i);
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider());
        builder.setItems(texts.toArray(new CharSequence[0]), iconIds, (dialog, which) -> actions.get(which).run());
        fragment.showDialog(builder.create());
    }

    private static void askToCompare(BaseFragment fragment, GatewayBackend.DeviceKey device, Runnable after) {
        if (fragment.getParentActivity() == null) {
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider());
        builder.setTitle(LocaleController.getString(R.string.PhogramMarkVerified));
        builder.setMessage(LocaleController.getString(R.string.PhogramMarkVerifiedText) + "\n\n" + grouped(device.fingerprint));
        builder.setPositiveButton(LocaleController.getString(R.string.PhogramFingerprintsMatch),
                (dialog, which) -> trust(fragment, device, GatewayBackend.DeviceKey.VERIFIED, after));
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        fragment.showDialog(builder.create());
    }

    private static void trust(BaseFragment fragment, GatewayBackend.DeviceKey device, int trust, Runnable after) {
        CogramGateway gateway = CogramGateway.getInstance(fragment.getCurrentAccount());
        Utilities.globalQueue.postRunnable(() -> {
            gateway.trustDevice(device.fingerprint, trust);
            if (after != null) {
                AndroidUtilities.runOnUIThread(after);
            }
        });
    }

    private void showCode() {
        showOwnCode(this);
    }

    private void scan() {
        scan(this, userId, this::load);
    }

    private static void scan(BaseFragment fragment, long userId, Runnable after) {
        if (fragment.getParentActivity() == null) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 23 && fragment.getParentActivity().checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            // The page's onRequestPermissionsResultFragment opens the camera once it is allowed.
            fragment.getParentActivity().requestPermissions(new String[]{Manifest.permission.CAMERA}, ActionIntroActivity.CAMERA_PERMISSION_REQUEST_CODE);
            return;
        }
        CogramGateway gateway = CogramGateway.getInstance(fragment.getCurrentAccount());
        CameraScanActivity.showAsSheet(fragment, false, CameraScanActivity.TYPE_QR, new CameraScanActivity.CameraScanActivityDelegate() {
            @Override
            public void didFindQr(String text) {
                Utilities.globalQueue.postRunnable(() -> {
                    int result = gateway.verifyDevices(userId, text);
                    AndroidUtilities.runOnUIThread(() -> {
                        tell(fragment, result);
                        if (after != null) {
                            after.run();
                        }
                    });
                });
            }
        });
    }

    private static void tell(BaseFragment fragment, int result) {
        if (fragment.getParentActivity() == null) {
            return;
        }
        int text = result == GatewayBackend.DeviceKey.SCAN_VERIFIED ? R.string.PhogramScanVerified
                : result == GatewayBackend.DeviceKey.SCAN_OTHERS_LEFT ? R.string.PhogramScanOthersLeft
                : result == GatewayBackend.DeviceKey.SCAN_NO_MATCH ? R.string.PhogramScanNoMatch
                : result == GatewayBackend.DeviceKey.SCAN_SAVED ? R.string.PhogramScanSaved
                : result == GatewayBackend.DeviceKey.SCAN_WRONG_PERSON ? R.string.PhogramScanWrongPerson
                : R.string.PhogramScanNotCode;
        AlertsCreator.showSimpleAlert(fragment, LocaleController.getString(R.string.PhogramVerifyDevices), LocaleController.getString(text));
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
