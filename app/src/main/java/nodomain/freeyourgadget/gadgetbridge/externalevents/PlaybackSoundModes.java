/*  Copyright (C) 2026 Gadgetbridge contributors

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>. */
package nodomain.freeyourgadget.gadgetbridge.externalevents;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import nodomain.freeyourgadget.gadgetbridge.BuildConfig;
import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.R;
import nodomain.freeyourgadget.gadgetbridge.activities.devicesettings.DeviceSettingsPreferenceConst;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;
import nodomain.freeyourgadget.gadgetbridge.model.BatteryConfig;
import nodomain.freeyourgadget.gadgetbridge.model.BatteryState;

/// Sound modes (noise control) that a media player asks for while it plays
/// or pauses, for example active noise cancelling during music and ambient
/// sound while paused.
///
/// The player sends abstract modes; this class maps them to each device's
/// own setting and applies them through the normal device settings path, so
/// the device settings screen shows the same value. A device takes part only
/// after the user allowed it in that device's Intent API settings.
///
/// Protocol 1:
///  * {@link #ACTION_PLAYBACK}: extras {@code protocol} (int), {@code state}
///    ({@code playing}, {@code paused}, {@code stopped}), {@code mode}
///    (one of {@link Mode}), optional {@code reply_to} (package name).
///  * {@link #ACTION_STATUS_REQUEST}: extra {@code reply_to}.
///  * {@link #ACTION_STATUS} is sent back to {@code reply_to} after both, and
///    whenever an allowed device connects, so the player can send its current
///    state again. It is also sent when an allowed device disconnects or its
///    battery changes, so a player's home screen widget stays current.
///    Extras: {@code protocol}, {@code reason} ({@code request},
///    {@code applied}, {@code connected}, {@code disconnected},
///    {@code battery}), {@code devices} (JSON array). An allowed, connected
///    device lists {@code batteries}: objects with {@code kind} ({@code left},
///    {@code right}, {@code case} or {@code battery}), {@code level} (0-100)
///    and {@code charging}.
///
/// The {@code state} {@code manual} means the user picked the mode in the
/// player (for example a widget button) rather than playback changing it.
public final class PlaybackSoundModes {
    private static final Logger LOG = LoggerFactory.getLogger(PlaybackSoundModes.class);

    public static final int PROTOCOL = 1;

    public static final String ACTION_PLAYBACK = "nodomain.freeyourgadget.gadgetbridge.action.PLAYBACK_SOUND_MODE";
    public static final String ACTION_STATUS_REQUEST = "nodomain.freeyourgadget.gadgetbridge.action.SOUND_MODE_STATUS_REQUEST";
    public static final String ACTION_STATUS = "nodomain.freeyourgadget.gadgetbridge.action.SOUND_MODE_STATUS";

    public static final String EXTRA_PROTOCOL = "protocol";
    public static final String EXTRA_STATE = "state";
    public static final String EXTRA_MODE = "mode";
    public static final String EXTRA_REPLY_TO = "reply_to";
    public static final String EXTRA_REASON = "reason";
    public static final String EXTRA_DEVICES = "devices";
    public static final String EXTRA_APP_VERSION = "app_version";

    /// Per-device opt-in (device specific preferences).
    public static final String PREF_ALLOW = "third_party_apps_playback_sound_mode";

    /// Last player package that asked for replies (global preferences).
    private static final String PREF_REPLY_TO = "playback_sound_mode_reply_to";

    private static final String PACKAGE_PATTERN = "^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$";

    public enum Mode {
        OFF, ANC, AMBIENT, ADAPTIVE;

        @Nullable
        static Mode parse(@Nullable final String value) {
            if (value == null) return null;
            try {
                return valueOf(value.trim().toUpperCase(Locale.ROOT));
            } catch (final IllegalArgumentException e) {
                return null;
            }
        }

        String wire() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /// How one device type stores its sound mode.
    private record Mapping(String key, boolean bool, String off, String anc, String ambient,
                           @Nullable String adaptive) {
        List<Mode> modes() {
            final List<Mode> modes = new ArrayList<>();
            modes.add(Mode.OFF);
            if (anc != null) modes.add(Mode.ANC);
            if (ambient != null) modes.add(Mode.AMBIENT);
            if (adaptive != null) modes.add(Mode.ADAPTIVE);
            return modes;
        }

        /// The stored value for a mode, with the nearest supported fallback.
        @Nullable
        String valueFor(final Mode mode) {
            return switch (mode) {
                case OFF -> off;
                case ANC -> anc;
                case AMBIENT -> ambient != null ? ambient : off;
                case ADAPTIVE -> adaptive != null ? adaptive : anc;
            };
        }

        @Nullable
        Mode current(final SharedPreferences prefs) {
            final String value;
            if (bool) {
                if (!prefs.contains(key)) return null;
                value = String.valueOf(prefs.getBoolean(key, false));
            } else {
                value = prefs.getString(key, null);
            }
            if (value == null) return null;
            if (value.equals(adaptive)) return Mode.ADAPTIVE;
            if (value.equals(anc)) return Mode.ANC;
            if (value.equals(ambient)) return Mode.AMBIENT;
            if (value.equals(off)) return Mode.OFF;
            return null;
        }
    }

