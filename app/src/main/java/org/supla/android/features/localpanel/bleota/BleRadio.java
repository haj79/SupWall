package org.supla.android.features.localpanel.bleota;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothAdapter;
import android.content.Context;
import android.util.Log;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/** Serializes toolbar switches and temporary BLE OTA radio ownership. */
public final class BleRadio {
 private static final ExecutorService worker=Executors.newSingleThreadExecutor();
 private static volatile Object owner;
 private static volatile boolean switching;
 private static boolean restoreOff;
 private BleRadio(){}
 public static void execute(Runnable job){worker.execute(job);}
 public static boolean busy(){return owner!=null||switching;}
 public static boolean enabled(Context context){
  try{BluetoothManager m=context.getSystemService(BluetoothManager.class);BluetoothAdapter a=m==null?null:m.getAdapter();return a!=null&&a.isEnabled();}
  catch(SecurityException e){return false;}
 }
 private static boolean set(Context c,boolean on){
  if(enabled(c)==on)return true;
  try{
   Process p=new ProcessBuilder("su","0","cmd","bluetooth_manager",on?"enable":"disable").redirectErrorStream(true).start();
   if(!p.waitFor(8,TimeUnit.SECONDS)){p.destroyForcibly();return false;}
   if(p.exitValue()!=0)return false;
   for(int i=0;i<30;i++){if(enabled(c)==on)return true;Thread.sleep(200);}
  }catch(Exception e){Log.w("SuplaBleRadio","Bluetooth switch failed",e);}
  return enabled(c)==on;
 }
 /** Mutating methods run on the single worker. */
 public static boolean toggle(Context c){
  if(owner!=null)return false;
  switching=true;
  try{return set(c,!enabled(c));}finally{switching=false;}
 }
 public static boolean acquire(Context c,Object token){
  if(owner!=null&&owner!=token)return false;
  if(owner==null){owner=token;restoreOff=!enabled(c);}
  return set(c,true);
 }
 public static boolean release(Context c,Object token){
  if(owner!=token)return true;
  try{return !restoreOff||set(c,false);}
  finally{restoreOff=false;owner=null;}
 }
}
