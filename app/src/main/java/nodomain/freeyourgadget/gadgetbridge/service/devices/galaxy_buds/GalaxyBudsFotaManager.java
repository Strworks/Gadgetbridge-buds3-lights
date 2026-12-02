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

/**
 * Samsung Galaxy Buds "Universal" SPP firmware-over-the-air (FOTA) encoders
 * and decoders.
 *
 * <p>Framing is the standard Buds+ SPP envelope:
 * {@code FD | len(16-bit LE, bit15=response) | msgId | payload | crc16-XMODEM | DD}.
 *
 * <p>Message IDs match {@code SppMessageEnums.cs} in ThePBone/GalaxyBudsClient:
 * <ul>
 *   <li>{@code 0xB9 FOTA_RESULT} — buds report success/failure after update.</li>
 *   <li>{@code 0xBB FOTA_OPEN} — host sends the firmware's SerializeTable to start.</li>
 *   <li>{@code 0xBC FOTA_CONTROL} — SendMtu / ReadyToDownload exchange.</li>
 *   <li>{@code 0xBD FOTA_DOWNLOAD_DATA} — host streams chunks.</li>
 *   <li>{@code 0xBE FOTA_UPDATE} — buds report flashing percent / state change.</li>
 * </ul>
 */
public final class GalaxyBudsFotaManager {

    public static final byte MSG_FOTA_RESULT        = (byte) 0xB9;
    public static final byte MSG_FOTA_OPEN          = (byte) 0xBB;
    public static final byte MSG_FOTA_CONTROL       = (byte) 0xBC;
    public static final byte MSG_FOTA_DOWNLOAD_DATA = (byte) 0xBD;
    public static final byte MSG_FOTA_UPDATE        = (byte) 0xBE;

    public static final byte CONTROL_ID_SEND_MTU          = 0x00;
    public static final byte CONTROL_ID_READY_TO_DOWNLOAD = 0x01;

    public static final byte UPDATE_ID_PERCENT      = 0x00;
    public static final byte UPDATE_ID_STATE_CHANGE = 0x01;

    public static final int MAX_MTU = 650;

    private static final byte SOM_BUDS_PLUS = (byte) 0xFD;
    private static final byte EOM_BUDS_PLUS = (byte) 0xDD;

    private GalaxyBudsFotaManager() {}

    /**
     * Encode FOTA_OPEN with the firmware table body produced by
     * {@link FirmwareBinary#serializeTable()}. Sent as a <em>request</em>.
     */
    public static byte[] encodeOpen(final byte[] serializeTable) {
        return encodeFrame(MSG_FOTA_OPEN, serializeTable, false);
    }

    /** Reply to the buds' FOTA_CONTROL with the same id and parameter. Response frame. */
    public static byte[] encodeControlReply(final byte controlId, final short parameter) {
        final byte[] body = new byte[]{
                controlId,
                (byte) (parameter & 0xff),
                (byte) ((parameter >> 8) & 0xff)
        };
        return encodeFrame(MSG_FOTA_CONTROL, body, true);
    }

    /**
     * Encode a FOTA_DOWNLOAD_DATA chunk. The 4-byte header carries the offset
     * (low 31 bits) and, in bit 31, whether this is NOT the last fragment
     * (GalaxyBudsClient: {@code isLastFragment ? i : i | int.MinValue}).
     */
    public static byte[] encodeDownloadData(final int offset, final byte[] chunk, final boolean isLastFragment) {
        if (chunk == null) throw new IllegalArgumentException("null chunk");
        if (offset < 0) throw new IllegalArgumentException("negative offset");
        int header = offset & 0x7FFFFFFF;
        if (!isLastFragment) header |= 0x80000000;
        final byte[] body = new byte[4 + chunk.length];
        body[0] = (byte) (header & 0xff);
        body[1] = (byte) ((header >> 8) & 0xff);
        body[2] = (byte) ((header >> 16) & 0xff);
        body[3] = (byte) ((header >> 24) & 0xff);
        System.arraycopy(chunk, 0, body, 4, chunk.length);
        return encodeFrame(MSG_FOTA_DOWNLOAD_DATA, body, true);
    }

