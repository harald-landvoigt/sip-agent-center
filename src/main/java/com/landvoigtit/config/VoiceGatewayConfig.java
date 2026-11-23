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
    }

    interface AiConfig {
        @WithDefault("echo")
        String provider();

        Optional<String> wsUrl();

        Optional<String> apiKey();

        @WithDefault("gpt-4o-realtime-preview")
        String model();

        Optional<String> systemPrompt();
    }
}
