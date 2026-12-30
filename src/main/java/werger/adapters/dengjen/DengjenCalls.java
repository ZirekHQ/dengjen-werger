package werger.adapters.dengjen;

import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.stub.ClientCalls;
import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import werger.domain.Speech;

/** The engine calls, each with its own deadline. A failed call throws {@code StatusRuntimeException}. */
record DengjenCalls(Channel channel, Duration deadline) {
    DengjenProto.Voice load(String configPath) {
        return ClientCalls.blockingUnaryCall(channel, DengjenProto.LOAD_VOICE, options(), configPath);
    }

    List<DengjenProto.Installed> installed() {
        return ClientCalls.blockingUnaryCall(
                channel, DengjenProto.LIST_INSTALLED, options(), DengjenProto.Empty.INSTANCE);
    }

    /** Synthesizes with {@code voice}'s format and joins the streamed chunks. */
    Speech synthesize(DengjenProto.Voice voice, DengjenProto.Utterance utterance) {
        Iterator<byte[]> chunks =
                ClientCalls.blockingServerStreamingCall(channel, DengjenProto.SYNTHESIZE, options(), utterance);
        ByteArrayOutputStream pcm = new ByteArrayOutputStream();
        chunks.forEachRemaining(pcm::writeBytes);
        return new Speech(pcm.toByteArray(), voice.sampleRate(), voice.channels(), voice.sampleWidth());
    }

    private CallOptions options() {
        return CallOptions.DEFAULT.withDeadlineAfter(deadline.toMillis(), TimeUnit.MILLISECONDS);
    }
}
