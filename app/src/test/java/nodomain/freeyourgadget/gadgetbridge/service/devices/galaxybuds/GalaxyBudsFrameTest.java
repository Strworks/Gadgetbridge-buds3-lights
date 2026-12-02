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
    public void fotaSessionStartCarriesSizeChunkAndName() {
        final byte[] frame = GalaxyBudsFotaManager.encodeSessionStart(1234, 240, "fw.bin");
        // Expected body: 01 | d2 04 00 00 | f0 00 | 06 | 'f' 'w' '.' 'b' 'i' 'n'
        // Frame overhead: FD | len_lo len_hi | 0x30 | body | crc_lo crc_hi | DD
        assertEquals((byte) 0xFD, frame[0]);
        assertEquals((byte) 0xDD, frame[frame.length - 1]);
        assertEquals(GalaxyBudsFotaManager.MSG_FOTA_SESSION, frame[3]);
        // Length field carries body (1+4+2+1+6 = 14) + msgId (1) + crc (2) = 17.
        assertEquals(17, frame[1] & 0xff);
        assertEquals(0, frame[2] & 0xff);
        // Spot-check the little-endian size field.
        assertEquals((byte) 0xd2, frame[5]);
        assertEquals((byte) 0x04, frame[6]);
    }
}
