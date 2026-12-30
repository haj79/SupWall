package org.supla.android.features.localpanel.bleota;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.Context;
import android.os.*;
import java.util.*;
import java.io.*;
import java.security.SecureRandom;

@SuppressWarnings("deprecation")
public final class BleOtaEngine {
 private final Context context;
 private final Handler ui=new Handler(Looper.getMainLooper());
 private final SecureRandom rng=new SecureRandom();
 private BluetoothGatt active;
 private BluetoothGattService service;
 private int epoch,watchId,notifyIndex,mtu=23,mode,verifyAttempts;
 private boolean running,writing,priority,finalAck,radioReady,radioPreparing,closed,verified,scanning;
 private String capabilityAddress="", detectedVersion="";
 private String stage="IDLE",mac="",pendingChar="",status="Gotowy",statsText="";
 private byte[] pendingResponse,key,fwVersion;
 private int random1,offset,chunk,lastStart,lastCount,initialOffset,percent;
 private long started,connected,transferStarted,transferFinished;
 private final Object radioToken=new Object();
 private OtaProtocol.Image session;
 private final String expectedVersion;
 private final boolean keepProbeConnection;
 private static final long CONFIRMATION_TIMEOUT_MS=120_000L;
 private long otaStarted;
 private final StringBuilder logs=new StringBuilder();
 private final String[] notifyIds={"bbb1","bba1","bba3"};
 private BluetoothLeScanner scanner;
 private ScanCallback scanCallback;
 private final Map<String,Entry> entries=new TreeMap<>();
 public static final class Entry {
  public final String mac,name;public final int rssi;
  Entry(String m,String n,int r){mac=m;name=n;rssi=r;}
 }
 public BleOtaEngine(Context c,long installed){this(c,installed,false);}
 public BleOtaEngine(Context c,long installed,boolean keepProbeConnection){context=c.getApplicationContext();expectedVersion=OtaProtocol.installedName(installed);this.keepProbeConnection=keepProbeConnection;started=SystemClock.elapsedRealtime();OtaProtocol.selfTest();}
 private boolean awaitingConfirmation(){return keepProbeConnection&&running&&mode==0&&stage.equals("READY")&&active!=null;}
 public boolean busy(){return (running&&!awaitingConfirmation())||radioPreparing||scanning;}
 public boolean updating(){return running&&mode!=0;}
 public boolean verified(){return verified;}
 public boolean isScanning(){return scanning;}
 public String capabilityAddress(){return capabilityAddress;}
 public String detectedVersion(){return detectedVersion;}
 public void probe(String address){
  if(closed||(running&&!awaitingConfirmation())||radioPreparing||verified||!BluetoothAdapter.checkBluetoothAddress(address)||!entries.containsKey(address))return;
  if(awaitingConfirmation()){
   if(address.equals(capabilityAddress))return;
   stop("Zmieniono urządzenie BLE");
  }
  endScan();
  capabilityAddress="";detectedVersion="";
  begin(0,address,null,2);
 }
 public String status(){return status;}
 public String stats(){return statsText;}
 public int percent(){return percent;}
 public String logs(){return logs.toString();}
 public List<Entry> devices(){
  List<Entry> result=new ArrayList<>(entries.values());
  result.sort(Comparator.comparingInt((Entry e)->e.rssi).reversed().thenComparing(e->e.mac));
  return result;
 }
 private void setStatus(String s){status=s;}
 private void setStats(String s){statsText=s;}
 private void appendStats(String s){statsText+=s;}
 private void setProgress(int p){percent=p;}
 private void controls(){}
 private void log(String s){record(s,true);}
 private void record(String s,boolean screen){
  String line=String.format(Locale.US,"+%d ms %s\n",SystemClock.elapsedRealtime()-started,s);
  android.util.Log.i("SuplaBleOta",line.trim());
  try(FileWriter w=new FileWriter(new File(context.getFilesDir(),"ble-ota.log"),true)){w.write(line);}catch(IOException ignored){}
  if(screen){logs.append(line);if(logs.length()>100000)logs.delete(0,logs.length()-80000);}
 }
 private static UUID uuid(String s){return UUID.fromString("0000"+s+"-0000-1000-8000-00805f9b34fb");}
 public void scan(){
  if(closed||busy()||verified)return;
  if(awaitingConfirmation())stop("Ponowne skanowanie BLE");
  capabilityAddress="";detectedVersion="";entries.clear();
  ensureRadio(()->{
   try{
    scanner=context.getSystemService(BluetoothManager.class).getAdapter().getBluetoothLeScanner();
    if(scanner==null){setStatus("Skaner niedostępny");return;}
    entries.clear();scanning=true;setStatus("Skanowanie BLE…");
    ScanCallback cb=new ScanCallback(){
     @Override public void onScanResult(int type,ScanResult r){ui.post(()->{
      if(scanCallback!=this||!scanning)return;
      ScanRecord record=r.getScanRecord();
      String addr=r.getDevice().getAddress();Entry previous=entries.get(addr);
      String advertised=record==null?null:record.getDeviceName();
      String name=advertised;
      if(name==null||name.trim().isEmpty())name=previous==null?null:previous.name;
      if(name==null||name.trim().isEmpty())name=r.getDevice().getName();
      boolean ck=name!=null&&name.toLowerCase(Locale.US).startsWith("ck");
      boolean otaService=record!=null&&record.getServiceUuids()!=null&&record.getServiceUuids().contains(new ParcelUuid(uuid("aaaa")));
      // Do not list unrelated nearby peripherals. An unnamed device needs OTA-service evidence.
      if(!ck&&!otaService&&previous==null)return;
      entries.put(addr,new Entry(addr,name==null||name.trim().isEmpty()?"":name,r.getRssi()));
     });}
     @Override public void onScanFailed(int code){ui.post(()->{if(scanCallback==this){endScan();setStatus("Błąd skanowania "+code);}});}
    };
    scanCallback=cb;
    scanner.startScan(Collections.emptyList(),new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),cb);
    ui.postDelayed(()->{if(scanCallback==cb){endScan();setStatus(entries.isEmpty()?"Nie wykryto urządzenia Bluetooth. Spróbuj aktualizacji Zigbee.":"Wybierz urządzenie BLE");}},30000);
   }catch(Exception e){endScan();setStatus("Błąd BLE: "+e.getMessage());}
  });
 }
 public void endScan(){ScanCallback cb=scanCallback;scanCallback=null;scanning=false;if(scanner!=null&&cb!=null)try{scanner.stopScan(cb);}catch(Exception ignored){}scanner=null;if(cb!=null)setStatus(entries.isEmpty()?"Nie wykryto urządzeń BLE":"Wybierz urządzenie BLE");}
 public void start(String address,byte[] raw,int manufacturer,int imageType,long installed){
  if(closed||busy()||verified)return;
  try{
   if(!BluetoothAdapter.checkBluetoothAddress(address))throw new IllegalArgumentException("Nieprawidłowy MAC");
   if(!address.equals(capabilityAddress))throw new IllegalArgumentException("Najpierw sprawdź wybrane urządzenie BLE");
   if(keepProbeConnection&&(!awaitingConfirmation()||!address.equals(mac)))throw new IllegalArgumentException("Sesja BLE wygasła. Ponów sprawdzanie.");
   if(!expectedVersion.equals(OtaProtocol.installedName(installed)))throw new IllegalArgumentException("Zmiana wersji urządzenia");
   OtaProtocol.Image image=OtaProtocol.prepare(raw,manufacturer,imageType,installed);
   capabilityAddress="";
   if(awaitingConfirmation()){
    // Keep GATT, negotiated MTU and subscriptions. Re-read the installed
    // version on this very connection before sending any OTA confirm.
    mode=1;session=image;otaStarted=SystemClock.elapsedRealtime();watchId++;
    setStatus("Sprawdzanie wersji w aktywnej sesji BLE…");
    log("START OTA "+mac+" (ta sama sesja GATT)\n"+image.report());
    write("VERSION","bba0",OtaProtocol.versionRequest(),true);
   }else begin(1,address,image,2);
  }catch(Exception e){
   if(keepProbeConnection&&running&&mode==1)fail("Nie można rozpocząć OTA: "+e.getMessage());
   else setStatus("Aktualizacja zablokowana: "+e.getMessage());
  }
 }
 public void close(){closed=true;endScan();if(running)stop("Zamknięto formularz");else restoreRadio();ui.removeCallbacksAndMessages(null);}
 private void ensureRadio(Runnable next){
  if(radioReady&&BleRadio.enabled(context)){next.run();return;}
  if(radioPreparing)return;
  radioPreparing=true;controls();setStatus("Włączanie Bluetooth…");
  BleRadio.execute(()->{
   boolean ok=BleRadio.acquire(context,radioToken);
   if(!ok)BleRadio.release(context,radioToken);
   ui.post(()->{if(closed)return;
    radioPreparing=false;radioReady=ok;controls();
    if(ok){setStatus("Bluetooth włączony");next.run();}
    else{setStatus("Nie udało się włączyć Bluetooth");log("Bluetooth niedostępny");}
   });
  });
 }
 private void restoreRadio(){
  radioReady=false;
  BleRadio.execute(()->{
   boolean ok=BleRadio.release(context,radioToken);
   if(!ok)ui.post(()->{if(!closed)log("Nie udało się przywrócić poprzedniego stanu Bluetooth");});
  });
 }
 private static String duration(long sec){return String.format(Locale.US,"%d:%02d",sec/60,sec%60);}
 private void updateStats(){
  if(transferStarted==0||session==null)return;
  long now=SystemClock.elapsedRealtime();
  double seconds=Math.max(0.001,((transferFinished==0?now:transferFinished)-transferStarted)/1000.0);
  double speed=(offset-initialOffset)/seconds;
  String remaining=speed>0?duration((long)Math.ceil((session.bytes.length-offset)/speed)):"—";
  setStats(String.format(Locale.forLanguageTag("pl-PL"),"Średnia prędkość: %.2f kB/s\nCzas transferu: %s • Pozostało: %s",speed/1000.0,duration((long)seconds),remaining));
 }
 private int readIndex;
 private void begin(int m,String address,OtaProtocol.Image image,int idx){
  if(running)return;
  if(!radioReady||!BleRadio.enabled(context)){ensureRadio(()->begin(m,address,image,idx));return;}
  epoch++;watchId++;running=true;verified=false;mode=m;readIndex=idx;mac=address;session=image;priority=true;
  started=SystemClock.elapsedRealtime();otaStarted=m==1?started:0;connected=0;verifyAttempts=0;offset=0;transferStarted=0;transferFinished=0;initialOffset=0;setStats("");setProgress(0);logs.setLength(0);setStatus("Łączenie");
  controls();
  log("START "+(m==1?"OTA":"READ")+" "+mac+(image==null?"":"\n"+image.report()));connect();
 }
 private void connect(){
  if(!running)return;notifyIndex=0;mtu=23;service=null;writing=false;pendingResponse=null;stage="CONNECT";
  try{
   BluetoothAdapter a=context.getSystemService(BluetoothManager.class).getAdapter();
   if(a==null||!a.isEnabled())throw new IllegalStateException("Bluetooth wyłączony");
   active=a.getRemoteDevice(mac).connectGatt(context,false,callback,BluetoothDevice.TRANSPORT_LE);
   if(active==null)throw new IllegalStateException("connectGatt null");
   watch("CONNECT",20000);
  }catch(Exception e){fail("connect: "+e);}
 }
 private void closeGatt(){BluetoothGatt g=active;active=null;writing=false;pendingResponse=null;watchId++;if(g!=null){try{g.disconnect();g.close();}catch(Exception ignored){}}}
 private void stop(String why){if(keepProbeConnection&&mode==0)capabilityAddress="";epoch++;closeGatt();if(session!=null&&transferStarted!=0){if(transferFinished==0)transferFinished=SystemClock.elapsedRealtime();updateStats();appendStats("\nCzas całej operacji: "+duration((SystemClock.elapsedRealtime()-(otaStarted==0?started:otaStarted))/1000));}running=false;stage="IDLE";key=null;session=null;restoreRadio();log(why);controls();}
 private void fail(String why){if(!running)return;log("FAIL "+stage+": "+why);if(mode==2){retryVerify();return;}if(awaitingConfirmation())setStatus("Sesja BLE zakończona: "+why+". Ponów sprawdzanie.");else setStatus("Zatrzymano: "+why);stop("Nie wysłano dalszych poleceń. Sprawdź wersję przed kolejną próbą.");}
 private void watch(String expected,long ms){int t=++watchId,e=epoch;ui.postDelayed(()->{if(running&&e==epoch&&t==watchId&&stage.equals(expected))fail(expected.equals("READY")?"upłynął czas na potwierdzenie (120 s)":"timeout "+expected);},ms);}
 private void later(Runnable r,long ms){int e=epoch;ui.postDelayed(()->{if(running&&e==epoch)r.run();},ms);}
 private final BluetoothGattCallback callback=new BluetoothGattCallback(){
  @Override public void onConnectionStateChange(BluetoothGatt g,int status,int state){ui.post(()->{
   if(g!=active||!running)return;log("STATE status="+status+" state="+state+" stage="+stage);
   if(state==BluetoothProfile.STATE_DISCONNECTED||status!=0){fail("BLE disconnect/status "+status);return;}
   if(state==BluetoothProfile.STATE_CONNECTED&&stage.equals("CONNECT")){
    connected=SystemClock.elapsedRealtime();stage="DISCOVER";if(priority)log("HIGH priority: "+g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH));
    if(!g.discoverServices())fail("discoverServices false");else watch(stage,10000);
   }
  });}
  @Override public void onServicesDiscovered(BluetoothGatt g,int status){ui.post(()->{
   if(g!=active||!stage.equals("DISCOVER"))return;
   if(status!=0){fail("discovery "+status);return;}service=g.getService(uuid("aaaa"));if(service==null){fail("Brak usługi BLE OTA AAAA");return;}
   for(BluetoothGattCharacteristic c:service.getCharacteristics())log("GATT "+c.getUuid()+" properties="+c.getProperties());
   stage="MTU";if(!g.requestMtu(517))fail("requestMtu false");else watch(stage,10000);
  });}
  @Override public void onMtuChanged(BluetoothGatt g,int value,int status){ui.post(()->{
   if(g!=active||!stage.equals("MTU"))return;if(status!=0){fail("MTU "+status);return;}
   mtu=value;log("MTU="+mtu);subscribe();
  });}
  @Override public void onDescriptorWrite(BluetoothGatt g,BluetoothGattDescriptor d,int status){ui.post(()->{
   if(g!=active||!stage.equals("NOTIFY")||notifyIndex>=notifyIds.length||!d.getCharacteristic().getUuid().equals(uuid(notifyIds[notifyIndex])))return;
   log("CCCD "+notifyIds[notifyIndex]+" status="+status);
   if(status!=0){fail("CCCD "+status);return;}notifyIndex++;subscribe();
  });}
  @Override public void onCharacteristicWrite(BluetoothGatt g,BluetoothGattCharacteristic c,int status){ui.post(()->{
   if(g!=active||!running||!writing||!c.getUuid().equals(uuid(pendingChar)))return;
   if(status!=0){fail("write status="+status);return;}writing=false;
   if(stage.equals("TRANSFER")){
    offset=lastStart+lastCount;int percent=(int)(100L*offset/session.bytes.length);setProgress(percent);
    setStatus("Wysłano "+offset+" / "+session.bytes.length+" B ("+percent+"%)");
    if(offset==session.bytes.length)transferFinished=SystemClock.elapsedRealtime();
    updateStats();
    if(offset==session.bytes.length){stage="FINAL_ACK";if(finalAck)sendFinish();else watch(stage,20000);}
    else later(()->{if(stage.equals("TRANSFER")&&!writing)sendBlock();},5);
   }else if(pendingResponse!=null){byte[] response=pendingResponse;pendingResponse=null;handleControl(response);}
  });}
  @Override public void onCharacteristicChanged(BluetoothGatt g,BluetoothGattCharacteristic c){byte[] b=c.getValue();if(b!=null)receive(g,c.getUuid(),b.clone());}
  @Override public void onCharacteristicChanged(BluetoothGatt g,BluetoothGattCharacteristic c,byte[] b){receive(g,c.getUuid(),b.clone());}
  @Override public void onReadRemoteRssi(BluetoothGatt g,int rssi,int status){ui.post(()->{if(g==active&&stage.equals("LISTEN"))log("RSSI="+rssi+" dBm status="+status);});}
 };
 private void subscribe(){
  if(!running||active==null)return;
  if(notifyIndex==notifyIds.length){
   if(mode==0&&readIndex==1){stage="LISTEN";watchId++;log("Tylko Notify");rssi();return;}
   write("VERSION","bba0",OtaProtocol.versionRequest(),true);return;
  }
  stage="NOTIFY";String id=notifyIds[notifyIndex];BluetoothGattCharacteristic c=service.getCharacteristic(uuid(id));
  if(c==null){fail("Brak charakterystyki BLE "+id.toUpperCase(Locale.US));return;}
  BluetoothGattDescriptor d=c.getDescriptor(uuid("2902"));if(d==null||!active.setCharacteristicNotification(c,true)){fail("Brak powiadomień BLE dla "+id.toUpperCase(Locale.US));return;}
  boolean ok;if(Build.VERSION.SDK_INT>=33)ok=active.writeDescriptor(d,BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)==BluetoothStatusCodes.SUCCESS;else{d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);ok=active.writeDescriptor(d);}
  if(!ok)fail("writeDescriptor false");else watch(stage,10000);
 }
 private String writeProblem(String id){
  BluetoothGattCharacteristic c=service==null?null:service.getCharacteristic(uuid(id));
  String label=id.toUpperCase(Locale.US);
  if(c==null)return "Brak charakterystyki BLE OTA "+label;
  if((c.getProperties()&BluetoothGattCharacteristic.PROPERTY_WRITE)==0)return "Brak Write Request dla "+label;
  return null;
 }
 private void write(String next,String id,byte[] b,boolean screen){
  if(!running||active==null||writing){fail("GATT busy");return;}
  BluetoothGattCharacteristic c=service.getCharacteristic(uuid(id));
  String problem=writeProblem(id);
  if(problem!=null){fail(problem);return;}
  if(b.length>mtu-3){fail("Za małe MTU dla "+id.toUpperCase(Locale.US));return;}
  stage=next;pendingChar=id;pendingResponse=null;writing=true;record("TX "+id+" len="+b.length+" "+OtaProtocol.hex(b),screen);
  try{
   boolean ok;if(Build.VERSION.SDK_INT>=33)ok=active.writeCharacteristic(c,b,BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)==BluetoothStatusCodes.SUCCESS;
   else{c.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);c.setValue(b);ok=active.writeCharacteristic(c);}
   if(!ok)fail("writeCharacteristic false");else watch(stage,15000);
  }catch(Exception e){fail("write: "+e);}
 }
 private void receive(BluetoothGatt g,UUID id,byte[] b){ui.post(()->{
  if(g!=active||!running)return;log("RX "+id+" "+OtaProtocol.hex(b));
  if(id.equals(uuid("bba1"))&&(stage.equals("VERSION")||stage.equals("CONFIRM")||stage.equals("FINISH"))){
   int expected=stage.equals("VERSION")?0x22:stage.equals("CONFIRM")?0x24:0x26;
   if(b.length<2||OtaProtocol.u16(b,0)!=expected)return;
   if(writing){pendingResponse=b;return;}handleControl(b);
  }else if(id.equals(uuid("bba3"))&&(stage.equals("TRANSFER")||stage.equals("FINAL_ACK"))){
   if(!OtaProtocol.valid(b,2,5)){fail("Nieprawidłowa odpowiedź transferu");return;}
   long ack=OtaProtocol.u32(b,4);int status=b[8]&255;
   if(status!=0){fail("Transfer status="+status+" offset="+ack+"; ręczna ponowna próba tylko tego samego obrazu");return;}
   if(ack>lastStart+lastCount){fail("Nieprawidłowy offset potwierdzenia "+ack);return;}
   if(lastStart+lastCount==session.bytes.length&&(ack==lastStart||ack==session.bytes.length)){finalAck=true;if(stage.equals("FINAL_ACK")&&!writing)sendFinish();}
  }
 });}
 private void handleControl(byte[] b){
  if(stage.equals("VERSION")){
   if(!OtaProtocol.valid(b,0x22,3)){fail("Nieprawidłowa odpowiedź wersji");return;}
   fwVersion=Arrays.copyOfRange(b,4,7);log("FW="+OtaProtocol.versionName(fwVersion));watchId++;
   detectedVersion=OtaProtocol.versionName(fwVersion);
   if(mode==0){
    List<String> problems=new ArrayList<>();
    if(!expectedVersion.equals(detectedVersion))problems.add("Zigbee: "+expectedVersion+", BLE: "+detectedVersion+" — różne wersje FW");
    for(String id:new String[]{"bba0","bba2"}){
     String problem=writeProblem(id);if(problem!=null)problems.add(problem);
    }
    if(problems.isEmpty()){
     capabilityAddress=mac;
     if(keepProbeConnection){
      stage="READY";setStatus("Interfejs BLE OTA zgodny — połączenie aktywne");
      log("READY: oczekiwanie na potwierdzenie w tej samej sesji GATT (120 s)");
      watch(stage,CONFIRMATION_TIMEOUT_MS);return;
     }
    }
    setStatus(problems.isEmpty()?"Interfejs BLE OTA zgodny":"Niezgodność BLE OTA: "+String.join("; ",problems));
    stop("Odczyt zakończony");return;
   }
   if(mode==2){
    if(OtaProtocol.compare(fwVersion,session.version)==0){setProgress(100);setStatus("SUKCES: FW "+session.label);context.getSharedPreferences("ble_ota_sessions",0).edit().remove("resume:"+mac).apply();verified=true;stop("OTA POTWIERDZONA: "+session.label);}
    else retryVerify();
    return;
   }
   if(OtaProtocol.compare(session.version,fwVersion)<=0){fail("Blokada downgrade lub tej samej wersji");return;}
   String installed=OtaProtocol.versionName(fwVersion);
   if(!installed.equals(expectedVersion)){fail("Niezweryfikowana wersja startowa "+installed);return;}
   if(mtu<23){fail("MTU zbyt małe");return;}
   String dataProblem=writeProblem("bba2");if(dataProblem!=null){fail(dataProblem);return;}
   random1=rng.nextInt(256);setStatus("Negocjacja OTA "+installed+" → "+session.label);
   write("CONFIRM","bba0",OtaProtocol.confirm(session.version,session.bytes.length,random1),true);
  }else if(stage.equals("CONFIRM")){
   if(!OtaProtocol.valid(b,0x24,10)){fail("Nieprawidłowa odpowiedź 0x24");return;}
   int status=b[4]&255;long max=OtaProtocol.u32(b,5),resume=OtaProtocol.u32(b,9);
   if(status!=0&&status!=1){fail("OTA confirm status="+status);return;}
   if(max<=10||max>65535||resume>session.bytes.length){fail("Nieprawidłowe parametry confirm");return;}
   chunk=(int)Math.min(Math.min(max,mtu-3L),244L)-10;
   if(chunk<=0){fail("Rozmiar danych bloku <=0");return;}
   String saved=context.getSharedPreferences("ble_ota_sessions",0).getString("resume:"+mac,"");
   if(status==1&&(!saved.equals(session.sha)||resume>=session.bytes.length)){fail("Wznowienie nieznanej/pełnej sesji zablokowane; nie wysyłam danych");return;}
   offset=status==0?0:(int)resume;
   initialOffset=offset;transferStarted=SystemClock.elapsedRealtime();transferFinished=0;
   if(!context.getSharedPreferences("ble_ota_sessions",0).edit().putString("resume:"+mac,session.sha).commit()){fail("Nie zapisano identyfikatora sesji");return;}
   key=OtaProtocol.sessionKey(random1,b[13]&255,session.version);finalAck=false;
   log("CONFIRM OK status="+status+" max="+max+" chunk="+chunk+" offset="+offset+" random1="+random1+" random2="+(b[13]&255));
   sendBlock();
  }else if(stage.equals("FINISH")){
   if(!OtaProtocol.valid(b,0x26,1)||b[4]!=0){fail("OTA finish odrzucone: "+OtaProtocol.hex(b));return;}
   log("FINISH zaakceptowane. Sprawdzam wersję po restarcie.");setStatus("Restart i weryfikacja FW. Krótko naciśnij przycisk czujnika, gdy się uruchomi.");mode=2;verifyAttempts=0;
   closeGatt();stage="REBOOT";later(()->{verifyAttempts++;connect();},8000);
  }
 }
 private void sendBlock(){
  if(!running||session==null||offset<0||offset>=session.bytes.length){fail("Nieprawidłowy offset transferu");return;}
  lastStart=offset;lastCount=Math.min(chunk,session.bytes.length-offset);
  byte[] frame=OtaProtocol.transfer(session.bytes,lastStart,lastCount,key);
  write("TRANSFER","bba2",frame,lastStart==0||lastStart+lastCount==session.bytes.length||((lastStart/chunk)%50==0));
 }
 private void sendFinish(){if(!finalAck||offset!=session.bytes.length){fail("Brak końcowego potwierdzenia transferu");return;}setStatus("Weryfikacja MD5 przez urządzenie");write("FINISH","bba0",OtaProtocol.finish(session),true);}
 private void retryVerify(){
  if(!running)return;closeGatt();stage="REBOOT";
  if(verifyAttempts>=6){setStatus("OTA zaakceptowana, wersja NIEZWERYFIKOWANA");stop("Brak potwierdzenia wersji po 6 próbach. Sprawdź Zigbee/BLE ręcznie. Bez ponownego flashowania.");return;}
  later(()->{verifyAttempts++;log("Weryfikacja FW próba "+verifyAttempts+"/6 — obudź czujnik krótkim naciśnięciem");connect();},5000);
 }
 private void rssi(){later(()->{if(!stage.equals("LISTEN")||active==null)return;try{active.readRemoteRssi();}catch(Exception ignored){}rssi();},5000);}
}
