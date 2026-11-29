package dev.fourparty.neobank.user;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Past;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.Locale;

/** Body of {@code POST /v1/users}. Limits match {@code SignUpRequest} in the spec. */
public record SignUpRequest(
        @NotBlank @Email @Size(max = 254) String email,
        @NotNull @Size(min = 8, max = 72) String password,
        @NotBlank @Size(max = 100) String firstName,
        @NotBlank @Size(max = 100) String lastName,
        @NotNull @Past LocalDate dateOfBirth) {

    /** What identifies "the same signup" for idempotency: everything except the password. */
    public record Fingerprint(String email, String firstName, String lastName, LocalDate dateOfBirth) {}

    public Fingerprint fingerprint() {
        return new Fingerprint(normalizedEmail(), firstName.trim(), lastName.trim(), dateOfBirth);
    }

    /** Emails are stored trimmed and lowercased (the users table rejects anything else). */
    public String normalizedEmail() {
        return email.trim().toLowerCase(Locale.ROOT);
    }

    @Override
    public String toString() {
        return "SignUpRequest[email=" + email + ", password=<hidden>]"; // never log a password
    }
}
