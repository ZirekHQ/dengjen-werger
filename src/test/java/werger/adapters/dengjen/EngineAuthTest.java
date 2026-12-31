package werger.adapters.dengjen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.ServerCalls;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import werger.ports.Result;
import werger.ports.SynthesisError;

class EngineAuthTest {
    private static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
    private static final Duration DEADLINE = Duration.ofSeconds(5);

    private final Map<String, Optional<String>> sent = new LinkedHashMap<>();
    private Optional<Status> refusal = Optional.empty();
    private Server server;
    private ManagedChannel channel;

    @AfterEach
    void stop() {
        if (channel != null) {
            channel.shutdownNow();
        }
        if (server != null) {
            server.shutdownNow();
        }
    }

    private ManagedChannel engine(String setting) throws IOException {
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name)
                .directExecutor()
                .addService(ServerInterceptors.intercept(service(), recorder()))
                .build()
                .start();
        channel = InProcessChannelBuilder.forName(name)
                .directExecutor()
                .intercept(new EngineAuth(setting))
                .build();
        return channel;
    }

    private static ServerServiceDefinition service() {
        return ServerServiceDefinition.builder("dengjen_grpc.DengjenGrpc")
                .addMethod(DengjenProto.LIST_INSTALLED, ServerCalls.asyncUnaryCall((request, response) -> {
                    response.onNext(List.of(new DengjenProto.Installed("fa-voice", "piper", "fa_IR")));
                    response.onCompleted();
                }))
                .addMethod(DengjenProto.LOAD_VOICE, ServerCalls.asyncUnaryCall((path, response) -> {
                    response.onNext(new DengjenProto.Voice("fa-hash", 22050, 1, 2, Set.of("a")));
                    response.onCompleted();
                }))
                .addMethod(DengjenProto.SYNTHESIZE, ServerCalls.asyncServerStreamingCall((utterance, response) -> {
                    response.onNext(new byte[] {1, 2});
                    response.onCompleted();
                }))
                .build();
    }

    private ServerInterceptor recorder() {
        return new ServerInterceptor() {
            @Override
            public <Q, R> ServerCall.Listener<Q> interceptCall(
                    ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
                sent.put(
                        call.getMethodDescriptor().getBareMethodName(),
                        Optional.ofNullable(headers.get(AUTHORIZATION)));
                refusal.ifPresent(status -> call.close(status, new Metadata()));
                return refusal.isPresent() ? new ServerCall.Listener<>() {} : next.startCall(call, headers);
            }
        };
    }

    private void callEveryMethod(ManagedChannel engine) {
        new DengjenGrpcSynthesizer(engine, "/voices/kmr.onnx.json", DEADLINE).speak("Silav");
        new DengjenBaseVoices(engine, "/voices", DEADLINE).voices();
    }

    @Test
    void everyEngineCallCarriesTheTrimmedToken() throws IOException {
        callEveryMethod(engine("  test-token\n"));

        assertThat(sent)
                .containsOnlyKeys("LoadVoice", "SynthesizeUtterance", "ListInstalledVoices")
                .allSatisfy((_, header) -> assertThat(header).contains("Bearer test-token"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " \t\n"})
    void aBlankSettingSendsNoAuthorization(String setting) throws IOException {
        callEveryMethod(engine(setting));

        assertThat(sent).hasSize(3).allSatisfy((_, header) -> assertThat(header).isEmpty());
    }

    @Test
    void aRefusedCallIsUnavailableAndWarnsWithoutTheToken() throws IOException {
        ManagedChannel engine = engine("test-token");
        refusal = Optional.of(Status.UNAUTHENTICATED.withDescription("missing or invalid access token"));
        var unavailable =
                Result.err(new SynthesisError.Unavailable("UNAUTHENTICATED: missing or invalid access token"));
        List<Object> failures = new ArrayList<>();

        List<ILoggingEvent> log = linesLoggedBy(() -> failures.addAll(resultsOfBothAdapters(engine)));

        assertThat(failures).containsExactly(unavailable, unavailable);
        assertTwoWarningsNameTheSetting(log);
        assertThat(log)
                .allSatisfy(line -> assertThat(line.getFormattedMessage()).doesNotContain("test-token"));
        assertThat(failures.toString()).doesNotContain("test-token");
    }

    private static List<Object> resultsOfBothAdapters(ManagedChannel engine) {
        return List.of(
                new DengjenGrpcSynthesizer(engine, "/voices/kmr.onnx.json", DEADLINE).speak("Silav"),
                new DengjenBaseVoices(engine, "/voices", DEADLINE).voices());
    }

    private static void assertTwoWarningsNameTheSetting(List<ILoggingEvent> log) {
        assertThat(log)
                .filteredOn(line -> line.getLevel() == Level.WARN)
                .hasSize(2)
                .allSatisfy(line -> assertThat(line.getFormattedMessage()).contains("DENGJEN_GRPC_AUTH_TOKEN"));
    }

    @Test
    void anyOtherFailureDoesNotBlameTheToken() throws IOException {
        ManagedChannel engine = engine("test-token");
        refusal = Optional.of(Status.UNAVAILABLE);

        assertThat(linesLoggedBy(() -> callEveryMethod(engine)))
                .noneSatisfy(line -> assertThat(line.getFormattedMessage()).contains("DENGJEN_GRPC_AUTH_TOKEN"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"test token", "test-tökən", "test\u007ftoken", "test\ntoken"})
    void aTokenWithOtherThanVisibleAsciiIsRefusedWithoutShowingIt(String setting) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new EngineAuth(setting))
                .withMessage("DENGJEN_GRPC_AUTH_TOKEN may hold only the visible ASCII characters ! to ~");
    }

    @Test
    void theEndsOfTheVisibleRangeAreAccepted() throws IOException {
        callEveryMethod(engine("!~"));

        assertThat(sent.values()).containsOnly(Optional.of("Bearer !~"));
    }

    @Test
    void theTokenStaysOutOfTheTextForm() {
        assertThat(new EngineAuth("test-token").toString()).doesNotContain("test-token");
    }

    private static List<ILoggingEvent> linesLoggedBy(Runnable action) {
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> heard = new ListAppender<>();
        heard.start();
        root.addAppender(heard);
        try {
            action.run();
            return heard.list;
        } finally {
            root.detachAppender(heard);
        }
    }
}
