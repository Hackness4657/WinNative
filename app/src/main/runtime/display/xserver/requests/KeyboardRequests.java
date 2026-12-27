package com.winlator.cmod.runtime.display.xserver.requests;

import static com.winlator.cmod.runtime.display.xserver.Keyboard.KEYSYMS_PER_KEYCODE;
import static com.winlator.cmod.runtime.display.xserver.XClientRequestHandler.RESPONSE_CODE_SUCCESS;

import com.winlator.cmod.runtime.display.connector.XInputStream;
import com.winlator.cmod.runtime.display.connector.XOutputStream;
import com.winlator.cmod.runtime.display.connector.XStreamLock;
import com.winlator.cmod.runtime.display.xserver.Keyboard;
import com.winlator.cmod.runtime.display.xserver.XClient;
import com.winlator.cmod.runtime.display.xserver.XKeycode;
import com.winlator.cmod.runtime.display.xserver.errors.XRequestError;
import java.io.IOException;

public abstract class KeyboardRequests {
  public static void getKeyboardMapping(
      XClient client, XInputStream inputStream, XOutputStream outputStream)
      throws IOException, XRequestError {
    int firstKeycode = inputStream.readUnsignedByte();
    int count = inputStream.readUnsignedByte();
    inputStream.skip(2);

    try (XStreamLock lock = outputStream.lock()) {
      int totalKeysyms = count * KEYSYMS_PER_KEYCODE;
      outputStream.writeByte(RESPONSE_CODE_SUCCESS);
      outputStream.writeByte(KEYSYMS_PER_KEYCODE);
      outputStream.writeShort(client.getSequenceNumber());
      outputStream.writeInt(totalKeysyms);
      outputStream.writePad(24);

      int start = (firstKeycode - Keyboard.MIN_KEYCODE) * KEYSYMS_PER_KEYCODE;
      int[] keysyms = client.xServer.keyboard.keysyms;
      for (int j = 0; j < totalKeysyms; j++) {
        int idx = start + j;
        outputStream.writeInt(idx >= 0 && idx < keysyms.length ? keysyms[idx] : 0);
      }
    }
    client.xServer.onKeyboardMappingRead(client);
  }

  public static void getModifierMapping(
      XClient client, XInputStream inputStream, XOutputStream outputStream)
      throws IOException, XRequestError {
    try (XStreamLock lock = outputStream.lock()) {
      final byte keycodesPerModifier = 2;
      outputStream.writeByte(RESPONSE_CODE_SUCCESS);
      outputStream.writeByte(keycodesPerModifier);
      outputStream.writeShort(client.getSequenceNumber());
      outputStream.writeInt(4); // 8 modifiers * 2 keycodes = 16 bytes = 4 words
      outputStream.writePad(24);
      // Shift
      outputStream.writeByte(XKeycode.KEY_SHIFT_L.id);
      outputStream.writeByte(XKeycode.KEY_SHIFT_R.id);
      // Lock (Caps Lock)
      outputStream.writeByte(XKeycode.KEY_CAPS_LOCK.id);
      outputStream.writeByte((byte) 0);
      // Control
      outputStream.writeByte(XKeycode.KEY_CTRL_L.id);
      outputStream.writeByte(XKeycode.KEY_CTRL_R.id);
      // Mod1 (Alt)
      outputStream.writeByte(XKeycode.KEY_ALT_L.id);
      outputStream.writeByte(XKeycode.KEY_ALT_R.id);
      // Mod2 (Num Lock)
      outputStream.writeByte(XKeycode.KEY_NUM_LOCK.id);
      outputStream.writeByte((byte) 0);
      // Mod3, Mod4, Mod5
      outputStream.writePad(6);
    }
  }
}
