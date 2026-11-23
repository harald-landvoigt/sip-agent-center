package com.landvoigtit.rtp;

import com.landvoigtit.config.VoiceGatewayConfig;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayDeque;
import java.util.Queue;

/**
 * Thread-safe dynamic port allocator for RTP media endpoints.
 * Allocates even port numbers within configured range [portMin, portMax].
 */
@ApplicationScoped
public class RtpPortPool {

    private static final Logger LOG = Logger.getLogger(RtpPortPool.class);

    @Inject
    VoiceGatewayConfig config;

    private final Queue<Integer> availablePorts = new ArrayDeque<>();

    @PostConstruct
    void init() {
        int min = config.rtp().portMin();
        final int max = config.rtp().portMax();

        // Ensure even start
        if (min % 2 != 0) {
            min++;
        }

        synchronized (availablePorts) {
            availablePorts.clear();
            for (int port = min; port <= max; port += 2) {
                availablePorts.add(port);
            }
        }
        LOG.infof("Initialized RTP port pool with %d ports (range %d-%d)", availablePorts.size(), min, max);
    }

    /**
     * Allocates an available even UDP port.
     * @return the port, or throws IllegalStateException if exhausted.
     */
    public int allocatePort() {
        synchronized (availablePorts) {
            final Integer port = availablePorts.poll();
            if (port == null) {
                throw new IllegalStateException("RTP port pool exhausted! No available ports in range.");
            }
            return port;
        }
    }

    /**
     * Releases a previously allocated port back to the pool.
     */
    public void releasePort(final int port) {
        synchronized (availablePorts) {
            if (!availablePorts.contains(port)) {
                availablePorts.add(port);
            }
        }
    }

    public int getAvailablePortCount() {
        synchronized (availablePorts) {
            return availablePorts.size();
        }
    }
}
