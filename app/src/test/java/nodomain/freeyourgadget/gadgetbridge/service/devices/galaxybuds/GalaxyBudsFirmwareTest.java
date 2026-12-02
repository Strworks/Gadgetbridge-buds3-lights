/*  Copyright (C) 2026 Strworks

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version. */
package nodomain.freeyourgadget.gadgetbridge.service.devices.galaxybuds;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import nodomain.freeyourgadget.gadgetbridge.service.devices.galaxy_buds.GalaxyBudsFirmware;

/**
 * Tests {@link GalaxyBudsFirmware} against a synthetic FOTA image in the real
 * segment-table layout: magic | totalSize | count | {id, crc32, offset, size}* | data | crc32.
 */
public class GalaxyBudsFirmwareTest {

    private static final int TRAILING_CRC = 0x0BADF00D;
    private static final byte[] SEG_A = {1, 2, 3, 4, 5};
    private static final byte[] SEG_B = {(byte) 0xA0, (byte) 0xA1, (byte) 0xA2};
    private static final int CRC_A = 0x11223344;
    private static final int CRC_B = 0xCAFEBABE;
    private static final int HEADER = 12 + 2 * 16; // 44
    private static final int OFF_A = HEADER;
    private static final int OFF_B = HEADER + SEG_A.length; // 49

    private static byte[] buildImage(final int magic, final int offB, final int sizeB) {
        final int length = HEADER + SEG_A.length + SEG_B.length + 4;
        final ByteBuffer b = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(magic);
        b.putInt(length);
        b.putInt(2);
        b.putInt(0).putInt(CRC_A).putInt(OFF_A).putInt(SEG_A.length);
        b.putInt(6).putInt(CRC_B).putInt(offB).putInt(sizeB);
        b.put(SEG_A);
        b.put(SEG_B);
        b.putInt(TRAILING_CRC);
        return b.array();
    }

    private static byte[] validImage() {
        return buildImage(GalaxyBudsFirmware.MAGIC_FOTA, OFF_B, SEG_B.length);
    }

    @Test
    public void parsesSegmentTable() throws Exception {
        final byte[] image = validImage();
        final GalaxyBudsFirmware fw = GalaxyBudsFirmware.parse(image);

        assertEquals(2, fw.getSegmentsCount());
        assertEquals(image.length, fw.getTotalSize());
        assertEquals(TRAILING_CRC, fw.getTrailingCrc32());
        assertNull(fw.getBuildName());

        final GalaxyBudsFirmware.Segment a = fw.getSegment(0);
        assertEquals(0, a.id);
        assertEquals(SEG_A.length, a.size);
        assertEquals(CRC_A, a.crc32);
        assertEquals(OFF_A, a.dataOffset);

        final GalaxyBudsFirmware.Segment b = fw.getSegment(6);
        assertEquals(6, b.id);
        assertEquals(SEG_B.length, b.size);
        assertEquals(CRC_B, b.crc32);
        assertEquals(OFF_B, b.dataOffset);
    }

    @Test
    public void segmentBytesSlicesAtAbsoluteOffset() throws Exception {
        final GalaxyBudsFirmware fw = GalaxyBudsFirmware.parse(validImage());
        assertArrayEquals(SEG_A, fw.segmentBytes(0, 0, SEG_A.length));
        assertArrayEquals(new byte[]{2, 3, 4}, fw.segmentBytes(0, 1, 3));
        assertArrayEquals(SEG_B, fw.segmentBytes(6, 0, SEG_B.length));
        assertArrayEquals(new byte[]{(byte) 0xA2}, fw.segmentBytes(6, 2, 1));
    }

    @Test(expected = IllegalArgumentException.class)
    public void segmentBytesRejectsOutOfRangeChunk() throws Exception {
        GalaxyBudsFirmware.parse(validImage()).segmentBytes(6, 1, SEG_B.length);
    }

    @Test
    public void serializeTableMatchesOpenBody() throws Exception {
        final GalaxyBudsFirmware fw = GalaxyBudsFirmware.parse(validImage());
        final byte[] expected = ByteBuffer.allocate(4 + 1 + 2 * 9).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(TRAILING_CRC)
                .put((byte) 2)
                .put((byte) 0).putInt(SEG_A.length).putInt(CRC_A)
                .put((byte) 6).putInt(SEG_B.length).putInt(CRC_B)
                .array();
        assertArrayEquals(expected, fw.serializeTable());
    }

    @Test(expected = GalaxyBudsFirmware.ParseException.class)
    public void rejectsBadMagic() throws Exception {
        GalaxyBudsFirmware.parse(buildImage(0x12345678, OFF_B, SEG_B.length));
    }

    @Test(expected = GalaxyBudsFirmware.ParseException.class)
    public void rejectsSegmentSizeIntoTrailingCrc() throws Exception {
        // One byte too long: would overlap the trailing CRC32.
        GalaxyBudsFirmware.parse(buildImage(GalaxyBudsFirmware.MAGIC_FOTA, OFF_B, SEG_B.length + 1));
    }

    @Test(expected = GalaxyBudsFirmware.ParseException.class)
    public void rejectsSegmentOffsetBeyondFile() throws Exception {
        GalaxyBudsFirmware.parse(buildImage(GalaxyBudsFirmware.MAGIC_FOTA, 0x7FFFFFF0, SEG_B.length));
    }

    @Test(expected = GalaxyBudsFirmware.ParseException.class)
    public void rejectsSegmentOffsetInsideTable() throws Exception {
        GalaxyBudsFirmware.parse(buildImage(GalaxyBudsFirmware.MAGIC_FOTA, 4, SEG_B.length));
    }

    @Test(expected = GalaxyBudsFirmware.ParseException.class)
    public void rejectsTruncatedSegmentTable() throws Exception {
        // Cut the image inside the second table entry.
        GalaxyBudsFirmware.parse(Arrays.copyOf(validImage(), 12 + 16 + 8));
    }

    @Test
    public void parsesRealImageIfPresent() throws Exception {
        final File f = new File("/mnt/FastestBig/rea/r510/build/FOTA_R510XXU0AZD9_test.bin");
        Assume.assumeTrue("real FOTA image not available", f.isFile());
        final GalaxyBudsFirmware fw = GalaxyBudsFirmware.parse(Files.readAllBytes(f.toPath()));
        assertEquals(1, fw.getSegmentsCount());
        final GalaxyBudsFirmware.Segment s = fw.getSegment(6);
        assertEquals(6, s.id);
        assertEquals(0xC90DC1F5, s.crc32);
        assertEquals(28, s.dataOffset);
        assertEquals(6407716, s.size);
    }
}
