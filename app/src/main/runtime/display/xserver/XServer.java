package com.winlator.cmod.runtime.display.xserver;

import android.util.Log;
import android.util.SparseArray;
import com.winlator.cmod.shared.math.Mathf;
import com.winlator.cmod.runtime.display.renderer.VulkanRenderer;
import com.winlator.cmod.runtime.display.winhandler.MouseEventFlags;
import com.winlator.cmod.runtime.display.winhandler.WinHandler;
import com.winlator.cmod.runtime.display.xserver.extensions.BigReqExtension;
import com.winlator.cmod.runtime.display.xserver.extensions.DRI3Extension;
import com.winlator.cmod.runtime.display.xserver.extensions.Extension;
import com.winlator.cmod.runtime.display.xserver.extensions.MITSHMExtension;
import com.winlator.cmod.runtime.display.xserver.extensions.PresentExtension;
import com.winlator.cmod.runtime.display.xserver.extensions.RenderExtension;
import com.winlator.cmod.runtime.display.xserver.extensions.SyncExtension;
import com.winlator.cmod.runtime.display.xserver.extensions.XInput2Extension;
import com.winlator.cmod.shared.android.CursorLocker;
import java.nio.charset.Charset;
import java.util.EnumMap;
import java.util.concurrent.locks.ReentrantLock;

public class XServer {
  private static final String SGSR_RESIZE_TAG = "SGSRResize";

  public enum Lockable {
    WINDOW_MANAGER,
    PIXMAP_MANAGER,
    DRAWABLE_MANAGER,
    GRAPHIC_CONTEXT_MANAGER,
    INPUT_DEVICE,
    CURSOR_MANAGER,
    SHMSEGMENT_MANAGER
  }

  public static final short VERSION = 11;
  public static final String VENDOR_NAME = "Elbrus Technologies, LLC";
  public static final Charset LATIN1_CHARSET = Charset.forName("latin1");
  public final SparseArray<Extension> extensions = new SparseArray<>();
  public final ScreenInfo screenInfo;
  public final PixmapManager pixmapManager;
  public final ResourceIDs resourceIDs = new ResourceIDs(128);
  public final GraphicsContextManager graphicsContextManager = new GraphicsContextManager();
  public final SelectionManager selectionManager;
  public final DrawableManager drawableManager;
  public final WindowManager windowManager;
  public final CursorManager cursorManager;
  public final Keyboard keyboard = Keyboard.createKeyboard(this);
  public final Pointer pointer = new Pointer(this);
  public final InputDeviceManager inputDeviceManager;
  public final GrabManager grabManager;
  public final CursorLocker cursorLocker;
  private SHMSegmentManager shmSegmentManager;
  private VulkanRenderer renderer;
  private WinHandler winHandler;
  private final EnumMap<Lockable, ReentrantLock> locks = new EnumMap<>(Lockable.class);
  private boolean relativeMouseMovement = false;
  private boolean pointerCaptureActive = false;
  private boolean simulateTouchScreen = false;
  private boolean isGrabbed = false;
  private XClient grabbingClient = null;
  private final boolean dri3Enabled;

  public XServer(ScreenInfo screenInfo) {
    this(screenInfo, true);
  }

  public XServer(ScreenInfo screenInfo, boolean dri3Enabled) {
    this.screenInfo = screenInfo;
    this.dri3Enabled = dri3Enabled;
    cursorLocker = new CursorLocker(this);
    cursorLocker.setEnabled(!relativeMouseMovement && !pointerCaptureActive);
    for (Lockable lockable : Lockable.values()) locks.put(lockable, new ReentrantLock());

    pixmapManager = new PixmapManager();
    drawableManager = new DrawableManager(this);
    cursorManager = new CursorManager(drawableManager);
    windowManager = new WindowManager(screenInfo, drawableManager);
    selectionManager = new SelectionManager(windowManager);
    inputDeviceManager = new InputDeviceManager(this);
    grabManager = new GrabManager(this);

    DesktopHelper.attachTo(this);
    setupExtensions();
  }

  public boolean isDri3Enabled() {
    return dri3Enabled;
  }

  /** Delta mouse delivery: the user's relative-mouse toggle, or a Wayland pointer lock. */
  public boolean isRelativeMouseMovement() {
    return relativeMouseMovement || externalRelativeMode;
  }

