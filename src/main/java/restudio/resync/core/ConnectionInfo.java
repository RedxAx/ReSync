package restudio.resync.core;

import org.java_websocket.WebSocket;
import org.java_websocket.WebSocketImpl;
import restudio.resync.Log;
import restudio.resync.protocol.Codec;
import restudio.resync.protocol.FrameSender;

import java.nio.ByteBuffer;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicInteger;

public class ConnectionInfo {
    private final WebSocket webSocket;
    private final FrameSender frameSender;
    private final int connectionId;
    private final long connectionTime;
    private final AtomicLong lastHeartbeat;
    private final AtomicLong bytesSent;
    private final AtomicLong bytesReceived;
    private final AtomicInteger lastInboundDataSequence;
    private volatile ConnectionState state;
    private volatile boolean protocolResourceAccess;
    private String clientId;
    private String clientVersion;
    private Set<String> clientCapabilities = Set.of();
    private volatile Set<String> negotiatedFlowCapabilities = Set.of();

    public ConnectionInfo(WebSocket webSocket, int connectionId) {
        this(webSocket, new SocketSender(webSocket, connectionId), connectionId);
    }

    public ConnectionInfo(WebSocket webSocket, FrameSender frameSender, int connectionId) {
        this.webSocket = webSocket;
        this.frameSender = frameSender;
        this.connectionId = connectionId;
        this.connectionTime = System.currentTimeMillis();
        this.lastHeartbeat = new AtomicLong(System.currentTimeMillis());
        this.bytesSent = new AtomicLong(0);
        this.bytesReceived = new AtomicLong(0);
        this.lastInboundDataSequence = new AtomicInteger(-1);
        this.state = ConnectionState.CONNECTING;
        this.protocolResourceAccess = false;
    }

    public WebSocket getWebSocket() {
        return webSocket;
    }

    public FrameSender getFrameSender() {
        return frameSender;
    }

    public int getMaxEncodedFrameBytes() {
        return frameSender == null ? FrameSender.UNBOUNDED_MAX_ENCODED_FRAME_BYTES : frameSender.getMaxEncodedFrameBytes();
    }

    public boolean isOpen() {
        ConnectionState current = state;
        return (current == ConnectionState.CONNECTING || current == ConnectionState.CONNECTED
            || current == ConnectionState.AUTHENTICATED)
            && (!(frameSender instanceof SocketSender sender) || !sender.closed)
            && (webSocket == null || webSocket.isOpen());
    }

    public int getConnectionId() {
        return connectionId;
    }

    public long getConnectionTime() {
        return connectionTime;
    }

    public long getLastHeartbeat() {
        return lastHeartbeat.get();
    }

    public void updateHeartbeat() {
        lastHeartbeat.set(System.currentTimeMillis());
    }

    public ConnectionState getState() {
        return state;
    }

    public synchronized void setState(ConnectionState state) {
        this.state = state;
        if ((state == ConnectionState.CLOSING || state == ConnectionState.CLOSED || state == ConnectionState.TIMED_OUT)
            && frameSender instanceof SocketSender sender) {
            sender.retire();
        }
    }

    public boolean hasProtocolResourceAccess() {
        return protocolResourceAccess;
    }

    public void setProtocolResourceAccess(boolean protocolResourceAccess) {
        this.protocolResourceAccess = protocolResourceAccess;
    }

    public String getClientId() {
        return clientId;
    }

    public void setClientId(String clientId) {
        this.clientId = clientId;
    }

    public String getClientVersion() {
        return clientVersion;
    }

    public void setClientVersion(String clientVersion) {
        this.clientVersion = clientVersion;
    }

    public Set<String> getClientCapabilities() {
        return clientCapabilities;
    }

    public void setClientCapabilities(Set<String> clientCapabilities) {
        this.clientCapabilities = clientCapabilities != null ? Set.copyOf(clientCapabilities) : Set.of();
    }

    public Set<String> getNegotiatedFlowCapabilities() {
        return negotiatedFlowCapabilities;
    }

    public void setNegotiatedFlowCapabilities(Set<String> negotiatedFlowCapabilities) {
        this.negotiatedFlowCapabilities = negotiatedFlowCapabilities != null ? Set.copyOf(negotiatedFlowCapabilities) : Set.of();
    }

    public boolean hasNegotiatedFlowCapability(String capability) {
        return capability != null && negotiatedFlowCapabilities.contains(capability);
    }

