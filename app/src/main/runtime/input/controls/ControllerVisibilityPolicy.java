package com.winlator.cmod.runtime.input.controls;

import android.content.Context;
import android.content.SharedPreferences;
import android.view.InputDevice;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.preference.PreferenceManager;
import com.winlator.cmod.runtime.container.Container;
import com.winlator.cmod.runtime.container.Shortcut;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Resolves and enforces which controllers (physical Android/SDL gamepads and/or the virtual
 * on-screen gamepad) are exposed to a running game.
 *
 * <p>Precedence rules:
 *
 * <ul>
 *   <li>Independent setting lookup: Game (Shortcut) &gt; Container &gt; Global.
 *   <li>If Global's {@code globalOverride} is disabled, the active independent setting wins.
 *   <li>If Global's {@code globalOverride} is enabled, Global overrides the active independent
 *       setting UNLESS that independent setting has {@code neverOverride == true}.
 * </ul>
 */
public final class ControllerVisibilityPolicy {
  public static final String PREF_MODE = "controller_visibility_mode";
  public static final String PREF_LABEL = "controller_visibility_label";
  public static final String PREF_HIDE_VIRTUAL = "controller_visibility_hide_virtual";
  public static final String PREF_GLOBAL_OVERRIDE = "controller_visibility_global_override";
  public static final String PREF_KNOWN_DEVICES = "controller_visibility_known_devices";

  public static final String EXTRA_MODE = "controllerVisibilityMode";
  public static final String EXTRA_LABEL = "controllerVisibilityLabel";
  public static final String EXTRA_HIDE_VIRTUAL = "controllerVisibilityHideVirtual";
  public static final String EXTRA_NEVER_OVERRIDE = "controllerVisibilityNeverOverride";

  public static final String MODE_INHERIT = "";
  public static final String MODE_ALL = "all";
  public static final String MODE_VIRTUAL_ONLY = "virtual";
  public static final String MODE_NONE = "none";
  public static final String DEVICE_PREFIX = "device:";

  public enum Source {
    GLOBAL,
    CONTAINER,
    GAME,
  }

  public static final class DetectedController {
    @NonNull public final String id;
    @NonNull public final String name;
    public final boolean connected;

    public DetectedController(@NonNull String id, @NonNull String name, boolean connected) {
      this.id = id;
      this.name = name;
      this.connected = connected;
    }

    @NonNull
    public String toModeValue() {
      return DEVICE_PREFIX + id;
    }
  }

  public static final class GlobalConfig {
    @NonNull public final String mode;
    @NonNull public final String label;
    public final boolean hideVirtual;
    public final boolean globalOverride;

    public GlobalConfig(
        @Nullable String mode, @Nullable String label, boolean hideVirtual, boolean globalOverride) {
      this.mode = normalizeConcreteMode(mode);
      this.label = label != null ? label : "";
      this.hideVirtual = normalizeHideVirtual(this.mode, hideVirtual);
      this.globalOverride = globalOverride;
    }
  }

  public static final class ScopedConfig {
    @NonNull public final String mode;
    @NonNull public final String label;
    public final boolean hideVirtual;
    public final boolean neverOverride;

    public ScopedConfig(
        @Nullable String mode, @Nullable String label, boolean hideVirtual, boolean neverOverride) {
      this.mode = normalizeScopedMode(mode);
      this.label = label != null ? label : "";
      this.hideVirtual = this.mode.isEmpty() ? hideVirtual : normalizeHideVirtual(this.mode, hideVirtual);
      this.neverOverride = neverOverride;
    }

    public boolean hasCustom() {
      return !mode.isEmpty();
    }
  }

  public static final class EffectivePolicy {
    @NonNull public final String mode;
    @NonNull public final String label;
    public final boolean hideVirtual;
    @NonNull public final Source source;
    public final boolean protectedFromOverride;

    public EffectivePolicy(
        @Nullable String mode,
        @Nullable String label,
        boolean hideVirtual,
        @NonNull Source source,
        boolean protectedFromOverride) {
      this.mode = normalizeConcreteMode(mode);
      this.label = label != null ? label : "";
      this.hideVirtual = normalizeHideVirtual(this.mode, hideVirtual);
      this.source = source;
      this.protectedFromOverride = protectedFromOverride;
    }

    @NonNull
    public static EffectivePolicy unrestricted() {
      return new EffectivePolicy(MODE_ALL, "", false, Source.GLOBAL, false);
    }

    public boolean isUnrestricted() {
      return MODE_ALL.equals(mode) && !hideVirtual;
    }

    public boolean isHideAll() {
      return MODE_NONE.equals(mode);
    }

    public boolean isVirtualOnly() {
      return MODE_VIRTUAL_ONLY.equals(mode);
    }

