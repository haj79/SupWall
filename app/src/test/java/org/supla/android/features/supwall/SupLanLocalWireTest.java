package org.supla.android.features.supwall;

// SPDX-License-Identifier: GPL-2.0-or-later
// Vectors: SUPLA/supla-device 7431ae41,
// extras/test/SupLanProductionTests/suplan_vectors_tests.cpp.

import static org.junit.Assert.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.Test;

public class SupLanLocalWireTest {
  private static byte[] hex(String s) {
    byte[] result = new byte[s.length() / 2];
    for (int i = 0; i < result.length; i++) result[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
    return result;
  }

  @Test public void officialVectorsAndReplay() throws Exception {
    byte[] context = SupLanLocalWire.context(1001, 1002, 1, 1);
    assertArrayEquals(hex("01000000000000000001000003e901000003ea0000000100000001"), context);
    byte[] key = hex("615620310e8a6abbf50536fdcb665e96341e88814a5fcee5474636357ca7e985");
    byte[] nonce = hex("000102030405060708090a0b0c0d0e0f");
    try (SupLanLocalWire.Peer peer = new SupLanLocalWire.Peer(context, key)) {
      assertArrayEquals(hex("010146521d2f6e26c5015da7c5748b606850000102030405060708090a0b0c0d0e0f8b1dd4da9c29ffe4d0a1c6c1895a4eb1"),
          peer.locate(nonce));
      assertTrue(peer.validLocateReply(hex("0102000102030405060708090a0b0c0d0e0ffed3613442b3459351ef93febcfa9c4b"), nonce));
      byte[] init = peer.init(nonce, 29);
      assertArrayEquals(hex("010346521d2f6e26c5015da7c5748b606850000102030405060708090a0b0c0d0e0f1d040000000000a3cc88271c9a3d94afeba2db8f8ed286"), init);
      byte[] accept = hex("010446521d2f6e26c5015da7c5748b606850101112131415161718191a1b1c1d1e1f01020304050607081d0400000000008534c7c2750f4a5177d20469a5004dea");
      try (SupLanLocalWire.Session session = peer.session(key, init, accept)) {
        assertArrayEquals(hex("f207633a8d05799b28b0c734e138ccfa"), session.txKey);
        assertArrayEquals(hex("7933a4a94ddd66a9"), session.txPrefix);
        assertArrayEquals(hex("06a16e7e5fdfa15373b0726712d8a580"), session.rxKey);
        assertArrayEquals(hex("84066b7bfba10814"), session.rxPrefix);
        assertArrayEquals(hex("000105010203040506070800000000000b70c4e8905f277bee703c2e6c7c6d4affa2a64940b79a7e5779774f"),
            session.read(50001, 0));
        byte[] ack = hex("0200000001000000000003");
        byte[] frame = SupLanLocalWire.seal(session.id, 0, session.rxKey, session.rxPrefix, ack);
        byte[] datagram = new byte[frame.length + 1];
        System.arraycopy(frame, 0, datagram, 1, frame.length);
        byte[] forged = datagram.clone();
        forged[forged.length - 1] ^= 1;
        assertNull(session.receive(forged));
        assertArrayEquals(ack, session.receive(datagram));
        assertNull(session.receive(datagram));
        assertEquals(3, SupLanLocalWire.ack(ack, 0));
        // Independent AES-CCM vector for a multi-block native channel snapshot.
        byte[] response = hex("000105010203040506070800000001002f39cf98433f309a3028c3c56a677aac6c5f949adcbf46b44f1e1508a1ebfc41fb60bcc0f23528c0ec8db77091c4bdb9e0e1fe39190181409a048a4ec722244a");
        byte[] stateApp = session.receive(response);
        assertNotNull(stateApp);
        assertEquals(45, SupLanLocalWire.state(stateApp, 50001, 2900)[26]);

      }
      accept[64] ^= 1;
      assertFalse(peer.validAccept(init, accept));
    }
  }

  @Test public void nativeShadingActionsMatchIndependentCcmVectors() throws Exception {
    // Separate sessions deliberately reuse the fixed test session ID/key only
    // for golden-vector comparison; production sends each sequence once.
    SupLanLocalWire.ShadingAction[] actions = {
        SupLanLocalWire.ShadingAction.OPEN, SupLanLocalWire.ShadingAction.CLOSE,
        SupLanLocalWire.ShadingAction.STOP, SupLanLocalWire.ShadingAction.POSITION
    };
    String[] plaintext = {
        "020000000901010000c3510000002800",
        "020000000901010000c3510000001e00",
        "020000000901010000c3510000006400",
        "020000000901010000c35100000033102d00ff00000000000000000000000000"
    };
    String[] encrypted = {
        "0001050102030405060708000000030010689686b2bb33f5ffaafd20e37ca248b3da6d77044c6e1096dccb744263a9642a",
        "0001050102030405060708000000030010689686b2bb33f5ffaafd20e37ca27eb318c99d0b519aef9d19723ac049c1f6b9",
        "0001050102030405060708000000030010689686b2bb33f5ffaafd20e37ca204b35d4a02935c86ecb20adb571d88534a08",
        "0001050102030405060708000000030020689686b2bb33f5ffaafd20e37ca253a365de268e7ef53fb8e5ff55834f89b29ed4de7e958aa0e945bfeed2edd4013d63"
    };
    for (int i = 0; i < actions.length; i++) {
      int pos = i == 3 ? 45 : -1;
      assertArrayEquals(hex(plaintext[i]), SupLanLocalWire.shadingApplication(50001, actions[i], pos));
      try (SupLanLocalWire.Session session = new SupLanLocalWire.Session(0x0102030405060708L,
          hex("f207633a8d05799b28b0c734e138ccfa"), hex("7933a4a94ddd66a9"), new byte[16], new byte[8])) {
        assertArrayEquals(hex(encrypted[i]), session.shading(50001, 3, actions[i], pos));
      }
    }
    assertEquals(3, SupLanLocalWire.controlAck(hex("0200000001000000000303"), 3));
    assertEquals(-1, SupLanLocalWire.controlAck(hex("0200000001000000000003"), 3));
    assertEquals(24, SupLanLocalWire.controlAck(hex("0200000001000000000318"), 3));
  }

  @Test(expected = IllegalArgumentException.class)
  public void rejectsOutOfRangePosition() {
    SupLanLocalWire.shadingApplication(50001, SupLanLocalWire.ShadingAction.POSITION, 101);
  }

  @Test public void monitoringRejectsAckFromEarlierReadCycle() {
    byte[] firstRead = hex("0200000001000000000003");
    byte[] nextRead = hex("0200000001000000000303");
    assertEquals(3, SupLanLocalWire.ack(firstRead, 0, 2));
    assertEquals(-1, SupLanLocalWire.ack(firstRead, 3, 5));
    assertEquals(3, SupLanLocalWire.ack(nextRead, 3, 5));
    assertEquals(-1, SupLanLocalWire.ack(nextRead, 6, 8));
  }

  @Test public void acceptsOnlyMatchingChannelAndType() {
    byte[] state = new byte[36];
    state[0] = (byte) 255;
    ByteBuffer.wrap(state).order(ByteOrder.LITTLE_ENDIAN).putInt(1, 2900);
    state[26] = 45;
    byte[] app = ByteBuffer.allocate(47).put((byte) 2).putInt(6).put((byte) 0)
        .put((byte) 1).putInt(50001).put(state).array();
    assertArrayEquals(state, SupLanLocalWire.state(app, 50001, 2900));
    assertNull(SupLanLocalWire.state(app, 50002, 2900));
    assertNull(SupLanLocalWire.state(app, 50001, 123));
    app[11] = 0;
    assertNull(SupLanLocalWire.state(app, 50001, 2900));
  }
}
