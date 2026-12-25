package com.winlator.cmod.runtime.wine;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class WineRequestHandler {

  abstract class RequestCodes {
    static final int OPEN_URL = 1;
    static final int GET_WINE_CLIPBOARD = 2;
    static final int SET_WINE_CLIPBAORD = 3;
  }

  private Context context;
  private volatile ServerSocket serverSocket;
  private volatile boolean running;
  private volatile ExecutorService executor;

  public ServerSocket getServerSocket() {
    return serverSocket;
  }

  public WineRequestHandler(Context context) {
    this.context = context;
  }

  public synchronized void start() {
    if (running) return;
    running = true;
    executor = Executors.newSingleThreadExecutor();
    final ExecutorService activeExecutor = executor;
    activeExecutor.execute(
        () -> {
          ServerSocket localServerSocket = null;
          try {
            localServerSocket = new ServerSocket(20000);
            serverSocket = localServerSocket;
            while (running) {
              try (Socket socket = localServerSocket.accept();
                  DataInputStream inputStream = new DataInputStream(socket.getInputStream());
                  DataOutputStream outputStream = new DataOutputStream(socket.getOutputStream())) {
                int requestCode = inputStream.readInt();
                handleRequest(inputStream, outputStream, requestCode);
              }
            }
          } catch (IOException e) {
            if (running) {
              Log.e("WineRequestHandler", "Server error", e);
            }
          } finally {
            if (executor == activeExecutor) running = false;
            try {
              if (localServerSocket != null) localServerSocket.close();
            } catch (IOException ignored) {
            }
            if (serverSocket == localServerSocket) serverSocket = null;
            activeExecutor.shutdown();
          }
        });
  }

  public synchronized void stop() {
    running = false;
    if (serverSocket != null) {
      try {
        serverSocket.close();
      } catch (IOException e) {
      }
      serverSocket = null;
    }
    if (executor != null) {
      executor.shutdownNow();
      executor = null;
    }
  }

  public void handleRequest(
      DataInputStream inputStream, DataOutputStream outputStream, int requestCode)
      throws IOException {

    switch (requestCode) {
      case RequestCodes.OPEN_URL:
        openURL(inputStream, outputStream);
        break;
      case RequestCodes.GET_WINE_CLIPBOARD:
        getWineClipboard(inputStream, outputStream);
        break;
      case RequestCodes.SET_WINE_CLIPBAORD:
        setWineClipboard(inputStream, outputStream);
        break;
    }
  }

  private void openURL(DataInputStream inputStream, DataOutputStream outputStream)
      throws IOException {
    int messageLength = inputStream.readInt();
    byte[] data = new byte[messageLength];
    inputStream.readFully(data);
    String url = new String(data, "UTF-8");
    Log.d("WineRequestHandler", "Received request code OPEN_URL with url " + url);
    Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
    context.startActivity(intent);
  }

  private void getWineClipboard(DataInputStream inputStream, DataOutputStream outputStream)
      throws IOException {
    int format = inputStream.readInt();
    int size = inputStream.readInt();
    if (size < 0 || size > 4 * 1024 * 1024) {
      Log.w("WineRequestHandler", "Ignoring invalid GET_WINE_CLIPBOARD size=" + size);
      return;
    }
    byte[] data = new byte[size];
    inputStream.readFully(data);
    if (format == 13) {
      final String clipboardData =
          new String(data, StandardCharsets.UTF_16LE).replace("\0", "");
      final Context appCtx = context.getApplicationContext();
      new android.os.Handler(android.os.Looper.getMainLooper())
          .post(
              () -> {
                try {
                  ClipboardManager clpm =
                      (ClipboardManager) appCtx.getSystemService(Context.CLIPBOARD_SERVICE);
                  if (clpm != null) {
                    clpm.setPrimaryClip(ClipData.newPlainText("", clipboardData));
                  }
                } catch (Exception e) {
                  Log.w("WineRequestHandler", "Failed to write Android clipboard", e);
                }
              });
    }
    Log.d(
        "WineRequestHandler",
        "Received request code GET_WINE_CLIPBOARD with format " + format + " and size " + size);
  }

  private void setWineClipboard(DataInputStream inputStream, DataOutputStream outputStream)
      throws IOException {
    int format = 13;
    final Context appCtx = context.getApplicationContext();
    final java.util.concurrent.atomic.AtomicReference<String> result =
        new java.util.concurrent.atomic.AtomicReference<>("");
    final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
    new android.os.Handler(android.os.Looper.getMainLooper())
        .post(
            () -> {
              try {
                ClipboardManager clipboardManager =
                    (ClipboardManager) appCtx.getSystemService(Context.CLIPBOARD_SERVICE);
                if (clipboardManager != null) {
                  ClipData clipData = clipboardManager.getPrimaryClip();
                  if (clipData != null && clipData.getItemCount() > 0) {
                    ClipData.Item item = clipData.getItemAt(0);
                    CharSequence text = item != null ? item.coerceToText(appCtx) : null;
                    if (text != null) {
                      result.set(text.toString());
                    }
                  }
                }
              } catch (Exception e) {
                Log.w("WineRequestHandler", "Failed to read Android clipboard", e);
              } finally {
                latch.countDown();
              }
            });
    try {
      latch.await(200L, java.util.concurrent.TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    String clipText = result.get();
    if (clipText == null) clipText = "";
    Log.d(
        "WineRequestHandler", "Received request code SET_WINE_CLIPBOARD for clipboard " + clipText);
    clipText = clipText + "\0";
    byte[] dataByte = clipText.getBytes(StandardCharsets.UTF_16LE);
    int size = dataByte.length;
    outputStream.writeInt(format);
    outputStream.writeInt(size);
    outputStream.write(dataByte);
    outputStream.flush();
  }
}
