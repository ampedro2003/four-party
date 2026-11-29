package dev.fourparty.neobank.user;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.fourparty.neobank.web.ApiTime;
import dev.fourparty.neobank.web.PublicId;

/** A user as the API shows it ({@code User} in the spec). Absent timestamps are omitted, not null. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record UserResponse(
        String id,
        String email,
        String firstName,
        String lastName,
        String dateOfBirth,
        String status,
        String createdAt,
        String verifiedAt,
        String closedAt) {

    public static UserResponse from(User user) {
        return new UserResponse(
                PublicId.encode(PublicId.USER, user.id()),
                user.email(),
                user.firstName(),
                user.lastName(),
                user.dateOfBirth().toString(),
                user.status().name(),
                ApiTime.format(user.createdAt()),
                ApiTime.format(user.verifiedAt()),
                ApiTime.format(user.closedAt()));
    }
}