    public synchronized void clearProtocolSession() {
        protocolResourceAccess = false;
        negotiatedFlowCapabilities = Set.of();
    }

    public long getBytesSent() {
        return bytesSent.get();
    }

    public void addBytesSent(long bytes) {
        bytesSent.addAndGet(bytes);
    }

    public long getBytesReceived() {
        return bytesReceived.get();
    }

    public void addBytesReceived(long bytes) {
        bytesReceived.addAndGet(bytes);
    }

    public long getConnectedDuration() {
        return System.currentTimeMillis() - connectionTime;
    }

    public boolean acceptInboundDataSequence(int sequence) {
        while (true) {
            int current = lastInboundDataSequence.get();
            if (sequence <= current) {
                return false;
            }
            if (lastInboundDataSequence.compareAndSet(current, sequence)) {
                return true;
            }
        }
    }

    public static final class OutputClosedException extends IllegalStateException {
        private OutputClosedException() {
            super("ReSync WebSocket Output Closed");
        }
    }

    private static final class SocketSender implements FrameSender {
        private static final int MAX_SOCKET_FRAMES = 64;
        private static final int MAX_BULK_FRAMES = 16;
        private static final int MAX_BULK_FRAME_BYTES = 32 * 1024;
        private static final long MAX_BULK_BYTES = 96L * 1024L;
        private static final int SOCKET_HEADER_BYTES = 14;
        private static final long MAX_SOCKET_BYTES = (long) Codec.DEFAULT_MAX_ENCODED_FRAME_BYTES + SOCKET_HEADER_BYTES;
        private final WebSocket socket;
        private final int connectionId;
        private volatile boolean closed;

        private SocketSender(WebSocket socket, int connectionId) {
            this.connectionId = connectionId;
            this.socket = socket;
        }

        @Override
        public synchronized void send(byte[] frame) {
            SendResult result = admit(frame, false);
            if (result != SendResult.ACCEPTED) {
                if (result == SendResult.BACKPRESSURED) {
                    fail(1013, "ReSync Output Queue Full", frame.length);
                }
                throw new OutputClosedException();
            }
        }

        @Override
        public synchronized SendResult trySend(byte[] frame) {
            return admit(frame, false);
        }

        @Override
        public synchronized SendResult trySendBulk(byte[] frame) {
            return admit(frame, true);
        }

        private SendResult admit(byte[] frame, boolean bulk) {
            if (closed || socket == null || !socket.isOpen()) {
                return SendResult.CLOSED;
            }
            int frameLimit = bulk ? MAX_BULK_FRAME_BYTES : getMaxEncodedFrameBytes();
            if (frame == null || frame.length == 0 || frame.length > frameLimit) {
                fail(1009, "ReSync Output Frame Too Large", frame == null ? 0 : frame.length);
                return SendResult.CLOSED;
            }
            long bytes = (long) frame.length + SOCKET_HEADER_BYTES;
            long byteLimit = bulk ? MAX_BULK_BYTES : MAX_SOCKET_BYTES;
            int frameCount = 1;
            int countLimit = bulk ? MAX_BULK_FRAMES : MAX_SOCKET_FRAMES;
            if (socket instanceof WebSocketImpl connection) {
                for (ByteBuffer queued : connection.outQueue) {
                    bytes += queued.capacity();
                    if (++frameCount > countLimit || bytes > byteLimit) {
                        return SendResult.BACKPRESSURED;
                    }
                }
            } else if (socket.hasBufferedData()) {
                return SendResult.BACKPRESSURED;
            }
            if (bytes > byteLimit) {
                return SendResult.BACKPRESSURED;
            }
            try {
                socket.send(frame);
                return SendResult.ACCEPTED;
            } catch (RuntimeException exception) {
                fail(1011, "ReSync Output Unavailable", frame.length);
                return SendResult.CLOSED;
            }
        }

        private void fail(int code, String reason, int frameBytes) {
            close(code, reason);
            Log.warn(reason + " (connection " + connectionId + ", close " + code + ", frame " + frameBytes + " bytes)");
        }

        @Override
        public synchronized void close(int code, String reason) {
            closed = true;
            if (socket != null) {
                socket.close(code, reason);
            }
        }

        private void retire() {
            closed = true;
        }

        @Override
        public int getMaxEncodedFrameBytes() {
            return Codec.DEFAULT_MAX_ENCODED_FRAME_BYTES;
        }

        @Override
        public int getMaxBulkEncodedFrameBytes() {
            return MAX_BULK_FRAME_BYTES;
        }
    }
}
