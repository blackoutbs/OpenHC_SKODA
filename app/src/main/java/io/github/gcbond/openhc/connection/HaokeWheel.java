package io.github.gcbond.openhc.connection;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.*;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.widget.Toast;
import io.github.gcbond.openhc.input.MediaKeys;
import io.github.gcbond.openhc.platform.bluetooth.HaokeBluetooth;
import io.github.gcbond.openhc.platform.compat.DiagLog;
import io.github.gcbond.openhc.platform.media.HaokePlayback;
import kotlin.Unit;
import kotlin.jvm.functions.Function0;

/** Listen only to the existing head-unit broadcast. No serial writes or ordered broadcast interception. */
public final class HaokeWheel extends BroadcastReceiver {
    private static final String ACTION = "com.jsbd.serial.mcutoapp";
    private static final String TAG = "OpenHC-Wheel";
    private static HaokeWheel active;
    private final Activity host;
    private final SharedPreferences prefs;
    private AlertDialog dialog;
    private static final int PREV = 0x10004, NEXT = 0x10002;
    private int previous, next, first, second;
    private long last = -1000;
    private HaokeWheel(Activity a) {
        host = a;
        prefs = a.getSharedPreferences("openhc-wheel", Context.MODE_PRIVATE);
        previous = prefs.getInt("previous", PREV);
        next = prefs.getInt("next", NEXT);
    }
    public static void attachWheel(Activity a) {
        if (!HaokeBluetooth.supported()) return;
        if (active != null) detachWheel(active.host);
        HaokeWheel receiver = new HaokeWheel(a);
        try {
            a.registerReceiver(receiver, new IntentFilter(ACTION));
            active = receiver;
            DiagLog.INSTANCE.i(TAG, "开始监听，上一首=" + receiver.previous + " 下一首=" + receiver.next);
        } catch (RuntimeException ex) {
            DiagLog.INSTANCE.i(TAG, "监听失败 " + ex.getClass().getSimpleName());
        }
    }
    public static void detachWheel(Activity a) {
        HaokeWheel receiver = active;
        if (receiver == null || receiver.host != a) return;
        active = null;
        DiagLog.INSTANCE.i(TAG, "暂停监听");
        if (receiver.dialog != null) receiver.dialog.dismiss();
        try { a.unregisterReceiver(receiver); } catch (IllegalArgumentException ignored) {}
    }
    public static Function0<Unit> learnButton() {
        return new Function0<Unit>() {
            public Unit invoke() {
                if (active != null) active.learn();
                return Unit.INSTANCE;
            }
        };
    }
    private void save(int prev, int following) {
        prefs.edit().putInt("previous",prev).putInt("next",following).apply();
        previous = prev;
        next = following;
        Toast.makeText(host, prev == 0 ? "已清除方向盘映射" : "已保存，投屏时生效", Toast.LENGTH_SHORT).show();
    }
    private void learn() {
        if (dialog != null) return;
        first = second = 0;
        dialog = new AlertDialog.Builder(host).setTitle("方向盘切歌 · 停车后操作")
            .setMessage("已适配原厂搜台信号。需要重新映射时，请短按一次「上一首」，然后等提示。")
            .setPositiveButton("保存",new DialogInterface.OnClickListener() {
                public void onClick(DialogInterface d,int which) {
                    if (first != 0 && second != 0 && first != second) save(first,second);
                }
            }).setNegativeButton("取消",null)
            .setNeutralButton("清除映射",new DialogInterface.OnClickListener() {
                public void onClick(DialogInterface d,int which) { save(0,0); }
            }).create();
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            public void onDismiss(DialogInterface d) { if (dialog == d) dialog = null; }
        });
        dialog.show();
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setEnabled(false);
    }
    // FF 66 length command reserved subtype state code checksum
    static int decode(byte[] b, int length) {
        if (b == null || (length != 9 && length != 10) || b.length != length ||
                b[0] != -1 || b[1] != 0x66 || b[2] != length - 4 || b[4] != 0) return 0;
        int sum = 0;
        for (int i=2;i<length;i++) sum += b[i];
        if ((sum & 255) != 0) return 0;
        // On this Skoda the stock radio reports the start of a seek. Ignore
        // the frequency updates, scan completion, TA and unrelated commands.
        if (length == 10 && b[3] == 1 && b[5] == 6 && b[7] == 0 && b[8] == 0)
            return b[6] == 4 ? PREV : b[6] == 2 ? NEXT : 0;
        if (length != 9 || b[3] != 12 || b[5] != 1) return 0;
        return (b[6]&255)*256 + (b[7]&255);
    }
    static int map(int frame, int prev, int following) {
        if (prev == 0 || following == 0 || prev == following || frame == 0) return 0;
        return frame == prev ? KeyEvent.KEYCODE_MEDIA_PREVIOUS :
               frame == following ? KeyEvent.KEYCODE_MEDIA_NEXT : 0;
    }
    static boolean duplicate(int key, int priorKey, long elapsed) {
        return key == priorKey && elapsed >= 0 && elapsed < 420;
    }
    private int lastKey;
    private final SeekProgress seek = new SeekProgress();
    // Some MCU broadcasts contain the FM steps and seek end without a start.
    // Recover only an ascending search, never individual tuner updates.
    static final class SeekProgress {
        private int steps, frequency;
        private long lastStep, explicit = -5000;
        boolean missingNext(byte[] data,int size,int frame,long now){
            if(frame==NEXT || frame==PREV){explicit=now;steps=0;return false;}
            if(data==null || data.length!=size || (size!=10 && size!=11) ||
                    data[0]!=-1 || data[1]!=102 || data[2]!=size-4 || data[3]!=1 || data[4]!=0)return false;
            int sum=0;
            for(int i=2;i<size;i++)sum+=data[i];
            if((sum&255)!=0)return false;
            if(size==10 && data[5]==6 && data[6]==0 && data[7]==0 && data[8]==0){
                boolean next=steps>=4 && now-lastStep<=300 && now-explicit>3000;
                steps=0;
                if(next)explicit=now;
                return next;
            }
            // The tuner can report a preset number while passing a saved station.
            if(size==11 && data[5]==4 && data[6]==1 && (data[7]&255)<=6){
                int value=(data[8]&255)*100+(data[9]&255);
                if(value<8750 || value>10800 || (data[9]&255)>99){steps=0;return false;}
                long gap=now-lastStep;
                int diff=value-frequency;
                steps=gap>=35 && gap<=240 && diff>=50 && diff<=250 ? steps+1:1;
                frequency=value;lastStep=now;
            }
            return false;
        }
    }
    @Override public void onReceive(Context c, Intent intent) {
        if (active != this || !ACTION.equals(intent.getAction())) return;
        int frame;
        try {
            byte[] data=intent.getByteArrayExtra("Data");
            int size=intent.getIntExtra("DataLen",0);
            frame=decode(data,size);
            if(seek.missingNext(data,size,frame,SystemClock.uptimeMillis()) && dialog==null &&
                    previous==PREV && next==NEXT && HaokePlayback.wheelBlock(host)==null){
                frame=NEXT;
                DiagLog.INSTANCE.i(TAG,"连续升频后收到搜台结束，补一次下一首");
            }
        }
        catch (RuntimeException malformed) { return; }
        if (frame == 0) return;
        int code = frame & 255;
        Log.i(TAG, frame >= 65536 ? "radio seek=" + code : "state=" + (frame >> 8) + " code=" + code);
        if (code == 0 || code == 163 || code == 164 || code == 255) return;
        long now = SystemClock.uptimeMillis();
        if (dialog != null) {
            if (!dialog.isShowing() || !dialog.getWindow().getDecorView().hasWindowFocus()
                    || now - last < 800 || second != 0) return;
            last = now;
            if (first == 0) {
                first = frame;
                dialog.setMessage("上一首已收到（" + code + "）。请短按一次方向盘「下一首」。");
            } else if ((first & 255) != code) {
                second = frame;
                dialog.setMessage("上一首 " + (first & 255) + "    下一首 " + code + "。确认无误后保存。");
                dialog.getButton(DialogInterface.BUTTON_POSITIVE).setEnabled(true);
            }
            return;
        }
        int key = map(frame, previous, next);
        if (key == 0) {
            if (frame == PREV || frame == NEXT) DiagLog.INSTANCE.i(TAG, "收到搜台信号 " + code + "，未映射");
            return;
        }
        String reason = duplicate(key, lastKey, now - last) ? "重复" : HaokePlayback.wheelBlock(host);
        if (reason != null) {
            DiagLog.INSTANCE.i(TAG, "收到 " + frame + "，未转发 " + key + "，原因 " + reason);
            return;
        }
        MediaKeys keys = MediaKeys.INSTANCE;
        if (keys.onWindowKey(new KeyEvent(now,now,KeyEvent.ACTION_DOWN,key,0))) {
            boolean up = keys.onWindowKey(new KeyEvent(now,SystemClock.uptimeMillis(),KeyEvent.ACTION_UP,key,0));
            last = now;
            lastKey = key;
            DiagLog.INSTANCE.i(TAG, "收到 " + frame + "，已交媒体键处理 " + key + "，抬起=" + up);
        } else {
            DiagLog.INSTANCE.i(TAG, "收到 " + frame + "，媒体键处理未接受 " + key);
        }
    }
}
