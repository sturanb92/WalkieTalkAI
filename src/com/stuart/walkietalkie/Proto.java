package com.stuart.walkietalkie;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * The tiny slice of protobuf the Muse noise envelope needs — a mirror of
 * musegadget/noise/_proto.py: varints (signed values pass through as their
 * two's-complement uint64, as protobuf int64/int32 fields do) and
 * length-delimited fields. No codegen, ten wire ops.
 */
final class Proto {
    private Proto() {}

    static final int WIRE_VARINT = 0;
    static final int WIRE_FIXED64 = 1;
    static final int WIRE_DELIMITED = 2;
    static final int WIRE_FIXED32 = 5;

    static void writeVarint(ByteArrayOutputStream out, long value) {
        long v = value;
        while (true) {
            int b = (int) (v & 0x7f);
            v >>>= 7;
            if (v == 0) {
                out.write(b);
                return;
            }
            out.write(b | 0x80);
        }
    }

    static void writeKey(ByteArrayOutputStream out, int field, int wireType) {
        writeVarint(out, ((long) field << 3) | wireType);
    }

    static void writeVarintField(ByteArrayOutputStream out, int field, long value) {
        writeKey(out, field, WIRE_VARINT);
        writeVarint(out, value);
    }

    static void writeBoolField(ByteArrayOutputStream out, int field, boolean value) {
        writeVarintField(out, field, value ? 1 : 0);
    }

    static void writeBytesField(ByteArrayOutputStream out, int field, byte[] data) {
        writeKey(out, field, WIRE_DELIMITED);
        writeVarint(out, data.length);
        out.write(data, 0, data.length);
    }

    static void writeStringField(ByteArrayOutputStream out, int field, String s) {
        writeBytesField(out, field, s.getBytes(StandardCharsets.UTF_8));
    }

    /** Cursor-based reader over one message buffer. */
    static final class Reader {
        private final byte[] buf;
        private int pos = 0;
        int field;
        int wireType;

        Reader(byte[] buf) { this.buf = buf; }

        boolean hasNext() { return pos < buf.length; }

        /** Advances to the next field; returns false at end of buffer. */
        boolean next() {
            if (pos >= buf.length) return false;
            long key = readVarint();
            field = (int) (key >>> 3);
            wireType = (int) (key & 7);
            return true;
        }

        long readVarint() {
            long value = 0;
            int shift = 0;
            for (int i = 0; i < 10; i++) {
                if (pos >= buf.length) throw new IllegalArgumentException("varint overrun");
                int b = buf[pos++] & 0xff;
                value |= (long) (b & 0x7f) << shift;
                if ((b & 0x80) == 0) return value;
                shift += 7;
            }
            throw new IllegalArgumentException("varint too long");
        }

        byte[] readBytes() {
            long len = readVarint();
            if (len < 0 || len > buf.length - pos) throw new IllegalArgumentException("bad length");
            byte[] out = new byte[(int) len];
            System.arraycopy(buf, pos, out, 0, (int) len);
            pos += (int) len;
            return out;
        }

        String readString() {
            return new String(readBytes(), StandardCharsets.UTF_8);
        }

        void skip() {
            switch (wireType) {
                case WIRE_VARINT: readVarint(); break;
                case WIRE_FIXED64: pos += 8; break;
                case WIRE_DELIMITED: readBytes(); break;
                case WIRE_FIXED32: pos += 4; break;
                default: throw new IllegalArgumentException("unsupported wire type " + wireType);
            }
            if (pos > buf.length) throw new IllegalArgumentException("skip overrun");
        }
    }
}
