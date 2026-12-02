/*  Copyright (C) 2026 Strworks

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version. */
package nodomain.freeyourgadget.gadgetbridge.service.devices.galaxy_buds;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parser for a Samsung Galaxy Buds {@code FOTA_*.bin} firmware image.
 *
 * <p>Layout (all little-endian), matching ThePBone/GalaxyBudsClient's
 * {@code FirmwareBinary.cs} / {@code FirmwareSegment.cs}:
 * <pre>
 *   u32 magic               = 0xCAFECAFE
 *   u32 totalSize
 *   u32 segmentsCount
 *   repeat segmentsCount of {   (segment table, 16 bytes per entry)
 *       u32 id
 *       u32 crc32
 *       u32 dataOffset          (absolute file offset of the segment data)
 *       u32 size
 *   }
 *   ...segment data...
 *   u32 trailingCrc32       (last 4 bytes of the file)
 * </pre>
 */
public final class GalaxyBudsFirmware {

    public static final int MAGIC_FOTA = 0xCAFECAFE;

    private static final Pattern BUILD_NAME_RE = Pattern.compile("R\\d{3,}[A-Z0-9]+");

    public static final class ParseException extends Exception {
        public ParseException(final String message) { super(message); }
    }

    public static final class Segment {
        public final int id;
        public final int size;
        public final int crc32;
        public final int dataOffset;

        public Segment(final int id, final int size, final int crc32, final int dataOffset) {
            this.id = id;
            this.size = size;
            this.crc32 = crc32;
            this.dataOffset = dataOffset;
        }
    }

    private final byte[] data;
    private final long totalSize;
    private final int segmentsCount;
    private final List<Segment> segments;
    private final int trailingCrc32;
    private final String buildName;

    private GalaxyBudsFirmware(final byte[] data, final long totalSize, final int segmentsCount,
                               final List<Segment> segments, final int trailingCrc32, final String buildName) {
        this.data = data;
        this.totalSize = totalSize;
        this.segmentsCount = segmentsCount;
        this.segments = Collections.unmodifiableList(segments);
        this.trailingCrc32 = trailingCrc32;
        this.buildName = buildName;
    }

    public static GalaxyBudsFirmware parse(final byte[] data) throws ParseException {
        if (data == null || data.length < 16) {
            throw new ParseException("file too small to be a FOTA image");
        }
        final ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        final int magic = buf.getInt(0);
        if (magic != MAGIC_FOTA) {
            throw new ParseException("not a FOTA image: magic=0x"
                    + Integer.toHexString(magic) + " expected 0xCAFECAFE");
        }
        final long totalSize = buf.getInt(4) & 0xffffffffL;
        if (totalSize == 0) {
            throw new ParseException("FOTA image reports zero size");
        }
        final int segmentsCount = buf.getInt(8);
        if (segmentsCount <= 0 || segmentsCount > 64) {
            throw new ParseException("implausible segment count " + segmentsCount);
        }
        final int tableStart = 12;
        final long tableEnd = tableStart + 16L * segmentsCount;
        final int dataLimit = data.length - 4; // exclude trailing CRC32
        if (tableEnd > dataLimit) {
            throw new ParseException("segment table truncated");
        }
        final List<Segment> segments = new ArrayList<>(segmentsCount);
        for (int i = 0; i < segmentsCount; i++) {
            final int entry = tableStart + 16 * i;
            final int id = buf.getInt(entry);
            final int crc = buf.getInt(entry + 4);
            final long offset = buf.getInt(entry + 8) & 0xffffffffL;
            final long size = buf.getInt(entry + 12) & 0xffffffffL;
            if (offset < tableEnd || offset + size > dataLimit) {
                throw new ParseException("segment " + id + " (offset " + offset + ", size "
                        + size + ") lies outside the file data area");
            }
            segments.add(new Segment(id, (int) size, crc, (int) offset));
        }
        final int trailingCrc = buf.getInt(data.length - 4);
        final String buildName = scanBuildName(data);
        return new GalaxyBudsFirmware(data, totalSize, segmentsCount, segments, trailingCrc, buildName);
    }

    private static String scanBuildName(final byte[] data) {
        // Scan the first 128 KiB (plenty for a header string) as ASCII.
        final int window = Math.min(data.length, 128 * 1024);
        final String ascii = new String(data, 0, window, StandardCharsets.US_ASCII);
        final Matcher m = BUILD_NAME_RE.matcher(ascii);
        return m.find() ? m.group() : null;
    }

    /**
     * Build the FOTA_OPEN body (equivalent to GalaxyBudsClient's
     * {@code FirmwareBinary.SerializeTable()}):
     * {@code i32 crc32 | u8 segmentsCount | repeat { u8 id, i32 size, i32 crc32 }}.
     */
    public byte[] serializeTable() {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        putInt(out, trailingCrc32);
        out.write(segmentsCount & 0xff);
        for (final Segment s : segments) {
            out.write(s.id & 0xff);
            putInt(out, s.size);
            putInt(out, s.crc32);
        }
        return out.toByteArray();
    }

    private static void putInt(final ByteArrayOutputStream out, final int v) {
        out.write(v & 0xff);
        out.write((v >> 8) & 0xff);
        out.write((v >> 16) & 0xff);
        out.write((v >> 24) & 0xff);
    }

    public byte[] segmentBytes(final int id, final int offset, final int length) {
        final Segment s = getSegment(id);
        if (s == null) throw new IllegalArgumentException("no segment " + id);
        if (offset < 0 || length < 0 || (long) offset + length > s.size) {
            throw new IllegalArgumentException("chunk out of range");
        }
        final byte[] out = new byte[length];
        System.arraycopy(data, s.dataOffset + offset, out, 0, length);
        return out;
    }

    public Segment getSegment(final int id) {
        for (final Segment s : segments) if (s.id == id) return s;
        return null;
    }

    public List<Segment> getSegments() { return segments; }
    public long getTotalSize() { return totalSize; }
    public int getSegmentsCount() { return segmentsCount; }
    public int getTrailingCrc32() { return trailingCrc32; }
    public String getBuildName() { return buildName; }
    public byte[] getRawData() { return data; }
}
