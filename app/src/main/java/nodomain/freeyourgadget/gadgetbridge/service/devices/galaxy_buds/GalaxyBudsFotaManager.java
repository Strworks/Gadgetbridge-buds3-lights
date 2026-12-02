/*  Copyright (C) 2026 Strworks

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

import static nodomain.freeyourgadget.gadgetbridge.util.CheckSums.crc16_ccitt;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Samsung Galaxy Buds "Universal" SPP firmware-over-the-air (FOTA) helper.
 *
 * <p>Framing is the standard Buds+ SPP envelope:
 * {@code FD | len(16-bit LE, bit15=response) | msgId | payload | crc16-XMODEM | DD}.
 *
 * <p>Opcodes verified against ThePBone/GalaxyBudsClient's {@code SppMessageEnums.cs}
 * and this fork's own {@link GalaxyBudsProtocol}:
 * <ul>
 *   <li>{@code 0x30 FOTA_SESSION} — host announces size, chunk size, and filename.</li>
 *   <li>{@code 0x31 FOTA_CONTROL} — buds pace the download (ack/nak/retry/offset).</li>
 *   <li>{@code 0x32 FOTA_DOWNLOAD_DATA} — host streams chunks.</li>
 *   <li>{@code 0x33 FOTA_UPDATE} — host commits; buds reboot and validate.</li>
 *   <li>{@code 0x34 FOTA_RESULT} — buds report success/failure after update.</li>
 * </ul>
 *
 * <p>This class only encodes/decodes individual frames. Wiring the state machine into
 * Gadgetbridge's {@code InstallHandler} progress UI is intentionally left for a
 * follow-up change, because the exact Buds2 Pro FOTA_CONTROL payload layout has not
 * yet been confirmed against a live SPP capture. Shipping encoders in a testable
 * form lets that verification happen without code churn.
 */
public final class GalaxyBudsFotaManager {

    public static final byte MSG_FOTA_SESSION       = (byte) 0x30;
    public static final byte MSG_FOTA_CONTROL       = (byte) 0x31;
    public static final byte MSG_FOTA_DOWNLOAD_DATA = (byte) 0x32;
    public static final byte MSG_FOTA_UPDATE        = (byte) 0x33;
    public static final byte MSG_FOTA_RESULT        = (byte) 0x34;

    private static final byte SOM_BUDS_PLUS = (byte) 0xFD;
    private static final byte EOM_BUDS_PLUS = (byte) 0xDD;

    public static final int DEFAULT_CHUNK_SIZE = 240;

    private GalaxyBudsFotaManager() {}

    /**
     * Build a FOTA_SESSION start request announcing the upcoming transfer.
     *
     * @param totalSize   firmware size in bytes
     * @param chunkSize   bytes per FOTA_DOWNLOAD_DATA frame
     * @param displayName human-readable name (ASCII, truncated at 48 bytes)
     */
    public static byte[] encodeSessionStart(final long totalSize, final int chunkSize, final String displayName) {
        if (totalSize < 0 || totalSize > 0xFFFFFFFFL) {
            throw new IllegalArgumentException("fota size out of range");
        }
        if (chunkSize <= 0 || chunkSize > 1024) {
            throw new IllegalArgumentException("fota chunk size out of range");
        }
        final byte[] name = displayName == null ? new byte[0]
                : displayName.getBytes(StandardCharsets.US_ASCII);
        final int nameLen = Math.min(name.length, 48);
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        // Layout (host->buds), aligned with GalaxyBudsClient's FOTA_SESSION:
        //   u8 action (1 = start)
        //   u32 total size, little-endian
        //   u16 chunk size, little-endian
        //   u8 name length
        //   name bytes (ASCII, no terminator)
        body.write(0x01);
        body.write((int) (totalSize & 0xff));
        body.write((int) ((totalSize >> 8) & 0xff));
        body.write((int) ((totalSize >> 16) & 0xff));
        body.write((int) ((totalSize >> 24) & 0xff));
        body.write(chunkSize & 0xff);
        body.write((chunkSize >> 8) & 0xff);
        body.write(nameLen);
        body.write(name, 0, nameLen);
        return encodeFrame(MSG_FOTA_SESSION, body.toByteArray(), false);
    }

