/*  Copyright (C) 2026 Strworks

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version. */
package nodomain.freeyourgadget.gadgetbridge.service.devices.galaxybuds;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

import nodomain.freeyourgadget.gadgetbridge.service.devices.galaxy_buds.GalaxyBudsFotaManager;
import nodomain.freeyourgadget.gadgetbridge.util.CheckSums;

/**
 * Framing test for the Galaxy Buds "Universal" SPP protocol. Verifies that a
 * 0x8E ({@code TWU_MSG_ID_BUDS_LIGHTING_SYNC}) frame with the "on + side=LEFT"
 * payload matches the wire bytes, with the CRC computed, not hard-coded.
 */
public class GalaxyBudsFrameTest {

    @Test
    public void lightingSyncLeftFrameMatchesSpec() {
        final byte msgId = (byte) 0x8E;
        final byte[] payload = new byte[]{0x01, 0x01}; // on, side=LEFT
        final int crc = CheckSums.crc16_ccitt(new byte[]{msgId, payload[0], payload[1]});

        final byte[] frame = GalaxyBudsFotaManager.encodeFrame(msgId, payload, false);

        final byte[] expected = new byte[]{
                (byte) 0xFD,       // SOM
                (byte) 0x05,       // low byte of length (payload + 3)
                (byte) 0x00,       // high byte of length / response flag
                msgId,             // 0x8E
                payload[0],        // on
                payload[1],        // side = LEFT
                (byte) (crc & 0xff),
                (byte) ((crc >> 8) & 0xff),
                (byte) 0xDD        // EOM
        };
        assertArrayEquals(expected, frame);
        // Spot check against the independently-computed value, so a regression in
        // the CRC table shows up with the right-shaped diff.
        assertEquals(0x034B, crc);
    }

    @Test
    public void fotaOpenFrameWrapsSerializeTable() {
        // A minimal fake SerializeTable: crc32 | segmentCount | {id,size,crc32}
        final byte[] body = new byte[]{
                0x11, 0x22, 0x33, 0x44,       // crc32
                0x01,                         // 1 segment
                0x00,                         // segment id = 0
                0x10, 0x00, 0x00, 0x00,       // size = 16
                (byte) 0xAA, (byte) 0xBB, (byte) 0xCC, (byte) 0xDD // crc32
        };
        final byte[] frame = GalaxyBudsFotaManager.encodeOpen(body);
        // Frame = FD | len_lo len_hi | 0xBB | body(14) | crc(2) | DD = 20 bytes.
        assertEquals(20, frame.length);
        assertEquals((byte) 0xFD, frame[0]);
        assertEquals((byte) 0xDD, frame[frame.length - 1]);
        assertEquals(GalaxyBudsFotaManager.MSG_FOTA_OPEN, frame[3]);
        // Length field: body (14) + msgId (1) + crc (2) = 17. Request (no response bit).
        assertEquals(17, frame[1] & 0xff);
        assertEquals(0, frame[2] & 0xff);
    }

    @Test
    public void fotaDownloadFrameHasOffsetAndLastFragmentFlag() {
        final byte[] chunk = new byte[]{1, 2, 3, 4};
        final byte[] last = GalaxyBudsFotaManager.encodeDownloadData(0x100, chunk, true);
        // Header at frame[4..7]: little-endian offset with bit31 clear for last-fragment.
        assertEquals((byte) 0x00, last[4]);
        assertEquals((byte) 0x01, last[5]);
        assertEquals((byte) 0x00, last[6]);
        assertEquals((byte) 0x00, last[7]);
        // Response frame → bit 15 of length (bit 7 of the high byte) is set.
        assertEquals(0x80, last[2] & 0x80);

        final byte[] notLast = GalaxyBudsFotaManager.encodeDownloadData(0x100, chunk, false);
        // Bit 31 of the header is set when more fragments follow.
        assertEquals((byte) 0x80, notLast[7]);
    }
}
