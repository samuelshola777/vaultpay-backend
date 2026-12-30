package com.vaultpay.userauthmgt.user;

import com.vaultpay.userauthmgt.user.request.UserCreateRequest;
import com.vaultpay.userauthmgt.user.request.UserLoginRequest;
import com.vaultpay.userauthmgt.user.request.UserResetPasswordRequest;
import com.vaultpay.userauthmgt.user.request.UserVerifyOtpRequest;
import com.vaultpay.userauthmgt.user.response.UserAuthResponse;
import com.vaultpay.userauthmgt.user.response.UserResponse;
import com.vaultpay.userauthmgt.userotp.UserOtp;
import com.vaultpay.userauthmgt.userotp.UserOtpRepository;
import com.vaultpay.userauthmgt.userotp.UserOtpType;
import com.vaultpay.utils.appsecurity.JwtService;
import com.vaultpay.utils.emailsenderservice.EmailSenderService;
import com.vaultpay.utils.exception.InvalidInputException;
import com.vaultpay.utils.exception.InvalidOperationException;
import com.vaultpay.utils.exception.ResourceNotFoundException;
import com.vaultpay.utils.exception.EmailVerificationRequiredException;
import com.vaultpay.wallet.WalletService;
import com.vaultpay.activitylog.ActivityAction;
import com.vaultpay.activitylog.ActivityLogService;
import com.vaultpay.notification.NotificationService;
import com.vaultpay.notification.NotificationType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import io.jsonwebtoken.JwtException;

@Service
@RequiredArgsConstructor
@Slf4j
public class UserService {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final String BROWSER_ACCOUNT_DOMAIN = "@vaultpay.invalid";

    private final UserRepository userRepository;
    private final UserOtpRepository userOtpRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final EmailSenderService emailSenderService;
    private final WalletService walletService;
    private final NotificationService notificationService;
    private final ActivityLogService activityLogService;

    @Value("${app.security.max-login-attempts:5}")
    private int maxLoginAttempts;

    @Value("${app.security.login-lock-minutes:15}")
    private long loginLockMinutes;

    @Value("${app.otp.expiration-minutes}")
    private long otpExpirationMinutes;

    @Transactional
    public UserResponse register(UserCreateRequest request) {
        try {
            String email = normalizeEmail(request.email());
            if (email.endsWith(BROWSER_ACCOUNT_DOMAIN)) {
                throw new InvalidInputException("This email domain is reserved");
            }
            if (userRepository.existsByEmailIgnoreCase(email)) {
                throw new InvalidOperationException("An account already exists with this email");
            }

            User user = User.builder()
                    .firstName(clean(request.firstName()))
                    .lastName(clean(request.lastName()))
                    .email(email)
                    .password(passwordEncoder.encode(request.password()))
                    .phoneNumber(cleanNullable(request.phoneNumber()))
                    .role(UserRole.USER)
                    .status(UserStatus.PENDING_VERIFICATION)
                    .emailVerified(false)
                    .build();

            User savedUser = userRepository.save(user);
            String verificationCode = createVerificationOtp(savedUser);
            sendVerificationEmailSafely(savedUser, verificationCode);
            activityLogService.log(savedUser.getId(), ActivityAction.REGISTERED, "USER", "User registered");
            return mapToResponse(savedUser);
        }catch(Exception e){
            log.info(e.getMessage()+"<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<");
        return mapToResponse(User.builder()
        .firstName("")
        .lastName("")
        .email("")
        .phoneNumber("")
        .role(UserRole.USER)
        .status(UserStatus.PENDING_VERIFICATION)
                .emailVerified(false)
        .build());
        }
    }

    @Transactional
    public void verifyEmail(UserVerifyOtpRequest request) {
        verifyAccount(findEmailAccount(request.email()), request.otp());
    }