  private volatile boolean externalRelativeMode;

  /** Wayland mode: a program holds a pointer lock, so input must arrive as deltas. */
  public void setExternalRelativeMode(boolean on) {
    externalRelativeMode = on;
  }

  /**
   * Wayland mode: no X client is connected, so the input the app injects (touchpad, on-screen
   * controls, keyboard) is handed to the compositor as well. Coordinates are screen pixels, keys
   * are evdev codes.
   */
  public interface InputSink {
    void onPointerMove(int x, int y);

    void onPointerButton(Pointer.Button button, boolean pressed);

    void onKey(int evdev, boolean pressed);
  }

  private volatile InputSink inputSink;

  public void setInputSink(InputSink sink) {
    inputSink = sink;
  }

  public boolean hasInputSink() {
    return inputSink != null;
  }

  private void sinkPointerMove() {
    InputSink sink = inputSink;
    if (sink != null) sink.onPointerMove(pointer.getX(), pointer.getY());
  }

  private void sinkPointerButton(Pointer.Button button, boolean pressed) {
    InputSink sink = inputSink;
    if (sink != null) sink.onPointerButton(button, pressed);
  }

  private void sinkKey(XKeycode xKeycode, boolean pressed) {
    InputSink sink = inputSink;
    if (sink != null) sink.onKey((xKeycode.id & 0xff) - 8, pressed);
  }

  public boolean isPointerCaptureActive() {
    return pointerCaptureActive;
  }

  public void setPointerCaptureActive(boolean pointerCaptureActive) {
    this.pointerCaptureActive = pointerCaptureActive;
    cursorLocker.setEnabled(!relativeMouseMovement && !pointerCaptureActive);
  }

  public void setRelativeMouseMovement(boolean relativeMouseMovement) {
    cursorLocker.setEnabled(!relativeMouseMovement && !pointerCaptureActive);
    this.relativeMouseMovement = relativeMouseMovement;
  }

  public boolean isSimulateTouchScreen() {
    return simulateTouchScreen;
  }

  public void setSimulateTouchScreen(boolean simulateTouchScreen) {
    this.simulateTouchScreen = simulateTouchScreen;
  }

  public VulkanRenderer getRenderer() {
    return renderer;
  }

  public GrabManager getGrabManager() {
    return grabManager;
  }

  public void setRenderer(VulkanRenderer renderer) {
    this.renderer = renderer;
  }

  public WinHandler getWinHandler() {
    return winHandler;
  }

  public void setWinHandler(WinHandler winHandler) {
    this.winHandler = winHandler;
  }

  public SHMSegmentManager getSHMSegmentManager() {
    return shmSegmentManager;
  }

  public void setSHMSegmentManager(SHMSegmentManager shmSegmentManager) {
    this.shmSegmentManager = shmSegmentManager;
  }

