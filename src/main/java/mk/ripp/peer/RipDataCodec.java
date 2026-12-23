package mk.ripp.peer;

import mk.ripp.config.TransferLimits;
import mk.ripp.peer.model.RipDataRequest;
import mk.ripp.peer.model.RipDataResponse;
import mk.ripp.peer.model.RipDataStatus;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Binary layout for chunk requests and responses on a data channel. */
public final class RipDataCodec {
    private static final int DEFAULT_REMOTE_MESSAGE_BYTES = 64 * 1024;
    private static final String MAX_MESSAGE_ATTRIBUTE = "a=max-message-size:";
    private static final int REQUEST_BYTES = 16 + Integer.BYTES;
    private static final int FRAME_HEADER = TransferLimits.RESPONSE_HEADER_BYTES;

    private RipDataCodec() {
    }

    public static ByteBuffer encodeRequest(RipDataRequest request) {
        ByteBuffer buffer = ByteBuffer.allocate(REQUEST_BYTES);
        putUuid(buffer, request.ripId());
        buffer.putInt(request.sequence());
        buffer.flip();
        return buffer;
    }

    public static RipDataRequest decodeRequest(ByteBuffer buffer) {
        ByteBuffer input = buffer.duplicate();
        if (input.remaining() != REQUEST_BYTES) {
            throw new IllegalArgumentException("Invalid RipDataRequest length");
        }
        UUID ripId = getUuid(input);
        int sequence = input.getInt();
        return new RipDataRequest(ripId, sequence);
    }

    /** Read the receive limit from the peer's data-channel SDP. See RFC 8841, section 6. */
    public static int maxSendMessageBytes(String remoteSdp) {
        if (remoteSdp == null) return DEFAULT_REMOTE_MESSAGE_BYTES;
        boolean dataChannel = false;
        for (String line : remoteSdp.split("\\R")) {
            if (line.startsWith("m=")) {
                dataChannel = line.startsWith("m=application ") && line.contains("SCTP");
            } else if (dataChannel && line.startsWith(MAX_MESSAGE_ATTRIBUTE)) {
                try {
                    long limit = Long.parseLong(line.substring(MAX_MESSAGE_ATTRIBUTE.length()));
                    if (limit == 0) return TransferLimits.MAX_MESSAGE_BYTES;
                    if (limit > 0) return (int) Math.min(limit, TransferLimits.MAX_MESSAGE_BYTES);
                } catch (NumberFormatException ignored) {
                    // An invalid attribute is not a usable limit.
                }
                break;
            }
        }
        return DEFAULT_REMOTE_MESSAGE_BYTES;
    }

    public static List<ByteBuffer> encodeResponse(RipDataResponse response, int messageLimit) {
        int payloadLimit = Math.min(messageLimit, TransferLimits.MAX_MESSAGE_BYTES) - FRAME_HEADER;
        if (payloadLimit <= 0) {
            throw new IllegalArgumentException("Peer's message limit cannot carry a rip response.");
        }
        byte[] data = response.data() == null ? new byte[0] : response.data();
        int count = Math.max(1, Math.ceilDiv(data.length, payloadLimit));
        if (count > 65536) throw new IllegalArgumentException("Too many frames");
        List<ByteBuffer> frames = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            int offset = index * payloadLimit;
            int length = Math.min(payloadLimit, data.length - offset);
            ByteBuffer buffer = ByteBuffer.allocate(FRAME_HEADER + length);
            putUuid(buffer, response.ripId());
            buffer.putInt(response.sequence());
            buffer.put(status(response.status()));
            buffer.putInt(index);
            buffer.putInt(count);
            buffer.putInt(length);
            if (length > 0) {
                buffer.put(data, offset, length);
            }
            buffer.flip();
            frames.add(buffer);
        }
        return frames;
    }

    /** Collects the frames of one response. Returns the response once every frame has arrived. */
    public static final class Assembler {
        private UUID ripId;
        private int sequence;
        private RipDataStatus status;
        private byte[][] pieces;
        private int received;
        private int bytes;
        private final int maxBytes;

        public Assembler(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        public RipDataResponse add(ByteBuffer frame) {
            ByteBuffer input = frame.duplicate();
            if (input.remaining() < FRAME_HEADER) {
                throw new IllegalArgumentException("RipDataResponse frame is too short");
            }
            UUID id = getUuid(input);
            int frameSequence = input.getInt();
            RipDataStatus frameStatus = status(input.get());
            int index = input.getInt();
            int count = input.getInt();
            int length = input.getInt();
            if (count <= 0 || count > Math.min(maxBytes, 65536) || index < 0 || index >= count
                    || length < 0 || input.remaining() != length || length > maxBytes - bytes
                    || (frameStatus == RipDataStatus.OK ? length == 0 : length != 0 || count != 1)) {
                throw new IllegalArgumentException("RipDataResponse frame is invalid");
            }
            if (pieces == null) {
                ripId = id;
                sequence = frameSequence;
                status = frameStatus;
                pieces = new byte[count][];
            } else if (!ripId.equals(id) || sequence != frameSequence || status != frameStatus || pieces.length != count) {
                throw new IllegalArgumentException("RipDataResponse frames do not belong together");
            }
            if (pieces[index] != null) {
                throw new IllegalArgumentException("Duplicate RipDataResponse frame " + index);
            }
            bytes += length;
            byte[] payload = new byte[length];
            input.get(payload);
            pieces[index] = payload;
            received++;
            if (received < count) {
                return null;
            }
            int total = 0;
            for (byte[] piece : pieces) {
                total += piece.length;
            }
            byte[] data = new byte[total];
            int offset = 0;
            for (byte[] piece : pieces) {
                System.arraycopy(piece, 0, data, offset, piece.length);
                offset += piece.length;
            }
            return new RipDataResponse(ripId, sequence, status, status == RipDataStatus.OK ? data : null);
        }
    }

    private static void putUuid(ByteBuffer buffer, UUID id) {
        buffer.putLong(id.getMostSignificantBits());
        buffer.putLong(id.getLeastSignificantBits());
    }

    private static UUID getUuid(ByteBuffer buffer) {
        return new UUID(buffer.getLong(), buffer.getLong());
    }

    private static byte status(RipDataStatus status) {
        return switch (status) {
            case OK -> 0;
            case NOT_FOUND -> 1;
            case ERROR -> 2;
        };
    }

    private static RipDataStatus status(byte status) {
        return switch (status) {
            case 0 -> RipDataStatus.OK;
            case 1 -> RipDataStatus.NOT_FOUND;
            case 2 -> RipDataStatus.ERROR;
            default -> throw new IllegalArgumentException("Unknown rip data status " + status);
        };
    }
}
