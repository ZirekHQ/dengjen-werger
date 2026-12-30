package werger.http;

import org.springframework.core.MethodParameter;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.server.ResponseStatusException;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.Result;
import werger.service.SignInError;
import werger.service.SignInService;

/**
 * Gives a controller method the signed-in {@link User}: the token's subject, provisioned on first sign-in. A suspended
 * user is refused here, so no controller has to remember to check. Only a parameter marked {@link AllowSuspended}
 * receives one.
 */
public class SignedInUser implements HandlerMethodArgumentResolver {
    private final SignInService signIns;

    /**
     * Resolves users through {@code signIns}.
     *
     * @param signIns decides which sign-ins have an account
     */
    public SignedInUser(SignInService signIns) {
        this.signIns = signIns;
    }

    /**
     * Handles every controller parameter of type {@link User}.
     *
     * @param parameter the controller method parameter
     * @return whether it is a {@link User}
     */
    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return parameter.getParameterType() == User.class;
    }

    /**
     * Finds or provisions the user the bearer token names.
     *
     * @param parameter the controller method parameter
     * @param mavContainer unused
     * @param webRequest unused
     * @param binderFactory unused
     * @return the signed-in user, active unless the parameter is marked {@link AllowSuspended}
     * @throws ResponseStatusException 401 without a verified token or for a subject that deleted its account, 403 for a
     *     suspended user where the parameter does not allow one
     */
    @Override
    public User resolveArgument(
            MethodParameter parameter,
            ModelAndViewContainer mavContainer,
            NativeWebRequest webRequest,
            WebDataBinderFactory binderFactory) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (!(authentication instanceof JwtAuthenticationToken token)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        User user = admitted(token.getToken());
        if (!allows(parameter, user.status())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "account suspended");
        }
        return user;
    }

    private static boolean allows(MethodParameter parameter, UserStatus status) {
        return status == UserStatus.ACTIVE
                || status == UserStatus.SUSPENDED && parameter.hasParameterAnnotation(AllowSuspended.class);
    }

    private User admitted(Jwt token) {
        return switch (signIns.signIn(token.getSubject())) {
            case Result.Ok<SignInError, User>(User user) -> user;
            case Result.Err<SignInError, User>(SignInError reason) -> throw refused(reason);
        };
    }

    private static ResponseStatusException refused(SignInError reason) {
        return switch (reason) {
            case SignInError.DeletedSubject _ -> accountDeleted();
        };
    }

    /** The answer to a request of a deleted account, whether it is refused at sign-in or when it saves. */
    static ResponseStatusException accountDeleted() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "this sign-in belongs to a deleted account");
    }
}