    /// The batteries last reported per device address, so unchanged
    /// battery events send nothing.
    private static final Map<String, String> SENT_BATTERIES = Collections.synchronizedMap(new HashMap<>());

    private PlaybackSoundModes() {
    }

    @Nullable
    private static Mapping mappingFor(@NonNull final GBDevice device) {
        return switch (device.getType()) {
            // Values from galaxy_buds_3_pro_noise_controls_options_values.
            case GALAXY_BUDS3_PRO -> new Mapping(
                    DeviceSettingsPreferenceConst.PREF_GALAXY_BUDS_PRO_NOISE_CONTROL,
                    false, "0", "1", "2", "3");
            // Values from galaxy_pro_noise_controls_options_values.
            case GALAXY_BUDS_PRO, GALAXY_BUDS2_PRO -> new Mapping(
                    DeviceSettingsPreferenceConst.PREF_GALAXY_BUDS_PRO_NOISE_CONTROL,
                    false, "0", "1", "2", null);
            case GALAXY_BUDS2 -> new Mapping(
                    DeviceSettingsPreferenceConst.PREF_GALAXY_BUDS_2_NOISE_CONTROL,
                    false, "0", "1", "2", null);
            // Buds Live only switch noise cancelling on or off.
            case GALAXY_BUDS_LIVE -> new Mapping(
                    DeviceSettingsPreferenceConst.PREF_GALAXY_BUDS_LIVE_ANC,
                    true, "false", "true", null, null);
            default -> null;
        };
    }

    public static boolean supports(@NonNull final GBDevice device) {
        return mappingFor(device) != null;
    }

    private static boolean allowed(@NonNull final GBDevice device) {
        return GBApplication.getDeviceSpecificSharedPrefs(device.getAddress())
                .getBoolean(PREF_ALLOW, false);
    }

    /// Applies [mode] on every connected, allowed device. Returns how many
    /// devices were changed.
    @SuppressLint("ApplySharedPref") // committed before the device reads it
    static int apply(@NonNull final Mode mode, @NonNull final String state) {
        int changed = 0;
        for (final GBDevice device : GBApplication.app().getDeviceManager().getDevices()) {
            final Mapping mapping = mappingFor(device);
            if (mapping == null || !device.isInitialized()) continue;
            if (!allowed(device)) {
                LOG.debug("Playback sound mode not allowed for {}", device.getAliasOrName());
                continue;
            }
            final String value = mapping.valueFor(mode);
            if (value == null) continue;
            final SharedPreferences prefs = GBApplication.getDeviceSpecificSharedPrefs(device.getAddress());
            final SharedPreferences.Editor editor = prefs.edit();
            if (mapping.bool()) {
                editor.putBoolean(mapping.key(), Boolean.parseBoolean(value));
            } else {
                editor.putString(mapping.key(), value);
            }
            editor.commit();
            // Always send: the earbuds can change mode by touch or by
            // Samsung's own app without Gadgetbridge noticing.
            LOG.info("Playback {}: setting {} on {} to {}", state, mapping.key(),
                    device.getAliasOrName(), value);
            GBApplication.deviceService(device).onSendConfiguration(mapping.key());
            changed++;
        }
        return changed;
    }

    static void rememberReplyTo(@Nullable final String replyTo) {
        if (!validPackage(replyTo)) return;
        final SharedPreferences prefs = GBApplication.getPrefs().getPreferences();
        if (replyTo.equals(prefs.getString(PREF_REPLY_TO, null))) return;
        prefs.edit().putString(PREF_REPLY_TO, replyTo).apply();
    }

    static boolean validPackage(@Nullable final String name) {
        return name != null && name.length() <= 255 && name.matches(PACKAGE_PATTERN);
    }

