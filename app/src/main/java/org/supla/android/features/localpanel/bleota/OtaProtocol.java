package org.supla.android.features.localpanel.bleota;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import java.util.zip.CRC32;

/** CoolKit OTA framing. Image format and device identity are validated independently. */
public final class OtaProtocol {
 public static final class Image {
  final byte[] bytes, md5, version;
  final String sha, label, source;
  Image(byte[] b, byte[] v, String s) {
   bytes=b;version=v;source=s;md5=digest("MD5",b);sha=hex(digest("SHA-256",b));label=versionName(v);
  }
  String report(){return "SONOFF | "+label+" | "+source+"\nBLE: "+bytes.length+" B\nMD5: "+hex(md5)+"\nSHA-256: "+sha;}
  /** Independent copies for optional file export; never mutate the transfer image. */
  public byte[] copyBleBytes(){return bytes.clone();}
  public byte[] copyZigbeeBytes(){return Arrays.copyOfRange(bytes,100,bytes.length);}
 }
 static byte[] digest(String name,byte[] b) {
  try{return MessageDigest.getInstance(name).digest(b);}catch(Exception e){throw new IllegalStateException(e);}
 }
 static String hex(byte[] b){char[] out=new char[b.length*2];String digits="0123456789abcdef";for(int i=0;i<b.length;i++){out[i*2]=digits.charAt((b[i]&255)>>>4);out[i*2+1]=digits.charAt(b[i]&15);}return new String(out);}
 static int u16(byte[] b,int at){return (b[at]&255)|((b[at+1]&255)<<8);}
 static long u32(byte[] b,int at){return (b[at]&255L)|((b[at+1]&255L)<<8)|((b[at+2]&255L)<<16)|((b[at+3]&255L)<<24);}
 static void require(boolean ok,String msg){if(!ok)throw new IllegalArgumentException(msg);}
 static String versionName(byte[] v){return (v[0]&255)+"."+(v[1]&255)+"."+(v[2]&255);}
 static int compare(byte[] a,byte[] b){for(int i=0;i<3;i++){int c=Integer.compare(a[i]&255,b[i]&255);if(c!=0)return c;}return 0;}
 static int crc(byte[] b,int start,int len){CRC32 c=new CRC32();c.update(b,start,len);return (int)c.getValue();}
 static byte[] wrap(byte[] ota,byte[] ver){
  byte[] h=new byte[100];h[0]=3;h[1]=1;
  byte[] v=versionName(ver).getBytes(StandardCharsets.US_ASCII);
  System.arraycopy(v,0,h,2,v.length);
  ByteBuffer be=ByteBuffer.wrap(h).order(ByteOrder.BIG_ENDIAN);
  be.putInt(20,crc(h,0,20));
  byte[] model="GENERAL_MODEL".getBytes(StandardCharsets.US_ASCII);
  System.arraycopy(model,0,h,24,model.length);System.arraycopy(v,0,h,56,v.length);
  h[75]=100;be.putInt(76,ota.length);be.putInt(80,crc(ota,0,ota.length));be.putInt(84,crc(h,24,60));
  byte[] out=Arrays.copyOf(h,100+ota.length);System.arraycopy(ota,0,out,100,ota.length);return out;
 }
 static void validateInner(byte[] ota,byte[] v,int manufacturer,int imageType){
  require(ota.length>=64 && u32(ota,0)==0x0BEEF11EL,"Nieprawidłowy nagłówek Zigbee OTA");
  require(u16(ota,6)==56 && u16(ota,8)==0,"Nieznany wariant nagłówka Zigbee");
  require(u16(ota,10)==manufacturer && u16(ota,12)==imageType,"Niezgodny Manufacturer/Image Type");
  require(u32(ota,14)==encodeVersion(v),"Niezgodna wersja Zigbee OTA");
  require(u32(ota,52)==ota.length && u16(ota,56)==0xF000 && u32(ota,58)==ota.length-64L,"Niezgodny rozmiar/tag OTA");
  require(u16(ota,4)==0x0100,"Nieznana wersja nagłówka Zigbee");
  // The final bytes belong to the vendor payload, not a constant Zigbee trailer.
 }
 // The observed SONOFF version encoding is 0xMMmp (e.g. 0x1004).
 // Do not guess other vendor version layouts.
 public static byte[] decodeVersion(long raw){
  require(raw>=0&&raw<=0xffffL,"Nieznane kodowanie wersji SONOFF");
  int major=(int)(raw>>>12),minor=(int)((raw>>>8)&15),patch=(int)(raw&255);
  require(major>0&&patch<=99,"Nieobsługiwane kodowanie wersji");
  return new byte[]{(byte)major,(byte)minor,(byte)patch};
 }
 static long encodeVersion(byte[] v){return ((v[0]&255L)<<12)|((v[1]&255L)<<8)|(v[2]&255L);}
 public static Image prepare(byte[] raw,int manufacturer,int imageType,long installed){
  require(raw.length>=64&&raw.length<=16*1024*1024,"Nieprawidłowy rozmiar firmware");
  boolean wrapped=u32(raw,0)!=0x0BEEF11EL;
  byte[] inner=wrapped?Arrays.copyOfRange(raw,Math.min(100,raw.length),raw.length):raw;
  require(inner.length>=64,"Brak obrazu Zigbee");
  byte[] v=decodeVersion(u32(inner,14));
  validateInner(inner,v,manufacturer,imageType);
  require(compare(v,decodeVersion(installed))>0,"Blokada downgrade lub tej samej wersji");
  byte[] image=wrap(inner,v);
  if(wrapped)require(Arrays.equals(raw,image),"Nieznany nagłówek BLE lub niezgodne CRC");
  return new Image(image,v,wrapped?"Oryginalny obraz BLE":"Konwersja Zigbee OTA → BLE");
 }
 /** Extract an intact CoolKit archive for storage only; installation still requires live identity. */
 public static byte[] extractZigbee(byte[] raw){
  require(raw.length>=164&&raw.length<=16*1024*1024&&raw[0]==3&&raw[1]==1,"Nieznany kontener BLE");
  byte[] inner=Arrays.copyOfRange(raw,100,raw.length);
  byte[] v=decodeVersion(u32(inner,14));
  require(u16(inner,10)==0x1286,"Nieznany producent obrazu BLE");
  validateInner(inner,v,0x1286,u16(inner,12));
  require(Arrays.equals(raw,wrap(inner,v)),"Nieznany nagłówek BLE lub niezgodne CRC");
  return inner;
 }
 public static String installedName(long installed){return versionName(decodeVersion(installed));}
 public static String targetName(byte[] raw,int manufacturer,int imageType,long installed){return prepare(raw,manufacturer,imageType,installed).label;}
 static ByteBuffer frame(int code,int payload){ByteBuffer b=ByteBuffer.allocate(4+payload).order(ByteOrder.LITTLE_ENDIAN);b.putShort((short)code).putShort((short)payload);return b;}
 static byte[] versionRequest(){return frame(0x21,1).put((byte)1).array();}
 static byte[] confirm(byte[] v,int size,int random){return frame(0x23,9).put((byte)1).put(v).putInt(size).put((byte)random).array();}
 static byte[] sessionKey(int r1,int r2,byte[] v){
  String input=String.format(Locale.US,"%02X%02X%02X%02X%02X",r1,r2,v[2]&255,v[1]&255,v[0]&255);
  return digest("MD5",input.getBytes(StandardCharsets.US_ASCII));
 }
 static byte[] transfer(byte[] image,int offset,int size,byte[] key){
  require(offset>=0 && size>0 && offset<=image.length-size && key.length==16,"Nieprawidłowy blok");
  int checksum=0;for(int i=0;i<size;i++)checksum+=image[offset+i]&255;
  ByteBuffer b=frame(1,6+size).put((byte)1).putInt(offset).put((byte)checksum);
  for(int i=0;i<size;i++)b.put((byte)(image[offset+i]^key[i%16]));return b.array();
 }
 static byte[] finish(Image image){return frame(0x25,20).put((byte)1).put(image.version).put(image.md5).array();}
 static boolean valid(byte[] b,int code,int payload){return b!=null&&b.length==payload+4&&u16(b,0)==code&&u16(b,2)==payload;}
 public static void selfTest(){
  byte[] key=sessionKey(140,211,new byte[]{1,0,5});
  require(hex(key).equals("bb1a2ba18eb3f74b7dba7d0f913d08f9"),"Self-test klucza");
  require(hex(confirm(new byte[]{1,0,4},208532,140)).equals("2300090001010004942e03008c"),"Self-test confirm");
  byte[] data=new byte[1654];for(int i=0;i<16;i++)data[1638+i]=(byte)i;
  require(hex(transfer(data,1638,16,key)).equals("01001600016606000078bb1b29a28ab6f14c75b377049d3006f6"),"Self-test transfer");
  require(hex(versionRequest()).equals("2100010001"),"Self-test version");
 }
 public static void main(String[] args) throws Exception {
  selfTest();
  System.out.println("OtaProtocol self-test OK");
 }
}
