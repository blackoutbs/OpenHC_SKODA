package io.github.gcbond.openhc.ui;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.os.Handler;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.github.gcbond.openhc.OpenHcApp;
import io.github.gcbond.openhc.connection.ConnectionUiState;
import io.github.gcbond.openhc.connection.HaokeWired;
import io.github.gcbond.openhc.connection.HaokeRadio;
import io.github.gcbond.openhc.connection.UsbAutoConnect;
import io.github.gcbond.openhc.connection.Notice;
import io.github.gcbond.openhc.connection.Phase;
import io.github.gcbond.openhc.platform.bluetooth.HaokeBluetooth;
import io.github.gcbond.openhc.wireless.AutoHold;
import io.github.gcbond.openhc.wireless.WirelessNotice;
import io.github.gcbond.openhc.wireless.WirelessPhase;
import io.github.gcbond.openhc.wireless.WirelessUiState;
import kotlin.Unit;
import kotlin.jvm.functions.Function0;

/** Only the idle card changes. OpenHC still owns USB permissions, sessions and projection. */
public final class HaokeHome {
    private HaokeHome() {}
    private static final ExecutorService READER = Executors.newSingleThreadExecutor();

    public static AutoHold banner(AutoHold hold) {
        return hold == AutoHold.BLUETOOTH_OFF && HaokeBluetooth.supported() ? null : hold;
    }

    public static AutoHold dial(AutoHold hold, String reason) {
        if (HaokeRadio.isAutoDial(reason) &&
                (hold == AutoHold.BLUETOOTH_OFF || hold == AutoHold.BLUETOOTH_ADDRESS_MISSING))
            return AutoHold.READY;
        if (hold == AutoHold.BLUETOOTH_OFF && HaokeBluetooth.MANUAL_DIAL.equals(reason)
                && HaokeBluetooth.supported()) return AutoHold.READY;
        return hold;
    }

    public static String unavailable(Context c, int id) {
        return HaokeBluetooth.supported() ? "Android 蓝牙接口暂不可用，请检查下方原厂蓝牙状态或使用 USB。" : c.getString(id);
    }
    public static String listenError(Context c, int id) {
        return HaokeBluetooth.supported() ? "HiCar 无线监听失败。可尝试指定手机，或用 USB 有线连接。" : c.getString(id);
    }
    public static boolean allowRadio(Enum<?> kind) {
        return (("MANUAL".equals(kind.name()) || "RECONNECT".equals(kind.name())) && HaokeRadio.radioReady()) || HaokeBluetooth.permit(kind);
    }
    public static String pairingError(Context c, int id) {
        return HaokeBluetooth.supported() ? "系统蓝牙配对接口不可用。原厂配对请在车机蓝牙页面操作。" : c.getString(id);
    }

