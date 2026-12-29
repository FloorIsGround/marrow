package com.marrow.mc264;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Zero-dependency pure-Java LZ4 block codec for packing dormant {@code SimpleBitStorage}
 * {@code long[]} backing arrays into compact {@code byte[]} buffers and inflating them back
 * bit-for-bit.
 *
 * <p>Uses a small {@link ThreadLocal} scratch buffer per thread so compression and read-only
 * decompression avoid temporary byte/hash-table allocations. Sections smaller than
 * {@link #MIN_COMPRESS_LONGS} or saving fewer than {@link #MIN_SAVINGS_BYTES} bytes are left
 * uncompressed ({@link #compressLongs(long[])} returns {@code null}).
 */
final class Lz4BlockCodec {

    /** Minimum {@code long[]} length worth compressing (512 B = 1-bit x 4096; skips biome arrays). */
    static final int MIN_COMPRESS_LONGS = 64;

    /** Maximum {@code long[]} length supported by the section codec (16 KiB = 32-bit x 4096). */
    static final int MAX_COMPRESS_LONGS = 2048;

    /** Minimum byte savings required to keep a compressed buffer instead of raw {@code long[]}. */
    static final int MIN_SAVINGS_BYTES = 256;

    private static final int MIN_MATCH = 4;
    private static final int LAST_LITERALS = 5;
    private static final int MF_LIMIT = 12;
    private static final int HASH_LOG = 12;
    private static final int HASH_SIZE = 1 << HASH_LOG;
    private static final int HASH_SHIFT = 32 - HASH_LOG;
    private static final int SKIP_TRIGGER = 7;
    private static final int MAX_DISTANCE = 65535;

    private static final VarHandle INT_LE =
        MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LONG_LE =
        MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private static final ThreadLocal<Scratch> TL_SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private static final class Scratch {
        byte[] inBuf = new byte[4096];
        byte[] outBuf = new byte[4352];
        final int[] hashTable = new int[HASH_SIZE];
        long[] longBuf = new long[512];
        boolean longBufInUse;

        byte[] ensureIn(int bytes) {
            if (inBuf.length < bytes) {
                inBuf = new byte[bytes];
            }
            return inBuf;
        }

        byte[] ensureOut(int bytes) {
            if (outBuf.length < bytes) {
                outBuf = new byte[bytes];
            }
            return outBuf;
        }

        long[] ensureLongs(int longs) {
            if (longBuf.length < longs) {
                longBuf = new long[longs];
            }
            return longBuf;
        }
    }

    private Lz4BlockCodec() {}

    /**
     * Returns a thread-local scratch {@code long[]} of at least {@code minLongs} elements for
     * leaf (non-callback) scopes. Allocates a fresh array if the thread-local buffer is currently
     * held by a callback scope via {@link #acquireLongScratch(int)}.
     */
    static long[] borrowLongScratch(int minLongs) {
        Scratch sc = TL_SCRATCH.get();
        if (sc.longBufInUse) {
            return new long[minLongs];
        }
        return sc.ensureLongs(minLongs);
    }

    /**
     * Acquires the thread-local scratch {@code long[]} across caller callbacks (e.g.
     * {@code BitStorage.getAll(IntConsumer)}). Allocates a fresh array only on re-entry on the
     * same thread. Must be paired with {@link #releaseLongScratch(long[])} in a {@code finally}
     * block.
     */
    static long[] acquireLongScratch(int minLongs) {
        Scratch sc = TL_SCRATCH.get();
        if (!sc.longBufInUse) {
            sc.longBufInUse = true;
            return sc.ensureLongs(minLongs);
        }
        return new long[minLongs];
    }

    /** Releases a scratch buffer obtained from {@link #acquireLongScratch(int)}. */
    static void releaseLongScratch(long[] buf) {
        Scratch sc = TL_SCRATCH.get();
        if (sc.longBuf == buf) {
            sc.longBufInUse = false;
        }
    }

    /**
     * Compresses {@code raw} using the standard LZ4 block format.
     *
     * @return a compact {@code byte[]} strictly shorter than {@code raw.length * 8 - MIN_SAVINGS_BYTES},
     *     or {@code null} if {@code raw} is out of range or incompressible.
     */
    static byte[] compressLongs(long[] raw) {
        if (raw == null || raw.length < MIN_COMPRESS_LONGS || raw.length > MAX_COMPRESS_LONGS) {
            return null;
        }
        int srcLen = raw.length << 3;
        int maxOut = srcLen - MIN_SAVINGS_BYTES;
        if (maxOut <= 16) {
            return null;
        }
        Scratch sc = TL_SCRATCH.get();
        byte[] in = sc.ensureIn(srcLen);
        for (int i = 0; i < raw.length; i++) {
            LONG_LE.set(in, i << 3, raw[i]);
        }
        byte[] out = sc.ensureOut(srcLen + 64);
        int compLen = compressBytes(in, srcLen, out, maxOut);
        if (compLen <= 0 || compLen > maxOut) {
            return null;
        }
        return Arrays.copyOf(out, compLen);
    }

    /** Decompresses {@code compressed} into a freshly allocated {@code long[rawLongs]}. */
    static long[] decompressToLongs(byte[] compressed, int rawLongs) {
        long[] dst = new long[rawLongs];
        decompressInto(compressed, rawLongs, dst);
        return dst;
    }

    /**
     * Decompresses {@code compressed} directly into {@code dst[0..rawLongs-1]} without allocating
     * heap arrays.
     */
    static void decompressInto(byte[] compressed, int rawLongs, long[] dst) {
        if (compressed == null || rawLongs < 0 || rawLongs > MAX_COMPRESS_LONGS
                || dst == null || dst.length < rawLongs) {
            throw new IllegalArgumentException("Invalid LZ4 decompress target");
        }
        if (rawLongs == 0) {
            return;
        }
        int dstBytes = rawLongs << 3;
        Scratch sc = TL_SCRATCH.get();
        byte[] out = sc.ensureOut(dstBytes);
        decompressBlock(compressed, out, dstBytes);
        for (int i = 0; i < rawLongs; i++) {
            dst[i] = (long) LONG_LE.get(out, i << 3);
        }
    }

    /**
     * Compresses an arbitrary byte buffer {@code in[0..srcLen-1]} into {@code out[0..maxOut-1]}
     * using the standard LZ4 block format (supporting buffers larger than 64 KiB via an {@code int[]}
     * hash table). Returns compressed length, or {@code -1} if output would exceed {@code maxOut}.
     */
    static int compressBytes(byte[] in, int srcLen, byte[] out, int maxOut) {
        if (in == null || out == null || in == out || srcLen <= 0 || srcLen > in.length
                || maxOut <= 0 || maxOut > out.length) {
            return -1;
        }
        int[] hashTable = TL_SCRATCH.get().hashTable;
        Arrays.fill(hashTable, -1);
        int ip = 0;
        int anchor = 0;
        int op = 0;
        int mflimit = srcLen - MF_LIMIT;
        int matchLimit = srcLen - LAST_LITERALS;

        if (srcLen >= MF_LIMIT + 1) {
            hashTable[hash4(readIntLE(in, 0))] = 0;
            ip = 1;

            outer:
            while (ip <= mflimit) {
                int ref;
                int findMatchAttempts = 1 << SKIP_TRIGGER;
                int nextIp = ip;
                while (true) {
                    ip = nextIp;
                    int step = findMatchAttempts++ >>> SKIP_TRIGGER;
                    nextIp = ip + step;
                    if (nextIp > mflimit) {
                        break outer;
                    }
                    int seq = readIntLE(in, ip);
                    int h = hash4(seq);
                    ref = hashTable[h];
                    hashTable[h] = ip;
                    if (ref >= 0 && ref < ip && (ip - ref) <= MAX_DISTANCE && readIntLE(in, ref) == seq) {
                        break;
                    }
                }

                // Extend match backwards to absorb identical preceding bytes.
                while (ip > anchor && ref > 0 && in[ip - 1] == in[ref - 1]) {
                    ip--;
                    ref--;
                }

                while (true) {
                    int litLen = ip - anchor;
                    int litNeed = 1 + extraLenBytes(litLen) + litLen + 2;
                    if (litNeed > maxOut - op) {
                        return -1;
                    }
                    int tokenPos = op++;
                    if (litLen >= 15) {
                        out[tokenPos] = (byte) 0xF0;
                        op = writeLen(out, op, litLen - 15);
                    } else {
                        out[tokenPos] = (byte) (litLen << 4);
                    }
                    if (litLen > 0) {
                        System.arraycopy(in, anchor, out, op, litLen);
                        op += litLen;
                    }

                    int offset = ip - ref;
                    out[op++] = (byte) offset;
                    out[op++] = (byte) (offset >>> 8);

                    ip += MIN_MATCH;
                    ref += MIN_MATCH;
                    int matchStart = ip;
                    while (ip + 8 <= matchLimit
                            && (long) LONG_LE.get(in, ip) == (long) LONG_LE.get(in, ref)) {
                        ip += 8;
                        ref += 8;
                    }
                    while (ip < matchLimit && in[ip] == in[ref]) {
                        ip++;
                        ref++;
                    }
                    int matchCode = ip - matchStart;
                    if (extraLenBytes(matchCode) > maxOut - op) {
                        return -1;
                    }
                    if (matchCode >= 15) {
                        out[tokenPos] |= 0x0F;
                        op = writeLen(out, op, matchCode - 15);
                    } else {
                        out[tokenPos] |= (byte) matchCode;
                    }

                    anchor = ip;
                    if (ip > mflimit) {
                        break outer;
                    }

                    hashTable[hash4(readIntLE(in, ip - 2))] = ip - 2;
                    int seq = readIntLE(in, ip);
                    int h = hash4(seq);
                    ref = hashTable[h];
                    hashTable[h] = ip;
                    if (!(ref >= 0 && ref < ip && (ip - ref) <= MAX_DISTANCE && readIntLE(in, ref) == seq)) {
                        ip++;
                        break;
                    }
                }
            }
        }

        int lastRun = srcLen - anchor;
        int lastNeed = 1 + extraLenBytes(lastRun) + lastRun;
        if (lastNeed > maxOut - op) {
            return -1;
        }
        if (lastRun >= 15) {
            out[op++] = (byte) 0xF0;
            op = writeLen(out, op, lastRun - 15);
        } else {
            out[op++] = (byte) (lastRun << 4);
        }
        if (lastRun > 0) {
            System.arraycopy(in, anchor, out, op, lastRun);
            op += lastRun;
        }
        return op;
    }

    static void decompressBlock(byte[] src, byte[] dst, int dstLen) {
        decompressBlock(src, src.length, dst, dstLen);
    }

    static void decompressBlock(byte[] src, int srcLen, byte[] dst, int dstLen) {
        if (src == null || dst == null || src == dst || srcLen <= 0 || srcLen > src.length
                || dstLen < 0 || dstLen > dst.length) {
            throw new IllegalArgumentException("Invalid LZ4 buffer bounds");
        }
        int ip = 0;
        int op = 0;
        while (ip < srcLen) {
            int token = src[ip++] & 0xFF;
            int litLen = token >>> 4;
            if (litLen == 15) {
                int add;
                do {
                    if (ip >= srcLen) {
                        throw new IllegalStateException("Truncated LZ4 literal length");
                    }
                    add = src[ip++] & 0xFF;
                    if (add > (dstLen - op) - litLen) {
                        throw new IllegalStateException("LZ4 literal out of bounds");
                    }
                    litLen += add;
                } while (add == 255);
            }
            if (litLen > srcLen - ip || litLen > dstLen - op) {
                throw new IllegalStateException("LZ4 literal out of bounds");
            }
            if (litLen > 0) {
                System.arraycopy(src, ip, dst, op, litLen);
                ip += litLen;
                op += litLen;
            }
            if (ip == srcLen) {
                break;
            }
            if (srcLen - ip < 2) {
                throw new IllegalStateException("Truncated LZ4 match offset");
            }
            int offset = (src[ip++] & 0xFF) | ((src[ip++] & 0xFF) << 8);
            if (offset <= 0 || offset > op) {
                throw new IllegalStateException("Invalid LZ4 match offset: " + offset);
            }
            int matchLen = (token & 0x0F) + MIN_MATCH;
            if ((token & 0x0F) == 15) {
                int add;
                do {
                    if (ip >= srcLen) {
                        throw new IllegalStateException("Truncated LZ4 match length");
                    }
                    add = src[ip++] & 0xFF;
                    if (add > (dstLen - op) - matchLen) {
                        throw new IllegalStateException("LZ4 match out of bounds");
                    }
                    matchLen += add;
                } while (add == 255);
            }
            if (matchLen > dstLen - op) {
                throw new IllegalStateException("LZ4 match out of bounds");
            }
            if (ip == srcLen) {
                throw new IllegalStateException("Missing final LZ4 literals");
            }
            if (offset >= matchLen) {
                System.arraycopy(dst, op - offset, dst, op, matchLen);
                op += matchLen;
            } else {
                int matchPos = op - offset;
                for (int i = 0; i < matchLen; i++) {
                    dst[op++] = dst[matchPos++];
                }
            }
        }
        if (op != dstLen) {
            throw new IllegalStateException("LZ4 decoded length mismatch: " + op + " != " + dstLen);
        }
    }

    private static int readIntLE(byte[] buf, int off) {
        return (int) INT_LE.get(buf, off);
    }

    private static int hash4(int seq) {
        return (seq * 0x9E3779B1) >>> HASH_SHIFT;
    }

    private static int extraLenBytes(int len) {
        return len >= 15 ? 1 + (len - 15) / 255 : 0;
    }

    private static int writeLen(byte[] out, int op, int len) {
        while (len >= 255) {
            out[op++] = (byte) 0xFF;
            len -= 255;
        }
        out[op++] = (byte) len;
        return op;
    }
}