    private void verifyAccount(User user, String code) {
        if (user.isEmailVerified()) {
            throw new InvalidOperationException("Email is already verified");
        }

        UserOtp otp = userOtpRepository
                .findFirstByUserAndTypeAndUsedFalseOrderByCreatedAtDesc(user, UserOtpType.EMAIL_VERIFICATION)
                .orElseThrow(() -> new InvalidInputException("Verification code is invalid or expired"));

        if (otp.getExpiresAt().isBefore(LocalDateTime.now())
                || !passwordEncoder.matches(code, otp.getCodeHash())) {
            throw new InvalidInputException("Verification code is invalid or expired");
        }

        otp.setUsed(true);
        user.setEmailVerified(true);
        user.setStatus(UserStatus.ACTIVE);
        userOtpRepository.save(otp);
        userRepository.save(user);
        walletService.createWalletForUser(user);
        notificationService.create(user, NotificationType.ACCOUNT, "Account verified",
                "Your VaultPay account and NGN wallet are now active.");
        activityLogService.log(user.getId(), ActivityAction.VERIFIED, "USER", "Email verified");
    }

    @Transactional
    public void resendVerificationOtp(String email) {
        User user = findEmailAccount(email);
        if (user.isEmailVerified()) {
            throw new InvalidOperationException("Email is already verified");
        }
        String verificationCode = createVerificationOtp(user);
        emailSenderService.sendVerificationOtp(user.getEmail(), user.getFirstName(), verificationCode);
    }

    public UserAuthResponse login(UserLoginRequest request) {
        User user = userRepository.findByEmailIgnoreCase(normalizeEmail(request.email())).orElse(null);
        if (user == null) {
            throw new InvalidInputException("Email or password is incorrect");
        }
        if (user.getLockedUntil() != null && user.getLockedUntil().isAfter(LocalDateTime.now())) {
            throw new InvalidOperationException("Account is temporarily locked. Try again later");
        }
        if (!passwordEncoder.matches(request.password(), user.getPassword())) {
            registerFailedLogin(user);
            throw new InvalidInputException("Email or password is incorrect");
        }
        if (!user.isEmailVerified()) {
            throw new EmailVerificationRequiredException(user.getEmail());
        }
        if (user.getStatus() != UserStatus.ACTIVE) {
            throw new InvalidOperationException("Account is not active");
        }

        user.setFailedLoginAttempts(0);
        user.setLockedUntil(null);
        userRepository.save(user);
        UserAuthResponse response = tokensFor(user);
        activityLogService.log(user.getId(), ActivityAction.LOGIN, "AUTHENTICATION", "User logged in");
        return response;
    }

    @Transactional
    public UserAuthResponse refresh(String refreshToken) {
        try {
            String email = jwtService.extractSubject(refreshToken);
            User user = userRepository.findByEmailIgnoreCase(email)
                    .orElseThrow(() -> new InvalidInputException("Refresh token is invalid"));
            if (user.getStatus() != UserStatus.ACTIVE || !jwtService.isValid(refreshToken, user, "refresh")) {
                throw new InvalidInputException("Refresh token is invalid or expired");
            }
            return tokensFor(user);
        } catch (JwtException | IllegalArgumentException exception) {
            throw new InvalidInputException("Refresh token is invalid or expired");
        }
    }

    @Transactional
    public void logout(User user) {
        user.setTokenVersion(user.getTokenVersion() + 1);
        userRepository.save(user);
        activityLogService.log(user.getId(), ActivityAction.LOGOUT, "AUTHENTICATION", "User logged out");
    }

    @Transactional
    public void forgotPassword(String email) {
        User user = userRepository.findByEmailIgnoreCase(normalizeEmail(email))
                .filter(account -> account.getBrowserOwnerHash() == null).orElse(null);
        if (user == null) {
            return;
        }
        emailSenderService.sendPasswordResetOtp(user.getEmail(), user.getFirstName(),
                createOtp(user, UserOtpType.PASSWORD_RESET));
    }

    @Transactional
    public void resetPassword(UserResetPasswordRequest request) {
        User user = userRepository.findByEmailIgnoreCase(normalizeEmail(request.email()))
                .filter(account -> account.getBrowserOwnerHash() == null)
                .orElseThrow(() -> new InvalidInputException("Password reset code is invalid or expired"));
        resetAccountPassword(user, request);
    }

