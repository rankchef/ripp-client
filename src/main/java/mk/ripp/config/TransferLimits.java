package mk.ripp.config;

public final class TransferLimits {
    public static final int MAX_MESSAGE_BYTES = 256 * 1024;
    public static final int RESPONSE_HEADER_BYTES =
            16 + Integer.BYTES + Byte.BYTES + Integer.BYTES + Integer.BYTES + Integer.BYTES;
    public static final int MAX_CHUNK_BYTES = MAX_MESSAGE_BYTES - RESPONSE_HEADER_BYTES;

    private TransferLimits() {}
}