    public static View card(View home, ConnectionUiState wired, WirelessUiState wireless,
            boolean loaded, boolean wiredOnly, boolean hotspot, boolean direct, HomeActions usb,
            WirelessActions radio, Function0<Unit> show, boolean fill, final String last, boolean quick) {
        if (wired.getPhase() == Phase.REPLUG_REQUIRED && HaokeWired.waitingForCall()) {
            return callRecovery(home.getContext(), usb, fill);
        }
        if (!loaded || wired.getPhase() != Phase.IDLE || wireless.getPhase() != WirelessPhase.IDLE
                || !HaokeBluetooth.supported()) return null;
        // Retain the original recovery controls when a prerequisite needs attention.
        Notice n = wired.getNotice();
        WirelessNotice w = wireless.getNotice();
        if (n == Notice.VpnConsentRequired.INSTANCE || n instanceof Notice.TrustStoreCorrupt
                || (!wiredOnly && (w instanceof WirelessNotice.TrustStoreCorrupt
                || w instanceof WirelessNotice.PermissionsDenied
                || w == WirelessNotice.BluetoothAddressMissing.INSTANCE
                || w == WirelessNotice.WriteSettingsRequired.INSTANCE))) return null;

        final Context c = home.getContext();
        LinearLayout body = WidgetsKt.column(c);
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        final TextView status = label(c, "正在读取原厂蓝牙状态…", 19, Palette.INSTANCE.getText());
        body.addView(status);
        body.addView(label(c, wiredOnly ? "仅有线模式 · 请关闭手机 USB 调试后插线" :
                "有线请关闭手机 USB 调试，测试无线前请拔线", 14, Palette.INSTANCE.getMuted()));
        LinearLayout row = new LinearLayout(c);
        row.setGravity(Gravity.CENTER);
        button(row, "USB 有线", true, usb.getOnStart());
        if (!wiredOnly) {
            final Function0<Unit> qr = radio.getOnStart();
            if (HaokeRadio.available(c)) {
                button(row, "外接蓝牙扫码", false, new Function0<Unit>() {
                    @Override public Unit invoke() {
                        HaokeRadio.begin(c, qr);
                        return Unit.INSTANCE;
                    }
                });
            } else {
                button(row, "无线扫码", false, qr);
            }
            button(row, "指定手机", false, new Function0<Unit>() {
                @Override public Unit invoke() {
                    choosePhone(c, last);
                    return Unit.INSTANCE;
                }
            });
        }
        button(row, "方向盘学习", false, io.github.gcbond.openhc.connection.HaokeWheel.learnButton());
        body.addView(row, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout options = new LinearLayout(c);
        options.setGravity(Gravity.CENTER);
        final CheckBox usbAuto = option(c, "插线自动连接", UsbAutoConnect.INSTANCE.isEnabled(c));
        usbAuto.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                UsbAutoConnect.INSTANCE.setEnabled(c, usbAuto.isChecked());
                boolean enabled = UsbAutoConnect.INSTANCE.isEnabled(c);
                usbAuto.setChecked(enabled);
                Toast.makeText(c, enabled ? "首次插线请勾选「默认使用」。手机和 USB 网卡可能各确认一次。" :
                        "插线自动连接已关闭", Toast.LENGTH_LONG).show();
            }
        });
        final CheckBox calls = option(c, "HiCar 通话优先", HaokeWired.preferCalls(c));
        calls.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                HaokeWired.setPreferCalls(c, calls.isChecked());
                Toast.makeText(c, calls.isChecked() ? "有线通话请开启车机麦克风。若仍走蓝牙，可在手机上关闭此配对的通话音频。" :
                        "下次连接使用原通话协商方式", Toast.LENGTH_LONG).show();
            }
        });
        options.addView(usbAuto, new LinearLayout.LayoutParams(0, -2, 1f));
        options.addView(calls, new LinearLayout.LayoutParams(0, -2, 1f));
        options.addView(label(c, "保活自动协商", 14, Palette.INSTANCE.getMuted()),
                new LinearLayout.LayoutParams(0, -2, 1f));
        body.addView(options, new LinearLayout.LayoutParams(-1, -2));
        status.addOnAttachStateChangeListener(new Watch(status));
        return WidgetsKt.cardBox(c, body, fill);
    }

    private static View callRecovery(Context c, HomeActions usb, boolean fill) {
        LinearLayout body = WidgetsKt.column(c);
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        final TextView message = label(c, "通话期间连接中断，请保持插线，挂断后将尝试恢复", 17, Palette.INSTANCE.getText());
        body.addView(message);
        LinearLayout row = new LinearLayout(c);
        button(row, "手动重试", false, usb.getOnRetryNow());
        button(row, "停止", false, usb.getOnStop());
        body.addView(row, new LinearLayout.LayoutParams(-1, -2));
        message.postDelayed(new Runnable() {
            @Override public void run() {
                if (message.getWindowToken() == null) return;
                if (HaokeWired.waitingForCall()) message.postDelayed(this, 1000);
                else message.setText("自动恢复已结束，若仍未连接，请手动重试或重新插线");
            }
        }, 1000);
        return WidgetsKt.cardBox(c, body, fill);
    }

    private static CheckBox option(Context c, String title, boolean checked) {
        CheckBox box = new CheckBox(c);
        box.setText(title);
        box.setChecked(checked);
        box.setTextColor(Palette.INSTANCE.getText());
        box.setTextSize(15);
        box.setMinHeight(dp(c, 48));
        return box;
    }

    private static int dp(Context c, int n) {
        return Math.round(c.getResources().getDisplayMetrics().density * n);
    }

    private static TextView label(Context c, String text, int size, int color) {
        TextView label = new TextView(c);
        label.setText(text);
        label.setTextSize(size);
        label.setTextColor(color);
        label.setGravity(Gravity.CENTER);
        label.setPadding(0, 0, 0, dp(c, 8));
        return label;
    }

    private static void button(LinearLayout row, String text, boolean primary, Function0<Unit> click) {
        Context c = row.getContext();
        TextView button = WidgetsKt.pillButton(c, text, primary, true, false, click);
        button.setMinWidth(0);
        button.setTextSize(16);
        button.setPadding(0, dp(c, 11), 0, dp(c, 11));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
        if (row.getChildCount() > 0) lp.leftMargin = dp(c, 8);
        row.addView(button, lp);
    }

    static String phoneAddress(String input, String car) {
        String s = input.trim().toUpperCase(Locale.US);
        if (!s.matches("[0-9A-F]{12}|[0-9A-F]{2}([:-][0-9A-F]{2}){5}")) return null;
        s = s.replace(":", "").replace("-", "");
        if ("000000000000".equals(s) || "FFFFFFFFFFFF".equals(s) || "020000000000".equals(s)) return null;
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < 12; i += 2) {
            if (i > 0) out.append(':');
            out.append(s.substring(i, i + 2));
        }
        return out.toString().equals(car) ? null : out.toString();
    }

    private static void choosePhone(final Context c, String last) {
        final EditText input = new EditText(c);
        input.setSingleLine(true);
        input.setHint("手机蓝牙地址，12 位十六进制");
        if (last != null) input.setText(last);
        final AlertDialog dialog = new AlertDialog.Builder(c).setTitle("主动连接手机 HiCar")
                .setMessage("请拔掉数据线，填写手机的蓝牙地址，不能填车机地址。")
                .setView(input).setNegativeButton("取消", null).setPositiveButton("连接", null).show();
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                String saved = c.getSharedPreferences("openhc-settings", Context.MODE_PRIVATE)
                        .getString("manual_bluetooth_address", "");
                String phone = phoneAddress(input.getText().toString(), phoneAddress(saved == null ? "" : saved, null));
                if (phone == null) {
                    input.setError("请检查手机蓝牙地址");
                    return;
                }
                OpenHcApp app = (OpenHcApp)c.getApplicationContext();
                dialog.dismiss();
                Toast.makeText(c, "请求连接指定手机，请留意手机提示", Toast.LENGTH_SHORT).show();
                app.getWireless().reconnectPhone(phone, HaokeBluetooth.MANUAL_DIAL);
            }
        });
    }

    private static final class Watch implements View.OnAttachStateChangeListener, Runnable {
        private final TextView label;
        private final Handler main = new Handler();
        private boolean attached;
        private boolean busy;
        Watch(TextView label) { this.label = label; }
        @Override public void onViewAttachedToWindow(View v) { attached = true; run(); }
        @Override public void onViewDetachedFromWindow(View v) {
            attached = false;
            main.removeCallbacks(this);
        }
        @Override public void run() {
            if (!attached || busy) return;
            if (!label.isShown() || label.getWindowVisibility() != View.VISIBLE) {
                main.postDelayed(this, 3000);
                return;
            }
            busy = true;
            READER.execute(new Runnable() {
                @Override public void run() {
                    final int state = HaokeBluetooth.readState();
                    main.post(new Runnable() {
                        @Override public void run() {
                            busy = false;
                            if (!attached) return;
                            String text = HaokeBluetooth.status(state);
                            if (!text.equals(label.getText().toString())) label.setText(text);
                            main.postDelayed(Watch.this, 3000);
                        }
                    });
                }
            });
        }
    }
}