    private void resetAccountPassword(User user, UserResetPasswordRequest request) {
        if (!request.newPassword().equals(request.confirmPassword())) {
            throw new InvalidInputException("Password confirmation does not match");
        }
        UserOtp otp = userOtpRepository
                .findFirstByUserAndTypeAndUsedFalseOrderByCreatedAtDesc(user, UserOtpType.PASSWORD_RESET)
                .orElseThrow(() -> new InvalidInputException("Password reset code is invalid or expired"));
        if (otp.getExpiresAt().isBefore(LocalDateTime.now())
                || !passwordEncoder.matches(request.otp(), otp.getCodeHash())) {
            throw new InvalidInputException("Password reset code is invalid or expired");
        }
        otp.setUsed(true);
        user.setPassword(passwordEncoder.encode(request.newPassword()));
        user.setTokenVersion(user.getTokenVersion() + 1);
        user.setFailedLoginAttempts(0);
        user.setLockedUntil(null);
        userOtpRepository.save(otp);
        userRepository.save(user);
        notificationService.create(user, NotificationType.SECURITY, "Password changed",
                "Your account password was reset successfully.");
        activityLogService.log(user.getId(), ActivityAction.PASSWORD_RESET, "AUTHENTICATION", "Password reset");
    }

    public UserResponse getProfile(User currentUser) {
        return mapToResponse(currentUser);
    }

    @Transactional
    public BrowserSignup registerBrowserAccount(String firstName, String lastName, String email, String password) {
        validateBrowserPassword(password);
        String normalizedEmail = normalizeEmail(email);
        if (normalizedEmail.endsWith(BROWSER_ACCOUNT_DOMAIN)) {
            throw new InvalidInputException("This email domain is reserved");
        }
        if (userRepository.existsByEmailIgnoreCase(normalizedEmail)) {
            throw new InvalidOperationException("An account already exists with this email");
        }
        byte[] randomBytes = new byte[32];
        SECURE_RANDOM.nextBytes(randomBytes);
        String owner = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
        User user = userRepository.save(User.builder()
                .firstName(clean(firstName)).lastName(clean(lastName))
                .email(normalizedEmail)
                .password(passwordEncoder.encode(password))
                .browserOwnerHash(passwordEncoder.encode(owner)).build());
        String code = createVerificationOtp(user);
        activityLogService.log(user.getId(), ActivityAction.REGISTERED, "USER", "Browser account registered");
        return new BrowserSignup(user.getEmail(), code, user.getId() + ":" + owner);
    }

    @Transactional
    public BrowserCode issueBrowserCode(String ownership, UserOtpType type) {
        User user = browserAccount(ownership);
        if (type == UserOtpType.EMAIL_VERIFICATION && user.isEmailVerified()) {
            throw new InvalidOperationException("Email is already verified");
        }
        return new BrowserCode(user.getEmail(), createOtp(user, type));
    }

    @Transactional
    public BrowserCode issueBrowserResetCode(String ownership, String email) {
        if (email == null) {
            return issueBrowserCode(ownership, UserOtpType.PASSWORD_RESET);
        }
        String normalizedEmail = normalizeEmail(email);
        return findOwnedBrowserAccount(ownership)
                .filter(user -> user.getEmail().equals(normalizedEmail))
                .map(user -> new BrowserCode(user.getEmail(), createOtp(user, UserOtpType.PASSWORD_RESET)))
                .orElse(null);
    }

    @Transactional
    public void verifyBrowserAccount(String ownership, UserVerifyOtpRequest request) {
        User account = browserAccount(ownership);
        requireMatchingEmail(account, request.email());
        verifyAccount(account, request.otp());
    }

    @Transactional
    public void resetBrowserPassword(String ownership, UserResetPasswordRequest request) {
        User account = browserAccount(ownership);
        requireMatchingEmail(account, request.email());
        validateBrowserPassword(request.newPassword());
        resetAccountPassword(account, request);
    }

