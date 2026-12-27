package com.winlator.cmod.runtime.display.xserver;

import android.util.SparseArray;
import com.winlator.cmod.runtime.display.xserver.events.SelectionClear;
import com.winlator.cmod.runtime.display.xserver.events.SelectionNotify;
import com.winlator.cmod.runtime.display.xserver.events.SelectionRequest;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

public class SelectionManager implements XResourceManager.OnResourceLifecycleListener {
  private final SparseArray<Selection> selections = new SparseArray<>();
  private volatile String hostClipboardText = "";

  public SelectionManager(WindowManager windowManager) {
    windowManager.addOnResourceLifecycleListener(this);
  }

  public static class Selection {
    public Window owner;
    private XClient client;
  }

  public void setSelection(int atom, Window owner, XClient client, int timestamp) {
    Selection selection = getSelection(atom);
    if (selection.owner != null
        && selection.client != null
        && (owner == null || selection.client != client)) {
      try {
        selection.client.sendEvent(new SelectionClear(timestamp, selection.owner, atom));
      } catch (Throwable ignored) {
      }
    }
    selection.owner = owner;
    selection.client = owner != null ? client : null;
  }

  public void setHostClipboardText(String text, Window hostOwnerWindow) {
    hostClipboardText = text != null ? text : "";
    if (hostOwnerWindow == null) return;
    int clipboardAtom = Atom.internAtom("CLIPBOARD");
    setSelection(clipboardAtom, hostOwnerWindow, null, (int) System.currentTimeMillis());
  }

  public String getHostClipboardText() {
    return hostClipboardText;
  }

  public void convertSelection(
      XClient requestorClient,
      Window requestor,
      int selectionAtom,
      int targetAtom,
      int propertyAtom,
      int timestamp) {
    Selection selection = getSelection(selectionAtom);
    if (selection.owner == null) {
      if (requestorClient != null) {
        requestorClient.sendEvent(
            new SelectionNotify(timestamp, requestor, selectionAtom, targetAtom, 0));
      }
      return;
    }

    if (selection.client == null) {
      int destProperty = propertyAtom != 0 ? propertyAtom : targetAtom;
      int resultProperty = writeHostClipboardProperty(requestor, targetAtom, destProperty);
      if (requestorClient != null) {
        requestorClient.sendEvent(
            new SelectionNotify(timestamp, requestor, selectionAtom, targetAtom, resultProperty));
      }
      return;
    }

    try {
      selection.client.sendEvent(
          new SelectionRequest(
              timestamp, selection.owner, requestor, selectionAtom, targetAtom, propertyAtom));
    } catch (Throwable ignored) {
      if (requestorClient != null) {
        requestorClient.sendEvent(
            new SelectionNotify(timestamp, requestor, selectionAtom, targetAtom, 0));
      }
    }
  }

  private int writeHostClipboardProperty(Window requestor, int targetAtom, int destProperty) {
    String targetName = Atom.isValid(targetAtom) ? Atom.getName(targetAtom) : null;
    if (targetName == null) {
      return 0;
    }
    if ("TARGETS".equals(targetName)) {
      int[] targets =
          new int[] {
            Atom.internAtom("TARGETS"),
            Atom.internAtom("UTF8_STRING"),
            Atom.internAtom("TEXT"),
            Atom.getId("STRING"),
            Atom.internAtom("text/plain;charset=utf-8"),
            Atom.internAtom("text/plain"),
          };
      ByteBuffer buf = ByteBuffer.allocate(targets.length * 4).order(ByteOrder.LITTLE_ENDIAN);
      for (int atom : targets) {
        buf.putInt(atom);
      }
      requestor.modifyProperty(
          destProperty,
          Atom.getId("ATOM"),
          Property.Format.INT_ARRAY,
          Property.Mode.REPLACE,
          buf.array());
      return destProperty;
    }

    if ("UTF8_STRING".equals(targetName)
        || "TEXT".equals(targetName)
        || "text/plain;charset=utf-8".equals(targetName)
        || "text/plain".equals(targetName)) {
      byte[] utf8 = hostClipboardText.getBytes(StandardCharsets.UTF_8);
      requestor.modifyProperty(
          destProperty,
          targetAtom,
          Property.Format.BYTE_ARRAY,
          Property.Mode.REPLACE,
          utf8);
      return destProperty;
    }

    if ("STRING".equals(targetName)) {
      byte[] latin1 = hostClipboardText.getBytes(StandardCharsets.ISO_8859_1);
      requestor.modifyProperty(
          destProperty,
          targetAtom,
          Property.Format.BYTE_ARRAY,
          Property.Mode.REPLACE,
          latin1);
      return destProperty;
    }

    return 0;
  }

  public Selection getSelection(int atom) {
    Selection selection = selections.get(atom);
    if (selection != null) return selection;
    selection = new Selection();
    selections.put(atom, selection);
    return selection;
  }

  @Override
  public void onFreeResource(XResource resource) {
    for (int i = 0; i < selections.size(); i++) {
      Selection selection = selections.valueAt(i);
      if (selection.owner == resource) {
        selection.owner = null;
        selection.client = null;
      }
    }
  }
}
