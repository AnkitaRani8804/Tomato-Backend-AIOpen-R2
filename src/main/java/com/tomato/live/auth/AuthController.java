package com.tomato.live.auth;

import com.tomato.live.common.error.ApiException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

@RestController
@RequestMapping("/api/auth")
@Tag(name = "Auth", description = "User registration and JWT login")
public class AuthController {

    public record RegisterRequest(
            @NotBlank @Email String email,
            @NotBlank @Size(min = 8, max = 128) String password,
            @NotBlank @Size(max = 200) String fullName,
            @NotNull Role role
    ) {}

    public record LoginRequest(
            @NotBlank @Email String email,
            @NotBlank String password
    ) {}

    public record AuthResponse(
            UUID userId,
            String email,
            String fullName,
            Role role,
            String token
    ) {}

    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public AuthController(JdbcTemplate jdbc, PasswordEncoder passwordEncoder, JwtService jwtService) {
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    @PostMapping("/register")
    @SecurityRequirements
    @Transactional
    @Operation(summary = "Register a new user and return a JWT token")
    public ResponseEntity<AuthResponse> register(@Valid @RequestBody RegisterRequest request) {
        String email = request.email().trim().toLowerCase(Locale.ROOT);
        String fullName = request.fullName().trim();
        UUID userId = UUID.randomUUID();
        String passwordHash = passwordEncoder.encode(request.password());

        int inserted = jdbc.update("""
                INSERT INTO users (id, email, full_name, role, password_hash, created_at)
                VALUES (?, ?, ?, ?, ?, NOW())
                ON CONFLICT (email) DO NOTHING
                """,
                userId, email, fullName, request.role().name(), passwordHash
        );
        if (inserted == 0) {
            throw ApiException.conflict("EMAIL_ALREADY_EXISTS", "An account with this email already exists");
        }

        if (request.role() == Role.RIDER) {
            jdbc.update("""
                    INSERT INTO riders (id, user_id, display_name, status, capacity, active_load, created_at, updated_at)
                    VALUES (?, ?, ?, 'ONLINE', 2, 0, NOW(), NOW())
                    """,
                    userId, userId, fullName
            );
        }

        String token = jwtService.issueToken(userId, email, request.role());
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(new AuthResponse(userId, email, fullName, request.role(), token));
    }

    @PostMapping("/login")
    @SecurityRequirements
    @Operation(summary = "Authenticate with email and password and return a JWT token")
    public ResponseEntity<AuthResponse> login(@Valid @RequestBody LoginRequest request) {
        String email = request.email().trim().toLowerCase(Locale.ROOT);
        List<UserRow> rows = jdbc.query(
                "SELECT id, email, full_name, role, password_hash FROM users WHERE email = ?",
                (rs, rowNum) -> new UserRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("email"),
                        rs.getString("full_name"),
                        Role.valueOf(rs.getString("role")),
                        rs.getString("password_hash")
                ),
                email
        );
        if (rows.isEmpty() || !passwordEncoder.matches(request.password(), rows.getFirst().passwordHash())) {
            throw ApiException.unauthorized("INVALID_CREDENTIALS", "Invalid email or password");
        }

        UserRow user = rows.getFirst();
        String token = jwtService.issueToken(user.id(), user.email(), user.role());
        return ResponseEntity.ok(new AuthResponse(user.id(), user.email(), user.fullName(), user.role(), token));
    }

    private record UserRow(UUID id, String email, String fullName, Role role, String passwordHash) {}
}
