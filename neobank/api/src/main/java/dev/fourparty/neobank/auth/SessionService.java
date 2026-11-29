package dev.fourparty.neobank.auth;

import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.user.User;
import dev.fourparty.neobank.user.UserRepository;
import java.util.Locale;
import java.util.Optional;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Logging in: check email and password, then issue a token. No server state is created.
 *
 * <p>Wrong email and wrong password give the same {@code 401 INVALID_CREDENTIALS}. To keep them
 * indistinguishable by timing too, an unknown email still runs one bcrypt comparison (against a dummy
 * hash); otherwise "unknown email" would answer in microseconds and "wrong password" in ~100 ms.
 */
@Service
public class SessionService {

    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final TokenService tokens;
    private final String dummyHash;

    public SessionService(UserRepository users, PasswordEncoder passwordEncoder, TokenService tokens) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.tokens = tokens;
        this.dummyHash = passwordEncoder.encode("not-a-real-password");
    }

    @Transactional(readOnly = true)
    public TokenService.IssuedToken logIn(String email, String password) {
        Optional<User> found = users.findByEmail(email.trim().toLowerCase(Locale.ROOT));
        boolean passwordMatches =
                passwordEncoder.matches(password, found.map(User::passwordHash).orElse(dummyHash));
        if (found.isEmpty() || !passwordMatches) {
            throw new ApiException(ErrorCode.INVALID_CREDENTIALS, "Wrong email or password.");
        }
        User user = found.get();
        // Only after the password is proven do we say why a known user can't log in.
        switch (user.status()) {
            case BLOCKED -> throw new ApiException(ErrorCode.USER_BLOCKED, "This user is blocked. Contact support.");
            case CLOSED -> throw new ApiException(ErrorCode.USER_CLOSED, "This user is closed.");
            case PENDING_VERIFICATION, ACTIVE, REJECTED -> {
                // can log in; PENDING_VERIFICATION and REJECTED users only see their status
            }
        }
        return tokens.issue(user.id());
    }
}