  public boolean resizeScreen(ScreenInfo newScreenInfo) {
    if (newScreenInfo == null) return false;
    try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.DRAWABLE_MANAGER, Lockable.INPUT_DEVICE)) {
      String oldScreenInfo = screenInfo.toString();
      Log.i(SGSR_RESIZE_TAG, "resizeScreen requested: current='" + oldScreenInfo +
          "' target='" + newScreenInfo + "'");
      if (screenInfo.width == newScreenInfo.width && screenInfo.height == newScreenInfo.height) {
        Log.i(SGSR_RESIZE_TAG, "resizeScreen no-op: screen already " + oldScreenInfo);
        return false;
      }
      screenInfo.setSize(newScreenInfo);
      windowManager.resizeRootWindow(screenInfo.width, screenInfo.height);
      pointer.setPosition(pointer.getClampedX(), pointer.getClampedY());
      Log.i(SGSR_RESIZE_TAG, "resizeScreen applied: '" + oldScreenInfo + "' -> '" +
          screenInfo + "' pointer=" + pointer.getX() + "," + pointer.getY());
      return true;
    }
  }

  public void stop() {
    cursorLocker.stop();
    renderer = null;
    shmSegmentManager = null;
  }

  private class SingleXLock implements XLock {
    private final ReentrantLock lock;

    private SingleXLock(Lockable lockable) {
      this.lock = locks.get(lockable);
      lock.lock();
    }

    @Override
    public void close() {
      lock.unlock();
    }
  }

  private class MultiXLock implements XLock {
    private final Lockable[] lockables;

    private MultiXLock(Lockable[] lockables) {
      this.lockables = lockables;
      for (Lockable lockable : lockables) locks.get(lockable).lock();
    }

    @Override
    public void close() {
      for (int i = lockables.length - 1; i >= 0; i--) {
        locks.get(lockables[i]).unlock();
      }
    }
  }

  public XLock lock(Lockable lockable) {
    return new SingleXLock(lockable);
  }

  public XLock lock(Lockable... lockables) {
    return new MultiXLock(lockables);
  }

  public XLock lockAll() {
    return new MultiXLock(Lockable.values());
  }

  public Extension getExtensionByName(String name) {
    for (int i = 0; i < extensions.size(); i++) {
      Extension extension = extensions.valueAt(i);
      if (extension.getName().equals(name)) return extension;
    }
    return null;
  }

  public void injectPointerMove(int x, int y) {
    try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
      pointer.setPosition(x, y);
    }
    sinkPointerMove();
  }

  public void injectPointerMoveDelta(int dx, int dy) {
    try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
      int beforeX = pointer.getX();
      int beforeY = pointer.getY();
      int x = beforeX + dx;
      int y = beforeY + dy;

      int maxX = screenInfo.width - 1;
      int maxY = screenInfo.height - 1;
      android.graphics.Rect confinement = grabManager.getConfinementBounds();
      if (confinement != null) {
        int minX = Math.max(0, confinement.left);
        int minY = Math.max(0, confinement.top);
        int maxX2 = Math.min(maxX, confinement.right - 1);
        int maxY2 = Math.min(maxY, confinement.bottom - 1);
        x = Mathf.clamp(x, minX, maxX2);
        y = Mathf.clamp(y, minY, maxY2);
        pointer.setPosition(x, y);
      } else {
        short softMarginX = (short) (screenInfo.width * 0.05f);
        short softMarginY = (short) (screenInfo.height * 0.05f);
        x = Mathf.clamp(x, -softMarginX, (screenInfo.width - 1) + softMarginX);
        y = Mathf.clamp(y, -softMarginY, (screenInfo.height - 1) + softMarginY);
        pointer.setPosition(x, y);

        int clampedX = x;
        int clampedY = y;
        if (x < 0) clampedX = 0;
        else if (x > screenInfo.width - 1) clampedX = screenInfo.width - 1;
        if (y < 0) clampedY = 0;
        else if (y > screenInfo.height - 1) clampedY = screenInfo.height - 1;
        pointer.setX(clampedX);
        pointer.setY(clampedY);
      }

      XInput2Extension xi = getExtension(XInput2Extension.MAJOR_OPCODE);
      if (xi != null) xi.emitRawMotion(2, (double)dx, (double)dy);
    }
    sinkPointerMove();
    if (renderer != null) renderer.requestCursorRender();
  }

  public void updatePointerForDisplay(int x, int y) {
    try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
      pointer.setX(x);
      pointer.setY(y);
    }
    if (renderer != null) renderer.requestCursorRender();
  }

  public void updatePointerForDisplayDelta(int dx, int dy) {
    try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
      short softMarginX = (short) (screenInfo.width * 0.05f);
      short softMarginY = (short) (screenInfo.height * 0.05f);
      int x = Mathf.clamp(pointer.getX() + dx, -softMarginX, (screenInfo.width - 1) + softMarginX);
      int y = Mathf.clamp(pointer.getY() + dy, -softMarginY, (screenInfo.height - 1) + softMarginY);
      pointer.setPosition(x, y);

      int clampedX = x;
      int clampedY = y;
      if (x < 0) clampedX = 0;
      else if (x > screenInfo.width - 1) clampedX = screenInfo.width - 1;
      if (y < 0) clampedY = 0;
      else if (y > screenInfo.height - 1) clampedY = screenInfo.height - 1;
      pointer.setX(clampedX);
      pointer.setY(clampedY);
    }
    if (renderer != null) renderer.requestCursorRender();
  }

  public void injectPointerButtonPress(Pointer.Button buttonCode) {
    if (winHandler != null) winHandler.onPointerButtonInjected(buttonCode, true);
    try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
      pointer.setButton(buttonCode, true);

      XInput2Extension xInput2Extension = getExtension(XInput2Extension.MAJOR_OPCODE);
      if (xInput2Extension != null) xInput2Extension.emitRawButton(2, buttonCode.ordinal() + 1, true);
    }
    sinkPointerButton(buttonCode, true);
  }

  public void injectPointerButtonRelease(Pointer.Button buttonCode) {
    if (winHandler != null) winHandler.onPointerButtonInjected(buttonCode, false);
    try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
      pointer.setButton(buttonCode, false);

      XInput2Extension xInput2Extension = getExtension(XInput2Extension.MAJOR_OPCODE);
      if (xInput2Extension != null) xInput2Extension.emitRawButton(2, buttonCode.ordinal() + 1, false);
    }
    sinkPointerButton(buttonCode, false);
  }

  public void injectKeyPress(XKeycode xKeycode) {
    injectKeyPress(xKeycode, 0);
  }

  public void injectKeyPress(XKeycode xKeycode, int keysym) {
    if (winHandler != null) winHandler.onKeyInjected(xKeycode, true);
    try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
      keyboard.setKeyPress(xKeycode.id, keysym);
    }
    sinkKey(xKeycode, true);
  }

  public void injectKeyRelease(XKeycode xKeycode) {
    if (winHandler != null) winHandler.onKeyInjected(xKeycode, false);
    try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
      keyboard.setKeyRelease(xKeycode.id);
    }
    sinkKey(xKeycode, false);
  }

  private static final int UNICODE_KEYCODE_START = 140;
  private static final int UNICODE_KEYCODE_POOL_SIZE = 96;
  private static final int UNICODE_BATCH_LIMIT = 80;
  private static final long MAPPING_NOTIFY_ACK_TIMEOUT_MS = 100L;
  private static final long MAPPING_NOTIFY_POST_ACK_MS = 25L;
  private static final long UNICODE_KEY_HOLD_MS = 10L;
  private static final long UNICODE_KEY_GAP_MS = 4L;
  private static final long CLIPBOARD_PASTE_DELAY_MS = 50L;

  private final java.util.concurrent.ExecutorService textInputExecutor =
      java.util.concurrent.Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "XServerUnicodeInput");
            t.setDaemon(true);
            return t;
          });
  private final Object mappingAckLock = new Object();
  private int mappingNotifyGen = 0;
  private int mappingAckGen = 0;
  private int unicodeKeycodeCursor = 0;
  private volatile android.content.Context hostContext;

  public void setHostContext(android.content.Context context) {
    this.hostContext = context != null ? context.getApplicationContext() : null;
  }

  public void onKeyboardMappingRead(XClient client) {
    if (client == null) return;
    synchronized (mappingAckLock) {
      mappingAckGen = mappingNotifyGen;
      mappingAckLock.notifyAll();
    }
  }

  public void shutdownTextInput() {
    textInputExecutor.shutdownNow();
  }

  public void setHostClipboardText(String text) {
    try (XLock lock = lock(Lockable.WINDOW_MANAGER)) {
      selectionManager.setHostClipboardText(text, windowManager.rootWindow);
    }
  }

  /**
   * Injects arbitrary Unicode text (including Traditional Chinese) into the focused X11 window
   * using a rotating pool of unused X11 keycodes mapped to standard X11 Unicode keysyms
   * ({@code 0x01000000 | codePoint}), compatible with Proton 11.0-2's {@code winex11.drv}.
   */
  public void injectUnicodeText(String text) {
    if (text == null || text.isEmpty() || textInputExecutor.isShutdown()) return;
    try {
      textInputExecutor.execute(
          () -> {
            try {
              injectUnicodeTextBlocking(text);
            } catch (Throwable t) {
              Log.w("XServer", "Failed to inject Unicode text", t);
            }
          });
    } catch (java.util.concurrent.RejectedExecutionException ignored) {
    }
  }

  /**
   * Queues a single non-character keystroke (e.g. Backspace, Delete, Left, Right, Enter) on the
   * same serial executor as {@link #injectUnicodeText(String)} so edits execute in strict order.
   */
  public void injectSpecialKey(XKeycode keycode) {
    if (keycode == null || textInputExecutor.isShutdown()) return;
    try {
      textInputExecutor.execute(
          () -> {
            try {
              injectKeyPress(keycode);
              sleepQuietly(UNICODE_KEY_HOLD_MS);
              injectKeyRelease(keycode);
              if (renderer != null) renderer.requestRenderCoalesced(VulkanRenderer.WAKE_WINHANDLER);
            } catch (Throwable t) {
              Log.w("XServer", "Failed to inject special key " + keycode, t);
            }
          });
    } catch (java.util.concurrent.RejectedExecutionException ignored) {
    }
  }

  /**
   * Syncs {@code text} to both Android's clipboard and XServer's standard X11 {@code CLIPBOARD}
   * selection, then injects {@code Ctrl+V} so games in Proton 11.0-2 X11 paste Traditional Chinese
   * reliably even if they ignore synthetic keymap changes.
   */
  public void pasteText(android.content.Context context, String text) {
    if (text == null || text.isEmpty() || textInputExecutor.isShutdown()) return;
    final android.content.Context effectiveCtx = context != null ? context : hostContext;
    try {
      textInputExecutor.execute(
          () -> {
            try {
              pasteTextBlocking(effectiveCtx, text);
            } catch (Throwable t) {
              Log.w("XServer", "Failed to paste text", t);
            }
          });
    } catch (java.util.concurrent.RejectedExecutionException ignored) {
    }
  }

  private void releaseStuckModifiers(boolean includeCtrl) {
    try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
      keyboard.clearSyntheticShift();
      keyboard.setKeyRelease(XKeycode.KEY_SHIFT_L.id);
      keyboard.setKeyRelease(XKeycode.KEY_SHIFT_R.id);
      keyboard.setKeyRelease(XKeycode.KEY_ALT_L.id);
      keyboard.setKeyRelease(XKeycode.KEY_ALT_R.id);
      if (includeCtrl) {
        keyboard.setKeyRelease(XKeycode.KEY_CTRL_L.id);
        keyboard.setKeyRelease(XKeycode.KEY_CTRL_R.id);
      }
    }
  }

  private void pasteTextBlocking(android.content.Context context, String text) {
    if (text == null || text.isEmpty()) return;
    if (context != null) {
      final android.content.Context appCtx = context.getApplicationContext();
      new android.os.Handler(android.os.Looper.getMainLooper())
          .post(
              () -> {
                try {
                  android.content.ClipboardManager cm =
                      (android.content.ClipboardManager)
                          appCtx.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                  if (cm != null) {
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("WinNative", text));
                  }
                } catch (Exception ignored) {
                }
              });
    }
    setHostClipboardText(text);
    sleepQuietly(CLIPBOARD_PASTE_DELAY_MS);
    releaseStuckModifiers(true);
    injectKeyPress(XKeycode.KEY_CTRL_L);
    sleepQuietly(10L);
    injectKeyPress(XKeycode.KEY_V);
    sleepQuietly(20L);
    injectKeyRelease(XKeycode.KEY_V);
    injectKeyRelease(XKeycode.KEY_CTRL_L);
    sleepQuietly(20L);
    if (renderer != null) renderer.requestRenderCoalesced(VulkanRenderer.WAKE_WINHANDLER);
  }

  private void injectUnicodeTextBlocking(String text) {
    final int len = text.length();
    int offset = 0;

    // Process in chunks of up to UNICODE_BATCH_LIMIT unique non-ASCII characters so an entire
    // mixed Chinese+English sentence (e.g. "我的RAM只有12GB") needs only ONE MappingNotify before
    // any keystroke is sent, avoiding mid-sentence map churn and never dropping Chinese chunks.
    int[] uniqueKeysyms = new int[UNICODE_BATCH_LIMIT];
    while (offset < len) {
      int uniqueCount = 0;
      int chunkEnd = offset;
      while (chunkEnd < len) {
        int cp = text.codePointAt(chunkEnd);
        int charLen = Character.charCount(cp);
        if (cp != '\r' && cp != '\n' && cp != '\t' && cp != '\b') {
          boolean isDirectAscii = (cp >= 0x20 && cp <= 0x7E && Keyboard.asciiToXKeycode(cp) != null);
          if (!isDirectAscii) {
            int ks = Keyboard.unicodeCodePointToKeysym(cp);
            if (ks != 0 && findKeysymIndex(uniqueKeysyms, uniqueCount, ks) < 0) {
              if (uniqueCount >= UNICODE_BATCH_LIMIT) {
                break;
              }
              uniqueKeysyms[uniqueCount++] = ks;
            }
          }
        }
        chunkEnd += charLen;
      }

      int firstCode = UNICODE_KEYCODE_START;
      if (uniqueCount > 0) {
        firstCode = mapUnicodeKeysyms(uniqueKeysyms, uniqueCount);
        releaseStuckModifiers(true);
      }

      for (int pos = offset; pos < chunkEnd; ) {
        int cp = text.codePointAt(pos);
        pos += Character.charCount(cp);

        if (cp == '\r') {
          continue;
        }
        if (cp == '\n' || cp == '\t' || cp == '\b') {
          XKeycode special =
              cp == '\n'
                  ? XKeycode.KEY_ENTER
                  : (cp == '\t' ? XKeycode.KEY_TAB : XKeycode.KEY_BKSP);
          injectKeyPress(special);
          sleepQuietly(UNICODE_KEY_HOLD_MS);
          injectKeyRelease(special);
          if (renderer != null) renderer.requestRenderCoalesced(VulkanRenderer.WAKE_WINHANDLER);
          continue;
        }

        if (cp >= 0x20 && cp <= 0x7E) {
          XKeycode asciiKey = Keyboard.asciiToXKeycode(cp);
          if (asciiKey != null) {
            boolean shifted = Keyboard.isAsciiShifted(cp);
            boolean isLetter = (cp >= 'A' && cp <= 'Z') || (cp >= 'a' && cp <= 'z');
            boolean capsOn = false;
            if (isLetter) {
              try (XLock lock = lock(Lockable.INPUT_DEVICE)) {
                capsOn =
                    keyboard.getModifiersMask().isSet(
                        Keyboard.getModifierFlag(XKeycode.KEY_CAPS_LOCK.id));
              }
            }
            boolean needShift = isLetter ? (shifted ^ capsOn) : shifted;
            injectAsciiKeystroke(asciiKey, needShift);
            continue;
          }
        }

        int ks = Keyboard.unicodeCodePointToKeysym(cp);
        if (ks == 0) continue;
        int idx = findKeysymIndex(uniqueKeysyms, uniqueCount, ks);
        if (idx < 0) continue;

        byte kc = (byte) (firstCode + idx);
        try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
          keyboard.setKeyPress(kc, ks);
        }
        sleepQuietly(UNICODE_KEY_HOLD_MS);
        try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
          keyboard.setKeyRelease(kc);
        }
        if (renderer != null) renderer.requestRenderCoalesced(VulkanRenderer.WAKE_WINHANDLER);
        if (pos < chunkEnd) {
          sleepQuietly(UNICODE_KEY_GAP_MS);
        }
      }

      offset = chunkEnd;
    }
  }

  private static int findKeysymIndex(int[] keysyms, int count, int target) {
    for (int i = 0; i < count; i++) {
      if (keysyms[i] == target) return i;
    }
    return -1;
  }

  private int mapUnicodeKeysyms(int[] keysyms, int count) {
    int startOffset = unicodeKeycodeCursor;
    if (startOffset + count > UNICODE_KEYCODE_POOL_SIZE) {
      startOffset = 0;
    }
    int firstCode = UNICODE_KEYCODE_START + startOffset;
    unicodeKeycodeCursor = (startOffset + count) % UNICODE_KEYCODE_POOL_SIZE;

    final int targetGen;
    try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
      synchronized (mappingAckLock) {
        targetGen = ++mappingNotifyGen;
      }
      for (int i = 0; i < count; i++) {
        byte kc = (byte) (firstCode + i);
        keyboard.setKeysyms(kc, keysyms[i], keysyms[i]);
      }
      inputDeviceManager.sendKeyboardMappingNotify((byte) firstCode, count);
    }

    // Wait briefly for any Wine/X11 client to call GetKeyboardMapping after MappingNotify.
    // Note: libX11's XRefreshKeyboardMapping lazily defers GetKeyboardMapping until the next key
    // event on some clients (and Wine's gdi_display uses a separate XClient from the window
    // thread), so NEVER abort keycode injection on timeout—the MappingNotify already precedes
    // our KeyPress events in FIFO order on the X11 socket.
    long deadline = System.nanoTime() + MAPPING_NOTIFY_ACK_TIMEOUT_MS * 1_000_000L;
    synchronized (mappingAckLock) {
      while (mappingAckGen < targetGen) {
        long remainNs = deadline - System.nanoTime();
        if (remainNs <= 0L) break;
        try {
          mappingAckLock.wait(remainNs / 1_000_000L, (int) (remainNs % 1_000_000L));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return firstCode;
        }
      }
    }
    sleepQuietly(MAPPING_NOTIFY_POST_ACK_MS);
    return firstCode;
  }

  private void injectAsciiKeystroke(XKeycode keycode, boolean needShift) {
    boolean alreadyShifted;
    try (XLock lock = lock(Lockable.INPUT_DEVICE)) {
      keyboard.clearSyntheticShift();
      alreadyShifted =
          keyboard.getModifiersMask().isSet(Keyboard.getModifierFlag(XKeycode.KEY_SHIFT_L.id));
    }
    boolean pressedShift = false;
    boolean releasedShiftTemporarily = false;
    if (needShift && !alreadyShifted) {
      injectKeyPress(XKeycode.KEY_SHIFT_L);
      pressedShift = true;
      sleepQuietly(6L);
    } else if (!needShift && alreadyShifted) {
      injectKeyRelease(XKeycode.KEY_SHIFT_L);
      releasedShiftTemporarily = true;
      sleepQuietly(6L);
    }
    injectKeyPress(keycode);
    sleepQuietly(UNICODE_KEY_HOLD_MS);
    injectKeyRelease(keycode);
    if (pressedShift) {
      sleepQuietly(4L);
      injectKeyRelease(XKeycode.KEY_SHIFT_L);
    } else if (releasedShiftTemporarily) {
      sleepQuietly(4L);
      injectKeyPress(XKeycode.KEY_SHIFT_L);
    }
    if (renderer != null) renderer.requestRenderCoalesced(VulkanRenderer.WAKE_WINHANDLER);
  }

  private static void sleepQuietly(long ms) {
    if (ms <= 0) return;
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private void registerExtension(Extension ext, int[] nextEventId, int[] nextErrorId) {
    if (ext.getNumEvents() > 0) {
      ext.setFirstEventId((byte) nextEventId[0]);
      nextEventId[0] += ext.getNumEvents();
    }
    if (ext.getNumErrors() > 0) {
      ext.setFirstErrorId((byte) nextErrorId[0]);
      nextErrorId[0] += ext.getNumErrors();
    }
    extensions.put(ext.getMajorOpcode(), ext);
  }

  public void enableRenderCursors() {
    extensions.put(RenderExtension.MAJOR_OPCODE, new RenderExtension(this));
  }

  public boolean isRenderCursorsEnabled() {
    return extensions.get(RenderExtension.MAJOR_OPCODE) != null;
  }

  private void setupExtensions() {
    int[] nextEventId = {64};
    int[] nextErrorId = {128};
    registerExtension(new BigReqExtension(), nextEventId, nextErrorId);
    registerExtension(new MITSHMExtension(), nextEventId, nextErrorId);
    if (dri3Enabled) {
      registerExtension(new DRI3Extension(), nextEventId, nextErrorId);
    }
    registerExtension(new PresentExtension(), nextEventId, nextErrorId);
    registerExtension(new SyncExtension(), nextEventId, nextErrorId);
    registerExtension(new XInput2Extension(), nextEventId, nextErrorId);
  }

  public <T extends Extension> T getExtension(int opcode) {
    return (T) extensions.get(opcode);
  }

  public synchronized void setGrabbed(boolean grabbed, XClient client) {
    this.isGrabbed = grabbed;
    this.grabbingClient = client;
  }

  public synchronized boolean isGrabbedBy(XClient client) {
    return isGrabbed && grabbingClient == client;
  }
}