    public boolean isSpecificPhysicalDevice() {
      return mode.startsWith(DEVICE_PREFIX) && mode.length() > DEVICE_PREFIX.length();
    }

    @Nullable
    public String getTargetDeviceId() {
      return isSpecificPhysicalDevice() ? mode.substring(DEVICE_PREFIX.length()) : null;
    }

    public boolean isVirtualGamepadAllowed() {
      if (MODE_NONE.equals(mode)) {
        return false;
      }
      if (MODE_VIRTUAL_ONLY.equals(mode)) {
        return true;
      }
      return !hideVirtual;
    }

    public boolean isPhysicalDeviceAllowed(@Nullable String deviceIdentifier) {
      if (MODE_NONE.equals(mode) || MODE_VIRTUAL_ONLY.equals(mode)) {
        return false;
      }
      if (MODE_ALL.equals(mode)) {
        return true;
      }
      if (isSpecificPhysicalDevice()) {
        if (deviceIdentifier == null || deviceIdentifier.isEmpty()) {
          return false;
        }
        return getTargetDeviceId().equals(deviceIdentifier);
      }
      return true;
    }

    public boolean isPhysicalDeviceAllowed(@Nullable InputDevice device) {
      if (device == null || !ExternalController.isGameController(device)) {
        return false;
      }
      return isPhysicalDeviceAllowed(ExternalController.getPhysicalDeviceIdentifier(device));
    }

    public boolean isSdlPadAllowed(@Nullable ExternalController pad) {
      if (pad == null) {
        return false;
      }
      return isPhysicalDeviceAllowed(pad.getId());
    }

    public int getMaxVisibleSlots(int configuredNumControllers) {
      int clamped = Math.max(1, Math.min(configuredNumControllers, 4));
      if (MODE_NONE.equals(mode)) {
        return 0;
      }
      if (MODE_VIRTUAL_ONLY.equals(mode)) {
        return 1;
      }
      if (isSpecificPhysicalDevice()) {
        return hideVirtual ? 1 : Math.min(clamped, 2);
      }
      return clamped;
    }

    /**
     * Returns whether empty {@code /dev/input/eventN} slots should be pre-created before any
     * matching controller is connected.
     */
    public boolean shouldPrecreateEmptySlots() {
      if (MODE_NONE.equals(mode)) {
        return false;
      }
      if (MODE_VIRTUAL_ONLY.equals(mode)) {
        return true;
      }
      if (isSpecificPhysicalDevice()) {
        return false;
      }
      return !hideVirtual;
    }

    /**
     * Returns whether an active physical controller's evdev/udev slot should stay alive (reset to
     * neutral rather than destroyed) when the controller disconnects/sleeps, so Proton 11.0-2 games
     * keep P1 bound seamlessly when the controller wakes back up.
     */
    public boolean shouldKeepSlotAliveOnDisconnect() {
      return isSpecificPhysicalDevice();
    }
  }

  private ControllerVisibilityPolicy() {}

  @NonNull
  public static String normalizeConcreteMode(@Nullable String rawMode) {
    if (rawMode == null) {
      return MODE_ALL;
    }
    String trimmed = rawMode.trim();
    if (trimmed.isEmpty() || "inherit".equalsIgnoreCase(trimmed) || MODE_ALL.equalsIgnoreCase(trimmed)) {
      return MODE_ALL;
    }
    if (MODE_VIRTUAL_ONLY.equalsIgnoreCase(trimmed)) {
      return MODE_VIRTUAL_ONLY;
    }
    if (MODE_NONE.equalsIgnoreCase(trimmed)) {
      return MODE_NONE;
    }
    if (trimmed.startsWith(DEVICE_PREFIX) && trimmed.length() > DEVICE_PREFIX.length()) {
      return trimmed;
    }
    return MODE_ALL;
  }

  @NonNull
  public static String normalizeScopedMode(@Nullable String rawMode) {
    if (rawMode == null) {
      return MODE_INHERIT;
    }
    String trimmed = rawMode.trim();
    if (trimmed.isEmpty() || "inherit".equalsIgnoreCase(trimmed)) {
      return MODE_INHERIT;
    }
    return normalizeConcreteMode(trimmed);
  }

  public static boolean normalizeHideVirtual(@NonNull String concreteMode, boolean hideVirtual) {
    if (MODE_NONE.equals(concreteMode)) {
      return true;
    }
    if (MODE_VIRTUAL_ONLY.equals(concreteMode)) {
      return false;
    }
    return hideVirtual;
  }

  public static boolean isHideVirtualEditable(@Nullable String mode) {
    String normalized = normalizeScopedMode(mode);
    return MODE_ALL.equals(normalized)
        || (normalized.startsWith(DEVICE_PREFIX) && normalized.length() > DEVICE_PREFIX.length());
  }

