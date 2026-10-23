package restudio.resync.protocol;

public interface FrameSender {
    int UNBOUNDED_MAX_ENCODED_FRAME_BYTES = Integer.MAX_VALUE;

    void send(byte[] frame);

    default SendResult trySend(byte[] frame) {
        send(frame);
        return SendResult.ACCEPTED;
    }

    default SendResult trySendBulk(byte[] frame) {
        return trySend(frame);
    }

    void close(int code, String reason);

    default int getMaxEncodedFrameBytes() {
        return UNBOUNDED_MAX_ENCODED_FRAME_BYTES;
    }

    default int getMaxBulkEncodedFrameBytes() {
        return getMaxEncodedFrameBytes();
    }

    enum SendResult {
        ACCEPTED,
        BACKPRESSURED,
        CLOSED
    }
}
