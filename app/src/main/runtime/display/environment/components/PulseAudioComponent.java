package com.winlator.cmod.runtime.display.environment.components;

import android.content.Context;
import android.util.Log;
import com.winlator.cmod.runtime.display.connector.UnixSocketConfig;
import com.winlator.cmod.runtime.display.environment.EnvironmentComponent;
import com.winlator.cmod.runtime.system.ProcessHelper;
import com.winlator.cmod.runtime.wine.EnvVars;
import com.winlator.cmod.shared.io.FileUtils;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

/**
 * PulseAudio server management.
 *
 * <p>This mirrors the GameNative PulseAudio stack, which is the coherent, maintained build that
 * reliably resumes audio after interruptions such as phone calls. The pieces that make resume work
 * live in the native binaries, not here:
 *
 * <ul>
 *   <li>{@code libpulseaudio.so} + the PulseAudio libs ship as jniLibs and run from
 *       {@code nativeLibraryDir}.
 *   <li>The {@code pulseaudio.tzst} asset provides a real {@code pactl} plus a minimal, matched
 *       module set ({@code module-native-protocol-unix}, {@code module-aaudio-sink},
 *       {@code libprotocol-native}). The {@code module-aaudio-sink} registers an AAudio error
 *       callback and reopens its output stream when Android disconnects it during a call — the
 *       actual recovery mechanism the previous build lacked.
 * </ul>
 *
 * <p>Pause/resume simply suspend and un-suspend the sink via {@code pactl suspend-sink}; the module
 * closes the AAudio device on suspend and reopens it on resume.
 */
public class PulseAudioComponent extends EnvironmentComponent {
  private static final String TAG = "PulseAudioComponent";
  private static final String SINK_NAME = "AAudioSink";

  private final UnixSocketConfig socketConfig;
  private final Options options;
  private static final Object lock = new Object();
  private boolean isPaused = false;

  public PulseAudioComponent(UnixSocketConfig socketConfig) {
    this(socketConfig, new Options());
  }

  public PulseAudioComponent(UnixSocketConfig socketConfig, Options options) {
    this.socketConfig = socketConfig;
    this.options = options != null ? options : new Options();
  }

  public static class Options {
    public static final int DEFAULT_LATENCY_MILLIS = 40;
    public static final int DEFAULT_FRAGMENT_MILLIS = 10;
    public static final int DEFAULT_SAMPLE_RATE = 48000;
    public static final int DEFAULT_ALTERNATE_SAMPLE_RATE = 44100;
    public static final int DEFAULT_CHANNELS = 2;
    public static final float DEFAULT_VOLUME = 1.0f;
    public static final float MAX_VOLUME = 2.0f;
    public static final String PERFORMANCE_MODE_NONE = "none";
    public static final String PERFORMANCE_MODE_POWER_SAVING = "power_saving";
    public static final String PERFORMANCE_MODE_LOW_LATENCY = "low_latency";

    public int latencyMillis = DEFAULT_LATENCY_MILLIS;
    public int fragmentMillis = DEFAULT_FRAGMENT_MILLIS;
    public int sampleRate = DEFAULT_SAMPLE_RATE;
    public int alternateSampleRate = DEFAULT_ALTERNATE_SAMPLE_RATE;
    public int channels = DEFAULT_CHANNELS;
    public float volume = DEFAULT_VOLUME;
    public String performanceMode = PERFORMANCE_MODE_NONE;
    public boolean sampleRateOverridden = false;
    public boolean alternateSampleRateOverridden = false;