  public static boolean defaultHideVirtualForMode(@Nullable String mode) {
    String normalized = normalizeScopedMode(mode);
    if (MODE_NONE.equals(normalized)) {
      return true;
    }
    if (MODE_VIRTUAL_ONLY.equals(normalized)) {
      return false;
    }
    return normalized.startsWith(DEVICE_PREFIX);
  }

  @NonNull
  public static EffectivePolicy resolve(
      @NonNull GlobalConfig global,
      @Nullable ScopedConfig container,
      @Nullable ScopedConfig shortcut) {
    ScopedConfig independent = null;
    Source independentSource = Source.GLOBAL;

    if (shortcut != null && shortcut.hasCustom()) {
      independent = shortcut;
      independentSource = Source.GAME;
    } else if (container != null && container.hasCustom()) {
      independent = container;
      independentSource = Source.CONTAINER;
    }

    if (independent == null) {
      return new EffectivePolicy(global.mode, global.label, global.hideVirtual, Source.GLOBAL, false);
    }

    if (global.globalOverride) {
      if (independent.neverOverride) {
        return new EffectivePolicy(
            independent.mode, independent.label, independent.hideVirtual, independentSource, true);
      }
      return new EffectivePolicy(global.mode, global.label, global.hideVirtual, Source.GLOBAL, false);
    }

    return new EffectivePolicy(
        independent.mode,
        independent.label,
        independent.hideVirtual,
        independentSource,
        independent.neverOverride);
  }

  @NonNull
  public static EffectivePolicy resolve(
      @NonNull Context context, @Nullable Container container, @Nullable Shortcut shortcut) {
    SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
    return resolve(loadGlobal(prefs), loadContainer(container), loadShortcut(shortcut));
  }

  @NonNull
  public static GlobalConfig loadGlobal(@NonNull SharedPreferences prefs) {
    String mode = prefs.getString(PREF_MODE, MODE_ALL);
    String label = prefs.getString(PREF_LABEL, "");
    boolean hideVirtual = prefs.getBoolean(PREF_HIDE_VIRTUAL, false);
    boolean globalOverride = prefs.getBoolean(PREF_GLOBAL_OVERRIDE, false);
    return new GlobalConfig(mode, label, hideVirtual, globalOverride);
  }

  public static void saveGlobal(@NonNull SharedPreferences prefs, @NonNull GlobalConfig config) {
    prefs
        .edit()
        .putString(PREF_MODE, config.mode)
        .putString(PREF_LABEL, config.label)
        .putBoolean(PREF_HIDE_VIRTUAL, config.hideVirtual)
        .putBoolean(PREF_GLOBAL_OVERRIDE, config.globalOverride)
        .apply();
  }

  @Nullable
  public static ScopedConfig loadContainer(@Nullable Container container) {
    if (container == null) {
      return null;
    }
    return new ScopedConfig(
        container.getExtra(EXTRA_MODE, MODE_INHERIT),
        container.getExtra(EXTRA_LABEL, ""),
        "1".equals(container.getExtra(EXTRA_HIDE_VIRTUAL, "0")),
        "1".equals(container.getExtra(EXTRA_NEVER_OVERRIDE, "0")));
  }

  public static void saveContainer(@NonNull Container container, @NonNull ScopedConfig config) {
    if (!config.hasCustom()) {
      container.putExtra(EXTRA_MODE, null);
      container.putExtra(EXTRA_LABEL, null);
      container.putExtra(EXTRA_HIDE_VIRTUAL, null);
      container.putExtra(EXTRA_NEVER_OVERRIDE, null);
    } else {
      container.putExtra(EXTRA_MODE, config.mode);
      container.putExtra(EXTRA_LABEL, config.label.isEmpty() ? null : config.label);
      container.putExtra(EXTRA_HIDE_VIRTUAL, config.hideVirtual ? "1" : "0");
      container.putExtra(EXTRA_NEVER_OVERRIDE, config.neverOverride ? "1" : "0");
    }
  }

  @Nullable
  public static ScopedConfig loadShortcut(@Nullable Shortcut shortcut) {
    if (shortcut == null) {
      return null;
    }
    return new ScopedConfig(
        shortcut.getExtra(EXTRA_MODE, MODE_INHERIT),
        shortcut.getExtra(EXTRA_LABEL, ""),
        "1".equals(shortcut.getExtra(EXTRA_HIDE_VIRTUAL, "0")),
        "1".equals(shortcut.getExtra(EXTRA_NEVER_OVERRIDE, "0")));
  }

