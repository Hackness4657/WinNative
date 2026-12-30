package com.winlator.cmod.runtime.display.lsfg;

import android.content.Context;
import android.net.Uri;
import android.util.Log;

import com.winlator.cmod.runtime.container.Container;
import com.winlator.cmod.runtime.system.ApplicationLogGate;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;

public final class LosslessScaling {
    public static final int STATUS_OK = 0;
    public static final int STATUS_NOT_INSTALLED = 1;
    public static final int STATUS_UNREADABLE_FILE = 2;
    public static final int STATUS_NOT_PORTABLE_EXECUTABLE = 3;
    public static final int STATUS_MISSING_SHADERS = 4;
    public static final int STATUS_TRANSLATION_FAILED = 5;
    public static final int STATUS_CACHE_UNUSABLE = 6;

    public static final int VARIANT_NONE = 0;
    public static final int VARIANT_FP16 = 1;
    public static final int VARIANT_FP32 = 2;
    public static final int VARIANT_DXBC = 3;
    public static final int VARIANT_V4 = 4;

    public static final String MODEL_3_1 = "3.1";
    public static final String MODEL_4_0 = "4.0";
    public static final String MODEL_ZEROFG = "zerofg";

    private static final String TAG = "LosslessScaling";
    private static final String DLL_NAME = "Lossless.dll";
    private static final String DLL_NAME_V3_ALT = "lsfg-vk.dll";
    private static final String STORE_DIR = "lsfg";
    private static final String CACHE_FP32 = "shaders-fp32.cache";
    private static final String CACHE_FP16 = "shaders-fp16.cache";
    private static final String CACHE_V4 = "shaders-v4.cache";
    private static final String STAGED_DLL = "Lossless.staged";

    private static final String[] DRIVE_C_CANDIDATES = {
        "Program Files (x86)/Steam/steamapps/common/Lossless Scaling/" + DLL_NAME,
        "Program Files (x86)/Steam/steamapps/common/Lossless Scaling/" + DLL_NAME_V3_ALT,
        "Program Files/Steam/steamapps/common/Lossless Scaling/" + DLL_NAME,
        "Program Files/Steam/steamapps/common/Lossless Scaling/" + DLL_NAME_V3_ALT,
        "Program Files (x86)/Lossless Scaling/" + DLL_NAME,
        "Program Files/Lossless Scaling/" + DLL_NAME,
    };

    private static final String[] DRIVE_ROOT_CANDIDATES = {
        "SteamLibrary/steamapps/common/Lossless Scaling/" + DLL_NAME,
        "SteamLibrary/steamapps/common/Lossless Scaling/" + DLL_NAME_V3_ALT,
        "steamapps/common/Lossless Scaling/" + DLL_NAME,
        "steamapps/common/Lossless Scaling/" + DLL_NAME_V3_ALT,
        "Steam/steamapps/common/Lossless Scaling/" + DLL_NAME,
        "Lossless Scaling/" + DLL_NAME,
        DLL_NAME,
        DLL_NAME_V3_ALT,
    };

    private static Boolean gpuSupported = null;
    private static String gpuSupportedDriver = null;

    static {
        System.loadLibrary("winlator");
    }

    private LosslessScaling() {}

    public static String normalizeModel(String model) {
        if (MODEL_ZEROFG.equals(model)) return MODEL_ZEROFG;
        if (MODEL_4_0.equals(model)) return MODEL_4_0;
        return MODEL_3_1;
    }

    public static File getStoreDir(Context context) {
        return new File(context.getFilesDir(), STORE_DIR);
    }

    public static String getZeroFgCacheSpec(Context context) {
        File store = getStoreDir(context);
        if (!store.isDirectory()) {
            // Best effort; pipeline cache is optional if directory creation fails.
            store.mkdirs();
        }
        return "zerofg:" + new File(store, "zerofg").getAbsolutePath();
    }

