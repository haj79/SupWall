package org.supla.android.features.supwall;

// SPDX-License-Identifier: GPL-2.0-or-later
// SupLAN v1 wire protocol, interoperable with SUPLA/supla-device 7431ae41.
// All lengths, labels and network ordering follow suplan_{crypto,session,data,fragment}.
// The fixed-profile CCM construction uses the platform AES block primitive
// (RFC 3610 / NIST SP 800-38C); no provider-specific CCM or new APK dependency.

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public final class SupLanLocalWire {
  private SupLanLocalWire() {}

  static byte[] context(int source, int destination, int epoch, long generation) {
    return ByteBuffer.allocate(27).put((byte) 1).putLong(0).put((byte) 1)
        .putInt(source).put((byte) 1).putInt(destination).putInt(epoch)
        .putInt((int) generation).array();
  }

  private static byte[] ascii(String s) { return s.getBytes(StandardCharsets.US_ASCII); }
  private static byte[] concat(byte[]... parts) {
    int length = 0;
    for (byte[] part : parts) length += part.length;
    ByteBuffer b = ByteBuffer.allocate(length);
    for (byte[] part : parts) b.put(part);
    return b.array();
  }
  private static byte[] sha(byte[] b) throws GeneralSecurityException {
    return MessageDigest.getInstance("SHA-256").digest(b);
  }
  private static byte[] hmac(byte[] key, byte[] input) throws GeneralSecurityException {
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(key, "HmacSHA256"));
    return mac.doFinal(input);
  }
  // All SupLAN v1 expansions here are <= one SHA-256 output block.
  private static byte[] expand(byte[] prk, String label, byte[] context, int length)
      throws GeneralSecurityException {
    byte[] block = hmac(prk, concat(ascii("SupLAN/v1/" + label), context, new byte[]{1}));
    try { return Arrays.copyOf(block, length); }
    finally { Arrays.fill(block, (byte) 0); }
  }
  private static byte[] mac16(byte[] key, byte[] data) throws GeneralSecurityException {
    byte[] full = hmac(key, data);
    try { return Arrays.copyOf(full, 16); }
    finally { Arrays.fill(full, (byte) 0); }
  }
  static final class Peer implements AutoCloseable {
    final byte[] hash, locator, locateKey, initKey, acceptKey;
    Peer(byte[] context, byte[] key) throws GeneralSecurityException {
      if (context.length != 27 || key.length != 32) throw new IllegalArgumentException();
      hash = sha(context);
      byte[] prk = hmac(hash, key);
      try {
        locator = mac16(key, concat(ascii("SupLAN/v1/peer-locator"), hash));
        locateKey = expand(prk, "locate-mac", new byte[0], 32);
        initKey = expand(prk, "session-init-mac", new byte[0], 32);
        acceptKey = expand(prk, "session-accept-mac", new byte[0], 32);
      } finally { Arrays.fill(prk, (byte) 0); }
    }
    byte[] locate(byte[] nonce) throws GeneralSecurityException {
      if (nonce.length != 16) throw new IllegalArgumentException();
      byte[] body = concat(new byte[]{1, 1}, locator, nonce);
      return concat(body, mac16(locateKey, concat(ascii("SupLAN/v1/locate-query"), body)));
    }
    boolean validLocateReply(byte[] frame, byte[] nonce) throws GeneralSecurityException {
      byte[] body = concat(new byte[]{1, 2}, nonce);
      return MessageDigest.isEqual(frame,
          concat(body, mac16(locateKey, concat(ascii("SupLAN/v1/locate-reply"), body))));
    }
    byte[] init(byte[] nonce, int version) throws GeneralSecurityException {
      if (nonce.length != 16 || version < 16 || version > 30) throw new IllegalArgumentException();
      byte[] prefix = ByteBuffer.allocate(41).put((byte) 1).put((byte) 3)
          .put(locator).put(nonce).put((byte) version).putShort((short) 1024).putInt(0).array();
      return concat(prefix, mac16(initKey, prefix));
    }
    boolean validAccept(byte[] init, byte[] frame) throws GeneralSecurityException {
      return init.length == 57 && frame.length == 65 && frame[0] == 1 && frame[1] == 4
          && MessageDigest.isEqual(locator, Arrays.copyOfRange(frame, 2, 18))
          && ByteBuffer.wrap(frame).getLong(34) != 0
          && (frame[42] & 255) >= 16 && (frame[42] & 255) <= (init[34] & 255)
          && (ByteBuffer.wrap(frame).getShort(43) & 65535) >= 1024
          && ByteBuffer.wrap(frame).getInt(45) == 0
          && MessageDigest.isEqual(Arrays.copyOfRange(frame, 49, 65),
              mac16(acceptKey, concat(init, Arrays.copyOf(frame, 49))));
    }
    Session session(byte[] key, byte[] init, byte[] accept) throws GeneralSecurityException {
      if (!validAccept(init, accept)) throw new GeneralSecurityException("Invalid SESSION_ACCEPT");
      long id = ByteBuffer.wrap(accept).getLong(34);
      byte[] prk = hmac(concat(Arrays.copyOfRange(init, 18, 34),
          Arrays.copyOfRange(accept, 18, 34)), key);
      try {
        byte[] ctx = concat(hash, sha(concat(init, accept)), ByteBuffer.allocate(8).putLong(id).array());
        return new Session(id, expand(prk, "i2r/traffic-key", ctx, 16),
            expand(prk, "i2r/nonce-prefix", ctx, 8),
            expand(prk, "r2i/traffic-key", ctx, 16), expand(prk, "r2i/nonce-prefix", ctx, 8));
      } finally { Arrays.fill(prk, (byte) 0); }
    }
    @Override public void close() {
      for (byte[] k : new byte[][]{hash, locator, locateKey, initKey, acceptKey}) Arrays.fill(k, (byte) 0);
    }
  }

  // Native action type 9 avoids legacy ChannelNewValue timing fields:
  // a local command must not modify the device's motor travel calibration.
  public enum ShadingAction {
    OPEN(40), CLOSE(30), STOP(100), POSITION(51);
    final int id;
    ShadingAction(int id) { this.id = id; }
  }

  static final class Session implements AutoCloseable {
    final long id;
    final byte[] txKey, txPrefix, rxKey, rxPrefix;
    private long highest = -1, bitmap = 0;
    Session(long id, byte[] txKey, byte[] txPrefix, byte[] rxKey, byte[] rxPrefix) {
      this.id = id; this.txKey = txKey; this.txPrefix = txPrefix;
      this.rxKey = rxKey; this.rxPrefix = rxPrefix;
    }

    // A native READ requests the authenticated current channel snapshot.
    byte[] read(int channelId, int sequence) throws GeneralSecurityException {
      if (channelId <= 0 || sequence < 0) throw new IllegalArgumentException();
      byte[] app = ByteBuffer.allocate(11).put((byte) 2).putInt(3).put((byte) 1)
          .put((byte) 1).putInt(channelId).array();
      return concat(new byte[]{0}, seal(id, sequence, txKey, txPrefix, app));
    }
    byte[] shading(int channelId, int sequence, ShadingAction action, int position)
        throws GeneralSecurityException {
      if (sequence < 0) throw new IllegalArgumentException();
      return concat(new byte[]{0}, seal(id, sequence, txKey, txPrefix, shadingApplication(channelId, action, position)));
    }

    byte[] receive(byte[] datagram) throws GeneralSecurityException {
      // READ ACK and 36-byte STATE always fit in a FULL datagram (< 250 bytes).
      if (datagram.length < 39 || datagram.length > 250 || datagram[0] != 0) return null;
      byte[] f = Arrays.copyOfRange(datagram, 1, datagram.length);
      ByteBuffer b = ByteBuffer.wrap(f);
      if (f[0] != 1 || f[1] != 5 || b.getLong(2) != id) return null;
      long seq = Integer.toUnsignedLong(b.getInt(10));
      int length = b.getShort(14) & 65535;
      if (length < 6 || f.length != 32 + length) return null;
      long distance = highest - seq;
      if (distance >= 64 || (distance >= 0 && (bitmap & (1L << distance)) != 0)) return null;
      byte[] header = Arrays.copyOf(f, 16);
      byte[] nonce = concat(rxPrefix, Arrays.copyOfRange(f, 10, 14));
      byte[] plain = ccmOpen(rxKey, nonce, header, Arrays.copyOfRange(f, 16, f.length));
      if (plain == null) return null;
      if (seq > highest) {
        long delta = seq - highest;
        bitmap = delta >= 64 ? 1 : (bitmap << delta) | 1;
        highest = seq;
      } else bitmap |= 1L << distance;
      return plain;
    }
    @Override public void close() {
      for (byte[] k : new byte[][]{txKey, txPrefix, rxKey, rxPrefix}) Arrays.fill(k, (byte) 0);
    }
  }

  static byte[] seal(long id, int seq, byte[] key, byte[] prefix, byte[] app)
      throws GeneralSecurityException {
    byte[] header = ByteBuffer.allocate(16).put((byte) 1).put((byte) 5)
        .putLong(id).putInt(seq).putShort((short) app.length).array();
    return concat(header, ccmSeal(key, concat(prefix, Arrays.copyOfRange(header, 10, 14)), header, app));
  }

  static byte[] shadingApplication(int channelId, ShadingAction action, int position) {
    if (channelId <= 0 || action == null ||
        (action == ShadingAction.POSITION ? position < 0 || position > 100 : position != -1))
      throw new IllegalArgumentException("Invalid shading command");
    // TAction_ShadingSystem_Parameters: absolute closing percentage, flags=0,
    // tilt=-1 (unchanged), thirteen reserved zero bytes.
    byte[] parameters = action == ShadingAction.POSITION
        ? ByteBuffer.allocate(16).put((byte) position).put((byte) 0).put((byte) -1).array()
        : new byte[0];
    return ByteBuffer.allocate(16 + parameters.length)
        .put((byte) 2).putInt(9).put((byte) 1).put((byte) 1).putInt(channelId)
        .putInt(action.id).put((byte) parameters.length).put(parameters).array();
  }

  /** Exact ACK sequence for CONTROL; not an ACK from an earlier READ. */
  static int controlAck(byte[] app, int sequence) {
    if (app.length != 11 || app[0] != 2 || app[5] != 0) return -1;
    ByteBuffer b = ByteBuffer.wrap(app);
    return b.getInt(1) == 1 && b.getInt(6) == sequence ? app[10] & 255 : -1;
  }

  /** ACK result for an issued READ (3 = success); -1 for other application data. */
  static int ack(byte[] app, int maxSequence) {
    return ack(app, 0, maxSequence);
  }
  static int ack(byte[] app, int minSequence, int maxSequence) {
    if (app.length != 11 || app[0] != 2 || app[5] != 0) return -1;
    ByteBuffer b = ByteBuffer.wrap(app);
    int sequence = b.getInt(6);
    return b.getInt(1) == 1 && sequence >= minSequence && sequence <= maxSequence ? app[10] & 255 : -1;
  }
  /** Native STATE, a packed TDS_SuplaDeviceChannel_E (LE) after resource ID (BE). */
  static byte[] state(byte[] app, int channelId, int expectedType) {
    if (app.length != 47 || app[0] != 2 || app[5] != 0 || app[6] != 1 || app[11] != (byte) 255) return null;
    ByteBuffer b = ByteBuffer.wrap(app);
    if (b.getInt(1) != 6 || b.getInt(7) != channelId) return null;
    byte[] snapshot = Arrays.copyOfRange(app, 11, 47);
    return ByteBuffer.wrap(snapshot).order(ByteOrder.LITTLE_ENDIAN).getInt(1) == expectedType ? snapshot : null;
  }

  // CCM parameters fixed by SupLAN v1: AES-128, nonce=12, tag=16, AAD=16,
  // L=3. Short, bounded messages only; authenticate before returning plaintext.
  private static Cipher aes(byte[] key) throws GeneralSecurityException {
    Cipher cipher = Cipher.getInstance("AES/ECB/NoPadding");
    cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
    return cipher;
  }
  private static void validate(byte[] key, byte[] nonce, byte[] aad, int len) {
    if (key.length != 16 || nonce.length != 12 || aad.length != 16 || len < 0 || len > 992)
      throw new IllegalArgumentException("Invalid CCM parameters");
  }
  private static byte[] counter(byte[] nonce, int count) {
    byte[] b = new byte[16];
    b[0] = 2;
    System.arraycopy(nonce, 0, b, 1, 12);
    b[13] = (byte) (count >>> 16); b[14] = (byte) (count >>> 8); b[15] = (byte) count;
    return b;
  }
  private static byte[] xor(byte[] a, byte[] b) {
    byte[] result = a.clone();
    for (int i = 0; i < result.length; i++) result[i] ^= b[i];
    return result;
  }
  private static byte[] tag(Cipher aes, byte[] nonce, byte[] aad, byte[] plain)
      throws GeneralSecurityException {
    byte[] b0 = counter(nonce, plain.length);
    b0[0] = 0x7a; // Adata=1, M=16, L=3.
    byte[] x = aes.doFinal(b0);
    byte[] encodedAad = new byte[32];
    encodedAad[1] = 16;
    System.arraycopy(aad, 0, encodedAad, 2, 16);
    for (int i = 0; i < encodedAad.length; i += 16)
      x = aes.doFinal(xor(x, Arrays.copyOfRange(encodedAad, i, i + 16)));
    for (int i = 0; i < plain.length; i += 16)
      x = aes.doFinal(xor(x, Arrays.copyOfRange(plain, i, i + 16)));
    return xor(x, aes.doFinal(counter(nonce, 0)));
  }
  private static byte[] crypt(Cipher aes, byte[] nonce, byte[] input) throws GeneralSecurityException {
    byte[] output = new byte[input.length];
    for (int i = 0; i < input.length; i += 16) {
      byte[] stream = aes.doFinal(counter(nonce, i / 16 + 1));
      for (int j = 0; j < Math.min(16, input.length - i); j++) output[i + j] = (byte) (input[i + j] ^ stream[j]);
      Arrays.fill(stream, (byte) 0);
    }
    return output;
  }
  private static byte[] ccmSeal(byte[] key, byte[] nonce, byte[] aad, byte[] plain)
      throws GeneralSecurityException {
    validate(key, nonce, aad, plain.length);
    Cipher cipher = aes(key);
    return concat(crypt(cipher, nonce, plain), tag(cipher, nonce, aad, plain));
  }
  private static byte[] ccmOpen(byte[] key, byte[] nonce, byte[] aad, byte[] encrypted)
      throws GeneralSecurityException {
    int size = encrypted.length - 16;
    validate(key, nonce, aad, size);
    Cipher cipher = aes(key);
    byte[] plain = crypt(cipher, nonce, Arrays.copyOf(encrypted, size));
    if (MessageDigest.isEqual(tag(cipher, nonce, aad, plain),
        Arrays.copyOfRange(encrypted, size, encrypted.length))) return plain;
    Arrays.fill(plain, (byte) 0);
    return null;
  }
}
