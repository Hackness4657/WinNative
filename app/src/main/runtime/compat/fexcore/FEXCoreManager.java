package com.winlator.cmod.runtime.compat.fexcore;

import android.content.Context;
import android.widget.Spinner;
import com.winlator.cmod.R;
import com.winlator.cmod.runtime.content.ContentProfile;
import com.winlator.cmod.runtime.content.ContentsManager;
import com.winlator.cmod.runtime.display.environment.ImageFs;
import com.winlator.cmod.shared.android.AppUtils;
import com.winlator.cmod.shared.io.FileUtils;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

public abstract class FEXCoreManager {
  private static final String[] APP_CONFIG_EXE_NAMES = {
    "RockstarService.exe",
    "RockstarSteamHelper.exe",
    "SocialClubHelper.exe",
    "UplayWebCore.exe",
    "steamservice.exe",
    "steamwebhelper.exe",
    "steam.exe",
  };

  private static final String[] WEBVIEW_LAUNCHER_EXE_NAMES = {
    "FfxivLauncherTC.exe",
    "ffxivlaunchertc.exe",
    "ffxivlauncher.exe",
    "ffxivlauncher64.exe",
    "msedgewebview2.exe",
  };

  private static final String[] FFXIV_GAME_EXE_NAMES = {
    "ffxiv_dx11.exe",
    "ffxiv.exe",
  };

  private static final String APP_CONFIG_CONTENT =
      "{\n"
          + "  \"Config\": {\n"
          + "    \"Multiblock\": \"0\",\n"
          + "    \"X87ReducedPrecision\": \"1\",\n"
          + "    \"VectorTSOEnabled\": \"1\",\n"
          + "    \"HalfBarrierTSOEnabled\": \"1\",\n"
          + "    \"MonoHacks\": \"0\"\n"
          + "  }\n"
          + "}\n";

  // WebView2 147 / Chromium-based launchers require full TSO + IEEE x87 precision to avoid hangs
  // while keeping Multiblock enabled for responsive UI; the launched game (e.g. ffxiv_dx11.exe)
  // stays on the container's fast Config.json preset.
  private static final String WEBVIEW_LAUNCHER_APP_CONFIG_CONTENT =
      "{\n"
          + "  \"Config\": {\n"
          + "    \"TSOEnabled\": \"1\",\n"
          + "    \"VectorTSOEnabled\": \"1\",\n"
          + "    \"MemcpySetTSOEnabled\": \"1\",\n"
          + "    \"HalfBarrierTSOEnabled\": \"1\",\n"
          + "    \"X87ReducedPrecision\": \"0\",\n"
          + "    \"Multiblock\": \"1\"\n"
          + "  }\n"
          + "}\n";

  // Fast Cmod 13.1.1 TSO override for FF14 game binaries when an existing container was left on
  // Compatibility/Stability for the launcher, so SSE/AVX loads avoid full VectorTSO barriers.
  private static final String FAST_GAME_APP_CONFIG_CONTENT =
      "{\n"
          + "  \"Config\": {\n"
          + "    \"TSOEnabled\": \"1\",\n"
          + "    \"VectorTSOEnabled\": \"0\",\n"
          + "    \"MemcpySetTSOEnabled\": \"0\",\n"
          + "    \"HalfBarrierTSOEnabled\": \"0\",\n"
          + "    \"X87ReducedPrecision\": \"1\",\n"
          + "    \"Multiblock\": \"1\"\n"
          + "  }\n"
          + "}\n";

  public static void loadFEXCoreVersion(
      Context context, ContentsManager contentsManager, Spinner spinner, String fexcoreVersion) {
    String[] originalItems = context.getResources().getStringArray(R.array.fexcore_version_entries);
    List<String> itemList = new ArrayList<>(Arrays.asList(originalItems));
    for (ContentProfile profile :
        contentsManager.getProfiles(ContentProfile.ContentType.CONTENT_TYPE_FEXCORE)) {
      String entryName = ContentsManager.getEntryName(profile);
      int firstDashIndex = entryName.indexOf('-');
      itemList.add(entryName.substring(firstDashIndex + 1));
    }
    AppUtils.setupThemedSpinner(spinner, context, itemList);
    AppUtils.setSpinnerSelectionFromValue(spinner, fexcoreVersion);
  }

  public static File ensureAppConfigOverrides(Context context) {
    return ensureAppConfigOverrides(context, null);
  }

  public static File ensureAppConfigOverrides(
      Context context, String effectiveContainerPreset) {
    try {
      ImageFs imageFs = ImageFs.find(context);
      File baseDir = new File(imageFs.home_path, ".fex-emu");
      List<File> appConfigDirs = new ArrayList<>();
      appConfigDirs.add(new File(baseDir, "AppConfig"));
      File driveC = new File(imageFs.getRootDir(), ImageFs.WINEPREFIX + "/drive_c");
      if (driveC.isDirectory()) {
        appConfigDirs.add(
            new File(
                imageFs.getRootDir(),
                ImageFs.WINEPREFIX
                    + "/drive_c/users/"
                    + ImageFs.USER
                    + "/AppData/Local/fex-emu/AppConfig"));
      }

      boolean protectGameFromSlowTso =
          FEXCorePreset.COMPATIBILITY.equals(effectiveContainerPreset)
              || FEXCorePreset.STABILITY.equals(effectiveContainerPreset);
      boolean hasExplicitPreset =
          effectiveContainerPreset != null && !effectiveContainerPreset.isEmpty();

      for (File appConfigDir : appConfigDirs) {
        appConfigDir.mkdirs();

        for (String exeName : APP_CONFIG_EXE_NAMES) {
          File appConfigFile = new File(appConfigDir, exeName + ".json");
          FileUtils.writeString(appConfigFile, APP_CONFIG_CONTENT);
        }
        for (String exeName : WEBVIEW_LAUNCHER_EXE_NAMES) {
          File appConfigFile = new File(appConfigDir, exeName + ".json");
          FileUtils.writeString(appConfigFile, WEBVIEW_LAUNCHER_APP_CONFIG_CONTENT);
        }
        for (String exeName : FFXIV_GAME_EXE_NAMES) {
          File appConfigFile = new File(appConfigDir, exeName + ".json");
          if (protectGameFromSlowTso) {
            FileUtils.writeString(appConfigFile, FAST_GAME_APP_CONFIG_CONTENT);
          } else if (hasExplicitPreset && appConfigFile.isFile()) {
            String existing = FileUtils.readString(appConfigFile);
            if (FAST_GAME_APP_CONFIG_CONTENT.equals(existing)) {
              appConfigFile.delete();
            }
          }
        }
      }

      return baseDir;
    } catch (Exception e) {
      return null;
    }
  }

  public static String findAppConfigExeName(String commandLine) {
    if (commandLine == null || commandLine.isEmpty()) return null;
    String lowerCommand = commandLine.toLowerCase(Locale.ENGLISH);
    for (String exeName : APP_CONFIG_EXE_NAMES) {
      if (lowerCommand.contains(exeName.toLowerCase(Locale.ENGLISH))) {
        return exeName;
      }
    }
    return null;
  }
}
