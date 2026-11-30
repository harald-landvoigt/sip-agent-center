package com.landvoigtit.ai;

import com.landvoigtit.ai.knowledge.KnowledgeRetriever;
import com.landvoigtit.ai.mistral.MistralVoicePipeline;
import com.landvoigtit.config.VoiceGatewayConfig;
import com.landvoigtit.session.CallSession;
import com.landvoigtit.session.ConversationSessionLogger;
import io.vertx.core.Vertx;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Factory for creating AiVoiceSession instances based on gateway configuration.
 */
@ApplicationScoped
public class AiVoicePipelineFactory {

    private static final Logger LOG = Logger.getLogger(AiVoicePipelineFactory.class);

    @Inject
    Vertx vertx;

    @Inject
    VoiceGatewayConfig config;

    @Inject
    KnowledgeRetriever knowledgeRetriever;

    @Inject
    ConversationSessionLogger sessionLogger;

    public AiVoiceSession createAiSession(final CallSession callSession) {
        final String provider = config.ai().provider().toLowerCase();
        LOG.infof("[%s] Selecting AI voice pipeline provider: %s", callSession.getCallId(), provider);

        return switch (provider) {
            case "openai-realtime", "openai" -> new OpenAiRealtimeVoicePipeline(vertx, config);
            case "mistral" -> new MistralVoicePipeline(
                    vertx,
                    config,
                    knowledgeRetriever,
                    sessionLogger.openSession(callSession.getCallId())
            );
            case "echo" -> new EchoAiVoicePipeline();
            default -> {
                LOG.warnf("[%s] Unknown AI provider '%s', defaulting to Echo pipeline", callSession.getCallId(), provider);
                yield new EchoAiVoicePipeline();
            }
        };
    }
}
