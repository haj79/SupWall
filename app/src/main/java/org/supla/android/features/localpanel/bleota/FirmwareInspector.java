package org.supla.android.features.localpanel.bleota;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
public final class FirmwareInspector {
 private static int u16(byte[] b,int p){return (b[p]&255)|((b[p+1]&255)<<8);}
 private static long u32(byte[] b,int p){return (long)u16(b,p)|((long)u16(b,p+2)<<16);}
 private static String hash(String algorithm,byte[] b)throws Exception{
  StringBuilder s=new StringBuilder();for(byte v:MessageDigest.getInstance(algorithm).digest(b))s.append(String.format(Locale.US,"%02x",v&255));return s.toString();
 }
 public static String inspect(byte[] b)throws Exception{
  StringBuilder s=new StringBuilder("Rozmiar: "+b.length+" B\nMD5: "+hash("MD5",b)+"\nSHA-256: "+hash("SHA-256",b)+"\n");
  if(b.length<4||u32(b,0)!=0x0BEEF11EL)return s.append("Format: nieznany / surowy BIN. Zgodność BLE niepotwierdzona.").toString();
  s.append("Format: Zigbee OTA\n");
  if(b.length<56)return s.append("BŁĄD: niepełny nagłówek").toString();
  int h=u16(b,6),flags=u16(b,8);long total=u32(b,52);
  s.append(String.format(Locale.US,"Nagłówek: %d B, flags: 0x%04X\nManufacturer: 0x%04X\nImage Type: 0x%04X\nFile Version: 0x%08X\nDeklarowany rozmiar: %d B\n",h,flags,u16(b,10),u16(b,12),u32(b,14),total));
  if(h<56||h>b.length||total<h||total>b.length)return s.append("BŁĄD: nieprawidłowe długości kontenera").toString();
  int p=h;
  while(p+6<=total){
   int tag=u16(b,p);long length=u32(b,p+2);p+=6;
   if(length>total-p)return s.append("BŁĄD: blok wykracza poza kontener").toString();
   byte[] payload=Arrays.copyOfRange(b,p,p+(int)length);
   s.append(String.format(Locale.US,"Tag 0x%04X, offset %d, %d B\nMD5 bloku: %s\nSHA-256 bloku: %s\n",tag,p,length,hash("MD5",payload),hash("SHA-256",payload)));
   p+=(int)length;
  }
  if(p!=total)s.append("Nierozpoznane końcowe bajty kontenera: ").append(total-p).append("\n");
  if(total!=b.length)s.append("Dane poza deklarowanym kontenerem: ").append(b.length-total).append(" B\n");
  return s.append("File Version jest wartością surową; mapowanie zależy od producenta.\nZgodność BLE niepotwierdzona. Bez zapisu firmware.").toString();
 }
}
