package com.landvoigtit.ai.mistral;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.landvoigtit.config.VoiceGatewayConfig;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Non-blocking SSE streaming client for Mistral Chat Completions (/v1/chat/completions).
 */
public final class MistralChatStreamClient {

    private static final Logger LOG = Logger.getLogger(MistralChatStreamClient.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String callId;
    private final HttpClient httpClient;
    private final VoiceGatewayConfig.MistralConfig config;
    private final String apiKey;

    public MistralChatStreamClient(
            final String callId,
            final HttpClient httpClient,
            final VoiceGatewayConfig.MistralConfig config,
            final String apiKey) {
        this.callId = callId;
        this.httpClient = httpClient;
        this.config = config;
        this.apiKey = apiKey;
    }

    public ActiveStream streamCompletion(
            final List<ChatMessage> messages,
            final Consumer<String> onTokenDelta,
            final Consumer<String> onComplete,
            final Consumer<Throwable> onError) {
        final ActiveStream handle = new ActiveStream();
        final String payload = buildRequestPayload(messages);
        if (payload == null) {
            onError.accept(new IllegalStateException("Failed to serialize Mistral chat request"));
            return handle;
        }

        final MistralUriHelper.Endpoint endpoint = MistralUriHelper.resolve(
                config.apiBaseUrl(),
                "/v1/chat/completions"
        );
        final RequestOptions options = new RequestOptions()
                .setMethod(HttpMethod.POST)
                .setHost(endpoint.host())
                .setPort(endpoint.port())
                .setURI(endpoint.uri())
                .setSsl(endpoint.ssl())
                .putHeader("Authorization", "Bearer " + apiKey)
                .putHeader("Content-Type", "application/json")
                .putHeader("Accept", "text/event-stream");

        httpClient.request(options).onComplete(ar -> {
            if (handle.isCancelled()) {
                return;
            }
            if (ar.failed()) {
                onError.accept(ar.cause());
                return;
            }
            sendRequest(ar.result(), payload, handle, onTokenDelta, onComplete, onError);
        });

        return handle;
    }

    private void sendRequest(
            final HttpClientRequest request,
            final String payload,
            final ActiveStream handle,
            final Consumer<String> onTokenDelta,
            final Consumer<String> onComplete,
            final Consumer<Throwable> onError) {
        handle.attachRequest(request);
        request.exceptionHandler(ex -> {
            if (!handle.isCancelled()) {
                onError.accept(ex);
            }
        });
        request.send(Buffer.buffer(payload)).onComplete(ar -> {
            if (handle.isCancelled()) {
                return;
            }
            if (ar.failed()) {
                onError.accept(ar.cause());
                return;
            }
            handleResponse(ar.result(), handle, onTokenDelta, onComplete, onError);
        });
    }

    private void handleResponse(
            final HttpClientResponse response,
            final ActiveStream handle,
            final Consumer<String> onTokenDelta,
            final Consumer<String> onComplete,
            final Consumer<Throwable> onError) {
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            response.body().onComplete(bodyAr -> {
                final String detail = bodyAr.succeeded() ? bodyAr.result().toString() : "unknown error";
                onError.accept(new IllegalStateException(
                        "Mistral Chat HTTP " + response.statusCode() + ": " + detail));
            });
            return;
        }

        final StringBuilder lineBuffer = new StringBuilder();
        final StringBuilder fullReply = new StringBuilder();
        final AtomicBoolean finished = new AtomicBoolean(false);

        response.handler(chunk -> processChunk(chunk, lineBuffer, fullReply, handle, finished, onTokenDelta, onComplete));
        response.endHandler(v -> {
            if (!handle.isCancelled() && finished.compareAndSet(false, true)) {
                onComplete.accept(fullReply.toString().trim());
            }
        });
        response.exceptionHandler(ex -> {
            if (!handle.isCancelled()) {
                onError.accept(ex);
            }
        });
    }

    private void processChunk(
            final Buffer chunk,
            final StringBuilder lineBuffer,
            final StringBuilder fullReply,
            final ActiveStream handle,
            final AtomicBoolean finished,
            final Consumer<String> onTokenDelta,
            final Consumer<String> onComplete) {
        if (handle.isCancelled()) {
            return;
        }
        lineBuffer.append(chunk.toString());
        int newlineIndex = lineBuffer.indexOf("\n");
        while (newlineIndex >= 0) {
            final String line = lineBuffer.substring(0, newlineIndex).trim();
            lineBuffer.delete(0, newlineIndex + 1);
            processSseLine(line, fullReply, handle, finished, onTokenDelta, onComplete);
            newlineIndex = lineBuffer.indexOf("\n");
        }
    }

    private void processSseLine(
            final String line,
            final StringBuilder fullReply,
            final ActiveStream handle,
            final AtomicBoolean finished,
            final Consumer<String> onTokenDelta,
            final Consumer<String> onComplete) {
        if (handle.isCancelled() || !line.startsWith("data:")) {
            return;
        }
        final String data = line.substring(5).trim();
        if (data.isEmpty()) {
            return;
        }
        if ("[DONE]".equals(data)) {
            if (finished.compareAndSet(false, true)) {
                onComplete.accept(fullReply.toString().trim());
            }
            return;
        }
        extractDeltaContent(data, fullReply, onTokenDelta);
    }

    private void extractDeltaContent(
            final String jsonData,
            final StringBuilder fullReply,
            final Consumer<String> onTokenDelta) {
        try {
            final JsonNode root = MAPPER.readTree(jsonData);
            final JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                return;
            }
            final String content = choices.get(0).path("delta").path("content").asText("");
            if (!content.isEmpty()) {
                fullReply.append(content);
                onTokenDelta.accept(content);
            }
        } catch (final Exception e) {
            LOG.debugf("[%s] Skipped non-JSON SSE chat payload: %s", callId, e.getMessage());
        }
    }

    private String buildRequestPayload(final List<ChatMessage> messages) {
        try {
            final ObjectNode root = MAPPER.createObjectNode();
            root.put("model", config.llmModel());
            root.put("stream", true);
            final ArrayNode array = root.putArray("messages");
            for (final ChatMessage msg : messages) {
                final ObjectNode node = array.addObject();
                node.put("role", msg.role());
                node.put("content", msg.content());
            }
            return MAPPER.writeValueAsString(root);
        } catch (final Exception e) {
            LOG.errorf("[%s] Error serializing Mistral chat payload: %s", callId, e.getMessage());
            return null;
        }
    }

    /**
     * Cancellable handle for an in-flight streaming chat completion.
     */
    public static final class ActiveStream {

        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private volatile HttpClientRequest request;

        void attachRequest(final HttpClientRequest request) {
            this.request = request;
            if (cancelled.get()) {
                abortRequest();
            }
        }

        public boolean isCancelled() {
            return cancelled.get();
        }

        public void cancel() {
            if (cancelled.compareAndSet(false, true)) {
                abortRequest();
            }
        }

        private void abortRequest() {
            final HttpClientRequest current = request;
            if (current != null) {
                try {
                    current.reset();
                } catch (final Exception ignored) {
                    // Request already ended
                }
            }
        }
    }
}
