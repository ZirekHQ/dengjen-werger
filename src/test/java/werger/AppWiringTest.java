package werger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerStreamTracer;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import werger.adapters.dengjen.DengjenBaseVoices;
import werger.adapters.supabase.SupabaseAdmin;

class AppWiringTest {
    private static final String PROJECT = "https://abcd.supabase.co";

    // Every Spring context in the tests replaces this bean, so only a direct call reaches it.
    @Test
    void theServerDeletesSignInRecordsThroughSupabase() {
        assertThat(new AppWiring().signInRecords(PROJECT, "sb_secret_x")).isInstanceOf(SupabaseAdmin.class);
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new AppWiring().signInRecords(PROJECT, " "))
                .withMessageContaining("supabase-secret-key");
    }

    // The channel has its own transport, so only a server on a real port can hear it.
    @Test
    void theEngineChannelSendsTheAccessToken() throws IOException {
        List<String> sent = new CopyOnWriteArrayList<>();
        Server engine = ServerBuilder.forPort(0)
                .addStreamTracerFactory(recorder(sent))
                .build()
                .start();
        ManagedChannel channel = new AppWiring().dengjenChannel("localhost:" + engine.getPort(), "test-token");
        try {
            new DengjenBaseVoices(channel, "/voices", Duration.ofSeconds(5)).voices();

            assertThat(sent).containsExactly("Bearer test-token");
        } finally {
            channel.shutdownNow();
            engine.shutdownNow();
        }
    }

    // Hears the headers of every call, even though this server implements no method.
    private static ServerStreamTracer.Factory recorder(List<String> sent) {
        return new ServerStreamTracer.Factory() {
            @Override
            public ServerStreamTracer newServerStreamTracer(String method, Metadata headers) {
                sent.add(headers.get(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER)));
                return new ServerStreamTracer() {};
            }
        };
    }
}
