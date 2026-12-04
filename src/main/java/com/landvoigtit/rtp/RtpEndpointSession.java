package com.landvoigtit.rtp;

import com.landvoigtit.audio.G711Codec;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.datagram.DatagramSocket;
import org.jboss.logging.Logger;

import java.net.InetSocketAddress;
import java.security.SecureRandom;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Handles RTP media transmission and reception for a single active call session.
 * Features:
 * - Reactive UDP datagram socket via Vert.x
 * - Automatic symmetric RTP latching
 * - Strict 20ms driftless packet pacer using high-precision nanoTime
 * - Outbound audio frame queue with instant flush for barge-in
 */
public class RtpEndpointSession implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(RtpEndpointSession.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String sessionId;
    private final Vertx vertx;
    private final int localPort;
    private final int payloadType;
    private final byte silenceByte;
    private final Consumer<byte[]> inboundAudioConsumer;

    private volatile String remoteHost;
    private volatile int remotePort;
    private volatile boolean symmetricRtpLatched = false;

    private DatagramSocket datagramSocket;
    private final ConcurrentLinkedQueue<byte[]> outboundQueue = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean running = new AtomicBoolean(false);

    private int sequenceNumber;
    private long timestamp;
    private final long ssrc;

    private Thread pacerThread;

    public RtpEndpointSession(
            final String sessionId,
            final Vertx vertx,
            final int localPort,
            final String initialRemoteHost,
            final int initialRemotePort,
            final int payloadType,
            final Consumer<byte[]> inboundAudioConsumer) {
        this.sessionId = sessionId;
        this.vertx = vertx;
        this.localPort = localPort;
        this.remoteHost = initialRemoteHost;
        this.remotePort = initialRemotePort;
        this.payloadType = payloadType;
        this.silenceByte = (payloadType == 8) ? G711Codec.PCMA_SILENCE : G711Codec.PCMU_SILENCE;
        this.inboundAudioConsumer = inboundAudioConsumer;

        this.sequenceNumber = RANDOM.nextInt(65535);
        this.timestamp = RANDOM.nextLong() & 0xFFFFFFFFL;
        this.ssrc = RANDOM.nextLong() & 0xFFFFFFFFL;
    }

    /**
     * Asynchronously binds the UDP socket and starts the driftless 20ms pacing loop.
     */
    public CompletableFuture<Void> start() {
        final CompletableFuture<Void> future = new CompletableFuture<>();

        datagramSocket = vertx.createDatagramSocket();
        datagramSocket.listen(localPort, "0.0.0.0").onComplete(ar -> {
            if (ar.succeeded()) {
                LOG.infof("[%s] RTP socket bound to port %d", sessionId, localPort);

                // Listen for inbound packets from the ATA
                datagramSocket.handler(packet -> {
                    try {
                        // Symmetric RTP latching: update remote destination to actual packet source
                        if (!symmetricRtpLatched) {
                            remoteHost = packet.sender().host();
                            remotePort = packet.sender().port();
                            symmetricRtpLatched = true;
                            LOG.infof("[%s] Symmetric RTP latched to %s:%d", sessionId, remoteHost, remotePort);
                        }

                        final byte[] data = packet.data().getBytes();
                        if (data.length >= RtpPacket.HEADER_SIZE) {
                            final RtpPacket rtp = RtpPacket.decode(data, 0, data.length);
                            // Only process audio payload matching our negotiated payload type
                            if (rtp.getPayloadType() == payloadType && rtp.getPayload() != null && rtp.getPayload().length > 0) {
                                if (inboundAudioConsumer != null) {
                                    inboundAudioConsumer.accept(rtp.getPayload());
                                }
                            }
                        }
                    } catch (final Exception e) {
                        LOG.warnf("[%s] Error processing inbound RTP packet: %s", sessionId, e.getMessage());
                    }
                });

                startPacer();
                future.complete(null);
            } else {
                LOG.errorf("[%s] Failed to bind RTP socket on port %d: %s", sessionId, localPort, ar.cause().getMessage());
                future.completeExceptionally(ar.cause());
            }
        });

        return future;
    }

    /**
     * Enqueues G.711 audio payload to be sent out over RTP.
     * Chunks should ideally be 160-byte frames (20ms) or will be sliced accordingly.
     */
    public void enqueueOutboundAudio(final byte[] audio) {
        if (!running.get() || audio == null || audio.length == 0) {
            return;
        }

        int offset = 0;
        while (offset < audio.length) {
            final int frameLen = Math.min(G711Codec.FRAME_BYTES_G711, audio.length - offset);
            final byte[] frame = new byte[G711Codec.FRAME_BYTES_G711];
            System.arraycopy(audio, offset, frame, 0, frameLen);
            // If partial frame, pad with silence
            if (frameLen < G711Codec.FRAME_BYTES_G711) {
                java.util.Arrays.fill(frame, frameLen, G711Codec.FRAME_BYTES_G711, silenceByte);
            }
            outboundQueue.add(frame);
            offset += frameLen;
        }
    }

    /**
     * Instantly flushes any queued outbound audio (used for barge-in / speech interruption).
     */
    public void flushOutboundAudio() {
        outboundQueue.clear();
    }

    private void startPacer() {
        running.set(true);
        pacerThread = Thread.ofPlatform().name("rtp-pacer-" + localPort).start(() -> {
            final long frameIntervalNs = 20_000_000L; // 20ms
            long nextFrameTimeNs = System.nanoTime();

            final byte[] silenceFrame = new byte[G711Codec.FRAME_BYTES_G711];
            java.util.Arrays.fill(silenceFrame, silenceByte);

            while (running.get()) {
                try {
                    final long nowNs = System.nanoTime();
                    final long sleepNs = nextFrameTimeNs - nowNs;

                    if (sleepNs > 0) {
                        final long millis = sleepNs / 1_000_000L;
                        final int nanos = (int) (sleepNs % 1_000_000L);
                        Thread.sleep(millis, nanos);
                    }

                    // Transmit frame
                    sendPacedFrame(silenceFrame);

                    nextFrameTimeNs += frameIntervalNs;
                    // Protect against cumulative timer drift if delayed
                    if (System.nanoTime() - nextFrameTimeNs > 100_000_000L) {
                        nextFrameTimeNs = System.nanoTime() + frameIntervalNs;
                    }
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (final Exception e) {
                    LOG.warnf("[%s] Error in RTP pacer loop: %s", sessionId, e.getMessage());
                }
            }
        });
    }

    private void sendPacedFrame(final byte[] defaultSilence) {
        if (remoteHost == null || remotePort <= 0 || datagramSocket == null) {
            return;
        }

        byte[] frame = outboundQueue.poll();
        if (frame == null) {
            frame = defaultSilence;
        }

        sequenceNumber = (sequenceNumber + 1) & 0xFFFF;
        timestamp = (timestamp + G711Codec.FRAME_SAMPLES) & 0xFFFFFFFFL;

        final RtpPacket rtp = new RtpPacket(payloadType, sequenceNumber, timestamp, ssrc, frame);
        final byte[] encoded = rtp.encode();

        datagramSocket.send(Buffer.buffer(encoded), remotePort, remoteHost).onComplete(ar -> {
            if (ar.failed()) {
                LOG.debugf("[%s] Failed to send RTP packet: %s", sessionId, ar.cause().getMessage());
            }
        });
    }

    @Override
    public void close() {
        if (running.compareAndSet(true, false)) {
            if (pacerThread != null) {
                pacerThread.interrupt();
            }
            outboundQueue.clear();
            if (datagramSocket != null) {
                datagramSocket.close().onComplete(ar -> {
                    LOG.infof("[%s] RTP socket closed on port %d", sessionId, localPort);
                });
            }
        }
    }

    public int getLocalPort() { return localPort; }
    public String getRemoteHost() { return remoteHost; }
    public int getRemotePort() { return remotePort; }
    public int getPayloadType() { return payloadType; }
    public int getQueuedFrameCount() { return outboundQueue.size(); }
}
