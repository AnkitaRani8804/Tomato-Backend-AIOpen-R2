package com.tomato.live.auth;

import java.util.UUID;

public record AuthenticatedUser(
        UUID userId,
        String email,
        Role role
) {
}
