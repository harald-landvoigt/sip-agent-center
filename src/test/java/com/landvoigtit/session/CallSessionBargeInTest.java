package com.landvoigtit.session;

import com.landvoigtit.ai.AiVoiceSession;
import com.landvoigtit.audio.G711Codec;
import com.landvoigtit.audio.VoiceActivityDetector;
import com.landvoigtit.audio.VoiceActivityDetector.VadState;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CallSessionBargeInTest {

    @Test
    void testIgnoresEchoAndShortNoiseDuringAiPlayback() {
        final VoiceActivityDetector vad = new VoiceActivityDetector(350.0, 60, 20, 1200.0, 100);
        final CallSession session = new CallSession(
                "barge-in-ignore-call", "sip:caller@test", "sip:agent@test", "tag-1", 8, null, null, vad
        );
        final RecordingAiSession ai = new RecordingAiSession();
        session.setAiSession(ai);
        session.setAiSpeaking(true);

        final byte[] silenceG711 = encodeAlawConstant((short) 0);
        final byte[] echoG711 = encodeAlawConstant((short) 700);
        final byte[] loudG711 = encodeAlawConstant((short) 3000);

        // Sustained low-level echo below barge-in threshold must not interrupt or reach STT
        for (int i = 0; i < 10; i++) {
            session.onInboundRtpAudio(echoG711);
        }

        // Brief loud noise burst (3 frames = 60ms < 100ms) followed by silence must not trigger barge-in
        for (int i = 0; i < 3; i++) {
            session.onInboundRtpAudio(loudG711);
        }
        session.onInboundRtpAudio(silenceG711);
        session.onInboundRtpAudio(silenceG711);

        assertEquals(0, ai.bargeInCount.get(), "Noise below threshold or duration must not trigger barge-in");
        assertTrue(ai.receivedStates.isEmpty(), "Audio during AI playback without barge-in must not trigger caller speech");
        assertTrue(session.isAiSpeaking(), "AI should still be marked as speaking");
    }

    @Test
    void testConfirmedBargeInReplaysBufferedFramesAndContinuesIntoNormalVad() {
        // 100ms barge-in = 5 frames at 20ms, hangover = 60ms = 3 frames
        final VoiceActivityDetector vad = new VoiceActivityDetector(350.0, 60, 20, 1200.0, 100);
        final CallSession session = new CallSession(
                "barge-in-confirm-call", "sip:caller@test", "sip:agent@test", "tag-2", 8, null, null, vad
        );
        final RecordingAiSession ai = new RecordingAiSession();
        session.setAiSession(ai);
        session.setAiSpeaking(true);

        final byte[] silenceG711 = encodeAlawConstant((short) 0);
        final byte[] loudG711 = encodeAlawConstant((short) 3000);

        // 5 loud frames confirm barge-in
        for (int i = 0; i < 5; i++) {
            session.onInboundRtpAudio(loudG711);
        }

        assertEquals(1, ai.bargeInCount.get(), "Expected exactly one barge-in callback");
        assertFalse(session.isAiSpeaking(), "AI speaking flag must be cleared on confirmed barge-in");
        assertEquals(
                List.of(
                        VadState.SPEECH_STARTED,
                        VadState.SPEECH_ACTIVE,
                        VadState.SPEECH_ACTIVE,
                        VadState.SPEECH_ACTIVE,
                        VadState.SPEECH_ACTIVE
                ),
                ai.receivedStates,
                "All buffered barge-in frames should be replayed from SPEECH_STARTED without clipping"
        );

        // Subsequent silence transitions cleanly to SPEECH_ENDED via normal VAD hangover (3 frames)
        session.onInboundRtpAudio(silenceG711);
        session.onInboundRtpAudio(silenceG711);
        session.onInboundRtpAudio(silenceG711);

        assertEquals(VadState.SPEECH_ENDED, ai.receivedStates.get(ai.receivedStates.size() - 1));
    }

    @Test
    void testDisabledBargeInIgnoresLoudSpeechDuringAiPlaybackAndResumesNormalVad() {
        final VoiceActivityDetector vad = new VoiceActivityDetector(350.0, 60, 20, 1200.0, 100);
        final CallSession session = new CallSession(
                "barge-in-disabled-call", "sip:caller@test", "sip:agent@test", "tag-3", 8, null, null, vad, false
        );
        final RecordingAiSession ai = new RecordingAiSession();
        session.setAiSession(ai);
        session.setAiSpeaking(true);

        final byte[] silenceG711 = encodeAlawConstant((short) 0);
        final byte[] loudG711 = encodeAlawConstant((short) 3000);

        for (int i = 0; i < 10; i++) {
            session.onInboundRtpAudio(loudG711);
        }

        assertFalse(session.isBargeInEnabled(), "Session should report barge-in disabled");
        assertEquals(0, ai.bargeInCount.get(), "Disabled barge-in must never fire callback");
        assertTrue(ai.receivedStates.isEmpty(), "Inbound audio during AI playback must be dropped when barge-in is disabled");
        assertTrue(session.isAiSpeaking(), "AI should still be marked as speaking");

        // Once AI finishes speaking, idle VAD must resume cleanly
        session.setAiSpeaking(false);
        for (int i = 0; i < 3; i++) {
            session.onInboundRtpAudio(loudG711);
        }
        for (int i = 0; i < 3; i++) {
            session.onInboundRtpAudio(silenceG711);
        }

        assertEquals(
                List.of(
                        VadState.SILENCE,
                        VadState.SPEECH_STARTED,
                        VadState.SPEECH_ACTIVE,
                        VadState.SPEECH_ACTIVE,
                        VadState.SPEECH_ACTIVE,
                        VadState.SPEECH_ENDED
                ),
                ai.receivedStates,
                "Normal idle VAD should resume cleanly after AI playback ends"
        );
    }

    private static byte[] encodeAlawConstant(final short sampleValue) {
        final short[] pcm = new short[160];
        Arrays.fill(pcm, sampleValue);
        return G711Codec.pcmToAlaw(pcm, 0, pcm.length);
    }

    private static final class RecordingAiSession implements AiVoiceSession {
        final AtomicInteger bargeInCount = new AtomicInteger();
        final List<VadState> receivedStates = new ArrayList<>();

        @Override
        public void start(final CallSession callSession) {}

        @Override
        public void onCallerAudio(final byte[] g711Frame, final short[] pcm16Frame, final VadState vadState) {
            receivedStates.add(vadState);
        }

        @Override
        public void onBargeIn() {
            bargeInCount.incrementAndGet();
        }

        @Override
        public void close() {}
    }
}
