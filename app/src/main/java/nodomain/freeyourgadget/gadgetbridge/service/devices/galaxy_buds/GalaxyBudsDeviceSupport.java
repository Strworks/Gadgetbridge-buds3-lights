/*  Copyright (C) 2021-2024 Arjan Schrijver, Petr Vaněk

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
package nodomain.freeyourgadget.gadgetbridge.service.devices.galaxy_buds;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.Bundle;
import androidx.annotation.NonNull;
import nodomain.freeyourgadget.gadgetbridge.R;
import nodomain.freeyourgadget.gadgetbridge.activities.devicesettings.DeviceSettingsPreferenceConst;

import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;
import nodomain.freeyourgadget.gadgetbridge.model.DeviceType;
import nodomain.freeyourgadget.gadgetbridge.service.btbr.TransactionBuilder;
import nodomain.freeyourgadget.gadgetbridge.service.serial.AbstractHeadphoneSerialDeviceSupportV2;
import nodomain.freeyourgadget.gadgetbridge.util.GB;

public class GalaxyBudsDeviceSupport extends AbstractHeadphoneSerialDeviceSupportV2<GalaxyBudsProtocol> {
    private final Handler debugHandler = new Handler(Looper.getMainLooper());
    private final AtomicInteger debugGeneration = new AtomicInteger();
    private volatile boolean debugRunning;
    private volatile long experimentOnReports;
    private volatile boolean stopOnReport = true;
    private volatile GalaxyBudsFotaSession fotaSession;

    private Buds3LightDiagnostics diagnostics() {
        return Buds3LightDiagnostics.forDevice(getDevice().getAddress());
    }

    @Override
    public void onSendConfiguration(final String config) {
        if (getDevice().getType() != DeviceType.GALAXY_BUDS3_PRO) {
            super.onSendConfiguration(config);
            return;
        }
        if (Buds3LightDiagnostics.CANCEL.equals(config)) {
            cancelExperiment("Cancelled by user");
        } else if (Buds3LightDiagnostics.RUN.equals(config)) {
            diagnostics().note("NOT SENT: debugger requests require an immutable options bundle");
        } else {
            queueDebugFrame(mDeviceProtocol.encodeSendConfiguration(config), config);
        }
    }

    private void queueDebugFrame(final byte[] frame, final String label) {
        if (frame == null) return;
        if (!getDevice().isConnected()) {
            diagnostics().note("NOT SENT: device disconnected, " + label);
            return;
        }
        final TransactionBuilder builder = createTransactionBuilder("Buds3 lights: " + label);
        builder.write(frame);
        builder.queue();
        diagnostics().queued(frame, label);
    }

    private void cancelExperiment(final String reason) {
        debugGeneration.incrementAndGet();
        debugHandler.removeCallbacksAndMessages(null);
        if (debugRunning) diagnostics().note(reason + ". Already queued frames cannot be recalled.");
        debugRunning = false;
    }

    @Override
    public void onTestNewFunction(final Bundle options) {
        if (getDevice().getType() == DeviceType.GALAXY_BUDS3_PRO && options != null
                && options.containsKey(Buds3LightDiagnostics.EXPERIMENT)) {
            startExperiment(new Bundle(options));
            return;
        }
        super.onTestNewFunction(options);
    }

    private void startExperiment(final Bundle request) {
        cancelExperiment("Previous experiment replaced");
        if (!getDevice().isConnected()) {
            diagnostics().note("Experiment not started: device disconnected");
            return;
        }
        final String experiment = request.getString(Buds3LightDiagnostics.EXPERIMENT, "custom");
        final List<byte[]> frames = new ArrayList<>();
        final byte[] on = Buds3LightDiagnostics.frame(0x8e, new byte[]{1}, 0);
        final byte[] off = Buds3LightDiagnostics.frame(0x8e, new byte[]{0}, 0);
        try {
            final byte[] style = mDeviceProtocol.encodeSendConfiguration(
                    DeviceSettingsPreferenceConst.PREF_GALAXY_BUDS_3_PRO_EARBUD_LIGHTS);
            switch (experiment) {
                case "custom":
                    final byte[] payload = Buds3LightDiagnostics.parsePayload(request.getString(Buds3LightDiagnostics.PAYLOAD, "01"));
                    final int flags = request.getInt(Buds3LightDiagnostics.FLAGS, 0);
                    final int repeats = Math.max(1, Math.min(16, request.getInt(Buds3LightDiagnostics.REPEAT, 1)));
                    for (int i = 0; i < repeats; i++) frames.add(Buds3LightDiagnostics.frame(0x8e, payload, flags));
                    break;
                case "on3": frames.add(on); frames.add(on); frames.add(on); break;
                case "off_on": frames.add(off); frames.add(on); break;
                case "style_on": frames.add(style); frames.add(on); break;
                case "on_style": frames.add(on); frames.add(style); break;
                case "off_style_on": frames.add(off); frames.add(style); frames.add(on); break;
                case "sweep":
                    for (int i = 0; i <= 15; i++) frames.add(Buds3LightDiagnostics.frame(0x8e, new byte[]{(byte) i}, 0));
                    break;
                case "sweep_all":
                    for (int i = 0; i <= 255; i++) frames.add(Buds3LightDiagnostics.frame(0x8e, new byte[]{(byte) i}, 0));
                    break;
                case "ack_manager_on":
                    frames.add(Buds3LightDiagnostics.frame(0x60, new byte[]{0}, Buds3LightDiagnostics.RESPONSE));
                    frames.add(Buds3LightDiagnostics.frame(0x61, new byte[]{0}, Buds3LightDiagnostics.RESPONSE));
                    frames.add(Buds3LightDiagnostics.frame(0x68, new byte[]{0}, Buds3LightDiagnostics.RESPONSE));
                    frames.add(Buds3LightDiagnostics.frame(0x88, new byte[]{1, 1,
                            (byte) Math.max(1, Math.min(255, request.getInt(Buds3LightDiagnostics.SDK, 35)))}, 0));
                    frames.add(on);
                    break;
                case "manager_samsung":
                case "manager_other":
                    final int sdk = Math.max(1, Math.min(255, request.getInt(Buds3LightDiagnostics.SDK, 35)));
                    frames.add(Buds3LightDiagnostics.frame(0x88,
                            new byte[]{1, (byte) ("manager_samsung".equals(experiment) ? 1 : 2), (byte) sdk}, 0));
                    frames.add(on);
                    break;
                case "firmware":
                    frames.add(Buds3LightDiagnostics.frame(0x24, new byte[0], 0));
                    frames.add(Buds3LightDiagnostics.frame(0x28, new byte[0], 0));
                    break;
                default: throw new IllegalArgumentException("Unknown experiment");
            }
            final int delay = Math.max("sweep_all".equals(experiment) ? 1000 : 250, Math.min(10000, request.getInt(Buds3LightDiagnostics.DELAY, 1000)));
            final int generation = debugGeneration.get();
            experimentOnReports = diagnostics().onReportCount();
            stopOnReport = request.getBoolean(Buds3LightDiagnostics.STOP_ON, true);
            debugRunning = true;
            diagnostics().note("Experiment " + experiment + ", " + frames.size() + " frames, " + delay + " ms spacing. Stop on ON report: " + stopOnReport
                    + "; rotate outgoing sequence: " + request.getBoolean(Buds3LightDiagnostics.ROTATE, false));
            for (int i = 0; i < frames.size(); i++) {
                final byte[] frame = frames.get(i).clone();
                if (request.getBoolean(Buds3LightDiagnostics.ROTATE, false)) {
                    frame[2] = (byte) ((frame[2] & ~Buds3LightDiagnostics.SEQUENCE) | ((i & 3) << 6));
                }
                final int step = i + 1;
                debugHandler.postDelayed(() -> {
                    if (generation != debugGeneration.get()) return;
                    if (!getDevice().isConnected()) { cancelExperiment("Stopped on disconnect"); return; }
                    queueDebugFrame(frame, experiment + " " + step + "/" + frames.size());
                    if (step == frames.size()) {
                        debugRunning = false;
                        diagnostics().note("Experiment queue complete. Mark the physical LED result.");
                    }
                }, (long) i * delay);
            }
        } catch (IllegalArgumentException exception) {
            diagnostics().note("NOT SENT: " + exception.getMessage());
        }
    }

    @Override
    public void onSocketRead(final byte[] data) {
        super.onSocketRead(data);
        if (getDevice().getType() == DeviceType.GALAXY_BUDS3_PRO && debugRunning
                && stopOnReport && diagnostics().onReportCount() > experimentOnReports) {
            cancelExperiment("Stopped after a new ON report. Check physical LEDs separately");
        }
    }

    @Override
    public void disconnect() {
        cancelExperiment("Stopped on disconnect");
        super.disconnect();
    }

    @Override
    public void dispose() {
        cancelExperiment("Stopped because support was disposed");
        super.dispose();
    }

    @Override
    public void onInstallApp(final Uri uri, @NonNull final Bundle options) {
        final DeviceType dt = getDevice().getType();
        if (dt != DeviceType.GALAXY_BUDS2_PRO && dt != DeviceType.GALAXY_BUDS3_PRO) {
            super.onInstallApp(uri, options);
            return;
        }
        if (!getDevice().isConnected()) {
            GB.updateInstallNotification(getContext().getString(R.string.device_not_connected),
                    false, 0, getContext());
            return;
        }
        if (fotaSession != null) {
            GB.updateInstallNotification(getContext().getString(R.string.galaxy_buds_firmware_failed,
                    "another transfer is in progress"), false, 0, getContext());
            return;
        }

        final byte[] bytes;
        try (InputStream in = getContext().getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("ContentResolver returned null stream");
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            final byte[] buf = new byte[32 * 1024];
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
            bytes = out.toByteArray();
        } catch (final IOException e) {
            GB.updateInstallNotification(getContext().getString(R.string.galaxy_buds_firmware_failed,
                    e.getMessage()), false, 0, getContext());
            return;
        }

        final GalaxyBudsFirmware firmware;
        try {
            firmware = GalaxyBudsFirmware.parse(bytes);
        } catch (final GalaxyBudsFirmware.ParseException e) {
            GB.updateInstallNotification(getContext().getString(R.string.galaxy_buds_firmware_failed,
                    e.getMessage()), false, 0, getContext());
            return;
        }

        fotaSession = new GalaxyBudsFotaSession(firmware);
        mDeviceProtocol.setFotaFrameListener(fotaSession);
        fotaSession.start();
    }

    private void endFotaSession(final GalaxyBudsFotaSession session) {
        if (fotaSession == session) {
            fotaSession = null;
            mDeviceProtocol.setFotaFrameListener(null);
        }
    }

    private void writeFotaFrame(final byte[] frame) {
        if (frame == null) return;
        final TransactionBuilder builder = createTransactionBuilder("Buds FOTA");
        builder.write(frame);
        builder.queue();
    }

    private final class GalaxyBudsFotaSession implements GalaxyBudsProtocol.FotaFrameListener {
        private final GalaxyBudsFirmware firmware;
        private int mtu;
        private int currentSegment;
        private long currentOffset;
        private boolean inProgress;

        GalaxyBudsFotaSession(final GalaxyBudsFirmware firmware) {
            this.firmware = firmware;
        }

        void start() {
            inProgress = true;
            GB.updateInstallNotification(getContext().getString(R.string.galaxy_buds_firmware_transferring),
                    true, 0, getContext());
            writeFotaFrame(GalaxyBudsFotaManager.encodeOpen(firmware.serializeTable()));
        }

        @Override
        public void onFotaFrame(final byte[] frame) {
            if (!inProgress) return;
            final int msg = frame[3] & 0xff;
            // Payload runs from frame[4] to frame[len-3] (crc(2) + eom(1)).
            final byte[] payload = Arrays.copyOfRange(frame, 4, frame.length - 3);
            switch (msg) {
                case 0xBB: // FOTA_OPEN session result
                    handleSession(GalaxyBudsFotaManager.decodeSession(payload));
                    break;
                case 0xBC: // FOTA_CONTROL
                    handleControl(GalaxyBudsFotaManager.decodeControl(payload));
                    break;
                case 0xBD: // FOTA_DOWNLOAD_DATA request
                    handleDownload(GalaxyBudsFotaManager.decodeDownload(payload));
                    break;
                case 0xBE: // FOTA_UPDATE
                    handleUpdate(GalaxyBudsFotaManager.decodeUpdate(payload));
                    break;
                case 0xB9: // FOTA_RESULT
                    handleResult(GalaxyBudsFotaManager.decodeResult(payload));
                    break;
                default:
                    break;
            }
        }

        private void handleSession(final GalaxyBudsFotaManager.Session session) {
            if (session == null || session.resultCode != 0) {
                fail("session result " + (session == null ? "null" : session.resultCode));
            }
        }

        private void handleControl(final GalaxyBudsFotaManager.Control control) {
            if (control == null) { fail("malformed FOTA_CONTROL"); return; }
            if (control.controlId == GalaxyBudsFotaManager.CONTROL_ID_SEND_MTU) {
                mtu = Math.min(control.parameter & 0xffff, GalaxyBudsFotaManager.MAX_MTU);
                writeFotaFrame(GalaxyBudsFotaManager.encodeControlReply(
                        GalaxyBudsFotaManager.CONTROL_ID_SEND_MTU, (short) mtu));
            } else if (control.controlId == GalaxyBudsFotaManager.CONTROL_ID_READY_TO_DOWNLOAD) {
                currentSegment = control.parameter & 0xffff;
                currentOffset = 0;
                writeFotaFrame(GalaxyBudsFotaManager.encodeControlReply(
                        GalaxyBudsFotaManager.CONTROL_ID_READY_TO_DOWNLOAD, (short) currentSegment));
            }
        }

        private void handleDownload(final GalaxyBudsFotaManager.DownloadRequest req) {
            if (req == null) { fail("malformed FOTA_DOWNLOAD_DATA"); return; }
            if (req.nak) {
                fail("device reported NAK at offset " + req.receivedOffset);
                return;
            }
            final GalaxyBudsFirmware.Segment seg = firmware.getSegment(currentSegment);
            if (seg == null) { fail("unknown segment " + currentSegment); return; }

            int offset = (int) req.receivedOffset;
            final int packets = Math.max(1, req.requestPacketNumber);
            final int chunkSize = Math.max(16, mtu > 0 ? mtu : 240);
            for (int i = 0; i < packets; i++) {
                if (offset >= seg.size) break;
                final int remaining = seg.size - offset;
                final int take = Math.min(chunkSize, remaining);
                final boolean last = (offset + take) >= seg.size;
                final byte[] slice = firmware.segmentBytes(seg.id, offset, take);
                writeFotaFrame(GalaxyBudsFotaManager.encodeDownloadData(offset, slice, last));
                offset += take;
            }
            currentOffset = offset;
        }

        private void handleUpdate(final GalaxyBudsFotaManager.Update update) {
            if (update == null) return;
            if (update.updateId == GalaxyBudsFotaManager.UPDATE_ID_PERCENT) {
                GB.updateInstallNotification(
                        getContext().getString(R.string.galaxy_buds_firmware_transferring),
                        true, update.percent, getContext());
            } else if (update.updateId == GalaxyBudsFotaManager.UPDATE_ID_STATE_CHANGE) {
                writeFotaFrame(GalaxyBudsFotaManager.encodeUpdateAck());
                if (update.state == 0) {
                    finish();
                } else {
                    fail("update state " + (update.state & 0xff)
                            + " result " + (update.resultCode & 0xff));
                }
            }
        }

        private void handleResult(final GalaxyBudsFotaManager.Result result) {
            if (result == null) return;
            writeFotaFrame(GalaxyBudsFotaManager.encodeResultAck());
            if (result.result == 0) {
                finish();
            } else {
                fail("FOTA_RESULT error " + (result.errorCode & 0xff));
            }
        }

        private void finish() {
            if (!inProgress) return;
            inProgress = false;
            GB.updateInstallNotification(
                    getContext().getString(R.string.galaxy_buds_firmware_finished),
                    false, 100, getContext());
            endFotaSession(this);
        }

        private void fail(final String reason) {
            if (!inProgress) return;
            inProgress = false;
            GB.updateInstallNotification(
                    getContext().getString(R.string.galaxy_buds_firmware_failed, reason),
                    false, 0, getContext());
            endFotaSession(this);
        }
    }

    @Override
    protected GalaxyBudsProtocol createDeviceProtocol() {
        return new GalaxyBudsProtocol(getDevice());
    }

    @Override
    protected UUID getSupportedService() {
        if (getDevice().getType().equals(DeviceType.GALAXY_BUDS)) {
            return GalaxyBudsProtocol.UUID_GALAXY_BUDS_DEVICE_CTRL;
        }
        return GalaxyBudsProtocol.UUID_GALAXY_BUDS_LIVE_DEVICE_CTRL;
    }

    @Override
    protected TransactionBuilder initializeDevice(final TransactionBuilder builder) {
        if (getDevice().getType() == DeviceType.GALAXY_BUDS3_PRO) {
            cancelExperiment("Device connection initialized");
            mDeviceProtocol.resetLightStream();
            diagnostics().note("Buds3 Pro connection initialized");
        }
        builder.setDeviceState(GBDevice.State.INITIALIZED);

        return builder;
    }
}