    public static Options fromEnvVars(EnvVars envVars) {
      Options options = new Options();
      if (envVars == null) return options;

      options.latencyMillis =
          Math.max(
              0,
              parseInt(
                  firstNonEmpty(
                      envVars.get("WINNATIVE_PULSE_LATENCY_MS"),
                      envVars.get("PULSE_LATENCY_MSEC")),
                  DEFAULT_LATENCY_MILLIS));
      options.fragmentMillis =
          Math.max(
              1,
              parseInt(
                  firstNonEmpty(
                      envVars.get("WINNATIVE_PULSE_FRAGMENT_MS"),
                      envVars.get("ANDROID_PULSE_FRAGMENT_MS")),
                  DEFAULT_FRAGMENT_MILLIS));
      String sampleRate =
          firstNonEmpty(
              envVars.get("WINNATIVE_PULSE_SAMPLE_RATE"),
              envVars.get("ANDROID_PULSE_SAMPLE_RATE"));
      options.sampleRateOverridden = !sampleRate.isEmpty();
      options.sampleRate =
          Math.max(
              8000,
              parseInt(sampleRate, DEFAULT_SAMPLE_RATE));

      String alternateSampleRate =
          firstNonEmpty(
              envVars.get("WINNATIVE_PULSE_ALTERNATE_SAMPLE_RATE"),
              envVars.get("ANDROID_PULSE_ALTERNATE_SAMPLE_RATE"));
      options.alternateSampleRateOverridden = !alternateSampleRate.isEmpty();
      options.alternateSampleRate =
          Math.max(
              8000,
              parseInt(alternateSampleRate, DEFAULT_ALTERNATE_SAMPLE_RATE));
      options.channels =
          Math.max(
              1,
              Math.min(
                  2,
                  parseInt(
                      firstNonEmpty(
                          envVars.get("WINNATIVE_PULSE_CHANNELS"),
                          envVars.get("ANDROID_PULSE_CHANNELS")),
                      DEFAULT_CHANNELS)));
      options.volume =
          Math.max(
              0.0f,
              Math.min(
                  parseFloat(
                      firstNonEmpty(
                          envVars.get("WINNATIVE_PULSE_VOLUME"),
                          envVars.get("ANDROID_PULSE_VOLUME")),
                      DEFAULT_VOLUME),
                  MAX_VOLUME));

      String performanceMode =
          firstNonEmpty(
              envVars.get("WINNATIVE_PULSE_AAUDIO_PERFORMANCE_MODE"),
              envVars.get("ANDROID_PULSE_AAUDIO_PERFORMANCE_MODE"));
      if (performanceMode.equalsIgnoreCase(PERFORMANCE_MODE_LOW_LATENCY)
          || performanceMode.equals("12")) {
        options.performanceMode = PERFORMANCE_MODE_LOW_LATENCY;
      } else if (performanceMode.equalsIgnoreCase(PERFORMANCE_MODE_POWER_SAVING)
          || performanceMode.equals("11")) {
        options.performanceMode = PERFORMANCE_MODE_POWER_SAVING;
      } else {
        options.performanceMode = PERFORMANCE_MODE_NONE;
      }

      return options;
    }

    private static String firstNonEmpty(String first, String second) {
      return first != null && !first.isEmpty() ? first : (second != null ? second : "");
    }

    private static int parseInt(String value, int fallback) {
      try {
        if (value != null && !value.isEmpty()) return Integer.parseInt(value);
      } catch (NumberFormatException ignored) {
      }
      return fallback;
    }

    private static float parseFloat(String value, float fallback) {
      try {
        if (value != null && !value.isEmpty()) return Float.parseFloat(value);
      } catch (NumberFormatException ignored) {
      }
      return fallback;
    }
  }