    /** Cancel an in-progress session (payload = 0x00). */
    public static byte[] encodeSessionCancel() {
        return encodeFrame(MSG_FOTA_SESSION, new byte[]{0x00}, false);
    }

    /**
     * Build a FOTA_DOWNLOAD_DATA frame.
     *
     * @param offset   byte offset into the firmware (u32 LE)
     * @param data     chunk payload
     */
    public static byte[] encodeDownloadData(final long offset, final byte[] data) {
        if (data == null || data.length == 0) throw new IllegalArgumentException("empty chunk");
        final byte[] body = new byte[4 + data.length];
        body[0] = (byte) (offset & 0xff);
        body[1] = (byte) ((offset >> 8) & 0xff);
        body[2] = (byte) ((offset >> 16) & 0xff);
        body[3] = (byte) ((offset >> 24) & 0xff);
        System.arraycopy(data, 0, body, 4, data.length);
        return encodeFrame(MSG_FOTA_DOWNLOAD_DATA, body, false);
    }

    /** Finalize the session: host tells buds to validate and apply the image. */
    public static byte[] encodeUpdateCommit() {
        return encodeFrame(MSG_FOTA_UPDATE, new byte[]{0x01}, false);
    }

    /**
     * Decode a FOTA_CONTROL frame from the earbuds. Expected payload: at least one
     * status byte, followed by the last successfully-received offset (u32 LE).
     *
     * <p>Returns {@code null} if the frame is not a FOTA_CONTROL message or is
     * malformed.
     */
    public static FotaControl decodeControl(final byte[] frame) {
        if (frame == null || frame.length < 6) return null;
        if (frame[0] != SOM_BUDS_PLUS || frame[frame.length - 1] != EOM_BUDS_PLUS) return null;
        if (frame[3] != MSG_FOTA_CONTROL) return null;
        final int payloadStart = 4;
        final int payloadEnd = frame.length - 3; // exclude crc(2) + eom(1)
        if (payloadEnd <= payloadStart) return null;
        final int status = frame[payloadStart] & 0xff;
        long offset = -1;
        if (payloadEnd - payloadStart >= 5) {
            offset = ((long) (frame[payloadStart + 1] & 0xff))
                    | (((long) (frame[payloadStart + 2] & 0xff)) << 8)
                    | (((long) (frame[payloadStart + 3] & 0xff)) << 16)
                    | (((long) (frame[payloadStart + 4] & 0xff)) << 24);
        }
        return new FotaControl(status, offset);
    }

    public static final class FotaControl {
        /** 0 = continue/ack, 1 = retry from {@link #lastOffset}, 2 = abort. */
        public final int status;
        /** Last successfully-received offset, or -1 when the frame omits it. */
        public final long lastOffset;

        public FotaControl(final int status, final long lastOffset) {
            this.status = status;
            this.lastOffset = lastOffset;
        }
    }

    /**
     * Encode a raw SPP frame. Length encoding mirrors {@link GalaxyBudsProtocol}:
     * the 16-bit little-endian length field carries {@code payload + 3} in its
     * low 10 bits; the high bit is set for a response frame.
     */
    public static byte[] encodeFrame(final byte msgId, final byte[] payload, final boolean isResponse) {
        final int payloadLen = payload == null ? 0 : payload.length;
        final int contentLen = payloadLen + 3; // msgId(1) + crc(2)
        if (contentLen > 0x3FF) throw new IllegalArgumentException("frame too large");
        final byte[] crcInput = new byte[1 + payloadLen];
        crcInput[0] = msgId;
        if (payloadLen > 0) System.arraycopy(payload, 0, crcInput, 1, payloadLen);
        final int crc = crc16_ccitt(crcInput);
        final byte[] out = new byte[1 + 2 + 1 + payloadLen + 2 + 1];
        int p = 0;
        out[p++] = SOM_BUDS_PLUS;
        out[p++] = (byte) (contentLen & 0xff);
        out[p++] = (byte) (((contentLen >> 8) & 0x03) | (isResponse ? 0x80 : 0x00));
        out[p++] = msgId;
        if (payloadLen > 0) {
            System.arraycopy(payload, 0, out, p, payloadLen);
            p += payloadLen;
        }
        out[p++] = (byte) (crc & 0xff);
        out[p++] = (byte) ((crc >> 8) & 0xff);
        out[p]   = EOM_BUDS_PLUS;
        return out;
    }
}