    private void validateBrowserPassword(String password) {
        if (password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new InvalidInputException("Use a password of at most 72 UTF-8 bytes");
        }
    }

    private User browserAccount(String ownership) {
        return findOwnedBrowserAccount(ownership)
                .orElseThrow(() -> new InvalidInputException("Open this page in the browser where you signed up"));
    }

    private Optional<User> findOwnedBrowserAccount(String ownership) {
        if (ownership == null || !ownership.matches(
                "[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}(?:@vaultpay\\.invalid)?:[A-Za-z0-9_-]{43}")) {
            return Optional.empty();
        }
        String[] parts = ownership.split(":", 2);
        // Older browser cookies identify the account by its generated email.
        Optional<User> account = parts[0].endsWith(BROWSER_ACCOUNT_DOMAIN)
                ? userRepository.findBrowserAccountForUpdate(parts[0])
                : userRepository.findBrowserAccountByIdForUpdate(UUID.fromString(parts[0]));
        return account
                .filter(user -> user.getRole() == UserRole.USER)
                .filter(user -> user.getStatus() == UserStatus.ACTIVE
                        || user.getStatus() == UserStatus.PENDING_VERIFICATION)
                .filter(user -> passwordEncoder.matches(parts[1], user.getBrowserOwnerHash()));
    }

    private void requireMatchingEmail(User account, String email) {
        if (!account.getEmail().equals(normalizeEmail(email))) {
            throw new InvalidInputException("This code is for a different account");
        }
    }

    public record BrowserSignup(String email, String otp, String owner) {}

    public record BrowserCode(String email, String otp) {}

    private String createVerificationOtp(User user) {
        return createOtp(user, UserOtpType.EMAIL_VERIFICATION);
    }

    private String createOtp(User user, UserOtpType type) {
        userOtpRepository.deleteAllByUserAndType(user, type);
        String code = generateOtp();
        UserOtp otp = UserOtp.builder()
                .user(user)
                .codeHash(passwordEncoder.encode(code))
                .type(type)
                .expiresAt(LocalDateTime.now().plusMinutes(otpExpirationMinutes))
                .used(false)
                .build();
        userOtpRepository.save(otp);
        return code;
    }

    private void sendVerificationEmailSafely(User user, String code) {
        try {
            emailSenderService.sendVerificationOtp(user.getEmail(), user.getFirstName(), code);
        } catch (RuntimeException exception) {
            log.error("User {} was registered, but the verification email could not be sent",
                    user.getId(), exception);
        }
    }

    private String generateOtp() {
        return String.format(Locale.ROOT, "%06d", SECURE_RANDOM.nextInt(1_000_000));
    }

    private User findEmailAccount(String email) {
        return userRepository.findByEmailIgnoreCase(normalizeEmail(email))
                .filter(account -> account.getBrowserOwnerHash() == null)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));
    }

    private UserResponse mapToResponse(User user) {
        return new UserResponse(
                user.getId(), user.getFirstName(), user.getLastName(), user.getEmail(),
                user.getPhoneNumber(), user.getRole(), user.getStatus(), user.isEmailVerified(),
                user.getCreatedAt()
        );
    }

    private String normalizeEmail(String email) {
        if (email == null || email.isBlank()) {
            throw new InvalidInputException("Email is required");
        }
        return email.trim().toLowerCase(Locale.ROOT);
    }

    private String clean(String value) {
        return value == null ? null : value.trim();
    }

    private String cleanNullable(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private void registerFailedLogin(User user) {
        int attempts = user.getFailedLoginAttempts() + 1;
        user.setFailedLoginAttempts(attempts);
        if (attempts >= maxLoginAttempts) {
            user.setLockedUntil(LocalDateTime.now().plusMinutes(loginLockMinutes));
            user.setFailedLoginAttempts(0);
        }
        userRepository.save(user);
    }

    private UserAuthResponse tokensFor(User user) {
        return new UserAuthResponse(
                jwtService.generateAccessToken(user), jwtService.generateRefreshToken(user),
                "Bearer", jwtService.getExpirationSeconds(), mapToResponse(user)
        );
    }
}
