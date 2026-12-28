package com.landvoigtit.config;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import java.util.Optional;

@ConfigMapping(prefix = "voice")
public interface VoiceGatewayConfig {

    SipConfig sip();
    RtpConfig rtp();
    AudioConfig audio();
    AiConfig ai();
    SessionLogConfig sessionLog();

    interface SessionLogConfig {
        @WithDefault("false")
        boolean enabled();

        Optional<String> directory();

        @WithDefault("false")
        boolean includeRagContent();
    }

    interface SipConfig {
        @WithDefault("0.0.0.0")
        String host();

        @WithDefault("5060")
        int port();

        Optional<String> advertisedIp();
    }

    interface RtpConfig {
        @WithDefault("10000")
        int portMin();

        @WithDefault("10200")
        int portMax();

        @WithDefault("20")
        int ptimeMs();
    }

    interface AudioConfig {
        @WithDefault("PCMA")
        String preferredCodec();

        @WithDefault("350.0")
        double vadRmsThreshold();

        @WithDefault("600")
        int vadSilenceMs();

        @WithDefault("true")
        boolean bargeInEnabled();

        @WithDefault("1200.0")
        double bargeInRmsThreshold();

        @WithDefault("300")
        int bargeInMinSpeechMs();
    }

    interface AiConfig {
        @WithDefault("echo")
        String provider();

        Optional<String> apiKey();

        Optional<String> systemPrompt();

        Optional<String> additionalPrompt();

        @WithDefault("Guten Tag! Wie kann ich Ihnen helfen?")
        String greetingMessage();

        @WithDefault("Entschuldigung, wollten Sie etwas sagen?")
        String bargeInPromptMessage();

        @WithDefault("Entschuldigung, die Sprachausgabe wurde unterbrochen. Bitte wiederholen Sie Ihre Frage.")
        String ttsErrorPromptMessage();

        @WithDefault("de")
        String language();

        @WithDefault("10")
        int maxHistoryTurns();

        @WithDefault("240")
        int minSpeechMs();

        MistralConfig mistral();

        KnowledgeConfig knowledge();
    }

    interface KnowledgeConfig {
        @WithDefault("false")
        boolean enabled();

        Optional<String> directory();

        @WithDefault("5")
        int maxDepth();

        @WithDefault("1048576")
        long maxFileBytes();

        @WithDefault("3")
        int maxSections();

        @WithDefault("1500")
        int maxSectionChars();

        @WithDefault("4000")
        int maxContextChars();

        @WithDefault("1.0")
        double minScore();
    }

    interface MistralConfig {
        @WithDefault("https://api.mistral.ai")
        String apiBaseUrl();

        @WithDefault("wss://api.mistral.ai")
        String wsBaseUrl();

        Optional<String> apiKey();

        @WithDefault("voxtral-mini-transcribe-realtime-3")
        String sttModel();

        @WithDefault("mistral-small-latest")
        String llmModel();

        @WithDefault("voxtral-mini-tts-3-0")
        String ttsModel();

        @WithDefault("voice_481")
        String voiceId();

        @WithDefault("24000")
        int ttsSampleRate();
    }
}