    /// Tells the player which devices take part, so it can explain what is
    /// missing. Devices the user did not allow are listed without address.
    static void sendStatus(@NonNull final Context context, @Nullable final String replyTo,
                           @NonNull final String reason) {
        if (!validPackage(replyTo)) return;
        final JSONArray devices = new JSONArray();
        for (final GBDevice device : GBApplication.app().getDeviceManager().getDevices()) {
            final Mapping mapping = mappingFor(device);
            if (mapping == null) continue;
            final boolean allowed = allowed(device);
            try {
                final JSONObject json = new JSONObject();
                json.put("name", device.getAliasOrName());
                json.put("connected", device.isInitialized());
                json.put("allowed", allowed);
                if (allowed) {
                    json.put("address", device.getAddress());
                    final JSONArray modes = new JSONArray();
                    for (final Mode mode : mapping.modes()) modes.put(mode.wire());
                    json.put("modes", modes);
                    final Mode current = mapping.current(
                            GBApplication.getDeviceSpecificSharedPrefs(device.getAddress()));
                    if (current != null) json.put("mode", current.wire());
                    if (device.isInitialized()) {
                        final JSONArray batteries = batteries(device);
                        json.put("batteries", batteries);
                        SENT_BATTERIES.put(device.getAddress(), batteries.toString());
                    }
                }
                devices.put(json);
            } catch (final JSONException e) {
                LOG.warn("Could not describe {}", device.getAliasOrName(), e);
            }
        }
        final Intent intent = new Intent(ACTION_STATUS);
        intent.setPackage(replyTo);
        intent.putExtra(EXTRA_PROTOCOL, PROTOCOL);
        intent.putExtra(EXTRA_REASON, reason);
        intent.putExtra(EXTRA_DEVICES, devices.toString());
        intent.putExtra(EXTRA_APP_VERSION, BuildConfig.VERSION_NAME);
        context.sendBroadcast(intent);
    }

    /// Called when a device finished connecting: the player resends its
    /// state, so the earbuds match what plays right now.
    public static void onDeviceInitialized(@NonNull final Context context, @NonNull final GBDevice device) {
        if (!supports(device) || !allowed(device)) return;
        final String replyTo = GBApplication.getPrefs().getPreferences().getString(PREF_REPLY_TO, null);
        if (replyTo == null) return;
        LOG.info("Asking {} for its playback state for {}", replyTo, device.getAliasOrName());
        sendStatus(context, replyTo, "connected");
    }

    /// Called when a device disconnected, so the player shows it is gone.
    public static void onDeviceDisconnected(@NonNull final Context context, @NonNull final GBDevice device) {
        if (!supports(device) || !allowed(device)) return;
        if (SENT_BATTERIES.remove(device.getAddress()) == null) return;
        final String replyTo = GBApplication.getPrefs().getPreferences().getString(PREF_REPLY_TO, null);
        if (replyTo == null) return;
        sendStatus(context, replyTo, "disconnected");
    }

    /// Called after a battery event; sends the status when a level or the
    /// charging state changed since the player heard it.
    public static void onBatteryChanged(@NonNull final Context context, @NonNull final GBDevice device) {
        if (!device.isInitialized() || !supports(device) || !allowed(device)) return;
        final String replyTo = GBApplication.getPrefs().getPreferences().getString(PREF_REPLY_TO, null);
        if (replyTo == null) return;
        final String batteries;
        try {
            batteries = batteries(device).toString();
        } catch (final JSONException e) {
            return;
        }
        if (batteries.equals(SENT_BATTERIES.get(device.getAddress()))) return;
        sendStatus(context, replyTo, "battery");
    }

    @NonNull
    private static JSONArray batteries(@NonNull final GBDevice device) throws JSONException {
        final JSONArray batteries = new JSONArray();
        final BatteryConfig[] configs = device.getDeviceCoordinator().getBatteryConfig(device);
        if (configs == null) return batteries;
        for (final BatteryConfig config : configs) {
            final int index = config.getBatteryIndex();
            final int level = device.getBatteryLevel(index);
            if (level == GBDevice.BATTERY_UNKNOWN) continue;
            final BatteryState state = device.getBatteryState(index);
            final JSONObject battery = new JSONObject();
            battery.put("kind", batteryKind(config.getBatteryLabel()));
            battery.put("level", level);
            battery.put("charging", state == BatteryState.BATTERY_CHARGING
                    || state == BatteryState.BATTERY_CHARGING_FULL);
            batteries.put(battery);
        }
        return batteries;
    }

    @NonNull
    private static String batteryKind(final int label) {
        if (label == R.string.left_earbud) return "left";
        if (label == R.string.right_earbud) return "right";
        if (label == R.string.battery_case) return "case";
        return "battery";
    }
}
