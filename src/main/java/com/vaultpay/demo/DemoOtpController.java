package com.vaultpay.demo;

import com.vaultpay.utils.ApiResponse;
import com.vaultpay.utils.exception.InvalidInputException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.springframework.http.HttpStatus.TOO_MANY_REQUESTS;

@RestController
@RequestMapping("/api/v1/users/public/demo-otp/{scenario}")
public class DemoOtpController {

    private static final int EXPIRY_SECONDS = 300;
    private static final int MAX_CHALLENGES = 1000;
    private final SecureRandom random = new SecureRandom();
    // Demo challenges have no user, email address, wallet, or account credentials.
    private final Map<UUID, Challenge> challenges = new HashMap<>();

    @PostMapping("/start")
    public synchronized ResponseEntity<ApiResponse<IssuedCode>> start(@PathVariable String scenario) {
        validateScenario(scenario);
        Instant now = Instant.now();
        challenges.values().removeIf(challenge -> !challenge.expiresAt().isAfter(now));
        if (challenges.size() >= MAX_CHALLENGES) {
            return ResponseEntity.status(TOO_MANY_REQUESTS).cacheControl(CacheControl.noStore())
                    .body(new ApiResponse<>(false, "Demo is busy. Try again shortly.", null));
        }
        UUID id = UUID.randomUUID();
        String otp = String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
        challenges.put(id, new Challenge(scenario, otp, now.plusSeconds(EXPIRY_SECONDS)));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new ApiResponse<>(true, "Demo code generated", new IssuedCode(id, otp)));
    }

    @PostMapping("/verify")
    public synchronized ResponseEntity<ApiResponse<Void>> verify(
            @PathVariable String scenario, @Valid @RequestBody VerifyCode request
    ) {
        validateScenario(scenario);
        Challenge challenge = challenges.get(request.challengeId());
        if (challenge == null || !challenge.scenario().equals(scenario)
                || !challenge.expiresAt().isAfter(Instant.now()) || !challenge.otp().equals(request.otp())) {
            throw new InvalidInputException("Code is incorrect or expired. Check it or request a new code.");
        }
        challenges.remove(request.challengeId());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new ApiResponse<>(true, "Demo code verified", null));
    }

    private void validateScenario(String scenario) {
        if (!scenario.equals("signup") && !scenario.equals("password-reset")) {
            throw new InvalidInputException("Unknown OTP demo scenario");
        }
    }

    public record IssuedCode(UUID challengeId, String otp) {}

    public record VerifyCode(@NotNull UUID challengeId, @NotNull @Pattern(regexp = "[0-9]{6}") String otp) {}

    private record Challenge(String scenario, String otp, Instant expiresAt) {}
}