    public static File getCacheFile(Context context, boolean fp16) {
        return new File(getStoreDir(context), fp16 ? CACHE_FP16 : CACHE_FP32);
    }

    public static File getV4CacheFile(Context context) {
        return new File(getStoreDir(context), CACHE_V4);
    }

    public static File resolveCacheFile(Context context, boolean preferFp16) {
        File preferred = getCacheFile(context, preferFp16);
        if (preferred.isFile()) return preferred;
        File fallback = getCacheFile(context, !preferFp16);
        return fallback.isFile() ? fallback : null;
    }

    public static boolean isV3Installed(Context context) {
        return resolveCacheFile(context, false) != null;
    }

    public static boolean isV4Installed(Context context) {
        return getV4CacheFile(context).isFile();
    }

    public static boolean isInstalled(Context context) {
        return isV3Installed(context) || isV4Installed(context);
    }

    /**
     * Resolve the active cache path for the requested frame-gen model ("3.1", "4.0", or "zerofg")
     * and precision. ZeroFG 1.3 uses built-in SPIR-V shaders and requires no external Lossless.dll.
     */
    public static String resolveCachePath(Context context, String model, boolean preferFp16) {
        if (MODEL_ZEROFG.equals(model)) {
            return getZeroFgCacheSpec(context);
        }
        final boolean wantV4 = MODEL_4_0.equals(model);
        if (wantV4 && isV4Installed(context)) {
            File v4 = getV4CacheFile(context);
            return preferFp16 ? (v4.getAbsolutePath() + "#fp16") : v4.getAbsolutePath();
        }
        File v3 = resolveCacheFile(context, true);
        if (v3 != null) {
            return v3.getAbsolutePath();
        }
        if (isV4Installed(context)) {
            File v4 = getV4CacheFile(context);
            return preferFp16 ? (v4.getAbsolutePath() + "#fp16") : v4.getAbsolutePath();
        }
        return getZeroFgCacheSpec(context);
    }

    public static String installedModelsSummary(Context context) {
        boolean has3 = isV3Installed(context);
        boolean has4 = isV4Installed(context);
        if (has3 && has4) return "LSFG 3.1 + 4.0";
        if (has4) return "LSFG 4.0";
        if (has3) return "LSFG 3.1";
        return "";
    }

    public static int getStatus(Context context, boolean preferFp16) {
        if (isV4Installed(context) && nativeInspectV4Cache(getV4CacheFile(context).getAbsolutePath()) == STATUS_OK) {
            return STATUS_OK;
        }
        File cache = resolveCacheFile(context, preferFp16);
        if (cache == null) return STATUS_NOT_INSTALLED;
        return nativeInspectCache(cache.getAbsolutePath());
    }

    public static boolean isCacheStale(Context context, File dll) {
        if (dll == null || !dll.isFile()) return false;
        final String path = dll.getAbsolutePath();
        final boolean dllIsV4 = nativeValidateV4Dll(path) == STATUS_OK;
        final boolean dllIsV3 = nativeValidateDll(path) == STATUS_OK;

        if (dllIsV4) {
            File v4 = getV4CacheFile(context);
            if (!v4.isFile() || !nativeV4CacheMatchesSource(v4.getAbsolutePath(), path)) {
                return true;
            }
        }
        if (dllIsV3) {
            File v3 = resolveCacheFile(context, true);
            if (v3 == null || !nativeCacheMatchesSource(v3.getAbsolutePath(), path)) {
                return true;
            }
        }
        return false;
    }

    public static int getVariant(Context context, boolean preferFp16) {
        if (isV4Installed(context)) return VARIANT_V4;
        File cache = resolveCacheFile(context, preferFp16);
        if (cache == null) return VARIANT_NONE;
        return nativeCacheVariant(cache.getAbsolutePath());
    }

    public static int dllVariant(File dll) {
        if (dll == null || !dll.isFile()) return VARIANT_NONE;
        final String path = dll.getAbsolutePath();
        if (nativeValidateV4Dll(path) == STATUS_OK) return VARIANT_V4;
        return nativeDllVariant(path);
    }

