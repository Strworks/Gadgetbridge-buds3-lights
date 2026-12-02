/*  Copyright (C) 2026 Strworks

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version. */
package nodomain.freeyourgadget.gadgetbridge.devices.galaxy_buds;

import android.app.Activity;
import android.content.Context;
import android.net.Uri;

import androidx.annotation.NonNull;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

import nodomain.freeyourgadget.gadgetbridge.R;
import nodomain.freeyourgadget.gadgetbridge.activities.install.FwAppInstallerActivity;
import nodomain.freeyourgadget.gadgetbridge.activities.install.InstallActivity;
import nodomain.freeyourgadget.gadgetbridge.devices.InstallHandler;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;
import nodomain.freeyourgadget.gadgetbridge.model.GenericItem;
import nodomain.freeyourgadget.gadgetbridge.service.devices.galaxy_buds.GalaxyBudsFirmware;

/**
 * {@link InstallHandler} for a Samsung Galaxy Buds FOTA {@code .bin} image.
 * Validates the 0xCAFECAFE magic and parses segment headers so the installer
 * screen can tell the user what they are about to flash.
 */
public class GalaxyBudsInstallHandler implements InstallHandler {
    private static final Logger LOG = LoggerFactory.getLogger(GalaxyBudsInstallHandler.class);

    private static final long MAX_SIZE = 32L * 1024 * 1024;

    private final Context context;
    private final Uri uri;
    private GalaxyBudsFirmware firmware;
    private String errorMessage;

    public GalaxyBudsInstallHandler(final Uri uri, final Context context) {
        this.context = context;
        this.uri = uri;
        try {
            final byte[] bytes = readAll(uri);
            firmware = GalaxyBudsFirmware.parse(bytes);
        } catch (final IOException e) {
            LOG.warn("Cannot read firmware URI", e);
            errorMessage = context.getString(R.string.fwinstaller_firmware_not_compatible_to_device);
        } catch (final GalaxyBudsFirmware.ParseException e) {
            LOG.info("Not a Galaxy Buds FOTA image: {}", e.getMessage());
            errorMessage = e.getMessage();
        }
    }

    private byte[] readAll(final Uri source) throws IOException {
        try (InputStream in = context.getContentResolver().openInputStream(source)) {
            if (in == null) throw new IOException("ContentResolver returned no stream for " + source);
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            final byte[] buf = new byte[32 * 1024];
            long total = 0;
            int n;
            while ((n = in.read(buf)) >= 0) {
                total += n;
                if (total > MAX_SIZE) {
                    throw new IOException("firmware larger than " + MAX_SIZE + " bytes; aborting");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    @NonNull
    @Override
    public Class<? extends Activity> getInstallActivity() {
        return FwAppInstallerActivity.class;
    }

    @Override
    public boolean isValid() {
        return firmware != null;
    }

    @Override
    public void validateInstallation(@NonNull final InstallActivity installActivity, @NonNull final GBDevice device) {
        if (firmware == null) {
            installActivity.setInfoText(errorMessage != null ? errorMessage
                    : context.getString(R.string.fwinstaller_firmware_not_compatible_to_device));
            installActivity.setInstallEnabled(false);
            return;
        }
        if (!device.isConnected() && !device.isInitialized()) {
            installActivity.setInfoText(context.getString(R.string.device_not_connected));
            installActivity.setInstallEnabled(false);
            return;
        }

        final GenericItem fwItem = new GenericItem();
        final String buildName = firmware.getBuildName();
        fwItem.setName(buildName != null ? buildName : context.getString(R.string.galaxy_buds_2_pro_firmware_title));
        fwItem.setDetails(context.getString(
                R.string.galaxy_buds_firmware_segments_summary,
                firmware.getSegmentsCount(),
                firmware.getTotalSize()));
        installActivity.setInstallItem(fwItem);

        installActivity.setInfoText(context.getString(
                R.string.galaxy_buds_firmware_ready_to_install,
                buildName != null ? buildName : "FOTA image"));
        installActivity.setInstallEnabled(true);
    }

    @Override
    public void onStartInstall(@NonNull final GBDevice device) {
        // All work happens in the device-support onInstallApp(uri, options).
    }

    public GalaxyBudsFirmware getFirmware() {
        return firmware;
    }
}
