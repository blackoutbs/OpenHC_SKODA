package io.github.gcbond.openhc.connection;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.*;
import android.hardware.usb.*;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.widget.Toast;
import io.github.gcbond.openhc.platform.bluetooth.RfcommEndpoint;
import io.github.gcbond.openhc.platform.bluetooth.RfcommEvents;
import io.github.gcbond.openhc.platform.bluetooth.RfcommClient;
import io.github.gcbond.openhc.platform.bluetooth.HaokeBluetooth;
import io.github.gcbond.openhc.OpenHcApp;
import io.github.gcbond.openhc.wireless.WirelessUiState;
import io.github.gcbond.openhc.platform.compat.DiagLog;
import java.io.*;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.*;
import kotlin.Unit;
import kotlin.jvm.functions.Function0;
import kotlin.jvm.functions.Function3;
import kotlin.jvm.functions.Function5;

/** One QR or trusted reconnect session owns the USB controller. Android Bluetooth stays independent. */
public final class HaokeRadio {
    private static final String AUTO = "CSR8510 自动回连";
    private static final UUID CONTROL = UUID.fromString("0000fe35-0000-1000-8000-00805f9b34fb");
    private static WeakReference<Activity> foreground = new WeakReference<Activity>(null);
    private static boolean paused, permissionAsked;
    private static int generation, tries;
    private static long leftAt;
    private String target;
    private static volatile HaokeRadio active;
    private static boolean starting;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final WeakReference<Activity> screen;
    private final Context app;
    private final Channel[] ports = new Channel[2];
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private volatile LocalSocket socket;
    private volatile LocalServerSocket server;
    private volatile Process process;
    private volatile String address;
    private volatile boolean closed;
    private DataInputStream input;
    private DataOutputStream output;
    private volatile boolean listening;
    private AlertDialog pairing;

    private HaokeRadio(Activity a) {
        screen = new WeakReference<Activity>(a);
        app = a.getApplicationContext();
    }

    static void log(String text) { DiagLog.INSTANCE.i("OpenHC-CSR", text); }

    public static void closeLegacySocket(Object socket){
        try {
            if(socket instanceof java.net.Socket)((java.net.Socket)socket).close();
            else if(socket instanceof java.net.ServerSocket)((java.net.ServerSocket)socket).close();
        } catch(IOException ignored){}
    }