    public static int variantRank(int variant) {
        switch (variant) {
            case VARIANT_V4: return 4;
            case VARIANT_FP16: return 3;
            case VARIANT_FP32: return 2;
            case VARIANT_DXBC: return 1;
            default: return 0;
        }
    }

    public static String variantName(int variant) {
        switch (variant) {
            case VARIANT_V4: return "lsfg-4.0";
            case VARIANT_FP16: return "spirv-fp16";
            case VARIANT_FP32: return "spirv-fp32";
            case VARIANT_DXBC: return "dxbc-translated";
            default: return "none";
        }
    }

    public static int validate(File dll) {
        if (dll == null || !dll.isFile()) return STATUS_NOT_INSTALLED;
        final String path = dll.getAbsolutePath();
        if (nativeValidateV4Dll(path) == STATUS_OK) return STATUS_OK;
        return nativeValidateDll(path);
    }

    /**
     * Installs LSFG 4.0 and/or LSFG 3.1 caches from the given DLL without deleting the other
     * model's existing cache, allowing both LSFG 3.1 and LSFG 4.0 to coexist side by side.
     */
    public static int installFrom(Context context, File dll) {
        if (dll == null || !dll.isFile()) return STATUS_NOT_INSTALLED;

        File store = getStoreDir(context);
        if (!store.isDirectory() && !store.mkdirs()) return STATUS_CACHE_UNUSABLE;
        File kept = new File(store, DLL_NAME);
        if (!dll.getAbsolutePath().equals(kept.getAbsolutePath())) {
            try (java.io.InputStream in = new java.io.FileInputStream(dll);
                    java.io.OutputStream out = new java.io.FileOutputStream(kept)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            } catch (java.io.IOException ignored) {
            }
        }

        final String source = dll.getAbsolutePath();
        final int v4Check = nativeValidateV4Dll(source);
        final int v3Check = nativeValidateDll(source);

        boolean installedAny = false;
        int lastError = STATUS_MISSING_SHADERS;

        if (v4Check == STATUS_OK) {
            File v4 = getV4CacheFile(context);
            int st = nativeBuildV4Cache(source, v4.getAbsolutePath());
            if (st == STATUS_OK) {
                installedAny = true;
                logInstalled(dll, VARIANT_V4, false);
            } else {
                lastError = st;
            }
        } else {
            lastError = v4Check;
        }

        if (v3Check == STATUS_OK) {
            File fp32 = getCacheFile(context, false);
            File fp16 = getCacheFile(context, true);
            deleteQuietly(fp32);
            deleteQuietly(fp16);

            int st = nativeBuildCache(source, fp32.getAbsolutePath(), false);
            if (st != STATUS_OK) {
                deleteQuietly(fp32);
                if (!installedAny) return st;
            } else if (nativeCacheVariant(fp32.getAbsolutePath()) == VARIANT_FP16) {
                if (fp32.renameTo(fp16)) {
                    installedAny = true;
                    logInstalled(dll, VARIANT_FP16, false);
                } else {
                    deleteQuietly(fp32);
                    if (!installedAny) return STATUS_CACHE_UNUSABLE;
                }
            } else {
                boolean hasFp16Alt = nativeBuildCache(source, fp16.getAbsolutePath(), true) == STATUS_OK
                        && nativeCacheVariant(fp16.getAbsolutePath()) == VARIANT_FP16;
                if (!hasFp16Alt) deleteQuietly(fp16);
                installedAny = true;
                logInstalled(dll, nativeCacheVariant(fp32.getAbsolutePath()), hasFp16Alt);
            }
        } else if (!installedAny && v3Check != STATUS_MISSING_SHADERS) {
            lastError = v3Check;
        }

        return installedAny ? STATUS_OK : lastError;
    }

