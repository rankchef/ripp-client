package mk.ripp.peer;

import java.nio.ByteBuffer;
import java.util.BitSet;
import java.util.function.Consumer;

/** Ordered ripp/2 channel. The signaling offer binds one rip to this channel. */
public final class SwarmCodec {
    public static final String PROTOCOL = "ripp/2";
    public static final byte HELLO = 1, ALL = 2, BITFIELD = 3, HAVE = 4, REQUEST = 5, DATA = 6;
    public static final int ENVELOPE = 1 + Long.BYTES;

    private SwarmCodec() {}

    public static ByteBuffer command(byte type) {
        return ByteBuffer.wrap(new byte[]{type});
    }

    public static ByteBuffer have(int sequence) {
        return ByteBuffer.allocate(5).put(HAVE).putInt(sequence).flip();
    }

    public static ByteBuffer wrap(byte type, long id, ByteBuffer payload) {
        return ByteBuffer.allocate(ENVELOPE + payload.remaining()).put(type).putLong(id)
                .put(payload.duplicate()).flip();
    }

    public static void bitfield(BitSet verified, int total, int limit, Consumer<ByteBuffer> send) {
        int block = limit - 5;
        if (block <= 0 || verified.length() > total) throw new IllegalArgumentException("Invalid bitmap");
        int bytes = Math.ceilDiv(total, 8);
        byte[] bits = verified.toByteArray();
        for (int pos = 0; pos < bytes;) {
            int n = Math.min(block, bytes - pos);
            var frame = ByteBuffer.allocate(5 + n).put(BITFIELD).putInt(pos);
            if (pos < bits.length) frame.put(bits, pos, Math.min(n, bits.length - pos));
            send.accept(frame.rewind());
            pos += n;
        }
    }

    public static final class Availability {
        private final int total;
        private final byte[] bitmap;
        private int offset;
        private BitSet bits;

        public Availability(int total) {
            this.total = total;
            bitmap = new byte[Math.ceilDiv(total, 8)];
        }

        public BitSet bits() {
            return bits;
        }

        public void accept(ByteBuffer frame) {
            byte type = frame.get();
            if (type == ALL && bits == null && offset == 0 && !frame.hasRemaining()) {
                bits = new BitSet(total);
                bits.set(0, total);
            } else if (type == BITFIELD && bits == null && frame.remaining() > 4
                    && frame.getInt() == offset && frame.remaining() <= bitmap.length - offset) {
                int n = frame.remaining();
                frame.get(bitmap, offset, n);
                offset += n;
                if (offset == bitmap.length) {
                    var decoded = BitSet.valueOf(bitmap);
                    if (decoded.length() > total) throw new IllegalArgumentException("Excess bits");
                    bits = decoded;
                }
            } else if (type == HAVE && bits != null && frame.remaining() == 4) {
                int sequence = frame.getInt();
                if (sequence < 0 || sequence >= total) throw new IllegalArgumentException("Invalid HAVE");
                bits.set(sequence);
            } else {
                throw new IllegalArgumentException("Invalid availability update");
            }
        }
    }
}