    /** Acknowledge a FOTA_UPDATE state notification. GalaxyBudsClient sends {@code [0x01]}. */
    public static byte[] encodeUpdateAck() {
        return encodeFrame(MSG_FOTA_UPDATE, new byte[]{0x01}, true);
    }

    /** Acknowledge FOTA_RESULT. */
    public static byte[] encodeResultAck() {
        return encodeFrame(MSG_FOTA_RESULT, new byte[]{0x01}, true);
    }

    /**
     * Encode a raw SPP frame. Length encoding mirrors {@link GalaxyBudsProtocol}:
     * the 16-bit little-endian length field carries {@code payload + 3} in its
     * low 10 bits; bit 12 (i.e. bit 4 of the high byte, 0x10) marks a response frame.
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
        out[p++] = (byte) (((contentLen >> 8) & 0x03) | (isResponse ? 0x10 : 0x00));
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

    // ---------- Decoders ----------

    /** Payload layout of a FOTA_OPEN session response. */
    public static final class Session {
        public final int resultCode;
        public Session(final int resultCode) { this.resultCode = resultCode; }
    }

    /** Payload layout of an incoming FOTA_CONTROL frame. */
    public static final class Control {
        public final byte controlId;
        /** For {@code SendMtu}, the proposed MTU. For {@code ReadyToDownload}, the segment id. */
        public final short parameter;
        public Control(final byte controlId, final short parameter) {
            this.controlId = controlId;
            this.parameter = parameter;
        }
    }

    /** Payload layout of an incoming FOTA_DOWNLOAD_DATA request from the buds. */
    public static final class DownloadRequest {
        /** True if the device reports a NAK and wants a retransmit. */
        public final boolean nak;
        /** Resume offset within the current segment. */
        public final long receivedOffset;
        /** Number of MTU-sized packets the device wants next. */
        public final int requestPacketNumber;
        public DownloadRequest(final boolean nak, final long receivedOffset, final int requestPacketNumber) {
            this.nak = nak;
            this.receivedOffset = receivedOffset;
            this.requestPacketNumber = requestPacketNumber;
        }
    }

    /** Payload layout of an incoming FOTA_UPDATE frame. */
    public static final class Update {
        public final byte updateId;
        public final int percent;
        public final byte state;
        public final byte resultCode;
        public Update(final byte updateId, final int percent, final byte state, final byte resultCode) {
            this.updateId = updateId;
            this.percent = percent;
            this.state = state;
            this.resultCode = resultCode;
        }
    }

    /** Payload layout of an incoming FOTA_RESULT frame. */
    public static final class Result {
        public final byte result;
        public final byte errorCode;
        public Result(final byte result, final byte errorCode) {
            this.result = result;
            this.errorCode = errorCode;
        }
    }

    public static Session decodeSession(final byte[] payload) {
        if (payload == null || payload.length < 1) return null;
        return new Session(payload[0] & 0xff);
    }

    public static Control decodeControl(final byte[] payload) {
        if (payload == null || payload.length < 1) return null;
        final byte controlId = payload[0];
        short parameter = 0;
        if (payload.length >= 3) {
            parameter = (short) ((payload[1] & 0xff) | ((payload[2] & 0xff) << 8));
        }
        return new Control(controlId, parameter);
    }

    public static DownloadRequest decodeDownload(final byte[] payload) {
        if (payload == null || payload.length < 5) return null;
        final boolean nak = (payload[3] & 0x80) != 0;
        final long offset = ((long) (payload[0] & 0xff))
                | (((long) (payload[1] & 0xff)) << 8)
                | (((long) (payload[2] & 0xff)) << 16)
                | (((long) (payload[3] & 0x7f)) << 24);
        final int packets = payload[4] & 0xff;
        return new DownloadRequest(nak, offset, packets);
    }

    public static Update decodeUpdate(final byte[] payload) {
        if (payload == null || payload.length < 3) return null;
        final byte id = payload[0];
        int percent = 0;
        byte state = 0;
        if (id == UPDATE_ID_PERCENT) {
            percent = payload[1] & 0xff;
        } else if (id == UPDATE_ID_STATE_CHANGE) {
            state = payload[1];
        }
        return new Update(id, percent, state, payload[2]);
    }

    public static Result decodeResult(final byte[] payload) {
        if (payload == null || payload.length < 2) return null;
        return new Result(payload[0], payload[1]);
    }
}
