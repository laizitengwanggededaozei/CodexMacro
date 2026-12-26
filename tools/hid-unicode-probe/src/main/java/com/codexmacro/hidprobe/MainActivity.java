package com.codexmacro.hidprobe;
import android.Manifest;
import android.app.Activity;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.*;
import java.util.*;

public class MainActivity extends Activity {
    private static UUID uuid(int shortId){return UUID.fromString(String.format(Locale.ROOT,"%08x-0000-1000-8000-00805f9b34fb",shortId));}
    private static final UUID HID=uuid(0x1812), INFO=uuid(0x2a4a), MAP=uuid(0x2a4b), REPORT=uuid(0x2a4d), REF=uuid(0x2908), CCC=uuid(0x2902), MODE=uuid(0x2a4e), CTRL=uuid(0x2a4c);
    // Standard keyboard control + independent 16-bit UCS-2 array on HID usage page 0x0010.
    // No vendor report and no clipboard, IME, Alt-code or Windows receiver.
    private static final byte[] MAP_BYTES=hex("05010906a1018501050719e029e715002501750195088102950175088101950675081500256505071900296581008502051019002affff150026ffff751095018140c0");
    private static final String SAMPLE="你好，Codex Macro, Git 123。";
    private final Handler main=new Handler(Looper.getMainLooper());
    private BluetoothGattServer server; private BluetoothLeAdvertiser advertiser; private BluetoothDevice host;
    private BluetoothGattCharacteristic key,unicode; private TextView state; private Button asciiButton, unicodeButton;
    private final Set<BluetoothGattCharacteristic> subscribed=new HashSet<>();
    private final ArrayDeque<BluetoothGattService> services=new ArrayDeque<>();
    private final ArrayDeque<byte[]> queue=new ArrayDeque<>();
    private BluetoothGattCharacteristic sending; private boolean inFlight=false;
    private static byte[] hex(String s){byte[] b=new byte[s.length()/2];for(int i=0;i<b.length;i++) b[i]=(byte)Integer.parseInt(s.substring(i*2,i*2+2),16);return b;}
    private void log(String s){main.post(()->{state.append("\n"+s);});}
    @Override public void onCreate(Bundle b){super.onCreate(b);
       LinearLayout root=new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL); root.setPadding(24,24,24,24);
       TextView instructions=new TextView(this); instructions.setText("仅限专用 Windows 测试输入框。停止正式 CodexMacro 与旧 EXE 后，使用 Windows 自带蓝牙配对。不要在已有草稿或敏感窗口测试。按钮只发固定文字，不发 Enter。若原配对仍存在，不擅自解除。");
       state=new TextView(this); state.setText("Bluetooth HID probe. 固定样本: "+SAMPLE);
       Button start=new Button(this);start.setText("开始 BLE HID 广播"); start.setOnClickListener(v->start());
       asciiButton=new Button(this);asciiButton.setText("ASCII 阳性对照: Codex Macro, Git 123.");asciiButton.setOnClickListener(v->run(false));
       unicodeButton=new Button(this);unicodeButton.setText("Unicode 实验: "+SAMPLE);unicodeButton.setOnClickListener(v->run(true));
       root.addView(instructions);root.addView(start);root.addView(asciiButton);root.addView(unicodeButton);root.addView(state);setContentView(root);buttons();
    }
    private void buttons(){asciiButton.setEnabled(host!=null&&subscribed.contains(key)&&sending==null);unicodeButton.setEnabled(host!=null&&subscribed.contains(unicode)&&sending==null);}
    private void start(){if(server!=null)return;
      if(checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)!=PackageManager.PERMISSION_GRANTED || checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE)!=PackageManager.PERMISSION_GRANTED){
        requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT,Manifest.permission.BLUETOOTH_ADVERTISE},22);return;}
      BluetoothManager m=getSystemService(BluetoothManager.class); BluetoothAdapter a=m.getAdapter(); if(a==null||!a.isEnabled()){log("蓝牙未启用");return;} advertiser=a.getBluetoothLeAdvertiser(); if(advertiser==null){log("不支持 BLE 外设广播");return;}
      server=m.openGattServer(this,callback);if(server==null){log("GATT server unavailable");return;}
      BluetoothGattService s=new BluetoothGattService(HID,BluetoothGattService.SERVICE_TYPE_PRIMARY);
      s.addCharacteristic(read(INFO,hex("11010001"))); s.addCharacteristic(read(MAP,MAP_BYTES));
      BluetoothGattCharacteristic c=new BluetoothGattCharacteristic(CTRL,BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED);s.addCharacteristic(c);
      c=new BluetoothGattCharacteristic(MODE,BluetoothGattCharacteristic.PROPERTY_READ|BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,BluetoothGattCharacteristic.PERMISSION_READ|BluetoothGattCharacteristic.PERMISSION_WRITE);c.setValue(new byte[]{1});s.addCharacteristic(c);
      key=report(1,8);unicode=report(2,2);s.addCharacteristic(key);s.addCharacteristic(unicode);
      
      // Mirror the original project's identified device, but increment revision for
      // the experimental report map. Use a fresh isolated Windows pairing.
      BluetoothGattService dis=new BluetoothGattService(uuid(0x180a),BluetoothGattService.SERVICE_TYPE_PRIMARY);
      dis.addCharacteristic(read(uuid(0x2a50),hex("023a3060830201")));
      dis.addCharacteristic(read(uuid(0x2a29),"CodexMacro HID Probe".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
      BluetoothGattService battery=new BluetoothGattService(uuid(0x180f),BluetoothGattService.SERVICE_TYPE_PRIMARY);
      battery.addCharacteristic(read(uuid(0x2a19),new byte[]{100}));
      services.add(dis);services.add(battery);services.add(s);
      addNextService();
    }
    private void addNextService(){if(server==null)return; BluetoothGattService next=services.pollFirst();if(next==null){advertiser.startAdvertising(new AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY).setConnectable(true).build(),new AdvertiseData.Builder().addServiceUuid(new android.os.ParcelUuid(HID)).build(),adv);return;}if(!server.addService(next)){log("GATT service rejected");close();}}
    private static BluetoothGattCharacteristic read(UUID id,byte[] value){BluetoothGattCharacteristic c=new BluetoothGattCharacteristic(id,BluetoothGattCharacteristic.PROPERTY_READ,BluetoothGattCharacteristic.PERMISSION_READ);c.setValue(value);return c;}
    private static BluetoothGattCharacteristic report(int id,int n){
       BluetoothGattCharacteristic c=new BluetoothGattCharacteristic(REPORT,BluetoothGattCharacteristic.PROPERTY_READ|BluetoothGattCharacteristic.PROPERTY_NOTIFY,BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED);c.setValue(new byte[n]);
       BluetoothGattDescriptor cc=new BluetoothGattDescriptor(CCC,BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED|BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED);cc.setValue(new byte[]{0,0});c.addDescriptor(cc);
       BluetoothGattDescriptor ref=new BluetoothGattDescriptor(REF,BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED);ref.setValue(new byte[]{(byte)id,1});c.addDescriptor(ref);return c;
    }
    private final AdvertiseCallback adv=new AdvertiseCallback(){@Override public void onStartSuccess(AdvertiseSettings a){log("广播成功，手工配对 Windows。");}@Override public void onStartFailure(int e){log("广播失败 "+e);}};
    private final BluetoothGattServerCallback callback=new BluetoothGattServerCallback(){
       @Override public void onServiceAdded(int status,BluetoothGattService s){main.post(()->{if(status!=BluetoothGatt.GATT_SUCCESS){log("Service status="+status);close();return;}addNextService();});
       }
       @Override public void onConnectionStateChange(BluetoothDevice d,int status,int newState){main.post(()->{
          if(newState==BluetoothProfile.STATE_CONNECTED&&status==0){ if(host!=null&&!host.equals(d)){server.cancelConnection(d);return;} host=d;log("GATT connected; waiting CCCD"); }
          else if(d.equals(host)){host=null;subscribed.clear();stopQueue();log("Disconnected");}buttons();
       });}
       @Override public void onCharacteristicReadRequest(BluetoothDevice d,int id,int offset,BluetoothGattCharacteristic c){respond(d,id,offset,c.getValue());}
       @Override public void onDescriptorReadRequest(BluetoothDevice d,int id,int offset,BluetoothGattDescriptor desc){respond(d,id,offset,desc.getValue());}
       @Override public void onDescriptorWriteRequest(BluetoothDevice d,int id,BluetoothGattDescriptor desc,boolean prepared,boolean response,int offset,byte[] value){
          boolean valid=!prepared&&offset==0&&desc.getUuid().equals(CCC)&&value.length==2&&value[1]==0&&(value[0]==0||value[0]==1);
          if(response)server.sendResponse(d,id,valid?BluetoothGatt.GATT_SUCCESS:BluetoothGatt.GATT_FAILURE,0,new byte[0]);
          if(valid)main.post(()->{if(!d.equals(host))return;desc.setValue(value);if(value[0]==1)subscribed.add(desc.getCharacteristic());else subscribed.remove(desc.getCharacteristic());log("CCCD report "+(desc.getCharacteristic()==key?1:2)+" notify="+(value[0]==1));buttons();});
       }
       @Override public void onCharacteristicWriteRequest(BluetoothDevice d,int id,BluetoothGattCharacteristic c,boolean prepared,boolean response,int offset,byte[] v){if(response)server.sendResponse(d,id,BluetoothGatt.GATT_SUCCESS,offset,new byte[0]);if(!prepared&&offset==0)c.setValue(v);}
       @Override public void onNotificationSent(BluetoothDevice d,int status){main.post(()->{if(!d.equals(host)||!inFlight)return;inFlight=false; if(status!=0){log("notification failed "+status);stopQueue(); buttons();return;} main.postDelayed(()->pump(),20);});}
    };
    private void respond(BluetoothDevice d,int id,int offset,byte[] value){if(value==null||offset>value.length){server.sendResponse(d,id,BluetoothGatt.GATT_INVALID_OFFSET,offset,new byte[0]);return;}server.sendResponse(d,id,BluetoothGatt.GATT_SUCCESS,offset,Arrays.copyOfRange(value,offset,value.length));}
    private void stopQueue(){queue.clear();sending=null;inFlight=false;}
    private void run(boolean u){if(host==null||sending!=null)return;sending=u?unicode:key;if(!subscribed.contains(sending)){stopQueue();return;}
      String text=u?SAMPLE:"Codex Macro, Git 123.";for(char c:text.toCharArray()){
        if(u){queue.add(new byte[]{(byte)c,(byte)(c>>8)});queue.add(new byte[2]);}
        else{byte[] r=new byte[8];if(c>='A'&&c<='Z'){r[0]=2;r[2]=(byte)(c-'A'+4);}else if(c>='a'&&c<='z')r[2]=(byte)(c-'a'+4);else if(c>='1'&&c<='9')r[2]=(byte)(c-'1'+0x1e);else if(c==' ')r[2]=0x2c;else if(c==',')r[2]=0x36;else if(c=='.')r[2]=0x37;else throw new IllegalArgumentException();queue.add(r);queue.add(new byte[8]);}}
       buttons();log("Begin report "+(u?2:1)+"; packets="+queue.size());pump();
    }
    private void pump(){if(inFlight||sending==null)return;if(host==null||!subscribed.contains(sending)){stopQueue();buttons();return;}if(queue.isEmpty()){log("All notifications acknowledged by Android transport; inspect Windows text independently.");stopQueue();buttons();return;}
       byte[] next=queue.removeFirst();sending.setValue(next);inFlight=server.notifyCharacteristicChanged(host,sending,false);if(!inFlight){log("notify not accepted; stop; neutral report best effort");sending.setValue(new byte[sending==key?8:2]);server.notifyCharacteristicChanged(host,sending,false);stopQueue();buttons();}}
    private void close(){if(advertiser!=null){advertiser.stopAdvertising(adv);advertiser=null;}if(server!=null){server.clearServices();server.close();server=null;}host=null;subscribed.clear();services.clear();stopQueue();}
    @Override protected void onDestroy(){close();super.onDestroy();}
}
