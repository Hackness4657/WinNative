package com.winlator.cmod.runtime.system;

public final class NativePerfTuning {
  static {
    System.loadLibrary("winlator");
  }

  private NativePerfTuning() {}

  public static native boolean nativeIsAdrenoAvailable();

  public static native boolean nativeSetGpuMaxClock(boolean enable);

  public static native void nativeRefreshGpuMaxClock();

  public static native int nativeReadGpuClockMhz();

  public static native long nativeDetectAllCoreMask();

  public static native long nativeDetectBigCoreMask();

  public static native int nativeApplySessionCpuTuning(
      boolean applyPriority,
      int targetNice,
      boolean applyAffinity,
      long cpuAffinityMask);

  public static native int nativeRevertSessionCpuTuning();

  public static native void nativeSetPacerInputs(
      int gpuGuardFps,
      long gpuGuardTimestampNs,
      int thermalCeilingFps,
      long thermalTimestampNs);

  public static native long nativeOpenGpuClockSampler(int[] errorOut);

  public static native int nativeSampleGpuClockMhz(long handle);

  public static native void nativeCloseGpuClockSampler(long handle);
}
