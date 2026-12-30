package werger.adapters.dengjen;

import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ForwardingClientCall.SimpleForwardingClientCall;
import io.grpc.ForwardingClientCallListener.SimpleForwardingClientCallListener;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Sends the engine's access token with every call, and says where to look when the engine refuses a call. */
public final class EngineAuth implements ClientInterceptor {
    private static final Logger LOG = LoggerFactory.getLogger(EngineAuth.class);
    private static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    // Not a record: a generated toString would print the token.
    private final Optional<String> credentials;

    /**
     * Takes the token from its setting, without the surrounding white space.
     *
     * @param setting the token; blank when the engine asks for none
     * @throws IllegalArgumentException if the engine could never accept the token; the message leaves it out
     */
    public EngineAuth(String setting) {
        String token = setting.strip();
        if (!token.chars().allMatch(c -> c >= '!' && c <= '~')) {
            throw new IllegalArgumentException(
                    "DENGJEN_GRPC_AUTH_TOKEN may hold only the visible ASCII characters ! to ~");
        }
        this.credentials = Optional.of(token).filter(t -> !t.isEmpty()).map(t -> "Bearer " + t);
    }

    @Override
    public <Q, R> ClientCall<Q, R> interceptCall(MethodDescriptor<Q, R> method, CallOptions options, Channel next) {
        return new SimpleForwardingClientCall<>(next.newCall(method, options)) {
            @Override
            public void start(Listener<R> listener, Metadata headers) {
                credentials.ifPresent(value -> headers.put(AUTHORIZATION, value));
                super.start(watched(listener), headers);
            }
        };
    }

    private static <R> ClientCall.Listener<R> watched(ClientCall.Listener<R> listener) {
        return new SimpleForwardingClientCallListener<>(listener) {
            @Override
            public void onClose(Status status, Metadata trailers) {
                if (status.getCode() == Status.Code.UNAUTHENTICATED) {
                    LOG.warn("the speech engine refused a call as unauthenticated; "
                            + "check that DENGJEN_GRPC_AUTH_TOKEN matches the engine's");
                }
                super.onClose(status, trailers);
            }
        };
    }
}