  public static void saveShortcut(@NonNull Shortcut shortcut, @NonNull ScopedConfig config) {
    if (!config.hasCustom()) {
      shortcut.putExtra(EXTRA_MODE, null);
      shortcut.putExtra(EXTRA_LABEL, null);
      shortcut.putExtra(EXTRA_HIDE_VIRTUAL, null);
      shortcut.putExtra(EXTRA_NEVER_OVERRIDE, null);
    } else {
      shortcut.putExtra(EXTRA_MODE, config.mode);
      shortcut.putExtra(EXTRA_LABEL, config.label.isEmpty() ? null : config.label);
      shortcut.putExtra(EXTRA_HIDE_VIRTUAL, config.hideVirtual ? "1" : "0");
      shortcut.putExtra(EXTRA_NEVER_OVERRIDE, config.neverOverride ? "1" : "0");
    }
  }

  @NonNull
  public static List<DetectedController> getAvailablePhysicalControllers(
      @NonNull Context context,
      @Nullable List<ExternalController> extraSdlControllers,
      @Nullable String savedMode,
      @Nullable String savedLabel) {
    SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
    LinkedHashMap<String, DetectedController> devices = new LinkedHashMap<>();

    int[] deviceIds = InputDevice.getDeviceIds();
    Map<String, InputDevice> bestById = new LinkedHashMap<>();
    for (int deviceId : deviceIds) {
      InputDevice device = InputDevice.getDevice(deviceId);
      if (device == null || !ExternalController.isGameController(device)) {
        continue;
      }
      String identifier = ExternalController.getPhysicalDeviceIdentifier(device);
      if (identifier == null || identifier.isEmpty()) {
        continue;
      }
      InputDevice current = bestById.get(identifier);
      if (current == null || device.getMotionRanges().size() > current.getMotionRanges().size()) {
        bestById.put(identifier, device);
      }
    }

    for (Map.Entry<String, InputDevice> entry : bestById.entrySet()) {
      String id = entry.getKey();
      String name = entry.getValue().getName();
      if (name == null || name.trim().isEmpty()) {
        name = id;
      }
      devices.put(id, new DetectedController(id, name.trim(), true));
    }

    if (extraSdlControllers != null) {
      for (ExternalController pad : extraSdlControllers) {
        if (pad == null || pad.getId() == null || pad.getId().isEmpty()) {
          continue;
        }
        String name = pad.getName() != null && !pad.getName().trim().isEmpty()
            ? pad.getName().trim()
            : pad.getId();
        devices.put(pad.getId(), new DetectedController(pad.getId(), name, true));
      }
    }

    rememberKnownDevices(prefs, devices);

    Map<String, String> known = loadKnownDevices(prefs);
    for (Map.Entry<String, String> entry : known.entrySet()) {
      if (!devices.containsKey(entry.getKey())) {
        devices.put(entry.getKey(), new DetectedController(entry.getKey(), entry.getValue(), false));
      }
    }

    if (savedMode != null && savedMode.startsWith(DEVICE_PREFIX)) {
      String savedId = savedMode.substring(DEVICE_PREFIX.length());
      if (!savedId.isEmpty() && !devices.containsKey(savedId)) {
        String fallbackName =
            savedLabel != null && !savedLabel.trim().isEmpty() ? savedLabel.trim() : savedId;
        devices.put(savedId, new DetectedController(savedId, fallbackName, false));
      }
    }

    return new ArrayList<>(devices.values());
  }

  private static Map<String, String> loadKnownDevices(@NonNull SharedPreferences prefs) {
    String raw = prefs.getString(PREF_KNOWN_DEVICES, "");
    if (raw == null || raw.isEmpty()) {
      return Collections.emptyMap();
    }
    LinkedHashMap<String, String> map = new LinkedHashMap<>();
    try {
      JSONObject json = new JSONObject(raw);
      for (Iterator<String> it = json.keys(); it.hasNext(); ) {
        String key = it.next();
        String val = json.optString(key, "");
        if (!key.isEmpty() && !val.isEmpty()) {
          map.put(key, val);
        }
      }
    } catch (JSONException ignored) {
    }
    return map;
  }

  private static void rememberKnownDevices(
      @NonNull SharedPreferences prefs, @NonNull Map<String, DetectedController> connected) {
    if (connected.isEmpty()) {
      return;
    }
    Map<String, String> existing = new LinkedHashMap<>(loadKnownDevices(prefs));
    boolean changed = false;
    for (DetectedController item : connected.values()) {
      String prev = existing.get(item.id);
      if (!item.name.equals(prev)) {
        existing.put(item.id, item.name);
        changed = true;
      }
    }
    if (!changed) {
      return;
    }
    JSONObject json = new JSONObject();
    try {
      for (Map.Entry<String, String> entry : existing.entrySet()) {
        json.put(entry.getKey(), entry.getValue());
      }
      prefs.edit().putString(PREF_KNOWN_DEVICES, json.toString()).apply();
    } catch (JSONException ignored) {
    }
  }
}