    public static int installFrom(Context context, Uri uri) {
        if (uri == null) return STATUS_NOT_INSTALLED;

        File staged = new File(context.getCacheDir(), STORE_DIR + File.separator + STAGED_DLL);
        File parent = staged.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            return STATUS_CACHE_UNUSABLE;
        }

        try {
            copyToFile(context, uri, staged);
        } catch (IOException e) {
            deleteQuietly(staged);
            Log.w(TAG, "Unable to stage the selected file", e);
            return STATUS_UNREADABLE_FILE;
        }

        try {
            return installFrom(context, staged);
        } finally {
            deleteQuietly(staged);
        }
    }

    public static boolean remove(Context context) {
        boolean removed = deleteQuietly(getCacheFile(context, false));
        removed |= deleteQuietly(getCacheFile(context, true));
        removed |= deleteQuietly(getV4CacheFile(context));
        return removed;
    }

    public static List<File> findInContainers(Collection<Container> containers) {
        LinkedHashSet<File> found = new LinkedHashSet<>();
        if (containers == null) return new ArrayList<>(found);

        for (Container container : containers) {
            if (container == null || container.getRootDir() == null) continue;

            File driveC = new File(container.getRootDir(), ".wine/drive_c");
            for (String candidate : DRIVE_C_CANDIDATES) {
                addIfReadable(found, new File(driveC, candidate));
            }

            for (String[] drive : container.drivesIterator()) {
                if (drive.length < 2 || drive[1] == null || drive[1].isEmpty()) continue;
                File root = new File(drive[1]);
                for (String candidate : DRIVE_ROOT_CANDIDATES) {
                    addIfReadable(found, new File(root, candidate));
                }
            }
        }
        return new ArrayList<>(found);
    }

    public static boolean isSupportedByGpu(Context context, String driverName) {
        final String key = driverName == null ? "" : driverName;
        if (gpuSupported != null && key.equals(gpuSupportedDriver)) return gpuSupported;

        boolean supported = nativeSupportsFrameGeneration(driverName, context);
        gpuSupported = supported;
        gpuSupportedDriver = key;
        return supported;
    }

    public static void invalidateGpuSupport() {
        gpuSupported = null;
        gpuSupportedDriver = null;
    }

    private static void logInstalled(File source, int variant, boolean bothVariants) {
        if (!ApplicationLogGate.isEnabled()) return;
        Log.i(TAG, "Shader cache built from " + source.getAbsolutePath()
                + " (" + source.length() + " bytes): variant=" + variantName(variant)
                + (bothVariants ? " (fp16 alternate available)" : ""));
    }

    private static void addIfReadable(LinkedHashSet<File> target, File candidate) {
        if (candidate.isFile() && candidate.canRead()) target.add(candidate);
    }

    private static void copyToFile(Context context, Uri uri, File destination) throws IOException {
        try (InputStream input = context.getContentResolver().openInputStream(uri)) {
            if (input == null) throw new IOException("openInputStream returned null");
            try (OutputStream output = new FileOutputStream(destination)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = input.read(buffer)) > 0) output.write(buffer, 0, read);
                output.flush();
            }
        }
    }

    private static boolean deleteQuietly(File file) {
        return file != null && file.isFile() && file.delete();
    }

    private static native int nativeValidateDll(String dllPath);

    private static native int nativeDllVariant(String dllPath);

    private static native int nativeBuildCache(String dllPath, String cachePath,
                                               boolean preferFp16);

    private static native int nativeInspectCache(String cachePath);

    private static native int nativeCacheVariant(String cachePath);

    private static native boolean nativeCacheMatchesSource(String cachePath, String dllPath);

    private static native int nativeValidateV4Dll(String dllPath);

    private static native int nativeBuildV4Cache(String dllPath, String cachePath);

    private static native int nativeInspectV4Cache(String cachePath);

    private static native boolean nativeV4CacheMatchesSource(String cachePath, String dllPath);

    private static native boolean nativeSupportsFrameGeneration(String driverName, Context context);
}