    public static boolean isAutoDial(String reason){
        HaokeRadio r=active;
        return AUTO.equals(reason) && r!=null && r.target!=null && radioReady();
    }
    public static void pauseAutoRadio(){paused=true;generation++;}
    public static boolean radioAttached(Activity a, Intent intent){
        if(intent==null || !UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction()))return false;
        try {
            Object extra=intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if(!(extra instanceof UsbDevice))return false;
            UsbDevice device=(UsbDevice)extra;
            if(device.getVendorId()!=0x0a12 || device.getProductId()!=1)return false;
            if((intent.getFlags()&Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)==0 && HaokeBluetooth.supported()){
                paused=false;permissionAsked=false;tries=0;
                if(foreground.get()==a)schedule(1500);
            }
            return true;
        } catch(RuntimeException invalid){return false;}
    }
    public static void backgroundRadio(Activity a){
        if(foreground.get()!=a)return;
        foreground.clear();generation++;
        leftAt=android.os.SystemClock.elapsedRealtime();
    }
    public static void foregroundRadio(Activity a){
        if(!HaokeBluetooth.supported())return;
        if(leftAt!=0 && android.os.SystemClock.elapsedRealtime()-leftAt>10000){
            tries=0;paused=false;
        }
        foreground=new WeakReference<Activity>(a);
        schedule(1800);
    }
    static String remembered(String known,boolean wiredOnly,String mode,boolean enabled){
        if(wiredOnly || known==null || !(mode==null?enabled:"CLIENT".equals(mode)||"AUTO".equals(mode)))return null;
        String last=known.substring(known.lastIndexOf(',')+1).trim().toUpperCase(Locale.ROOT);
        return last.matches("([0-9A-F]{2}:){5}[0-9A-F]{2}") &&
                !"00:00:00:00:00:00".equals(last) && !"FF:FF:FF:FF:FF:FF".equals(last)?last:null;
    }
    private static String targetFor(Activity a){
        SharedPreferences prefs=a.getSharedPreferences("openhc-wireless",Context.MODE_PRIVATE);
        String last=remembered(prefs.getString("known_phones",null),prefs.getBoolean("wired_only",false),
                prefs.getString("auto_connect_mode",null),prefs.getBoolean("connect_on_bluetooth",true));
        if(last==null || !prefs.getBoolean("wifi_direct",false) || prefs.getBoolean("car_hotspot",false))return null;
        UsbManager usb=(UsbManager)a.getSystemService(Context.USB_SERVICE);
        if(usb==null)return null;
        for(UsbDevice device:usb.getDeviceList().values())
            if(device.getVendorId()==0x12d1||device.getVendorId()==0x339b)return null;
        OpenHcApp app=(OpenHcApp)a.getApplicationContext();
        if(((WirelessUiState)app.getWireless().getState().getValue()).getActive())return null;
        return last;
    }
    private static void schedule(long delay){
        final int ticket=++generation;
        if(paused || tries>=3 || foreground.get()==null)return;
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable(){public void run(){
            final Activity a=foreground.get();
            if(ticket!=generation||a==null||a.isFinishing()||paused||starting||active!=null)return;
            if(!a.hasWindowFocus())return;
            final String last=targetFor(a);
            if(last==null||!available(a))return;
            UsbManager manager=(UsbManager)a.getSystemService(Context.USB_SERVICE);
            UsbDevice device=find(manager);
            if(device==null)return;
            if(!manager.hasPermission(device)){
                if(permissionAsked)return;
                permissionAsked=true;
            }
            tries++;
            log("自动回连最近的无线手机，尝试 "+tries);
            begin(a,new Function0<Unit>(){public Unit invoke(){
                HaokeRadio r=active;
                if(r!=null && !paused && last.equals(targetFor(a)) && !last.equals(r.address)){
                    r.target=last;
                    ((OpenHcApp)a.getApplicationContext()).getWireless().reconnectPhone(last,AUTO);
                }else if(r!=null)r.shutdown();
                return Unit.INSTANCE;
            }},true);
        }},delay);
    }

    private static UsbDevice find(UsbManager manager) {
        if (manager == null) return null;
        for (UsbDevice d : manager.getDeviceList().values()) {
            if (d.getVendorId() != 0x0a12 || d.getProductId() != 1 ||
                    d.getDeviceClass() != 224 || d.getDeviceSubclass() != 1 || d.getDeviceProtocol() != 1) continue;
            for (int i=0;i<d.getInterfaceCount();i++) {
                UsbInterface f=d.getInterface(i);
                if (f.getId()!=0 || f.getInterfaceClass()!=224) continue;
                int present=0;
                for (int e=0;e<f.getEndpointCount();e++) {
                    UsbEndpoint ep=f.getEndpoint(e);
                    if (ep.getAddress()==129 && ep.getType()==3) present|=1;
                    if (ep.getAddress()==130 && ep.getType()==2) present|=2;
                    if (ep.getAddress()==2 && ep.getType()==2) present|=4;
                }
                if (present==7) return d;
            }
        }
        return null;
    }

    public static boolean available(Context c) {
        try {
            InputStream in=c.getAssets().open("csr-radio");
            in.close();
            return find((UsbManager)c.getSystemService(Context.USB_SERVICE))!=null;
        } catch(Exception ignored){ return false; }
    }

    public static void begin(Context c, final Function0<Unit> start) {
        generation++;
        begin(c,start,false);
    }
    private static void begin(Context c, final Function0<Unit> start, final boolean auto) {
        if (starting) return;
        while (c instanceof ContextWrapper && !(c instanceof Activity)) c=((ContextWrapper)c).getBaseContext();
        if (!(c instanceof Activity)) return;
        final Activity a=(Activity)c;
        final UsbManager manager=(UsbManager)a.getSystemService(Context.USB_SERVICE);
        final UsbDevice device=find(manager);
        if(device==null){toast(a,"未找到 CSR8510，请检查 USB 接口");return;}
        if(active!=null)active.shutdown();
        starting=true;
        if(manager.hasPermission(device)){launch(a,start,manager,device,auto);return;}
        final String action=a.getPackageName()+".CSR."+UUID.randomUUID();
        final Handler h=new Handler(Looper.getMainLooper());
        class Permission extends BroadcastReceiver implements Runnable {
            boolean done;
            @Override public void onReceive(Context c,Intent intent){run();}
            @Override public void run(){
                if(done)return;
                done=true;h.removeCallbacks(this);
                a.unregisterReceiver(this);
                if(a.isFinishing()||!manager.hasPermission(device)){
                    starting=false;toast(a,"请允许 OpenHC 使用 CSR8510 蓝牙适配器");return;
                }
                launch(a,start,manager,device,auto);
            }
        }
        Permission callback=new Permission();
        a.registerReceiver(callback,new IntentFilter(action));
        h.postDelayed(callback,45000);
        try {
            manager.requestPermission(device,PendingIntent.getBroadcast(a,0,
                    new Intent(action).setPackage(a.getPackageName()),PendingIntent.FLAG_ONE_SHOT));
        } catch(RuntimeException err){callback.run();}
    }

    private static void toast(Context c,String text){ Toast.makeText(c,text,Toast.LENGTH_LONG).show(); }
    private static void launch(final Activity a, final Function0<Unit> start, final UsbManager manager, final UsbDevice d,boolean auto){
        final HaokeRadio radio=new HaokeRadio(a);
        active=radio;
        if(!auto)toast(a,"正在启动外接蓝牙…");
        new Thread(new Runnable(){@Override public void run(){
            try{
                radio.connect(manager,d);
                radio.ui.post(new Runnable(){@Override public void run(){
                    starting=false;
                    if(active!=radio||a.isFinishing()||!a.hasWindowFocus()){
                        radio.shutdown();toast(a,"请回到 OpenHC 再点一次外接蓝牙");return;
                    }
                    start.invoke();
                    radio.ui.postDelayed(new Runnable(){@Override public void run(){
                        if(!radio.listening)radio.shutdown();
                    }},30000);
                }});
                radio.receive();
            }catch(final Exception failure){
                if(!radio.closed){
                    log("外接蓝牙停止 "+failure.getClass().getSimpleName()+" "+failure.getMessage());
                    radio.ui.post(new Runnable(){@Override public void run(){
                        starting=false;
                        toast(radio.app,"外接蓝牙连接中断，请检查适配器后重新扫码");
                    }});
                    radio.failPorts();
                }
            }finally{radio.shutdown();}
        }},"OpenHC-CSR").start();
    }

    private void connect(UsbManager manager,UsbDevice d) throws IOException {
        File executable=new File(app.getDir("radio",0),"csr-radio");
        InputStream src=app.getAssets().open("csr-radio");
        try {
            FileOutputStream out=new FileOutputStream(executable);
            try{
                byte[] block=new byte[8192];
                for(int n;(n=src.read(block))>0;)out.write(block,0,n);
            }finally{out.close();}
        }finally{src.close();}
        if(!executable.setExecutable(true,true))throw new IOException("exec permission");
        String name="csr-"+UUID.randomUUID();
        server=new LocalServerSocket(name);
        final LocalServerSocket listener=server;
        ui.postDelayed(new Runnable(){@Override public void run(){
            if(server==listener)try{listener.close();}catch(IOException ignored){}
        }},5000);
        try{
            process=Runtime.getRuntime().exec(new String[]{executable.getPath(),name},null,
                    app.getDir("csr_bonds",Context.MODE_PRIVATE));
            socket=listener.accept();
        }finally{server=null;listener.close();}
        if(socket.getPeerCredentials().getUid()!=android.os.Process.myUid())throw new IOException("peer UID");
        socket.setSoTimeout(11000);
        input=new DataInputStream(socket.getInputStream());
        output=new DataOutputStream(socket.getOutputStream());
        UsbDeviceConnection connection=manager.openDevice(d);
        if(connection==null)throw new IOException("USB open");
        try{
            ParcelFileDescriptor fd=ParcelFileDescriptor.fromFd(connection.getFileDescriptor());
            try{
                socket.setFileDescriptorsForSend(new FileDescriptor[]{fd.getFileDescriptor()});
                output.writeByte('U');output.flush();
                socket.setFileDescriptorsForSend(null);
            }finally{fd.close();}
        }finally{connection.close();}
        if(input.readInt()!=0x52000006)throw new IOException("controller startup");
        byte[] mac=new byte[6];input.readFully(mac);
        String local=format(mac);
        if("00:00:00:00:00:00".equals(local)||"FF:FF:FF:FF:FF:FF".equals(local))throw new IOException("invalid address");
        socket.setSoTimeout(0);
        address=local;
        log("CSR8510 已就绪");
    }

    static String format(byte[] mac){
        return String.format(Locale.ROOT,"%02X:%02X:%02X:%02X:%02X:%02X",mac[0],mac[1],mac[2],mac[3],mac[4],mac[5]);
    }
    public static String radioAddress(String fallback){
        HaokeRadio r=active;
        return r!=null && r.address!=null && !r.closed?r.address:fallback;
    }
    public static boolean radioReady(){return radioAddress(null)!=null;}

    public static RfcommEndpoint dialRadio(Function5<String,UUID,Integer,Boolean,RfcommClient.Events,RfcommEndpoint> factory,
            final String phone, UUID uuid, Integer channel, Boolean secure, final RfcommClient.Events events){
        HaokeRadio r=active;
        if(r==null || r.closed || r.target==null)return factory.invoke(phone,uuid,channel,secure,events);
        return r.clientEndpoint(phone,uuid,channel,secure,events);
    }
    private RfcommEndpoint clientEndpoint(final String phone,UUID uuid,Integer number,Boolean secure,final RfcommClient.Events client){
        final int port=CONTROL.equals(uuid)?0:1;
        Channel ch=new Channel(port,uuid,new RfcommEvents(){
            public void onListening(int ignored){}
            public void onAccepted(String address){
                if(phone.equalsIgnoreCase(address))client.onConnected();
                else client.onConnectFailed("回连手机不匹配");
            }
            public void onListenFailed(String reason){client.onConnectFailed(reason);}
            public void onClosed(){client.onClosed();}
            public void onData(byte[] data){client.onData(data);}
            public void onConnectionError(String reason){client.onConnectionError(reason);}
        });
        ch.outgoing=true;
        int remote=number==null?0:number;
        if(!target.equalsIgnoreCase(phone)||Boolean.TRUE.equals(secure)||remote<0||remote>30||
                (port==0 && remote!=0))return ch;
        ByteBuffer buf=ByteBuffer.allocate(23);
        for(String octet:target.split(":"))buf.put((byte)Integer.parseInt(octet,16));
        ch.request=buf.put((byte)remote).putLong(uuid.getMostSignificantBits()).putLong(uuid.getLeastSignificantBits()).array();
        return ch;
    }

    @SuppressWarnings("unchecked")
    public static RfcommEndpoint openRadio(Function3<String,UUID,RfcommEvents,RfcommEndpoint> factory,
                                           String name,UUID uuid,RfcommEvents events){
        HaokeRadio r=active;
        if(r==null || r.address==null || r.closed)return factory.invoke(name,uuid,events);
        return r.makeEndpoint(name,uuid,events);
    }

    // An instance factory avoids javac's Objects.requireNonNull on a qualified inner constructor (API 19).
    private RfcommEndpoint makeEndpoint(String name,UUID uuid,RfcommEvents events){
        return new Channel("OpenHC-Auth".equals(name)?1:0,uuid,events);
    }
    private void receive() throws IOException {
        while(!closed){
            int kind=input.readUnsignedByte(), i=input.readUnsignedByte(), n=input.readUnsignedShort();
            byte[] data=new byte[n];input.readFully(data);
            if(kind=='K' && n==0){
                log(i==1?"已加载匹配的外接蓝牙配对记录":i==2?"已保存确认过的外接蓝牙配对记录":
                        i==3?"外接蓝牙配对记录写入失败":"已清除失效的外接蓝牙配对记录");
                continue;
            }
            if(kind=='P' && n==4){log("外接蓝牙请求核对配对");askPairing(ByteBuffer.wrap(data).getInt());continue;}
            if(i>=2)throw new IOException("channel index");
            Channel ch;
            synchronized(ports){ch=ports[i];}
            if(ch==null)continue;
            switch(kind){
                case 'L': log("RFCOMM 监听 "+(7+i));ch.events.onListening(7+i);break;
                case 'A':
                    if(n!=6)throw new IOException("address length");
                    log(ch.outgoing ? "主动回连已接通 "+(i==0?"控制":"认证") : "手机已连接 RFCOMM "+(7+i));
                    ch.accepted=true;ch.events.onAccepted(format(data));break;
                case 'D':ch.events.onData(data);break;
                case 'E':log("外接通道未接通 "+i);ch.events.onListenFailed("外接蓝牙通道建立失败");break;
                case 'C':log("RFCOMM 关闭 "+(7+i));ch.events.onClosed();break;
                default:throw new IOException("unexpected event");
            }
        }
    }

    private void askPairing(final int code){
        ui.post(new Runnable(){@Override public void run(){
            Activity a=screen.get();
            if(closed||a==null||a.isFinishing()||!a.hasWindowFocus()){send('N',0,null);return;}
            DialogInterface.OnClickListener choice=new DialogInterface.OnClickListener(){
                @Override public void onClick(DialogInterface d,int which){
                    send(which==DialogInterface.BUTTON_POSITIVE?'Y':'N',0,null);
                }
            };
            pairing=new AlertDialog.Builder(a).setTitle("外接蓝牙配对")
                .setMessage(String.format(Locale.ROOT,"请核对手机上的配对码 %06d，仅在一致时允许。",code))
                .setCancelable(false).setPositiveButton("一致",choice).setNegativeButton("拒绝",choice).show();
            final AlertDialog current=pairing;
            ui.postDelayed(new Runnable(){@Override public void run(){
                if(current.isShowing()){current.dismiss();send('N',0,null);}
            }},25000);
        }});
    }

    private void send(final int type,final int port,final byte[] data){
        if(closed)return;
        try{writer.execute(new Runnable(){@Override public void run(){
            try{
                int size=data==null?0:data.length;
                if(size>65535)throw new IOException("radio frame too large");
                output.writeInt((type<<24)|(port<<16)|size);
                if(size>0)output.write(data);
                output.flush();
            }catch(IOException err){if(!closed){failPorts();shutdown();}}
        }});}catch(RejectedExecutionException stopped){}
    }

    private void failPorts(){
        Channel[] all;
        synchronized(ports){all=new Channel[]{ports[0],ports[1]};}
        for(Channel ch:all)if(ch!=null){
            if(ch.accepted)ch.events.onConnectionError("外接蓝牙断开");
            else ch.events.onListenFailed("外接蓝牙未就绪");
        }
    }

    public static void stopRadio(){
        final HaokeRadio r=active;
        if(r==null)return;
        r.ui.postDelayed(new Runnable(){@Override public void run(){r.shutdown();}},500);
    }

    private synchronized void shutdown(){
        if(closed)return;
        closed=true;
        if(active==this)active=null;
        writer.shutdownNow();
        if(socket!=null){
            try{socket.shutdownOutput();}catch(IOException ignored){}
            try{socket.shutdownInput();}catch(IOException ignored){}
            try{socket.close();}catch(IOException ignored){}
        }
        ui.post(new Runnable(){@Override public void run(){
            if(pairing!=null&&pairing.isShowing())pairing.dismiss();
            if(target!=null && !paused && active==null && !starting){
                if(ports[1]!=null && ports[1].accepted)return;
                schedule(tries==1?8000:18000);
            }
        }});
        final Process proc=process;
        if(proc!=null)ui.postDelayed(new Runnable(){@Override public void run(){
            try{proc.exitValue();}catch(IllegalThreadStateException alive){proc.destroy();}
        }},1600);
    }

    private final class Channel implements RfcommEndpoint {
        final int port;
        final UUID uuid;
        final RfcommEvents events;
        volatile boolean accepted;
        boolean outgoing;
        byte[] request;
        Channel(int i,UUID u,RfcommEvents e){port=i;uuid=u;events=e;}
        @Override public void start(){
            if(closed){events.onListenFailed("外接蓝牙已断开");return;}
            if(outgoing && request==null){events.onListenFailed("外接蓝牙仅连接 HiCar 服务");return;}
            synchronized(ports){
                if(ports[port]!=null){events.onListenFailed("外接蓝牙通道正在使用");return;}
                ports[port]=this;listening=true;
            }
            if(outgoing){
                log(port==0?"主动查询手机 HiCar 控制服务":"主动连接手机 HiCar 认证服务");
                send('B',port,request);return;
            }
            send('L',port,ByteBuffer.allocate(16).putLong(uuid.getMostSignificantBits()).putLong(uuid.getLeastSignificantBits()).array());
        }
        @Override public void write(byte[] bytes){if(accepted&&bytes.length>0)send('D',port,bytes.clone());}
        @Override public void closeListener(){if(!outgoing)send('U',port,null);}
        @Override public void closeConnection(){synchronized(ports){if(ports[port]==this)send('C',port,null);}}
    }
}