  private static final java.util.concurrent.ExecutorService CONTROL_EXECUTOR =
      java.util.concurrent.Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "PulseAudioControl");
            t.setDaemon(true);
            return t;
          });
  private final Object stateLock = new Object();
  private Boolean pendingSuspend = null;
  private boolean controlScheduled = false;
  private volatile boolean stopped = false;

  @Override
  public void start() {
    synchronized (stateLock) {
      stopped = false;
      pendingSuspend = null;
    }
    synchronized (lock) {
      if (!isServerRunning()) {
        killAllPulseAudioProcesses();
        startPulseAudio();
        isPaused = false;
      }
    }
  }

  @Override
  public void stop() {
    synchronized (stateLock) {
      stopped = true;
      pendingSuspend = null;
    }
    synchronized (lock) {
      isPaused = false;
      killAllPulseAudioProcesses();
    }
  }

  public void suspendAsync() {
    scheduleControl(true);
  }

  public void resumeAsync() {
    scheduleControl(false);
  }

  private void scheduleControl(boolean wantSuspend) {
    boolean shouldSubmit = false;
    synchronized (stateLock) {
      if (stopped) return;
      pendingSuspend = Boolean.valueOf(wantSuspend);
      if (!controlScheduled) {
        controlScheduled = true;
        shouldSubmit = true;
      }
    }
    if (shouldSubmit) {
      CONTROL_EXECUTOR.execute(this::drainPendingControl);
    }
  }

  private void drainPendingControl() {
    while (true) {
      final Boolean want;
      synchronized (stateLock) {
        if (stopped || pendingSuspend == null) {
          controlScheduled = false;
          return;
        }
        want = pendingSuspend;
        pendingSuspend = null;
      }
      try {
        if (want.booleanValue()) {
          if (!stopped) suspend();
        } else {
          if (!stopped) resume();
        }
      } catch (Throwable t) {
        Log.w(TAG, "Async PulseAudio control failed", t);
      }
    }
  }

  public void suspend() {
    synchronized (lock) {
      if (!isPaused && isServerRunning()) {
        isPaused = true;
        updateSink(true);
      }
    }
  }

  public void resume() {
    synchronized (lock) {
      if (isPaused) {
        if (isServerRunning()) {
          isPaused = false;
          updateSink(false);
        } else {
          // Daemon died while backgrounded; relaunch it. default.pa re-creates the sink.
          start();
        }
      }
    }
  }

  public boolean isServerRunning() {
    String info = execPactlCommand("info").toLowerCase(java.util.Locale.ROOT);
    return info.contains("server name:") && !info.contains("connection failure");
  }

  private void updateSink(boolean suspend) {
    execPactlCommand("suspend-sink " + SINK_NAME + " " + (suspend ? "true" : "false"));
  }

  private void killAllPulseAudioProcesses() {
    File proc = new File("/proc");
    String[] allPids =
        proc.list((dir, name) -> new File(dir, name).isDirectory() && name.matches("[0-9]+"));
    if (allPids == null) return;
    boolean killed = false;
    for (String pidStr : allPids) {
      String cmdline = ProcessHelper.readProcCmdline(pidStr);
      if (cmdline.contains("libpulseaudio.so")) {
        try {
          ProcessHelper.killProcess(Integer.parseInt(pidStr));
          killed = true;
        } catch (NumberFormatException ignored) {
        }
      }
    }
    if (killed) {
      try {
        Thread.sleep(200);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private void startPulseAudio() {
    Context context = environment.getContext();
    String nativeLibraryDir = context.getApplicationInfo().nativeLibraryDir;

    File workingDir = new File(context.getFilesDir(), "/pulseaudio");
    if (!workingDir.isDirectory()) {
      workingDir.mkdirs();
      FileUtils.chmod(workingDir, 0771);
    }

    // Clear any stale runtime state (e.g. cookie) from a previous run.
    File configDir = new File(workingDir, ".config");
    if (configDir.exists()) FileUtils.delete(configDir);

    int perfModeInt = 0;
    boolean lowLatency = false;
    if (Options.PERFORMANCE_MODE_LOW_LATENCY.equals(options.performanceMode)) {
      perfModeInt = 1;
      lowLatency = true;
    } else if (Options.PERFORMANCE_MODE_POWER_SAVING.equals(options.performanceMode)) {
      perfModeInt = 2;
    }
    String sinkParams = "volume=" + options.volume + " performance_mode=" + perfModeInt;
    if (options.sampleRateOverridden) sinkParams += " rate=" + options.sampleRate;
    if (lowLatency) sinkParams += " low_latency=true";

    int fragMs = Math.max(5, options.fragmentMillis);
    int targetLatencyMs =
        Math.max(
            fragMs * 2,
            options.latencyMillis > 0 ? options.latencyMillis : Options.DEFAULT_LATENCY_MILLIS);
    int fragments = Math.max(2, Math.min(32, (targetLatencyMs + fragMs - 1) / fragMs));
    String daemonConfContent =
        String.join(
            "\n",
            "default-sample-rate = " + options.sampleRate,
            "alternate-sample-rate = " + options.alternateSampleRate,
            "default-sample-channels = " + options.channels,
            "default-fragments = " + fragments,
            "default-fragment-size-msec = " + fragMs,
            "high-priority = yes",
            "nice-level = -11",
            "realtime-scheduling = no",
            "");

    File daemonConf = new File(workingDir, "daemon.conf");
    FileUtils.writeString(daemonConf, daemonConfContent);
    File pulseConfigDir = new File(workingDir, ".config/pulse");
    if (!pulseConfigDir.isDirectory()) pulseConfigDir.mkdirs();
    FileUtils.writeString(new File(pulseConfigDir, "daemon.conf"), daemonConfContent);

    File configFile = new File(workingDir, "default.pa");
    FileUtils.writeString(
        configFile,
        String.join(
            "\n",
            "load-module module-native-protocol-unix auth-anonymous=1 auth-cookie-enabled=false socket=\""
                + socketConfig.path
                + "\"",
            "load-module module-aaudio-sink " + sinkParams,
            "set-default-sink " + SINK_NAME,
            ""));

    File modulesDir = new File(workingDir, "modules");

    ArrayList<String> envVars = new ArrayList<>();
    envVars.add("LD_LIBRARY_PATH=/system/lib64:" + nativeLibraryDir + ":" + modulesDir);
    envVars.add("HOME=" + workingDir);
    envVars.add("TMPDIR=" + environment.getTmpDir());
    envVars.add("PULSE_CONFIG=" + daemonConf.getAbsolutePath());

    String command = nativeLibraryDir + "/libpulseaudio.so";
    command += " --system=false";
    command += " --disable-shm=true";
    command += " --fail=false";
    command += " -n --file=default.pa";
    command += " --daemonize=true";
    command += " --use-pid-file=false";
    command += " --high-priority=true";
    command += " --exit-idle-time=-1";

    ProcessHelper.exec(command, envVars.toArray(new String[0]), workingDir);
  }

  private String execPactlCommand(String command) {
    Context context = environment.getContext();
    String nativeLibraryDir = context.getApplicationInfo().nativeLibraryDir;
    File workingDir = new File(context.getFilesDir(), "/pulseaudio");
    if (!workingDir.isDirectory()) return "";

    File pactl = new File(workingDir, "pactl");
    if (!pactl.isFile()) {
      Log.w(TAG, "pactl not found at " + pactl.getAbsolutePath());
      return "";
    }
    if (!pactl.canExecute()) FileUtils.chmod(pactl, 0755);

    File modulesDir = new File(workingDir, "modules");
    StringBuilder output = new StringBuilder();
    try {
      String[] envp =
          new String[] {
            "LD_LIBRARY_PATH=/system/lib64:" + nativeLibraryDir + ":" + modulesDir,
            "HOME=" + workingDir,
            "PULSE_SERVER=" + socketConfig.path,
            "TMPDIR=" + environment.getTmpDir()
          };
      Process process =
          Runtime.getRuntime().exec(pactl.getAbsolutePath() + " " + command, envp, workingDir);
      boolean finished =
          process.waitFor(1500, java.util.concurrent.TimeUnit.MILLISECONDS);
      if (!finished) {
        process.destroyForcibly();
        Log.w(TAG, "pactl timed out for command: " + command);
        return "";
      }
      try (BufferedReader reader =
          new BufferedReader(new InputStreamReader(process.getInputStream()))) {
        String line;
        while ((line = reader.readLine()) != null) {
          output.append(line).append('\n');
        }
      }
    } catch (IOException e) {
      return "";
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return "";
    }
    return output.toString();
  }
}
